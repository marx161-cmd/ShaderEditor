package com.termux.shadereditor.opengl;

import android.content.Context;
import android.opengl.GLES20;
import android.opengl.GLES30;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shadereditor.beat.BeatClock;
import com.termux.shadereditor.beat.MusicState;
import com.termux.shadereditor.beat.SongClock;
import com.termux.shadereditor.beat.SongInputs;
import com.termux.shadereditor.beat.SongLoader;
import com.termux.shadereditor.beat.SongModel;
import com.termux.shadereditor.beat.SongNames;
import com.termux.shadereditor.beat.SongPlan;
import com.termux.shadereditor.beat.SongRead;
import com.termux.shadereditor.beat.SongRuntime;

import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.nio.ShortBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * The song inputs of SONG_INPUT_SPEC.md on the GL side (v136, package P steps P4/P6/P7): which song_
 * names each program declares (SongPlan, opt-in by declaration), ONE evaluation per frame at the frame's
 * presentation instant (C.1), the declared uniforms per program, and the song textures:
 * song_table (RGBA32F 2048 x 160, allocated once, the pack's rows written when a pack is ready; a
 * separate small live table is bound in live mode and while loading -- never a half-written table),
 * song_curves / song_curves200 (R16F), song_spectrum / song_spectrum200 (R8) allocated once at their cap
 * and filled in <= 1 MB chunks per frame, song_bands (R32F 120 x 1, per frame).
 * A shader with no song_ name: configure() returns at once, nothing is computed, set or bound.
 */
final class BuiltinSongUniforms {
	private static final int CHUNK_BYTES = 1 << 20;
	private static final String[] BIG = {"song_curves", "song_spectrum", "song_curves200", "song_spectrum200"};
	private static final int[] BIG_NEED = {SongLoader.NEED_CURVES_TEX, SongLoader.NEED_SPECTRUM_TEX,
			SongLoader.NEED_CURVES200_TEX, SongLoader.NEED_SPECTRUM200_TEX};

	/** Test seam (vectors scenario e / the device self-check): scripted live inputs instead of the detectors. */
	volatile SongInputs.LiveInputs debugLive;
	volatile double debugLiveSlow;
	/** Test seam (the device self-check): a fixed song clock for THIS instance only (the wallpaper is not touched). */
	@Nullable
	volatile SongClock.Snap debugSnap;

	@NonNull
	private final Context context;
	private GlDevice device;
	private boolean gles3;
	@Nullable
	private SongNames names;
	@Nullable
	private SongInputs inputs;
	@Nullable
	private SongInputs.Session session;
	private SongPlan[] plans = new SongPlan[0];
	private boolean active;
	private int needs;
	private boolean wantBands, wantTable;
	private final boolean[] wantBig = new boolean[4];
	@Nullable
	private volatile BeatClock beatClock;

	// `// READ` declarations of this shader (SONG_READ.md): dynamic uniforms, values on the GL thread
	@Nullable
	private SongRead.Reader reader;
	private double[] readValues = new double[0];
	private ReadSlot[][] readPlans = new ReadSlot[0][];

	private static final class ReadSlot {
		final String name;
		final int offset, floats;

		ReadSlot(String name, int offset, int floats) {
			this.name = name;
			this.offset = offset;
			this.floats = floats;
		}
	}

	// per frame
	private float[] values = new float[0];
	private float[][] arrays = new float[0][];
	private SongNames.Uniform[] arrayUniforms = new SongNames.Uniform[0];
	private final float[] bandsF = new float[120];
	private final SongInputs.LiveInputs liveIn = new SongInputs.LiveInputs();
	private double unwrapped;
	private double lastWrapped = Double.NaN;
	private float lastChange = Float.NaN;
	private final List<double[]> changeList = new ArrayList<>();
	private String liveKey = "\u0000";
	private final JdspBandsFeed bandsFeed = new JdspBandsFeed();
	private long lastAudioNanos = Long.MIN_VALUE / 2;

