package com.termux.shadereditor.opengl;

import android.content.Context;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.opengl.GLES30;

import androidx.annotation.NonNull;

import com.termux.shadereditor.beat.MiniJson;
import com.termux.shadereditor.beat.SongClock;
import com.termux.shadereditor.beat.SongIndex;
import com.termux.shadereditor.beat.SongInputSpec;
import com.termux.shadereditor.beat.SongNames;
import com.termux.shadereditor.beat.SongRuntime;
import com.termux.shadereditor.beat.SongVectorsCheck;

import java.io.BufferedReader;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The on-device self-check of SONG_INPUT_SPEC.md (F.S3, P4/P6/P7; intent SONG_SELFCHECK): the names file's
 * self-check shader, compiled by this GPU's driver, fed by the REAL song layer (song index -> pack loader with
 * the identity check -> SongInputs session -> BuiltinSongUniforms: declared uniforms, song_table / curves /
 * spectrum uploads, song_bands) in an own offscreen GL context, rendered into a 256 x 4 R32F target and read
 * back. The wallpaper's renderer and clock are not touched: the fixed clock and the scripted live inputs are
 * set on this instance only. The read-back numbers are written to a file; comrade compares them with
 * song_input_vectors.json (JVM: SongDeviceReadbackTest), so the phone never parses the 6 MB vectors file.
 * <p>Request file, one job per line, tab-separated:
 * <br>P &lt;label&gt; &lt;pack file&gt; &lt;t seconds&gt;   -- that pack at heard time t (fixed clock, "playing")
 * <br>L &lt;label&gt; &lt;slow&gt; &lt;live_inputs json&gt; -- live mode with these scripted live inputs (scenario e seam)
 * <br>S &lt;label&gt;                              -- the song that PLAYS NOW by the real song clock (waits up to 20 s
 * for its pack); the status line names the pack, the clock source and the wall clock of the frame
 * <br>W &lt;label&gt; &lt;ms&gt;                         -- wait (no record)
 * <br>Output: &lt;out&gt;.bin = 1024 float32 LE per job in request order (NaN when a job failed),
 * &lt;out&gt;.txt = one status line per job.
 */
public final class SongSelfCheck {
	private static final int W = 256, H = 4;

	private SongSelfCheck() {
	}

