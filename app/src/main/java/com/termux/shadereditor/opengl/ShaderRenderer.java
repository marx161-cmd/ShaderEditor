package com.termux.shadereditor.opengl;

import android.annotation.SuppressLint;
import android.annotation.TargetApi;
import android.content.Context;
import android.hardware.display.DisplayManager;
import android.opengl.GLES20;
import android.opengl.GLSurfaceView;
import android.os.Build;
import android.view.Display;
import android.view.MotionEvent;
import android.view.WindowManager;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.Collections;
import java.util.List;

import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;

public class ShaderRenderer implements GLSurfaceView.Renderer {
	public interface OnRendererListener {
		void onInfoLog(@NonNull List<ShaderError> error);

		void onFramesPerSecond(int fps);
	}

	public static final String UNIFORM_BACKBUFFER = "backbuffer";
	public static final String UNIFORM_BATTERY = "battery";
	public static final String UNIFORM_BATTERY_TEMP = "batteryTemp";
	public static final String UNIFORM_CAMERA_ADDENT = "cameraAddent";
	public static final String UNIFORM_CAMERA_BACK = "cameraBack";
	public static final String UNIFORM_CAMERA_FRONT = "cameraFront";
	public static final String UNIFORM_CAMERA_ORIENTATION = "cameraOrientation";
	public static final String UNIFORM_DATE = "date";
	public static final String UNIFORM_DAYTIME = "daytime";
	public static final String UNIFORM_FRAME_NUMBER = "frame";
	public static final String UNIFORM_FTIME = "ftime";
	public static final String UNIFORM_GRAVITY = "gravity";
	public static final String UNIFORM_GYROSCOPE = "gyroscope";
	public static final String UNIFORM_LAST_NOTIFICATION_TIME = "lastNotificationTime";
	public static final String UNIFORM_LIGHT = "light";
	public static final String UNIFORM_LINEAR = "linear";
	public static final String UNIFORM_MAGNETIC = "magnetic";
	public static final String UNIFORM_MOUSE = "mouse";
	public static final String UNIFORM_NIGHT_MODE = "nightMode";
	public static final String UNIFORM_NOTIFICATION_COUNT = "notificationCount";
	public static final String UNIFORM_OFFSET = "offset";
	public static final String UNIFORM_ORIENTATION = "orientation";
	public static final String UNIFORM_INCLINATION = "inclination";
	public static final String UNIFORM_INCLINATION_MATRIX = "inclinationMatrix";
	public static final String UNIFORM_POINTERS = "pointers";
	public static final String UNIFORM_POINTER_COUNT = "pointerCount";
	public static final String UNIFORM_POSITION = "position";
	public static final String UNIFORM_POWER_CONNECTED = "powerConnected";
	public static final String UNIFORM_PRESSURE = "pressure";
	public static final String UNIFORM_PROXIMITY = "proximity";
	public static final String UNIFORM_RESOLUTION = "resolution";
	public static final String UNIFORM_SURFACE_RESOLUTION = "surfaceResolution";
	public static final String UNIFORM_ROTATION_MATRIX = "rotationMatrix";
	public static final String UNIFORM_ROTATION_VECTOR = "rotationVector";
	public static final String UNIFORM_SCREEN_LOCKED = "screenLocked";
	public static final String UNIFORM_SECOND = "second";
	public static final String UNIFORM_START_RANDOM = "startRandom";
	public static final String UNIFORM_SUB_SECOND = "subsecond";
	public static final String UNIFORM_TIME = "time";
	public static final String UNIFORM_MEDIA_VOLUME = "mediaVolume";
	public static final String UNIFORM_MIC_AMPLITUDE = "micAmplitude";
	public static final String UNIFORM_MPV_AUDIO_LEVEL = "mpvAudioLevel";
	// Beat clock (beat/BeatClock.java): continuous count (wraps at 1024),
	// phase 0..1, confidence 0..1, BPM, source 0 none / 1 live / 2 cached map.
	public static final String UNIFORM_BEAT_COUNT = "beatCount";
	public static final String UNIFORM_BEAT_PHASE = "beatPhase";
	public static final String UNIFORM_BEAT_CONF = "beatConf";
	public static final String UNIFORM_BEAT_BPM = "beatBpm";
	public static final String UNIFORM_BEAT_SOURCE = "beatSource";
	public static final String UNIFORM_TOUCH = "touch";
	public static final String UNIFORM_TOUCH_START = "touchStart";