	// textures
	@Nullable
	private GlTexture2D packTable, liveTable, bandsTex;
	private final GlTexture2D[] big = new GlTexture2D[4];
	@Nullable
	private SongModel uploaded;          // the model whose data the pack textures hold completely
	@Nullable
	private SongModel uploading;
	private int stage, stageRow;
	private int liveStamp = -1;
	private String lastState = "";

	BuiltinSongUniforms(@NonNull Context context) {
		this.context = context;
	}

	boolean active() {
		return active;
	}

	/** GL thread. usesSong = the source mentions song_ at all (else nothing is looked up). */
	void configure(@NonNull GlDevice device, @NonNull List<GlProgram> programs, boolean usesSong, boolean gles3,
			@Nullable String sourceText) {
		this.device = device;
		this.gles3 = gles3;
		active = false;
		reader = null;
		readValues = new double[0];
		readPlans = new ReadSlot[0][];
		plans = new SongPlan[programs.size()];
		needs = 0;
		wantBands = wantTable = false;
		java.util.Arrays.fill(wantBig, false);
		if (usesSong) {
			SongNames n = SongRuntime.names(context);
			if (n != null) {
				names = n;
				for (int i = 0; i < plans.length; i++) {
					GlProgram p = programs.get(i);
					plans[i] = SongPlan.build(n, name -> device.hasUniform(p, name));
					if (plans[i] != null) {
						active = true;
						needs |= plans[i].needs;
						for (String t : plans[i].textures) {
							wantTable |= t.equals("song_table");
							wantBands |= t.equals("song_bands");
							for (int b = 0; b < 4; b++) {
								wantBig[b] |= t.equals(BIG[b]);
							}
						}
					}
				}
			}
		}
		// `// READ` lines: a shader declares what it wants from the cache and gets a uniform (SONG_READ.md)
		if (sourceText != null && sourceText.contains("// READ") && names != null) {
			SongRead.Parse rp = SongRead.parse(sourceText);
			for (String e : rp.errors) {
				SongRuntime.log("SongInput read " + e);
			}
			if (!rp.decls.isEmpty()) {
				reader = new SongRead.Reader(names, rp.decls, SongRuntime::log);
				readValues = new double[reader.floats()];
				readPlans = new ReadSlot[programs.size()][];
				for (int i = 0; i < plans.length; i++) {
					List<ReadSlot> slots = new ArrayList<>();
					for (int k = 0; k < rp.decls.size(); k++) {
						SongRead.Decl d = rp.decls.get(k);
						addReadSlot(programs.get(i), slots, d.name, reader.offset(k), d.floats);
						addReadSlot(programs.get(i), slots, d.knownName(), reader.offset(k) + d.floats, 1);
					}
					readPlans[i] = slots.toArray(new ReadSlot[0]);
					if (!slots.isEmpty()) {
						active = true;
					}
				}
				SongRuntime.log("SongInput read configure programs " + programs.size() + " declarations "
						+ rp.decls.size() + " slots " + countReadSlots());
			}
		}
		if (!gles3) {                      // the song textures need ES 3 (float formats, texelFetch)
			wantTable = wantBands = false;
			java.util.Arrays.fill(wantBig, false);
			needs &= SongLoader.NEED_CURVES_NOW | SongLoader.NEED_STEMBANDS;   // plain uniforms work on ES 2
		}
		// textures this shader no longer declares
		if (!wantTable) {
			device.deleteTexture(packTable);
			device.deleteTexture(liveTable);
			packTable = liveTable = null;
		}
		if (!wantBands) {
			device.deleteTexture(bandsTex);
			bandsTex = null;
		}
		for (int b = 0; b < 4; b++) {
			if (!wantBig[b]) {
				device.deleteTexture(big[b]);
				big[b] = null;
			}
		}
		uploaded = uploading = null;
		liveStamp = -1;
		if (reader != null) {
			needs |= SongLoader.NEED_READS;
		}
		if (!active) {
			releaseClock();
			return;
		}
		SongNames n = names;
		if (inputs == null) {
			inputs = new SongInputs(n);
			session = inputs.newSession();
			values = new float[n.floats];
			List<SongNames.Uniform> au = new ArrayList<>();
			for (SongNames.Uniform u : n.uniforms) {
				if (u.array > 0) {
					au.add(u);
				}
			}
			arrayUniforms = au.toArray(new SongNames.Uniform[0]);
			arrays = new float[arrayUniforms.length][];
			for (int i = 0; i < arrays.length; i++) {
				arrays[i] = new float[arrayUniforms[i].array];
			}
		}
		if (beatClock == null) {
			beatClock = BeatClock.acquire(context);
		}
		SongLoader sl = SongRuntime.loader(context);
		if (sl != null) {
			sl.setReads(reader != null ? reader.decls : java.util.Collections.emptyList());
		}
		SongRuntime.log("SongInput configure programs " + programs.size() + " needs " + needs
				+ (wantTable ? " song_table" : "") + (wantBands ? " song_bands" : "")
				+ (wantBig[0] ? " song_curves" : "") + (wantBig[1] ? " song_spectrum" : "")
				+ (wantBig[2] ? " song_curves200" : "") + (wantBig[3] ? " song_spectrum200" : ""));
	}