	public static void run(@NonNull Context context, @NonNull File request, @NonNull File out) {
		long t0 = System.nanoTime();
		EGLDisplay dpy = EGL14.EGL_NO_DISPLAY;
		EGLContext ctx = EGL14.EGL_NO_CONTEXT;
		EGLSurface surf = EGL14.EGL_NO_SURFACE;
		try (PrintWriter txt = new PrintWriter(new File(out.getPath() + ".txt"), "UTF-8");
				DataOutputStream bin = new DataOutputStream(new java.io.BufferedOutputStream(
						new FileOutputStream(out.getPath() + ".bin")))) {
			SongNames names = SongRuntime.names(context);
			SongIndex index = SongRuntime.index();
			if (names == null || index == null) {
				throw new IllegalStateException("names file or song index missing");
			}
			dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
			int[] ver = new int[2];
			EGL14.eglInitialize(dpy, ver, 0, ver, 1);
			EGLConfig[] cfg = new EGLConfig[1];
			int[] n = new int[1];
			EGL14.eglChooseConfig(dpy, new int[]{EGL14.EGL_RENDERABLE_TYPE, 0x40 /* ES3 */, EGL14.EGL_SURFACE_TYPE,
					EGL14.EGL_PBUFFER_BIT, EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
					EGL14.EGL_NONE}, 0, cfg, 0, 1, n, 0);
			if (n[0] < 1) {
				throw new IllegalStateException("no EGL config");
			}
			ctx = EGL14.eglCreateContext(dpy, cfg[0], EGL14.EGL_NO_CONTEXT,
					new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE}, 0);
			surf = EGL14.eglCreatePbufferSurface(dpy, cfg[0],
					new int[]{EGL14.EGL_WIDTH, 16, EGL14.EGL_HEIGHT, 16, EGL14.EGL_NONE}, 0);
			if (ctx == EGL14.EGL_NO_CONTEXT || surf == EGL14.EGL_NO_SURFACE
					|| !EGL14.eglMakeCurrent(dpy, surf, surf, ctx)) {
				throw new IllegalStateException("no offscreen GL context (EGL error " + EGL14.eglGetError() + ")");
			}
			GlDevice device = new GlDevice(32);
			String fragment = "#version 300 es\nprecision highp float; precision highp int;\n" + names.helperGlsl + "\n"
					+ names.selfcheckBodyGlsl
					+ "\nout vec4 o; void main(){ o = vec4(songSelfcheck(ivec2(gl_FragCoord.xy))); }\n";
			List<String> verr = new SongInputSpec(names).validate(fragment);
			if (!verr.isEmpty()) {
				throw new IllegalStateException("validator rejects the self-check shader: " + verr);
			}
			long c0 = System.nanoTime();
			GlProgramBuildResult built = device.createProgram(
					"#version 300 es\nin vec2 position;\nvoid main() { gl_Position = vec4(position, 0., 1.); }\n",
					fragment, ShaderLineMapping.identity());
			if (!built.succeeded() || built.getProgram() == null) {
				throw new IllegalStateException("self-check shader does not compile: " + built.getInfoLog());
			}
			double compileMs = (System.nanoTime() - c0) / 1e6;
			GlProgram program = built.getProgram();
			int[] ids = new int[2];
			GLES20.glGenTextures(1, ids, 0);
			GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ids[0]);
			GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST);
			GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST);
			GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES30.GL_R32F, W, H, 0, GLES30.GL_RED, GLES20.GL_FLOAT, null);
			GLES20.glGenFramebuffers(1, ids, 1);
			GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, ids[1]);
			GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D,
					ids[0], 0);
			int status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER);
			String target = "R32F";
			if (status != GLES20.GL_FRAMEBUFFER_COMPLETE) {       // no single-channel float target: RGBA32F
				GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES30.GL_RGBA32F, W, H, 0, GLES20.GL_RGBA, GLES20.GL_FLOAT,
						null);
				status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER);
				target = "RGBA32F";
			}
			if (status != GLES20.GL_FRAMEBUFFER_COMPLETE) {
				throw new IllegalStateException("float render target incomplete: 0x" + Integer.toHexString(status));
			}
			device.resetState();
			BuiltinSongUniforms song = new BuiltinSongUniforms(context);
			song.configure(device, List.of(program), true, true, null);
			if (!song.active()) {
				throw new IllegalStateException("the self-check program declares no song input?");
			}
			ProgramBindings bindings = new ProgramBindings(program);
			Mesh quad = Mesh.fullScreenQuad();
			ByteBuffer px = ByteBuffer.allocateDirect(W * H * 16).order(ByteOrder.nativeOrder());
			ByteBuffer rec = ByteBuffer.allocate(W * H * 4).order(ByteOrder.LITTLE_ENDIAN);
			int[] maxTex = new int[1];
			GLES20.glGetIntegerv(GLES20.GL_MAX_TEXTURE_SIZE, maxTex, 0);
			txt.println(String.format(Locale.US, "# %s | GL %s | %s | max texture %d | target %s | self-check compile %.0f ms",
					names.logLine(), GLES20.glGetString(GLES20.GL_VERSION), GLES20.glGetString(GLES20.GL_RENDERER),
					maxTex[0], target, compileMs));
			int jobs = 0, failed = 0;
			try (BufferedReader r = new BufferedReader(new InputStreamReader(new java.io.FileInputStream(request),
					StandardCharsets.UTF_8))) {
				String line;
				while ((line = r.readLine()) != null) {
					if (line.isEmpty() || line.startsWith("#")) {
						continue;
					}
					String[] f = line.split("\t", 4);
					if (f[0].equals("W")) {
						Thread.sleep(Long.parseLong(f[2]));
						continue;
					}
					long j0 = System.nanoTime();
					String extra = "";
					String state;
					int frames = 0;
					try {
						if (f[0].equals("P")) {
							SongIndex.Entry e = index.byPack(f[2]);
							if (e == null) {
								throw new IllegalStateException("not in the song index: " + f[2]);
							}
							double t = Double.parseDouble(f[3]);
							song.debugLive = null;
							// "playing" with speed 0: the clock stands at t (the vectors' point checks)
							song.debugSnap = new SongClock.Snap(e, t, System.nanoTime(), true, 0.0, true, "selfcheck",
									"selfcheck");
							long deadline = System.nanoTime() + 20_000_000_000L;
							while (true) {
								long now = System.nanoTime();
								song.beginFrame(now, now);
								frames++;
								if (song.cachedFor(e.pack)) {
									break;
								}
								if (now > deadline) {
									throw new IllegalStateException("pack not ready after 20 s (stale? see song_input.log)");
								}
								Thread.sleep(4);
							}
						} else if (f[0].equals("L")) {
							Map<String, Object> j = MiniJson.obj(MiniJson.parse(f[3]));
							song.debugSnap = SongClock.NONE;
							song.debugLiveSlow = Double.parseDouble(f[2]);
							song.debugLive = SongVectorsCheck.liveFromJson(j);
							long now = System.nanoTime();
							song.beginFrame(now, now);
							frames++;
						} else if (f[0].equals("S")) {
							song.debugLive = null;
							song.debugSnap = null;                    // the real song clock
							long deadline = System.nanoTime() + 20_000_000_000L;
							long now, wallMs;
							while (true) {
								now = System.nanoTime();
								wallMs = System.currentTimeMillis();
								song.beginFrame(now, now);
								frames++;
								if (song.cachedPack() != null) {
									break;
								}
								if (now > deadline) {
									throw new IllegalStateException("no cached song is playing (live mode after 20 s)");
								}
								Thread.sleep(4);
							}
							extra = "\tpack=" + song.cachedPack() + "\twall_ms=" + wallMs + "\tsrc="
									+ song.clockSource();
						} else {
							throw new IllegalStateException("unknown job " + f[0]);
						}
						bindings.clear();
						song.apply(bindings, 0);
						GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, ids[1]);
						device.setViewport(0, 0, W, H);
						device.applyBindings(bindings);
						device.draw(quad, program);
						GLES20.glFinish();
						px.clear();
						GLES20.glReadPixels(0, 0, W, H, GLES20.GL_RGBA, GLES20.GL_FLOAT, px);
						int err = GLES20.glGetError();
						if (err != 0) {
							throw new IllegalStateException("GL error 0x" + Integer.toHexString(err));
						}
						FloatBuffer fb = px.asFloatBuffer();
						rec.clear();
						for (int i = 0; i < W * H; i++) {
							rec.putFloat(fb.get(i * 4));
						}
						state = String.format(Locale.US, "ok cached=%.0f jumps=%.0f time=%.4f", song.value("song_cached"),
								song.value("song_jumps"), song.value("song_time"));
					} catch (Exception ex) {
						failed++;
						rec.clear();
						for (int i = 0; i < W * H; i++) {
							rec.putFloat(Float.NaN);
						}
						state = "FAILED " + ex;
					}
					bin.write(rec.array());
					jobs++;
					txt.println(String.format(Locale.US, "%s\t%s\t%s\tframes=%d\t%.1f ms%s", f[0], f[1], state, frames,
							(System.nanoTime() - j0) / 1e6, extra));
				}
			}
			song.debugSnap = null;
			song.debugLive = null;
			song.release();
			String done = String.format(Locale.US, "SongInput selfcheck device run: %d jobs, %d failed, %.1f s -> %s.bin",
					jobs, failed, (System.nanoTime() - t0) / 1e9, out.getPath());
			txt.println("# " + done);
			SongRuntime.log(done);
		} catch (Throwable e) {
			SongRuntime.log("SongInput error selfcheck: " + e + (e.getCause() != null ? " <- " + e.getCause() : ""));
			android.util.Log.w(SongRuntime.TAG, "selfcheck", e);
		} finally {
			if (dpy != EGL14.EGL_NO_DISPLAY) {
				EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
				if (surf != EGL14.EGL_NO_SURFACE) {
					EGL14.eglDestroySurface(dpy, surf);
				}
				if (ctx != EGL14.EGL_NO_CONTEXT) {
					EGL14.eglDestroyContext(dpy, ctx);
				}
			}
		}
	}
}