	private static final int MAX_TEXTURES = 32;
	private static final long FPS_UPDATE_FREQUENCY_NS = 200000000L;
	private static final float NS_PER_SECOND = 1000000000f;
	private static final float DEFAULT_REFRESH_RATE = 60f;

	private final GlDevice device = new GlDevice(MAX_TEXTURES);
	private final RendererProgramManager programManager =
			new RendererProgramManager(MAX_TEXTURES);
	private final ShaderRenderPipeline renderPipeline =
			new ShaderRenderPipeline(device, Mesh.fullScreenQuad());
	private final BuiltinUniforms builtinUniforms;
	private final Context context;
	private final Object thumbnailLock = new Object();

	@Nullable
	private OnRendererListener onRendererListener;
	@NonNull
	private BuiltinUniforms.SurfaceState surfaceState =
			BuiltinUniforms.SurfaceState.empty();
	private long lastRender;
	private byte[] thumbnail = new byte[1];
	private boolean captureThumbnail;
	private volatile long nextFpsUpdate;
	private volatile float sum;
	private volatile float samples;
	private volatile int lastFps;
	private volatile float refreshRate = DEFAULT_REFRESH_RATE;
	private float quality = 1f;
	// KEEP_STATE + in-place reload (scope.md 2026-10-23, v112)
	private volatile boolean sourceChanged;
	private volatile boolean keepState;
	private volatile long pausedAtNs;
	private boolean freshContext;
	private boolean programsReady;
	private int surfaceWidth;
	private int surfaceHeight;
	private volatile SimFeed simFeed;   // "#define FEED <name>" (v113)
	private volatile FrameFile frameFile;   // "#define FRAME_FILE <sampler> <file>" (v159, toybox)
	private volatile boolean frameFileDropped;   // the old one's texture is deleted on the GL thread
	private FrameFile frameFileOld;
	// FPS_CAP frames (v114): the vsync the pacer requested this frame for; each frame is presented at that vsync +
	// PRESENT_LATENCY_NS (eglPresentationTimeANDROID), so frames land evenly spaced instead of 1..4 vsyncs apart,
	// and the feed is sampled for that same moment. 0 = not paced (present as soon as possible).
	private static final long PRESENT_LATENCY_NS = 50_000_000L;   // 33 ms: 13 of 54 frames ready < 2 ms before target -> slipped a vsync
	private volatile long pacedFrameNs;
	private long presentNs;

	public ShaderRenderer(Context context) {
		this.context = context;
		builtinUniforms = new BuiltinUniforms(context);
	}

	public void setVersion(int version) {
		programManager.setVersion(version);
	}

	public void setFragmentShader(String source, float quality) {
		setQuality(quality);
		programManager.setFragmentShader(source);
		sourceChanged = true;   // reloaded on the next frame if no new context does it first
		resetFps();
	}

	// Same feed + exports as before = keep the running one (its touch counters and mappings).
	private volatile boolean feedShown;   // between onSurfaceChanged and pause (v132)

	public void setFeed(String name, List<String> exports) {
		SimFeed f = simFeed;
		if (name == null) {
			simFeed = null;
			if (f != null) {
				f.close();
			}
		} else if (f == null || !f.getName().equals(name) || !f.getExports().equals(exports)) {
			SimFeed nf = new SimFeed(name, exports, context);
			if (f != null) {
				f.close();
			}
			// v132: a feed switched in while ALREADY shown (SET_WALLPAPER intent) never saw a surface change, so it
			// stayed "hidden" and its brain sat paused until the next hide/show. Hand it the live state now.
			if (feedShown && surfaceWidth > 0) {
				nf.setCanvas(surfaceWidth, surfaceHeight);
				nf.setVisible(true);
			}
			simFeed = nf;
		}
	}