	private int countReadSlots() {
		int n = 0;
		for (ReadSlot[] p : readPlans) {
			n += p == null ? 0 : p.length;
		}
		return n;
	}

	/** One declared uniform, only if this program kept it AND its GL type matches (0x8B50..52 = vec2..4). */
	private void addReadSlot(@NonNull GlProgram p, @NonNull List<ReadSlot> out, @NonNull String name, int offset,
			int floats) {
		if (!device.hasUniform(p, name)) {
			return;
		}
		int want = floats == 1 ? GLES20.GL_FLOAT : 0x8B4F + floats;   // vec2 0x8B50, vec3 0x8B51, vec4 0x8B52
		int got = device.getUniformType(p, name);
		if (got != want) {
			SongRuntime.log("SongInput read '" + name + "' has GL type 0x" + Integer.toHexString(got)
					+ ", not 0x" + Integer.toHexString(want) + " (declare it as " + typeName(floats) + ") -- not set");
			return;
		}
		out.add(new ReadSlot(name, offset, floats));
	}

	private static String typeName(int floats) {
		return floats == 1 ? "float" : "vec" + floats;
	}

	/** The old GL context is gone: forget its texture objects (never delete them in the new one). */
	void discardContext() {
		packTable = liveTable = bandsTex = null;
		java.util.Arrays.fill(big, null);
		uploaded = uploading = null;
		liveStamp = -1;
	}

	/** Any thread (pause): only the listener. */
	void release() {
		releaseClock();
	}

	private void releaseClock() {
		if (beatClock != null) {
			BeatClock.release();
			beatClock = null;
		}
	}

