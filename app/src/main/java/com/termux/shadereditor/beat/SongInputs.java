package com.termux.shadereditor.beat;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The song layer's per-frame state (SONG_INPUT_SPEC.md A.1, A.2.3, C.3): which values a shader
 * gets this frame -- the pack's (cache mode, {@link SongModel#eval}) or the live fallback (live
 * mode, {@link #liveEval}) -- plus the session rules: song_jumps on song change and seek, song_cached
 * only while a verified pack is ready, the live session clock and the slow-level EMA.
 * Plain Java; the live detectors feed it through {@link LiveInputs} (the test seam: the JVM tests
 * feed the vectors' scripted live inputs here instead of the real detectors).
 */
public final class SongInputs {
	/** One frame of live inputs (vectors scenario e "live_inputs"). */
	public static final class LiveInputs {
		public double t;                         // live clock: seconds since the live session started
		public boolean running;
		public double count, bpm, conf;          // beat clock: UNWRAPPED count
		public final List<double[]> kicks = new ArrayList<>();       // (t, strength, count at the hit or -1)
		public double changes, changeAge;
		public final double[] sec = new double[8];
		public final List<double[]> changeList = new ArrayList<>(); // (t_change, count at the change or -1)
		public double rms, rmsRaw;
		public final double[] cur = new double[6];
		public final double[] bands = new double[120];

		public void clear() {
			t = 0;
			running = false;
			count = bpm = conf = 0;
			kicks.clear();
			changes = 0;
			changeAge = 0;
			Arrays.fill(sec, 0);
			changeList.clear();
			rms = rmsRaw = 0;
			Arrays.fill(cur, 0);
			Arrays.fill(bands, 0);
		}
	}

	/** The live song_table (A.2.3): 5 rows, start rows T0 1, T10 2, T11 3, T12 4, others 5. */
	public static final class LiveTable {
		public static final int ROWS = 5;
		public final float[] data;
		public final double[][] dir = new double[19][4];
		final double[][] times = new double[19][];

		LiveTable(int width) {
			data = new float[ROWS * width * 4];
		}
	}

	private static final int[] LIVE_START = new int[19];

	static {
		Arrays.fill(LIVE_START, 5);
		LIVE_START[0] = 1;
		LIVE_START[10] = 2;
		LIVE_START[11] = 3;
		LIVE_START[12] = 4;
	}

	final SongNames N;
	private final double[] scratchItem = new double[40];

	public SongInputs(SongNames names) {
		this.N = names;
	}

	public SongNames names() {
		return N;
	}

	public LiveTable newLiveTable() {
		return new LiveTable(N.tableWidth);
	}

	/**
	 * Live mode (no pack): every uniform's live/absent value from the live inputs (CLARIFICATIONS 19,
	 * gen_vectors.py live_eval). {@code slow} = the session's EMA of rms. Rewrites {@code tab}.
	 */
	public void liveEval(LiveInputs in, double slow, double[] v, double[] bands, LiveTable tab) {
		for (SongNames.Uniform u : N.uniforms) {
			double a;
			if (u.array > 0) {
				a = Double.isNaN(u.absent) ? 0.0 : u.absent;
			} else if (u.cls.equals("T") || u.cls.equals("M") || u.cls.equals("C")) {
				a = u.absent;
			} else {
				a = 0.0;
			}
			Arrays.fill(v, u.offset, u.offset + u.floats(), a);
		}
		double t = in.t;
		boolean run = in.running;
		double c = in.count, bpm = in.bpm, conf = in.conf;
		double sp = run ? 60.0 / bpm : 0.0;
		set(v, "song_cached", 0.0);
		set(v, "song_playing", run ? 1.0 : 0.0);
		set(v, "song_time", t);
		Arrays.fill(v, N.off("song_chroma"), N.off("song_chroma") + 12, 0.0);
		if (run) {
			set(v, "song_tempo", bpm);
			set(v, "song_tempo_usual", bpm);
			set(v, "song_beat", c);
			set(v, "song_beat_phase", c - Math.floor(c));
			set(v, "song_beat_length", sp);
			set(v, "song_beat_strength", conf);
			set(v, "song_beat_known", conf > N.constant("conf_gate") ? 1.0 : 0.0);
			double r = c - 4.0 * Math.floor(c / 4.0);
			set(v, "song_bar", Math.floor(c / 4.0));
			set(v, "song_bar_phase", r / 4.0);
			set(v, "song_bar_length", 4.0 * sp);
			set(v, "song_bar_length_beats", 4.0);
			set(v, "song_bar_since", r * sp);
			set(v, "song_bar_since_beats", r);
			set(v, "song_bar_in", (4.0 - r) * sp);
			set(v, "song_bar_in_beats", 4.0 - r);
			set(v, "song_bar_known", 1.0);
		} else {
			set(v, "song_tempo", 0.0);
			set(v, "song_tempo_usual", 0.0);
		}
		set(v, "song_section", in.changes);
		set(v, "song_section_since", in.changeAge);
		for (int i = 0; i < 8; i++) {
			set(v, "song_section_" + SongModel.AXES[i], SongModel.AXES[i].equals("tension") ? 0.0 : in.sec[i]);
		}
		set(v, "song_section_known", 1.0);
		if (!in.kicks.isEmpty()) {
			double[] k = in.kicks.get(in.kicks.size() - 1);
			set(v, "song_kick_since", t - k[0]);
			set(v, "song_kick_since_beats", run && k[2] >= 0 ? c - k[2] : N.absentT);
			set(v, "song_kick_strength", k[1]);
		}
		set(v, "song_kick_known", 1.0);
		set(v, "song_mix_level", in.rms);
		set(v, "song_mix_level_fast", in.rmsRaw);
		set(v, "song_mix_level_slow", slow);
		for (int i = 0; i < 6; i++) {
			set(v, "song_mix_" + SongModel.AXES[i], in.cur[i]);
		}
		set(v, "song_mix_known", 1.0);
		for (String nm : new String[]{"song_curves_rate", "song_curves_frames", "song_spectrum_rate",
				"song_spectrum_frames", "song_curves200_frames", "song_spectrum200_frames", "song_curves200_rate",
				"song_spectrum200_rate"}) {
			set(v, nm, 0.0);
		}
		// live table
		Arrays.fill(tab.data, 0f);
		int W = N.tableWidth;
		int capK = N.liveCapacity("kick"), capS = N.liveCapacity("section");
		List<double[]> kick = new ArrayList<>();
		for (int i = Math.max(0, in.kicks.size() - capK); i < in.kicks.size(); i++) {
			double[] k = in.kicks.get(i);
			kick.add(new double[]{k[0], k[2], k[1], 0.0});
		}
		List<double[]> beats = new ArrayList<>(), bars = new ArrayList<>();
		if (run) {
			int f = (int) Math.floor(c);
			for (int k = Math.max(0, f - 15); k <= f + 16; k++) {
				double tk = t + (k - c) * sp;
				double[] it = new double[24];
				it[0] = tk;
				it[1] = conf;
				it[2] = bpm;
				it[8] = -1.0;
				it[9] = -1.0;
				it[10] = Math.floorDiv(k, 4);
				it[11] = Math.floorMod(k, 4);
				beats.add(it);
				if (Math.floorMod(k, 4) == 0) {
					double[] b = new double[12];
					b[0] = tk;
					b[1] = k;
					b[2] = 4.0;
					b[9] = t + (k + 4 - c) * sp;
					b[10] = k + 4.0;
					b[11] = -1.0;
					bars.add(b);
				}
			}
		}
		List<double[]> secs = new ArrayList<>();
		for (int i = Math.max(0, in.changeList.size() - capS); i < in.changeList.size(); i++) {
			double[] ch = in.changeList.get(i);
			double[] it = new double[40];
			it[0] = ch[0];
			it[1] = N.absentT;
			it[2] = ch[1];
			it[3] = N.absentT;
			it[4] = it[5] = it[6] = it[7] = -1.0;
			secs.add(it);
		}
		for (int T = 0; T < 19; T++) {
			List<double[]> items = T == 0 ? kick : T == 10 ? beats : T == 11 ? bars : T == 12 ? secs : null;
			int n = items == null ? 0 : items.size();
			SongNames.Table tb = N.tables.get(T);
			int st = LIVE_START[T];
			tab.dir[T][0] = st;
			tab.dir[T][1] = n;
			tab.dir[T][2] = tb.texels;
			tab.dir[T][3] = tb.itemsPerRow;
			for (int k = 0; k < 4; k++) {
				tab.data[T * 4 + k] = (float) tab.dir[T][k];
			}
			double[] times = new double[n];
			for (int i = 0; i < n; i++) {
				double[] it = items.get(i);
				times[i] = it[0];
				int base = ((st + i / tb.itemsPerRow) * W + (i % tb.itemsPerRow) * tb.texels) * 4;
				for (int k = 0; k < tb.texels * 4; k++) {
					tab.data[base + k] = (float) it[k];
				}
			}
			tab.times[T] = times;
		}
		int co = N.off("song_cursor");
		for (int T = 0; T < 18; T++) {
			int cnt = 0;
			for (double x : tab.times[T]) {
				if (x <= t) {
					cnt++;
				}
			}
			v[co + T] = cnt;
		}
		Arrays.fill(v, N.off("song_sounding"), N.off("song_sounding") + 5, 0.0);
		if (bands != null) {
			System.arraycopy(in.bands, 0, bands, 0, 120);
		}
	}

	private void set(double[] v, String name, double x) {
		v[N.off(name)] = x;
	}

	// ------------------------------------------------------------------------------- the session

	/** What a frame shows: values + which table/textures to bind. */
	public static final class Frame {
		public final double[] values;
		public final double[] bands = new double[120];
		public boolean cached;              // values from the model (cache mode)
		public SongModel model;             // the bound pack (cache mode), else null
		public LiveTable live;              // the bound live table (live mode)

		Frame(int floats) {
			values = new double[floats];
		}
	}

	/**
	 * The session rules (C.3): one instance per renderer / song clock. Call {@link #frame} once per
	 * frame with the wall instant, the playing song's key (null = none), its heard time, the play
	 * state and the model when it is READY (null while loading / no verified pack).
	 */
	public final class Session {
		private double jumps;
		private String key;
		private boolean have;
		private double lastT, lastWall;
		private boolean lastPlaying;
		private double lastSpeed = 1.0;
		private double liveStart;
		private boolean liveStarted;
		private double ema;
		private boolean emaSet;
		private double emaWall;
		public final Frame frame = new Frame(N.floats);
		public final LiveTable live = newLiveTable();

		public double jumps() {
			return jumps;
		}

		/** Seconds on the live clock at wall (resets on a song change). */
		public double liveTime(double wall) {
			if (!liveStarted) {
				liveStarted = true;
				liveStart = wall;
			}
			return wall - liveStart;
		}

		/** Song identity + seek bookkeeping; returns true when this frame is a jump. */
		public boolean track(double wall, String songKey, double t, boolean playing) {
			return track(wall, songKey, t, playing, 1.0);
		}

		/** As above with the player's speed (the seek test extrapolates with the speed the clock used). */
		public boolean track(double wall, String songKey, double t, boolean playing, double speed) {
			boolean jump = false;
			if (songKey != null) {
				if (!songKey.equals(key) || !have) {
					jump = true;
					liveStarted = true;
					liveStart = wall;
					emaSet = false;
				} else {
					double expect = lastT + (wall - lastWall) * (lastPlaying ? lastSpeed : 0.0);
					if (Math.abs(t - expect) > N.constant("jump_threshold_s")) {
						jump = true;
					}
				}
				key = songKey;
				have = true;
				lastT = t;
				lastWall = wall;
				lastPlaying = playing;
				lastSpeed = speed;
			} else {
				have = false;
			}
			if (jump) {
				jumps += 1.0;
			}
			return jump;
		}

		/** The slow level: EMA with tau 3 s over the frames' wall times, init = first sample. */
		public double slowLevel(double wall, double rms) {
			if (!emaSet) {
				ema = rms;
				emaSet = true;
			} else {
				double dt = Math.max(wall - emaWall, 0.0);
				double a = 1.0 - Math.exp(-dt / N.constant("slow_level_ema_tau_s"));
				ema += a * (rms - ema);
			}
			emaWall = wall;
			return ema;
		}

		/**
		 * One frame. {@code ready} = the verified model for songKey (null: not ready / no pack -> live
		 * values from {@code liveIn}, whose t the caller took from {@link #liveTime}).
		 */
		public Frame frame(double wall, String songKey, double t, boolean playing, SongModel ready,
				LiveInputs liveIn, boolean wantBands) {
			return frame(wall, songKey, t, playing, 1.0, ready, liveIn, wantBands);
		}

		public Frame frame(double wall, String songKey, double t, boolean playing, double speed, SongModel ready,
				LiveInputs liveIn, boolean wantBands) {
			track(wall, songKey, t, playing, speed);
			Frame f = frame;
			if (ready != null) {
				ready.eval(t, playing ? 1.0 : 0.0, f.values, wantBands ? f.bands : null);
				f.cached = true;
				f.model = ready;
				f.live = null;
				slowLevel(wall, liveIn != null ? liveIn.rms : 0.0);
			} else {
				LiveInputs in = liveIn;
				double slow = slowLevel(wall, in.rms);
				liveEval(in, slow, f.values, wantBands ? f.bands : null, live);
				f.cached = false;
				f.model = null;
				f.live = live;
			}
			f.values[N.off("song_jumps")] = jumps;
			return f;
		}
	}

	public Session newSession() {
		return new Session();
	}
}