	/** v159: the FRAME_FILE line of the source ({sampler, path}) or null; same line = keep the running one. */
	public void setFrameFile(String[] decl) {
		FrameFile f = frameFile;
		if (decl == null) {
			if (f != null) {
				frameFile = null;
				dropFrameFile(f);
			}
		} else if (f == null || !f.getSampler().equals(decl[0]) || !f.getPath().equals(decl[1])) {
			frameFile = new FrameFile(decl[0], decl[1]);
			if (f != null) {
				dropFrameFile(f);
			}
		}
	}

	private synchronized void dropFrameFile(FrameFile f) {
		if (frameFileOld != null && frameFileOld != f) {
			frameFileOld.releaseGl(null);   // two drops before a frame: the first one's texture leaks with nothing
		}
		frameFileOld = f;
		frameFileDropped = true;
	}

	private void applyFrameFile(List<ProgramBindings> bindings, long nowNs) {
		if (frameFileDropped) {
			synchronized (this) {
				if (frameFileOld != null) {
					frameFileOld.releaseGl(device);
					frameFileOld = null;
				}
				frameFileDropped = false;
			}
		}
		FrameFile ff = frameFile;
		if (ff != null) {
			ff.apply(device, bindings, nowNs);
		}
	}

	public void setPacedFrame(long frameTimeNanos) {
		pacedFrameNs = frameTimeNanos;
	}

	public void setKeepState(boolean keep) {
		keepState = keep;
	}

	// Called by the view after the GL thread paused.
	public void pause() {
		synchronized (this) {
			statLastNs = 0;   // the hidden gap is not a frame interval
		}
		feedShown = false;
		SimFeed f = simFeed;
		if (f != null) {
			f.setVisible(false);
		}
		if (keepState) {
			builtinUniforms.pauseListeners();
			pausedAtNs = System.nanoTime();
		} else {
			builtinUniforms.release();
		}
	}

	public void setQuality(float quality) {
		this.quality = quality;
		builtinUniforms.setQuality(quality);
	}

	public void setOnRendererListener(OnRendererListener listener) {
		onRendererListener = listener;
	}

	@Override
	public void onSurfaceCreated(GL10 gl, EGLConfig config) {
		freshContext = true;
		sourceChanged = false;
		SimFeed f = simFeed;
		if (f != null) {
			f.releaseGl(null);           // the old context took its PBOs/FBO with it
		}
		FrameFile ff = frameFile;
		if (ff != null) {
			ff.releaseGl(null);          // v159: and the frame texture
		}
		device.resetState();
		device.disable(GLES20.GL_CULL_FACE);
		device.disable(GLES20.GL_BLEND);
		device.disable(GLES20.GL_DEPTH_TEST);
		device.setClearColor(0f, 0f, 0f, 1f);

		discardContextResources();
		var thumbnailErrors = renderPipeline.createContextResources();
		if (!thumbnailErrors.isEmpty()) {
			submitErrors(thumbnailErrors);
		}

		loadProgram();
	}

	private void loadProgram() {
		programsReady = false;
		if (programManager.hasPreparedShader()) {
			resetFps();
			var reloadResult = programManager.reload(context, device);
			submitErrors(reloadResult.textureErrors());
			if (reloadResult.succeeded()) {
				submitErrors(Collections.emptyList());
				programsReady = true;
				configureUniforms();
			} else if (!reloadResult.programErrors().isEmpty()) {
				submitErrors(reloadResult.programErrors());
			}
		}
	}

	private void configureUniforms() {
		List<GlProgram> programs;
		if (programManager.isMultipass()) {
			programs = programManager.getPassPrograms().stream()
					.map(RendererProgramManager.PassProgram::program)
					.toList();
		} else {
			programs = List.of(programManager.getMainProgram());
		}
		builtinUniforms.configure(
				device,
				programs,
				programManager.getFTimeMax(),
				programManager.getTextureResources(),
				programManager.isMultipass(),
				programManager.getExternalTextures(),
				programManager.isGles3(),
				programManager.usesSongInputs(),
				programManager.sourceText());
	}

	// The source changed while the context is alive (KEEP_STATE pause, or "Update wallpaper"
	// while visible): free the old shader's GL objects, build the new one, fresh clock.
	private void reloadInPlace() {
		sourceChanged = false;
		SimFeed f = simFeed;
		if (f != null) {
			f.releaseGl(device);
		}
		FrameFile ff = frameFile;
		if (ff != null) {
			ff.releaseGl(device);        // v159: re-created (and fully uploaded) on the next frame
		}
		builtinUniforms.release();
		renderPipeline.releaseTargets();
		renderPipeline.releaseMultipassTargets();
		programManager.releaseContextResources(device);
		loadProgram();
		surfaceState = builtinUniforms.updateSurface(
				surfaceWidth, surfaceHeight, System.nanoTime());
	}