	/**
	 * Once per frame, GL thread, before any program's apply. instantNs = the instant this frame is shown
	 * (System.nanoTime base): the song clock is evaluated there (C.1).
	 */
	void beginFrame(long instantNs, long now) {
		if (!active) {
			return;
		}
		if (beatClock == null) {
			beatClock = BeatClock.acquire(context);
		}
		BeatClock clock = beatClock;
		SongInputs.Session s = session;
		SongNames n = names;
		for (int k = 0; k < 4; k++) {          // declared = allocated once at the cap (D.3): never an unbound sampler
			if (wantBig[k] && big[k] == null) {
				allocBig(k);
			}
		}
		SongClock.Snap own = debugSnap;
		SongClock.Snap snap = own != null ? own : clock.songSnap();
		double wall = instantNs / 1e9;
		double t = snap.heardAt(instantNs);
		SongLoader loader = SongRuntime.loader(context);
		SongModel ready = null;
		SongRead.Reader readNow = null;
		if (snap.entry != null && loader != null && snap.anchored) {
			SongLoader.Loaded l = loader.ready(snap.entry, needs);
			if (l == null) {
				loader.request(snap.entry, needs);
				SongRuntime.lastPack = snap.entry.pack;
			} else if (texturesReady(l)) {
				ready = l.model;
				readNow = l.read;
				SongRuntime.lastPack = l.entry.pack;
			}
		}
		SongInputs.LiveInputs dbg = debugLive;
		SongInputs.Frame f;
		if (dbg != null) {
			f = s.frame;
			inputs.liveEval(dbg, debugLiveSlow, f.values, f.bands, s.live);
			f.cached = false;
			f.model = null;
			f.live = s.live;
			liveStamp = -1;
		} else {
			if (snap.key == null ? liveKey != null : !snap.key.equals(liveKey)) {
				liveKey = snap.key;       // the live session restarts with the song (liveTime resets in track())
				changeList.clear();
			}
			fillLive(clock, s, wall, now, ready == null);
			f = s.frame(wall, snap.key, t, snap.playing, snap.speed, ready, liveIn, wantBands);
		}
		for (int i = 0; i < values.length; i++) {
			values[i] = (float) f.values[i];
		}
		for (int i = 0; i < arrays.length; i++) {
			System.arraycopy(values, arrayUniforms[i].offset, arrays[i], 0, arrays[i].length);
		}
		if (reader != null) {
			if (readNow != null && f.cached && readNow.floats() == readValues.length) {
				readNow.eval(t, readValues);
			} else {
				java.util.Arrays.fill(readValues, 0.0);   // not available: every _known reads 0
			}
		}
		if (wantTable && f.live != null) {
			uploadLive(f.live);
		}
		if (wantBands) {
			for (int i = 0; i < 120; i++) {
				bandsF[i] = (float) f.bands[i];
			}
			if (bandsTex == null) {
				bandsTex = device.createTexture2D();
			}
			device.updateFloatTexture2D(bandsTex, bandsF, 120, 1);
		}
		String state = (f.cached ? "cached " : "live ") + (snap.key == null ? "-" : snap.key);
		if (!state.equals(lastState)) {
			lastState = state;
			SongRuntime.log("SongInput state " + state + String.format(java.util.Locale.US, " t=%.3f jumps=%.0f",
					t, s.jumps()));
		}
		frameCached = f.cached;
		lastSource = snap.source + " " + snap.route;
	}

	private String lastSource = "";

	@NonNull
	String clockSource() {
		return lastSource;
	}

	private boolean frameCached;

	/** The last frame's values came from this pack (file name), all declared textures uploaded. */
	boolean cachedFor(@NonNull String pack) {
		return frameCached && uploaded != null && session != null && session.frame.model == uploaded
				&& pack.equals(uploaded.stem + ".npz");
	}

	/** The pack (stem) the last frame's values came from, null in live mode / while loading. */
	@Nullable
	String cachedPack() {
		return frameCached && uploaded != null && session != null && session.frame.model == uploaded
				? uploaded.stem : null;
	}

	float value(@NonNull String name) {
		return values[names.off(name)];
	}

	/** Per program: only what it declares. */
	void apply(@NonNull ProgramBindings b, int index) {
		if (!active || index >= plans.length) {
			return;
		}
		SongPlan p = plans[index];
		if (p != null) {
			for (SongNames.Uniform u : p.scalars) {
				b.setFloat(u.name, values[u.offset]);
			}
			for (SongNames.Uniform u : p.arrays) {
				for (int i = 0; i < arrayUniforms.length; i++) {
					if (arrayUniforms[i] == u) {
						b.setFloatArray(u.name, u.array, arrays[i]);
					}
				}
			}
			for (String t : p.textures) {
				switch (t) {
					case "song_table":
						b.setTexture(t, frameCached && packTable != null ? packTable : liveTable);
						break;
					case "song_bands":
						b.setTexture(t, bandsTex);
						break;
					default:
						for (int k = 0; k < 4; k++) {
							if (t.equals(BIG[k])) {
								b.setTexture(t, big[k]);
							}
						}
						break;
				}
			}
		}
		if (index < readPlans.length && readPlans[index] != null) {
			for (ReadSlot s : readPlans[index]) {
				switch (s.floats) {
					case 1: b.setFloat(s.name, (float) readValues[s.offset]); break;
					case 2: b.setFloat2(s.name, new float[]{(float) readValues[s.offset],
							(float) readValues[s.offset + 1]}); break;
					case 3: b.setFloat3(s.name, new float[]{(float) readValues[s.offset],
							(float) readValues[s.offset + 1], (float) readValues[s.offset + 2]}); break;
					default: b.setFloat4(s.name, new float[]{(float) readValues[s.offset],
							(float) readValues[s.offset + 1], (float) readValues[s.offset + 2],
							(float) readValues[s.offset + 3]}); break;
				}
			}
		}
	}