	@Override
	public void onSurfaceChanged(GL10 gl, int width, int height) {
		long now = System.nanoTime();
		lastRender = now;
		refreshRate = getRefreshRate(context);
		// KEEP_STATE resume: same context, same size -> keep every buffer, the clock skips the
		// hidden span, only the listeners come back.
		boolean kept = !freshContext && programsReady &&
				width == surfaceWidth && height == surfaceHeight;
		freshContext = false;
		surfaceWidth = width;
		surfaceHeight = height;
		feedShown = true;
		SimFeed feed = simFeed;
		if (feed != null) {
			feed.setCanvas(width, height);
			feed.setVisible(true);
		}
		if (kept) {
			long paused = pausedAtNs;
			pausedAtNs = 0;
			if (paused > 0) {
				builtinUniforms.skipClock(now - paused);
			}
			configureUniforms();
			resetFps();
			return;
		}
		surfaceState = builtinUniforms.updateSurface(width, height, now);
		if (surfaceState.renderTargetsChanged()) {
			renderPipeline.releaseTargets();
			renderPipeline.releaseMultipassTargets();
		}

		resetFps();
	}

	// v156 WALLPAPER SHELF live row: frames drawn + intervals since the shelf last asked (GL thread writes).
	private long statLastNs, statFrames, statSumNs, statMaxNs;

	/** {frames, sum of frame intervals ns, longest interval ns} since the last call; resets the counters. */
	public synchronized long[] takeFrameStats() {
		long[] r = {statFrames, statSumNs, statMaxNs};
		statFrames = 0;
		statSumNs = 0;
		statMaxNs = 0;
		return r;
	}

	private synchronized void countFrame() {
		long t = System.nanoTime();
		if (statLastNs > 0) {
			long d = t - statLastNs;
			++statFrames;
			statSumNs += d;
			if (d > statMaxNs) {
				statMaxNs = d;
			}
		}
		statLastNs = t;
	}

	@Override
	public void onDrawFrame(GL10 gl) {
		countFrame();
		if (sourceChanged && !freshContext) {
			reloadInPlace();
		}
		long paced = pacedFrameNs;
		presentNs = paced > 0 ? paced + PRESENT_LATENCY_NS : 0L;
		if (presentNs > 0) {
			android.opengl.EGLExt.eglPresentationTimeANDROID(
					android.opengl.EGL14.eglGetCurrentDisplay(),
					android.opengl.EGL14.eglGetCurrentSurface(android.opengl.EGL14.EGL_DRAW),
					presentNs);
		}
		if (programManager.isMultipass()) {
			renderMultipassFrame();
		} else {
			renderSinglePassFrame();
		}
	}

	// v136 song inputs (SONG_INPUT_SPEC.md C.1): "now" = the instant this frame is SHOWN -- presentNs for FPS_CAP
	// frames (paced vsync + 50 ms, what the sim feed uses), else now + one vsync.
	private long songInstant() {
		return presentNs > 0 ? presentNs : System.nanoTime() + (long) (1e9f / Math.max(refreshRate, 1f));
	}

	private void renderSinglePassFrame() {
		var surfaceProgram = programManager.getSurfaceProgram();
		var mainProgram = programManager.getMainProgram();
		var surfaceBindings = programManager.getSurfaceBindings();
		if (surfaceProgram == null ||
				mainProgram == null ||
				surfaceBindings == null) {
			device.clear(GLES20.GL_COLOR_BUFFER_BIT |
					GLES20.GL_DEPTH_BUFFER_BIT);
			cancelCaptureThumbnail();
			return;
		}

		if (!renderPipeline.hasTargets()) {
			var targetErrors = renderPipeline.ensureTargets(
					context,
					surfaceState.renderWidth(),
					surfaceState.renderHeight(),
					programManager.getBackBufferParameters());
			if (!targetErrors.isEmpty()) {
				submitErrors(targetErrors);
			}
			if (!renderPipeline.hasTargets()) {
				cancelCaptureThumbnail();
				return;
			}
		}

		var frame = builtinUniforms.beginFrame(renderPipeline.getBackTexture(), songInstant());
		if (frame == null) {
			device.clear(GLES20.GL_COLOR_BUFFER_BIT |
					GLES20.GL_DEPTH_BUFFER_BIT);
			cancelCaptureThumbnail();
			return;
		}

		applyButtons(frame.bindings());
		applyFrameFile(frame.bindings(), frame.now());
		renderPipeline.renderMainPass(frame.bindings().get(0), mainProgram);
		renderPipeline.renderSurfacePass(
				surfaceBindings,
				surfaceProgram,
				frame.surfaceWidth(),
				frame.surfaceHeight());
		renderPipeline.swapTargets();
		captureThumbnail();

		if (onRendererListener != null) {
			updateFps(frame.now());
		}

		builtinUniforms.endFrame();
	}

	private void renderMultipassFrame() {
		var passes = programManager.getPassPrograms();
		if (passes.isEmpty()) {
			device.clear(GLES20.GL_COLOR_BUFFER_BIT |
					GLES20.GL_DEPTH_BUFFER_BIT);
			cancelCaptureThumbnail();
			return;
		}

		var frame = builtinUniforms.beginFrame(null, songInstant());
		if (frame == null) {
			device.clear(GLES20.GL_COLOR_BUFFER_BIT |
					GLES20.GL_DEPTH_BUFFER_BIT);
			cancelCaptureThumbnail();
			return;
		}

		int surfaceWidth = frame.surfaceWidth();
		int surfaceHeight = frame.surfaceHeight();

		if (!renderPipeline.hasMultipassTargets()) {
			boolean gles3 = programManager.isGles3();
			boolean halfFloat = device.supportsHalfFloatColorBuffer(gles3);
			var targetErrors = renderPipeline.ensureMultipassTargets(
					passes,
					programManager.getComputeImages(),
					surfaceWidth,
					surfaceHeight,
					quality,
					halfFloat,
					gles3);
			if (!targetErrors.isEmpty()) {
				submitErrors(targetErrors);
			}
			if (!renderPipeline.hasMultipassTargets()) {
				cancelCaptureThumbnail();
				return;
			}
		}

		applyButtons(frame.bindings());
		applyFrameFile(frame.bindings(), frame.now());
		SimFeed feed = simFeed;
		if (feed != null) {
			feed.apply(frame.bindings(), presentNs > 0 ? presentNs : frame.now());
		}
		renderPipeline.renderMultipass(
				frame.bindings(),
				passes,
				surfaceWidth,
				surfaceHeight);
		if (feed != null) {
			feed.afterFrame(renderPipeline, device, frame.now());
		}
		captureMultipassThumbnail(frame.bindings());

		if (onRendererListener != null) {
			updateFps(frame.now());
		}

		builtinUniforms.endFrame();
	}

	// CONTROL NOTIFICATION (v116): "uniform int u_btn_<id>" = presses of that button so far.
	private static void applyButtons(List<ProgramBindings> bindings) {
		String[] names = com.termux.shadereditor.service.ShaderControls.uniformNames();
		for (int i = 0; i < names.length; ++i) {
			int n = com.termux.shadereditor.service.ShaderControls.count(i);
			for (ProgramBindings pb : bindings) {
				pb.setInt(names[i], n);
			}
		}
		// v156 WALLPAPER SHELF controls: "uniform int|float u_ctl_<id>" = the value set on the shelf (values only,
		// never a recompile)
		var controls = com.termux.shadereditor.service.ShelfControls.controls();
		for (int i = 0; i < controls.length; ++i) {
			if (!controls[i].hasUniform()) {
				continue;   // v157: a TEXT control is for the brain only (GLSL has no strings)
			}
			float v = com.termux.shadereditor.service.ShelfControls.value(i);
			boolean slider = controls[i].kind == com.termux.shadereditor.service.ShelfControls.SLIDER;
			for (ProgramBindings pb : bindings) {
				if (slider) {
					pb.setFloat(controls[i].uniform, v);
				} else {
					pb.setInt(controls[i].uniform, Math.round(v));
				}
			}
		}
	}