	// ------------------------------------------------------------------ live inputs (the real detectors)

	private void fillLive(BeatClock clock, SongInputs.Session s, double wall, long now, boolean liveMode) {
		SongInputs.LiveInputs in = liveIn;
		BeatClock.State st = clock.state();
		double wrapped = st.countAt(now);
		if (Double.isNaN(lastWrapped)) {
			unwrapped = wrapped;
		} else {
			double d = wrapped - lastWrapped;
			double w = BeatClock.BEAT_WRAP;
			d -= w * Math.floor(d / w + 0.5);
			unwrapped += d;
		}
		lastWrapped = wrapped;
		MusicState.Snapshot m = clock.music();
		bandsFeed.poll(now);
		if (bandsFeed.live) {
			lastAudioNanos = now;
		}
		float raw = bandsFeed.live ? bandsFeed.features[0] : 0f;     // norm_db of the frame rms over -60..0 dB
		in.rmsRaw = raw;
		in.rms = Math.min(1f, Math.max(0f, 1.5f * raw - 0.5f));      // = u_rms (floor moved to -40 dB)
		if (!liveMode) {
			return;             // cache mode: only the slow-level EMA keeps running
		}
		in.t = s.liveTime(wall);
		in.running = now - lastAudioNanos < 3_000_000_000L && st.bpm > 0;   // package D interpretation 5
		in.count = unwrapped;
		in.bpm = st.bpm;
		in.conf = st.conf;
		double liveStartWall = wall - in.t;
		in.kicks.clear();
		for (double[] k : clock.liveKicks()) {      // (nanos, strength, wrapped count at the hit)
			double tk = k[0] / 1e9 - liveStartWall;
			if (tk < 0 || tk > in.t) {
				continue;
			}
			double w = BeatClock.BEAT_WRAP;
			double back = wrapped - k[2];
			back -= w * Math.floor(back / w);
			in.kicks.add(new double[]{tk, k[1], in.running ? unwrapped - back : -1.0});
		}
		if (Float.isNaN(lastChange)) {
			lastChange = m.change;
		} else if (m.change != lastChange) {
			lastChange = m.change;
			double tc = m.changeNanos / 1e9 - liveStartWall;
			if (tc >= 0) {
				changeList.add(new double[]{tc, in.running ? unwrapped : -1.0});
				if (changeList.size() > 16) {
					changeList.remove(0);
				}
			}
		}
		in.changeList.clear();
		in.changeList.addAll(changeList);
		in.changes = m.change;
		in.changeAge = m.changeAge(now);
		for (int i = 0; i < 4; i++) {
			in.sec[i] = Math.max(m.secA[i], 0f);
			in.sec[4 + i] = Math.max(m.secB[i], 0f);
			in.cur[i] = Math.max(m.curA[i], 0f);
		}
		in.cur[4] = Math.max(m.curB[0], 0f);
		in.cur[5] = Math.max(m.curB[1], 0f);
		for (int i = 0; i < 120; i++) {       // = bands_db (108 bands, same centres), 108..119 = 0
			in.bands[i] = i < JdspBandsFeed.N && bandsFeed.live ? bandsFeed.cooked[i] : 0.0;
		}
	}

	// ------------------------------------------------------------------ textures

	private void uploadLive(SongInputs.LiveTable live) {
		int h = java.util.Arrays.hashCode(live.data);
		int w = names.tableWidth;
		if (liveTable == null) {
			liveTable = device.createTexture2D();
			device.allocTexture2D(liveTable, GLES30.GL_RGBA32F, w, SongInputs.LiveTable.ROWS, GLES20.GL_RGBA,
					GLES20.GL_FLOAT);
			liveStamp = ~h;
		}
		if (h != liveStamp) {              // rewritten only when it changed (a few times per second)
			liveStamp = h;
			device.subImage2D(liveTable, 0, 0, w, SongInputs.LiveTable.ROWS, GLES20.GL_RGBA, GLES20.GL_FLOAT,
					FloatBuffer.wrap(live.data));
		}
	}