	public void unregisterListeners() {
		pause();
	}

	public void touchAt(MotionEvent e) {
		builtinUniforms.updateTouch(e);
		SimFeed f = simFeed;
		if (f != null) {
			f.touch(e);
		}
	}

	/** v128 TOUCH GATE: the launcher's COMMAND_TAP (a tap on empty home space). */
	public void wallpaperTap(long uptimeNs) {
		SimFeed f = simFeed;
		if (f != null) {
			f.tapConfirmed(uptimeNs);
		}
	}

	public void setOffset(float x, float y) {
		builtinUniforms.updateOffset(x, y);
	}

	public byte[] getThumbnail() {
		synchronized (thumbnailLock) {
			captureThumbnail = true;
			try {
				thumbnailLock.wait(1000);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				captureThumbnail = false;
				return null;
			}
			return thumbnail;
		}
	}

	private void resetFps() {
		sum = 0;
		samples = 0;
		lastFps = 0;
		nextFpsUpdate = 0;
	}

	private void submitErrors(@NonNull List<ShaderError> errors) {
		if (onRendererListener != null) {
			onRendererListener.onInfoLog(errors);
		}
	}

	private void discardContextResources() {
		builtinUniforms.clearConfiguration();
		renderPipeline.discardContextResources();
		programManager.discardContextResources();
	}

	private void captureThumbnail() {
		synchronized (thumbnailLock) {
			var surfaceBindings = programManager.getSurfaceBindings();
			var surfaceProgram = programManager.getSurfaceProgram();
			if (captureThumbnail &&
					surfaceBindings != null &&
					surfaceProgram != null) {
				thumbnail = renderPipeline.captureThumbnail(
						surfaceBindings,
						surfaceProgram);
				captureThumbnail = false;
				thumbnailLock.notifyAll();
			}
		}
	}

	private void captureMultipassThumbnail(@NonNull List<ProgramBindings> bindings) {
		synchronized (thumbnailLock) {
			if (captureThumbnail) {
				thumbnail = renderPipeline.captureMultipassThumbnail(
						bindings,
						programManager.getPassPrograms());
				captureThumbnail = false;
				thumbnailLock.notifyAll();
			}
		}
	}

	private void cancelCaptureThumbnail() {
		synchronized (thumbnailLock) {
			if (captureThumbnail) {
				captureThumbnail = false;
				thumbnailLock.notifyAll();
			}
		}
	}

	private void updateFps(long now) {
		long delta = now - lastRender;

		synchronized (this) {
			sum += Math.min(NS_PER_SECOND / delta, refreshRate);

			if (++samples > 0xffff) {
				sum = sum / samples;
				samples = 1;
			}
		}

		if (now > nextFpsUpdate) {
			int fps = Math.round(sum / samples);
			if (fps != lastFps && onRendererListener != null) {
				onRendererListener.onFramesPerSecond(fps);
				lastFps = fps;
			}
			nextFpsUpdate = now + FPS_UPDATE_FREQUENCY_NS;
		}

		lastRender = now;
	}

	private static float getRefreshRate(Context context) {
		float refreshRate = DEFAULT_REFRESH_RATE;
		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
			Display display = getDisplay(context);
			if (display != null && display.getMode() != null) {
				refreshRate = display.getMode().getRefreshRate();
			}
		} else {
			WindowManager windowManager = (WindowManager) context
					.getSystemService(Context.WINDOW_SERVICE);
			if (windowManager != null) {
				refreshRate = windowManager.getDefaultDisplay()
						.getRefreshRate();
			}
		}
		return refreshRate > 0f ? refreshRate : DEFAULT_REFRESH_RATE;
	}

	@SuppressLint("UseRequiresApi")
	@TargetApi(Build.VERSION_CODES.R)
	private static Display getDisplay(Context context) {
		try {
			return context.getDisplay();
		} catch (UnsupportedOperationException e) {
			// Fall through. Thrown when the context isn't associated
			// with a display.
		}
		DisplayManager displayManager = context.getSystemService(
				DisplayManager.class);
		if (displayManager == null) {
			return null;
		}
		return displayManager.getDisplay(Display.DEFAULT_DISPLAY);
	}
}