	/** Uploads the loaded song's declared textures, <= 1 MB of big-texture rows per frame; true when complete. */
	private boolean texturesReady(SongLoader.Loaded l) {
		SongModel m = l.model;
		if (uploaded == m) {
			return true;
		}
		if (uploading != m) {
			uploading = m;
			uploaded = null;
			stage = -1;
			stageRow = 0;
		}
		SongNames n = names;
		if (stage == -1) {
			if (wantTable) {
				int w = n.tableWidth;
				if (packTable == null) {
					packTable = device.createTexture2D();
					device.allocTexture2D(packTable, GLES30.GL_RGBA32F, w, n.tableCapRows, GLES20.GL_RGBA,
							GLES20.GL_FLOAT);
				}
				// interpretation 8 (package D): the table goes up in one go, so a half-written table never shows
				device.subImage2D(packTable, 0, 0, w, m.tableRows, GLES20.GL_RGBA, GLES20.GL_FLOAT,
						FloatBuffer.wrap(m.table, 0, m.tableRows * w * 4));
			}
			stage = 0;
			stageRow = 0;
			return nextStage(l);
		}
		int budget = CHUNK_BYTES;
		while (stage < 4 && budget > 0) {
			if (!wantBig[stage]) {
				stage++;
				stageRow = 0;
				continue;
			}
			boolean curve = stage == 0 || stage == 2;
			SongModel.CurveTex c = stage == 0 ? l.curves : stage == 2 ? l.curves200 : null;
			SongModel.SpecTex sp = stage == 1 ? l.spectrum : stage == 3 ? l.spectrum200 : null;
			if (c == null && sp == null) {
				return false;                 // the loader has not built it (needs changed): asked again next frame
			}
			int width = curve ? c.width : sp.width, height = curve ? c.height : sp.height;
			int rowBytes = curve ? width * 2 : width;
			if (big[stage] == null) {
				allocBig(stage);
			}
			int rows = Math.min(height - stageRow, Math.max(budget / rowBytes, 1));
			if (rows > 0) {
				if (curve) {
					device.subImage2D(big[stage], 0, stageRow, width, rows, GLES30.GL_RED, GLES30.GL_HALF_FLOAT,
							ShortBuffer.wrap(c.data, stageRow * width, rows * width));
				} else {
					device.subImage2D(big[stage], 0, stageRow, width, rows, GLES30.GL_RED, GLES20.GL_UNSIGNED_BYTE,
							ByteBuffer.wrap(sp.data, stageRow * width, rows * width));
				}
				stageRow += rows;
				budget -= rows * rowBytes;
			}
			if (stageRow >= height) {
				stage++;
				stageRow = 0;
			}
		}
		return nextStage(l);
	}

	private void allocBig(int k) {
		boolean curve = k == 0 || k == 2;
		big[k] = device.createTexture2D();
		int capRows = capRows(names, BIG[k]);
		if (curve) {
			device.allocTexture2D(big[k], GLES30.GL_R16F, 2048, capRows, GLES30.GL_RED, GLES30.GL_HALF_FLOAT);
		} else {
			device.allocTexture2D(big[k], GLES30.GL_R8, 1920, capRows, GLES30.GL_RED, GLES20.GL_UNSIGNED_BYTE);
		}
	}

	private boolean nextStage(SongLoader.Loaded l) {
		while (stage < 4 && !wantBig[stage]) {
			stage++;
		}
		if (stage >= 4) {
			uploaded = uploading;
			uploading = null;
			return true;
		}
		return false;
	}

	private static int capRows(SongNames n, String texture) {
		for (Object o : com.termux.shadereditor.beat.MiniJson.arr(n.root.get("textures"))) {
			java.util.Map<String, Object> t = com.termux.shadereditor.beat.MiniJson.obj(o);
			if (texture.equals(t.get("name"))) {
				return (int) com.termux.shadereditor.beat.MiniJson.num(t.get("cap_rows"));
			}
		}
		throw new IllegalStateException(texture);
	}
}
