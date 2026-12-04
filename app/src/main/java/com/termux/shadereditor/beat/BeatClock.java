package com.termux.shadereditor.beat;

import android.content.ComponentName;
import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.MotionEvent;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;


import java.io.File;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.nio.ByteOrder;
import java.nio.MappedByteBuffer;

import com.termux.shadereditor.opengl.JdspBandsFeed;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import com.termux.shadereditor.service.NotificationService;

/**
 * The phone's beat clock (scope.md 2026-10-10). One thread, shared by every
 * shader that uses a beat uniform:
 * <ul>
 *   <li>feeds BeatTracker every 60 Hz frame from JDSP's bands.bin v2 ring
 *   (never drops or doubles a frame);</li>
 *   <li>reads the active media session; when the song is in the desktop's
 *   beat-map cache (~/.shader/beatmaps.json, from beatmaps-sync-pixel) the
 *   stored grid steers the tracker through its PLL -- a port of
 *   beat_session.py (gates, duration rule, map_lookup);</li>
 *   <li>publishes a snapshot the renderer extrapolates between frames.</li>
 * </ul>
 * 2026-11-19 (v136, SONG_INPUT_SPEC.md P3 + decision A): beatmaps.json is retired. The playing song is
 * found in the small song index (~/.shader/song_index.json, SongIndex) by what the player reports, and
 * its own v2 pack (~/.shader/features_v2) supplies the grid + the u_ms_* song (SongLoader, identity
 * checked). A PAUSED session keeps its song (song clock frozen); a MediaController.Callback refreshes at
 * once; the go file is stat'ed every loop and understands "pause"; offsets are per output
 * (~/.shader/song_offsets.json). The song clock snapshot (SongClock.Snap) is published for the renderer.
 */
public final class BeatClock {
	private static final String TAG = "BeatClock";
	private static final String HOME = "/data/data/com.termux/files/home";
	private static final File BANDS = new File(
			"/data/data/com.termux.jdsp/files/bands.bin");
	public static final File INDEX = new File(HOME, ".shader/song_index.json");
	public static final File PACKS = new File(HOME, ".shader/features_v2");
	private static final File OFFSETS = new File(HOME, ".shader/song_offsets.json");
	private static final File OFFSET = new File(HOME, ".shader/beat_offset_ms.txt");
	private static final File LOG = new File(HOME, ".shader/beat_clock.log");
	// Desktop go signal (scope.md 2026-10-10/11): comrade's ~/bin/shader-go-signal writes
	// it straight into Termux home over its persistent SSH shell (the one it measures the
	// clock offset on). "go <heard_start_phone_ms> <duration_s> <key>" or "stop <ms>";
	// the start already includes the speaker delay and the clock offset.
	private static final File GO = new File(HOME, ".shader/shader_go.txt");
	// v147 (SONG_INPUT_SPEC.md A.7): written just before each go by a 2026-12-04+ desktop, tab-separated
	// "song <go key> <pack file> <artist> <title> <duration_s> <player key>" -- the pack the DESKTOP resolved
	// (exact key or its name match), so the phone needs neither the same key nor tonight's index. Old desktops
	// never write it; a side file whose go key is not the go line's is ignored.
	private static final File GO_SONG = new File(HOME, ".shader/shader_go_song.txt");
	// Cybersyn's mirror of comrade's player has no usable position: never match it --
	// the go signal carries the song instead.
	private static final String MIRROR_PKG = "com.termux.cybersyn";

	private static final int BANDS_N = 108;
	private static final int HDR_OFF = BANDS_N * 4;
	private static final int SEQ_OFF = HDR_OFF + 8;
	private static final int VER_OFF = HDR_OFF + 4;
	private static final int RING_LEN_OFF = HDR_OFF + 12;
	private static final int HZ_OFF = HDR_OFF + 20;
	private static final int RING_OFF = HDR_OFF + 32;
	private static final int MAGIC = 0x3242444A;
	private static final double DB_FLOOR = -90.0;

	// beat_session.py gates

	public static final int SOURCE_NONE = 0;
	public static final int SOURCE_LIVE = 1;
	public static final int SOURCE_MAP = 2;
	public static final int SOURCE_TAP = 3;
	public static final int SOURCE_DESKTOP = 4;

	// Tap tempo (scope.md 2026-10-10, gesture 2026-10-19): a DELIBERATE gesture.
	// ON = one finger holds, a second finger taps TAP_MIN+ times (intervals within
	// TAP_TOL of their median -> least-squares tempo + phase); OFF = hold + one tap.
	// A tap = the second finger down and up again within TAP_UP_MAX_NS; a third
	// finger voids the gesture; it is judged when the holding finger lifts. Runs
	// until switched off or the wallpaper is hidden (screen off / app switch).
	private static final int TAP_MIN = 4;
	private static final double TAP_TOL = 0.15;
	private static final long TAP_UP_MAX_NS = 350_000_000L;
	// v121..v124: every finger landing was an onset; v125: only body knocks are (x the loudest recent onset); see BeatTracker.addOnset
	private static final double TAP_ONSET = 1.0;
	private static final int EV_OFF = -1;
	private static final int EV_KNOCK = -2;   // v124: a body knock (KnockDetector), t = when it hit

	/** Immutable snapshot for the render thread. */
	public static final class State {
		public final double count;
		public final double ratePerSec;
		public final double bpm;
		public final double conf;
		public final int source;
		public final long nanos;

		State(double count, double ratePerSec, double bpm, double conf,
				int source, long nanos) {
			this.count = count;
			this.ratePerSec = ratePerSec;
			this.bpm = bpm;
			this.conf = conf;
			this.source = source;
			this.nanos = nanos;
		}

		/** Beat count extrapolated to {@code now}, at most 0.1 s ahead. */
		public double countAt(long now) {
			double dt = Math.min(Math.max(now - nanos, 0L) / 1e9, 0.1);
			return BeatTracker.mod(count + dt * ratePerSec, BeatTracker.BEAT_WRAP);
		}
	}

	private static BeatClock instance;
	private static int users;

	@NonNull
	private final Context context;
	private volatile State state = new State(0, 2, 120, 0, SOURCE_NONE,
			System.nanoTime());
	private volatile boolean running;
	// The live clock thread; an older one (stop + quick re-acquire) sees it
	// is no longer current and exits on its next loop.
	private volatile Thread thread;

	private BeatClock(@NonNull Context context) {
		this.context = context.getApplicationContext();
	}

	public static synchronized BeatClock acquire(@NonNull Context context) {
		if (instance == null) {
			instance = new BeatClock(context);
		}
		if (users++ == 0) {
			instance.start();
		}
		return instance;
	}

	public static synchronized void release() {
		if (instance != null && users > 0 && --users == 0) {
			instance.stop();
		}
	}

	@NonNull
	public State state() {
		return state;
	}

	/** The u_ms_* music-state values (MusicState.java). */
	@NonNull
	public MusicState.Snapshot music() {
		return music.snapshot();
	}

	/** A touch event (masked action, pointer count incl. the acting one, the acting
	 * pointer's id, System.nanoTime base) for the tap-tempo gesture; any thread. */
	public static void touch(int action, int pointers, int pointerId, long nanos) {
		BeatClock c = instance;
		if (c != null && c.running) {
			c.tapQueue.add(new long[]{action, pointers, pointerId, nanos});
		}
	}

	/** The wallpaper went hidden (screen off / app switch): tap tempo off; any thread. */
	public static void tapOff() {
		BeatClock c = instance;
		if (c != null && c.running) {
			c.tapQueue.add(new long[]{EV_OFF, 0, 0, 0});
		}
	}

	/** v124: a knock on the phone's body (KnockDetector, System.nanoTime of the hit); any thread. */
	static void knock(long nanos) {
		BeatClock c = instance;
		if (c != null && c.running) {
			c.tapQueue.add(new long[]{EV_KNOCK, 0, 0, nanos});
		}
	}

	/** Mic level (0..1 amplitude) while a shader has the mic open; any thread. */
	public void feedMic(float amplitude, long nanos) {
		micAmp = amplitude;
		micNanos = nanos;
	}

	private void start() {
		running = true;
		thread = new Thread(this::run, "BeatClock");
		thread.setDaemon(true);
		thread.start();
	}

	private void stop() {
		running = false;
		if (thread != null) {
			thread.interrupt();
			thread = null;
		}
	}

	// --- thread ---

	private static final class Track {
		String artist;
		String title;
		double durationS;
		double bpm;
		double[] beats;          // null until the pack is loaded
		double medianIv;
		@Nullable
		MusicState.Song ms;      // the u_ms_* song, from the pack
		SongIndex.Entry entry;   // the song index row (its pack loads asynchronously)
		@Nullable
		SongModel model;         // v142: the loaded pack's model (drum hits for the Rust outputs)
	}

	@Nullable
	private volatile SongIndex index;
	private long indexModified;
	private final SongClock.Offsets offsets = new SongClock.Offsets();
	private volatile SongClock.Snap songSnap = SongClock.NONE;
	private String route = "phone:speaker";
	private volatile boolean routeDirty = true;
	private long routeCheckedAt;
	private volatile boolean pollNow;
	@Nullable
	private MediaController watched;
	private final MediaController.Callback sessionCallback = new MediaController.Callback() {
		@Override
		public void onPlaybackStateChanged(@Nullable PlaybackState state) {
			pollNow = true;
		}

		@Override
		public void onMetadataChanged(@Nullable MediaMetadata metadata) {
			pollNow = true;
		}
	};
	private String sessionPkg = "";
	private boolean goPaused;
	private double goPausePos;
	private String lastClockLog = "";
	private double lastSnapT = Double.NaN;
	private long lastSnapWall;
	private boolean lastSnapPlaying;

	private final BeatTracker tracker = new BeatTracker();
	private MappedByteBuffer bands;
	private int[] delay = new int[BANDS_N];
	private int maxDelay;
	private int alignedVersion = -1;
	private float alignedHz;
	private long lastSeq = -1;
	private final double[] row = new double[BANDS_N];
	private final double[] linRow = new double[BANDS_N];
	private final MusicState music = new MusicState();
	private final double[] silentRow = new double[BANDS_N];

	private long goModified;
	private Track goTrack;
	private long goStartMs;
	private double goDurS;
	private String goLabel = "";
	private String sessionKey;
	private Track matched;
	private String matchedLabel = "";
	private PlaybackState playback;
	private long lastSessionPoll;
	private PrintWriter log;
	private long lastLog;
	private long lastFrameNanos;

	private final java.util.concurrent.ConcurrentLinkedQueue<long[]> tapQueue =
			new java.util.concurrent.ConcurrentLinkedQueue<>();
	private final java.util.ArrayList<Long> taps = new java.util.ArrayList<>();
	private boolean tapActive;
	private long tapT0;
	private double tapPeriodNs;
	private boolean gestureLive;
	private int anchorId;
	private long tapperDownAt;
	private float frameRms;
	private volatile float micAmp;
	private volatile long micNanos;
	private String tapLabel = "";

	// --- Rust audio (v137, 2026-11-22; shader-backdrop/AUDIO_RUST_HANDOFF.md stage 2) ---
	// With the switch file ~/.shader/audio_rust present and the process ~/shader-audio/shader-audio
	// publishing, this thread stops analysing: it says hello (keeps the process awake while a beat
	// shader is visible), forwards touches / knocks, sends the matched song's beat-map position as
	// `ref`, and copies the block's beat + music state. No fresh block for 2 s = back to the Java
	// clock for this run (the way back needs nothing else).
	private RustAudio rust;
	private long rustHello, rustRef, rustFresh, rustTry;
	private boolean rustHadRef, rustHadSong, rustWarned;

	/**
	 * What the Rust block has beyond the Java clock (v141): drum accents, held note, the "stems" rows and the
	 * drum-flatten weights, with the desktop's names. Immutable; null while the Java clock runs.
	 */
	public static final class RustFrame {
		public final int seq;
		public final float kick, drumMid, drumHigh, held, heldPitch, stemDrums, stemBass, stemTonal, barPhase;
		/** 108 x 4: drums, bass, tonal, onset (levels 0..1); null unless a shader asked for it. */
		@Nullable public final float[] stems;
		/** 108 x 1: how much of each band is drum right now; null unless a shader asked for it. */
		@Nullable public final float[] kickflat;

		/**
		 * {@code env} = null: the live accents from the block. Otherwise the playing song's ANALYSED hits (v142, as
		 * shader-backdrop live_fallback.cache_overlay does on the desktop): kick / snare / hats envelope at this
		 * moment, which replace the live drum values and gate the drums row.
		 */
		RustFrame(int seq, RustAudio r, boolean rows, @Nullable double[] env) {
			this.seq = seq;
			kick = env != null ? (float) env[0] : r.f32("u_kick");
			drumMid = env != null ? (float) env[1] : r.f32("u_drum_mid");
			drumHigh = env != null ? (float) env[2] : r.f32("u_drum_high");
			held = r.f32("u_held");
			heldPitch = r.f32("u_held_pitch");
			stemBass = r.f32("u_stem_bass");
			stemTonal = r.f32("u_stem_tonal");
			barPhase = r.f32("u_beat_bar_phase");
			if (rows) {
				stems = new float[4 * 108];
				String[] names = {"drums", "bass", "tonal", "onset"};
				for (int i = 0; i < 4; i++) {
					System.arraycopy(r.f32s(names[i], 108), 0, stems, i * 108, 108);
				}
				kickflat = r.f32s("kickflat", 108);
			} else {
				stems = null;
				kickflat = null;
			}
			if (env == null) {
				stemDrums = r.f32("u_stem_drums");
			} else {
				// drums row = the drawn band levels gated by the cached envelopes (kick 0..27, snare 28..63, hats 64..107)
				float[] bands = r.f32s("bands", 108);
				float mx = 0f;
				for (int b = 0; b < 108; b++) {
					float v = bands[b] * (float) env[b < 28 ? 0 : b < 64 ? 1 : 2];
					mx = Math.max(mx, v);
					if (stems != null) {
						stems[b] = v;
					}
				}
				stemDrums = mx;
			}
		}
	}

	private volatile RustFrame rustFrame;
	private static volatile boolean rustRowsWanted;
	private int rustSeq;

	/** The Rust block's extra outputs, or null while the Java clock runs. */
	@Nullable
	public RustFrame rust() {
		return rustFrame;
	}

	/** A shader declared `stems` / `kickflat`: copy those rows out of the block too. */
	public static void wantRustRows(boolean want) {
		rustRowsWanted = want;
	}

	private RustAudio rustProbe;
	private long rustProbeAt;
	private int rustProbeFresh;

	/**
	 * Java-clock mode: look for a LIVE Rust block every 5 s. The file alone proves nothing (after a
	 * reboot or a crash of the process it is still there), so a probe says hello and waits for three
	 * fresh blocks before the mode changes; until then the Java clock keeps running.
	 */
	private boolean rustProbe(long now) {
		if (rustProbe == null) {
			if (now - rustTry < 5_000_000_000L) {
				return false;
			}
			rustTry = now;
			if (!RustAudio.SWITCH.exists()) {
				return false;
			}
			try {
				rustProbe = new RustAudio();
				rustProbe.read();
				rustProbe.send("hello");
				rustProbeAt = now;
				rustProbeFresh = 0;
			} catch (Exception e) {
				if (!rustWarned) {
					rustWarned = true;
					Log.w(TAG, "beat clock: no Rust audio block (" + e + ") -- Java clock");
				}
				rustProbe = null;
			}
			return false;
		}
		if (rustProbe.read()) {
			rustProbeFresh++;
		}
		if (rustProbeFresh >= 3) {
			rust = rustProbe;
			rustProbe = null;
			rustFresh = now;
			rustHello = now;
			rustWarned = false;
			Log.i(TAG, "beat clock: Rust audio block");
			return true;
		}
		if (now - rustProbeAt > 1_500_000_000L) {
			if (!rustWarned) {
				rustWarned = true;
				Log.w(TAG, "beat clock: Rust audio block is not being written (~/shader-audio/ensure.sh) -- Java clock");
			}
			rustProbe.close();
			rustProbe = null;
		}
		return false;
	}

	// drum index in SongModel (kick, snare, tom, hat, cymbal) and envelope decay (s) for kick / snare / hats
	private static final int[] ENV_DRUM = {0, 1, 3};
	private static final double[] ENV_TAU = {0.12, 0.09, 0.05};

	/**
	 * The playing cached song's drum envelopes now -- (0.5 + 0.5 strength) exp(-age / tau) of the newest analysed
	 * hit at or before the heard position -- or null when no loaded song is playing (then the live accents stand).
	 */
	@Nullable
	private double[] cachedDrumEnv() {
		Track song = localPlaying() ? matched : desktopActive() ? goTrack : null;
		double pos = heardPosition();
		if (song == null || song.model == null || Double.isNaN(pos)) {
			return null;
		}
		SongModel m = song.model;
		double[] env = new double[3];
		for (int k = 0; k < 3; k++) {
			double[] t = m.drumT[ENV_DRUM[k]];
			double[] a = m.drumAct[ENV_DRUM[k]];
			if (t == null || t.length == 0) {
				continue;
			}
			int lo = 0, hi = t.length;              // the first hit AFTER pos
			while (lo < hi) {
				int mid = (lo + hi) >>> 1;
				if (t[mid] <= pos) {
					lo = mid + 1;
				} else {
					hi = mid;
				}
			}
			if (lo > 0) {
				double s = a != null && lo - 1 < a.length ? Math.min(Math.max(a[lo - 1], 0.0), 1.0) : 1.0;
				env[k] = (0.5 + 0.5 * s) * Math.exp(-(pos - t[lo - 1]) / ENV_TAU[k]);
			}
		}
		return env;
	}

	/** One loop pass in Rust mode; false = give up on it (stale block). */
	private boolean rustStep(long now) {
		if (now - rustHello > 1_000_000_000L) {
			rustHello = now;
			if (!RustAudio.SWITCH.exists()) {           // switched off while running
				Log.i(TAG, "beat clock: Rust audio switched off -- Java clock");
				rust.close();
				rust = null;
				rustFrame = null;
				return false;
			}
			rust.send("hello");
		}
		long[] ev;
		while ((ev = tapQueue.poll()) != null) {
			if (ev[0] == EV_KNOCK) {
				rust.send("knock " + ev[3]);
			} else if (ev[0] == EV_OFF) {
				rust.send("tap_off");
			} else {
				rust.send("touch " + ev[0] + " " + ev[1] + " " + ev[2] + " " + ev[3]);
			}
		}
		// v143: the song layer runs in the Rust process. It is told the song clock (heard position at a nanoTime) and
		// the pack file 20 times a second and does the rest itself: beat map + bar lock, analysed drum hits, stem
		// levels, sections. Without a pack file the old `ref` (beat map only) still goes out.
		if (now - rustRef > 50_000_000L) {
			rustRef = now;
			SongClock.Snap sn = songSnap;
			SongLoader loader = sn.entry != null ? SongRuntime.loader(context) : null;
			if (loader != null) {
				rust.send("song " + sn.wall0 + " " + sn.t0 + " " + (sn.playing ? 1 : 0) + " " + sn.speed + " "
						+ (sn.anchored ? 1 : 0) + " " + ("go".equals(sn.source) ? SOURCE_DESKTOP : SOURCE_MAP) + " "
						+ loader.packFile(sn.entry).getAbsolutePath());
				rustHadSong = true;
			} else if (rustHadSong) {
				rust.send("song_clear");
				rustHadSong = false;
			}
			if (loader == null) {
				boolean local = localPlaying();
				Track song = local ? matched : desktopActive() ? goTrack : null;
				double pos = heardPosition();
				double[] got = song == null || song.beats == null || Double.isNaN(pos)
						? null : mapLookup(song.beats, pos, song.medianIv);
				if (got != null) {
					rust.send("ref " + now + " " + got[0] + " " + got[2] + " 0 " + (local ? SOURCE_MAP : SOURCE_DESKTOP));
					rustHadRef = true;
				} else if (rustHadRef) {
					rust.send("ref_clear");
					rustHadRef = false;
				}
			}
		}
		if (rust.read()) {
			rustFresh = now;
			long t = rust.i64("t_write_ns");
			state = new State(rust.f64("beat_count"), rust.f64("beat_rate"), rust.f32("u_beat_bpm"),
					rust.f32("u_beat_conf"), (int) rust.f32("beat_source"), t);
			MusicState.Snapshot live = new MusicState.Snapshot(rust.f32("u_ms_source"),
					rust.f32s("u_ms_cur_a", 4), rust.f32s("u_ms_cur_b", 4), rust.f32s("u_ms_sec_a", 4),
					rust.f32s("u_ms_sec_b", 4), rust.f32s("u_ms_next_a", 4), rust.f32s("u_ms_next_b", 4),
					rust.f32("u_ms_change"), t - (long) (rust.f32("u_ms_change_age") * 1e9),
					rust.f32("u_ms_next_in"), rust.f32("u_ms_drop_in"), rust.f32("u_ms_bar_phase"),
					rust.f32("u_ms_repeat"), rust.f32("u_ms_song_pos"));
			// song_layer = 1: the block already holds the playing song's analysed values; else overlay them here (v142)
			boolean layer = rust.f32("song_layer") > 0.5f;
			if (layer) {
				music.setRust(live);
			} else {
				music.updateRust(live, now, heardPosition());
			}
			rustFrame = new RustFrame(++rustSeq, rust, rustRowsWanted, layer ? null : cachedDrumEnv());
		} else if (now - rustFresh > 2_000_000_000L) {
			Log.w(TAG, "beat clock: Rust audio block stale for 2 s -- Java clock");
			rust.close();
			rust = null;
			rustFrame = null;
			rustTry = now;
			return false;
		}
		return true;
	}

	private void run() {
		openLog();
		long sleepMs = 8;
		boolean rustMode = false;
		while (running && Thread.currentThread() == thread) {
			try {
				long now = System.nanoTime();
				if (pollNow || now - lastSessionPoll > 500_000_000L) {
					pollNow = false;
					lastSessionPoll = now;
					pollSession();
				}
				if (readGo()) {                       // v136: stat every loop (8 ms), not every 500 ms
					Track song = localPlaying() ? matched : desktopActive() ? goTrack : null;
					music.setSong(song != null ? song.ms : null);
				}
				fillLoaded(matched);
				fillLoaded(goTrack);
				publishSong(now);
				if (!rustMode) {                      // switched on / the process (re)appeared
					rustMode = rustProbe(now);
				}
				if (rustMode) {                       // the analysis runs in ~/shader-audio/shader-audio
					rustMode = rustStep(now);
					writeLog(now);
					Thread.sleep(2 * sleepMs);     // the block changes 60 times a second; the count is extrapolated
					continue;
				}
				processTaps(now);
				int fed = feedFrames(now);
				if (fed == 0 && now - lastFrameNanos > 100_000_000L) {
					// Nothing playing through JDSP: flywheel at the last tempo
					// (a silent frame = zero onset), like the desktop does
					// through a stalled stream.
					steer(now);
					tracker.update(silentRow, now / 1e9, now / 1e9);
					music.update(null, 0.0, now / 1e9, now, tracker.count(), tracker.conf(), heardPosition());
					lastFrameNanos = now - 83_000_000L; // ~one frame per loop at 60 Hz
					publish(now);
				}
				writeLog(now);
				Thread.sleep(sleepMs);
			} catch (InterruptedException e) {
				break;
			} catch (Exception e) {
				Log.w(TAG, "beat clock error", e);
				try {
					Thread.sleep(500);
				} catch (InterruptedException ie) {
					break;
				}
			}
		}
		if (rust != null) {
			rust.close();
			rust = null;
		}
		rustFrame = null;
		if (rustProbe != null) {
			rustProbe.close();
			rustProbe = null;
		}
		if (log != null) {
			log.close();
			log = null;
		}
	}

	private int feedFrames(long now) {
		if (bands == null && !mapBands()) {
			return 0;
		}
		if (bands.getInt(HDR_OFF) != MAGIC) {
			bands = null;
			return 0;
		}
		long seq = bands.getInt(SEQ_OFF) & 0xffffffffL;
		int ringLen = bands.getInt(RING_LEN_OFF);
		float hz = bands.getFloat(HZ_OFF);
		if (ringLen <= 0 || hz <= 0f) {
			return 0;
		}
		// v110: the tracker sees the same per-band group-delay-aligned rows as
		// the shaders' band textures (JdspBandsFeed / desktop comp_rows), so a
		// kick the wallpaper detects and the grid the tracker produces agree.
		// Band b of frame k is read from frame k - delay_b, which must still be
		// in the ring: resync earlier when we fall behind by that much.
		int version = bands.getInt(VER_OFF);
		if (alignedVersion != version || alignedHz != hz) {
			alignedVersion = version;
			alignedHz = hz;
			delay = JdspBandsFeed.delayFrames(version, hz, ringLen - 4);
			maxDelay = 0;
			for (int d : delay) {
				maxDelay = Math.max(maxDelay, d);
			}
		}
		if (lastSeq < 0 || seq < lastSeq || seq - lastSeq > ringLen - 2 - maxDelay) {
			lastSeq = Math.max(0, seq - 1); // start, engine restart, or we fell behind
		}
		int fed = 0;
		frameRms = bands.getFloat(HDR_OFF + 28);
		double pos = heardPosition();
		for (long k = lastSeq; k < seq; k++) {
			for (int b = 0; b < BANDS_N; b++) {
				long kb = k - delay[b];
				double lin = kb < 0 ? 1e-9
						: Math.max(bands.getFloat(RING_OFF + (int) (kb % ringLen) * BANDS_N * 4 + b * 4), 1e-9f);
				linRow[b] = lin;
				double db = 20.0 * Math.log10(lin);
				row[b] = BeatTracker.clamp((db - DB_FLOOR) / -DB_FLOOR, 0.0, 1.0);
			}
			steer(now);
			tracker.update(row, k / (double) hz, now / 1e9);
			music.update(linRow, frameRms, k / (double) hz, now, tracker.count(), tracker.conf(), pos);
			fed++;
		}
		lastSeq = seq;
		if (fed > 0) {
			lastFrameNanos = now;
			publish(now);
		}
		return fed;
	}

	private boolean mapBands() {
		if (!BANDS.exists() || BANDS.length() < RING_OFF) {
			return false;
		}
		try (FileChannel ch = FileChannel.open(BANDS.toPath(), StandardOpenOption.READ)) {
			bands = ch.map(FileChannel.MapMode.READ_ONLY, 0, ch.size());
			bands.order(ByteOrder.LITTLE_ENDIAN);
			lastSeq = -1;
			return true;
		} catch (IOException e) {
			bands = null;
			return false;
		}
	}

	private void publish(long now) {
		int source = localPlaying() ? SOURCE_MAP
				: desktopActive() ? SOURCE_DESKTOP
				: tapActive ? SOURCE_TAP
				: tracker.conf() > BeatTracker.CONF_GATE ? SOURCE_LIVE
				: SOURCE_NONE;
		state = new State(tracker.count(), 1.0 / Math.max(tracker.tbeat(), 1e-3),
				tracker.bpm(), tracker.conf(), source, now);
	}

	/** beat_session.py _update: steer from the map while one is matched, else from taps. */
	private void steer(long now) {
		Track song = localPlaying() ? matched : desktopActive() ? goTrack : null;
		if (song == null) {
			if (tapActive) {
				double beats = (now - tapT0) / tapPeriodNs;
				tracker.setReference(BeatTracker.mod(beats, 1.0), tapPeriodNs / 1e9);
			} else {
				tracker.clearReference();
			}
			return;
		}
		double t = heardPosition();
		double[] got = song.beats == null || Double.isNaN(t) ? null : mapLookup(song.beats, t, song.medianIv);
		if (got == null) {
			tracker.clearReference();
			return;
		}
		tracker.setReference(got[1], got[2]);
	}

	/** A cached song plays in a local media session (beats the desktop). */
	private boolean localPlaying() {
		return matched != null && playback != null &&
				playback.getState() == PlaybackState.STATE_PLAYING;
	}

	/** v136: the matched local song is playing OR paused (a pause keeps the song, C.3). */
	private boolean localActive() {
		return matched != null && playback != null &&
				(playback.getState() == PlaybackState.STATE_PLAYING
						|| playback.getState() == PlaybackState.STATE_PAUSED);
	}

	/** The desktop's song (go signal) is playing (or paused, v136) as heard now. */
	private boolean desktopActive() {
		if (goTrack == null) {
			return false;
		}
		if (goPaused) {
			return true;
		}
		long now = System.currentTimeMillis();
		return now >= goStartMs - 5_000L && now <= goStartMs + (long) (goDurS * 1000.0) + 2_000L;
	}

	/** Position in the active cached song as heard (offset of its output applied), NaN when none. */
	private double heardPosition() {
		if (localPlaying()) {
			return songPosition() - offsets.seconds(route);
		}
		if (desktopActive() && !goPaused) {
			return (System.currentTimeMillis() - goStartMs) / 1000.0 - offsets.seconds(SongClock.GO_ROUTE);
		}
		return Double.NaN;
	}

	/** The song clock for the renderer (C.1): a snapshot (t0 at wall0 = now, playing, speed). */
	private void publishSong(long now) {
		SongClock.Snap snap;
		if (matched != null
				&& (localPlaying() || (localActive() && !(desktopActive() && !goPaused)))) {
			// a local song that plays wins; a PAUSED local song only while comrade's song is not playing
			boolean playing = playback.getState() == PlaybackState.STATE_PLAYING;
			snap = new SongClock.Snap(matched.entry, songPosition() - offsets.seconds(route), now, playing,
					playing ? playback.getPlaybackSpeed() : 1.0, playback.getLastPositionUpdateTime() > 0, route,
					"session " + sessionPkg);
		} else if (desktopActive()) {
			double t = goPaused ? goPausePos - offsets.seconds(SongClock.GO_ROUTE)
					: (System.currentTimeMillis() - goStartMs) / 1000.0 - offsets.seconds(SongClock.GO_ROUTE);
			snap = new SongClock.Snap(goTrack.entry, t, now, !goPaused, 1.0, true, SongClock.GO_ROUTE, "go");
		} else {
			snap = SongClock.NONE;
		}
		SongClock.Snap old = songSnap;
		songSnap = snap;
		clockLog(old, snap, now);
	}

	/** "SongInput clock ..." on song change, play/pause and seek (P3 check). */
	private void clockLog(SongClock.Snap old, SongClock.Snap snap, long now) {
		String what = null;
		if (!java.util.Objects.equals(old.key, snap.key)) {
			what = snap.key == null ? "no song" : "song " + snap.entry.label();
		} else if (snap.key != null && old.playing != snap.playing) {
			what = snap.playing ? "play" : "pause";
		} else if (snap.key != null && !Double.isNaN(lastSnapT)) {
			double expect = lastSnapT + (now - lastSnapWall) / 1e9 * (lastSnapPlaying ? snap.speed : 0.0);
			if (Math.abs(snap.t0 - expect) > 0.3) {
				what = String.format(Locale.US, "seek %.2f -> %.2f", expect, snap.t0);
			}
		}
		lastSnapT = snap.t0;
		lastSnapWall = now;
		lastSnapPlaying = snap.playing;
		if (what != null) {
			SongRuntime.log(String.format(Locale.US, "SongInput clock %s t=%.3f route=%s src=%s", what, snap.t0,
					snap.route, snap.source));
		}
	}

	/** The song clock (C.1): the latest snapshot, refreshed every clock loop. */
	@NonNull
	public SongClock.Snap songSnap() {
		return songSnap;
	}

	public static final double BEAT_WRAP = BeatTracker.BEAT_WRAP;

	/** The live low-band onsets (MusicState): (nanoTime, strength 0..1, wrapped beat count at the hit). */
	@NonNull
	public double[][] liveKicks() {
		return music.liveKicks();
	}

	/** The active output's key and the offsets table (calibration, P5). */
	@NonNull
	public String route() {
		SongClock.Snap s = songSnap;
		return s.entry != null && !s.route.isEmpty() ? s.route : route;
	}

	/** Writes one route's measured offset (ms) into ~/.shader/song_offsets.json; picked up on the next poll. */
	public void putOffset(@NonNull String routeKey, double ms) throws IOException {
		offsets.put(OFFSETS, routeKey, ms);
	}

	public double offsetMs(@NonNull String routeKey) {
		return offsets.seconds(routeKey) * 1000.0;
	}

	/** The playing song's index row, its heard position now (NaN when none) -- for the sim feed etc. */
	@Nullable
	public SongIndex.Entry songEntry() {
		return songSnap.entry;
	}

	/** A matched track whose pack finished loading: its grid + u_ms_* song (SongLoader). */
	private void fillLoaded(@Nullable Track t) {
		if (t == null || t.beats != null) {
			return;
		}
		SongLoader l = SongRuntime.loader(context);
		if (l == null) {
			return;
		}
		SongLoader.Loaded x = l.ready(t.entry, 0);
		if (x == null) {
			return;
		}
		t.beats = x.beats;
		t.medianIv = x.medianIv;
		t.ms = x.music;
		t.model = x.model;
		t.bpm = t.entry.bpm;
		Track song = localPlaying() ? matched : desktopActive() ? goTrack : null;
		if (song == t) {
			music.setSong(t.ms);
		}
	}

	private double songPosition() {
		long since = SystemClock.elapsedRealtime() - playback.getLastPositionUpdateTime();
		return (playback.getPosition() + since * playback.getPlaybackSpeed()) / 1000.0;
	}

	/** beat_session.py map_lookup -> {count, phase, tbeat}. */
	@Nullable
	static double[] mapLookup(double[] bt, double t, double medianIv) {
		if (bt == null || bt.length < 2 || medianIv <= 0.0) {
			return null;
		}
		int last = bt.length - 1;
		double count;
		double tbeat;
		if (t <= bt[0]) {
			tbeat = bt[1] - bt[0];
			count = -(bt[0] - t) / Math.max(tbeat, 1e-6);
		} else if (t >= bt[last]) {
			tbeat = bt[last] - bt[last - 1];
			count = last + (t - bt[last]) / Math.max(tbeat, 1e-6);
		} else {
			int lo = 0;
			int hi = last;
			while (hi - lo > 1) {
				int mid = (lo + hi) >>> 1;
				if (bt[mid] <= t) {
					lo = mid;
				} else {
					hi = mid;
				}
			}
			tbeat = bt[lo + 1] - bt[lo];
			count = lo + (t - bt[lo]) / Math.max(tbeat, 1e-6);
		}
		return new double[]{count, BeatTracker.mod(count, 1.0), tbeat};
	}

	// --- tap tempo ---

	private void processTaps(long now) {
		long[] ev;
		while ((ev = tapQueue.poll()) != null) {
			int action = (int) ev[0];
			int pointers = (int) ev[1];
			int id = (int) ev[2];
			long t = ev[3];
			if (action == EV_KNOCK) {                 // v124: a body knock = a rhythm tap (onset only, no gesture)
				tracker.addOnset(TAP_ONSET, (now - t) / 1e9);
				continue;
			}
			// v125 (user 2026-10-30: "screen taps aren't rhythm anymore, they're for triggering stuff, side taps rhythm"):
			// finger landings are no longer flywheel onsets (v121) -- only body knocks (EV_KNOCK) are; hold + tap stays the lock.
			switch (action) {
				case EV_OFF:
					gestureLive = false;
					clearTap("wallpaper hidden");
					break;
				case MotionEvent.ACTION_DOWN:              // the holding finger
					gestureLive = true;
					anchorId = id;
					tapperDownAt = 0;
					taps.clear();
					break;
				case MotionEvent.ACTION_POINTER_DOWN:
					if (!gestureLive) {
						break;
					}
					if (pointers == 2) {
						tapperDownAt = t;
					} else {
						gestureLive = false;
						Log.i(TAG, "tap gesture voided: " + pointers + " fingers");
					}
					break;
				case MotionEvent.ACTION_POINTER_UP:
					if (!gestureLive) {
						break;
					}
					if (id == anchorId) {                 // the holding finger lifted first
						endGesture();
						break;
					}
					if (tapperDownAt != 0 && t - tapperDownAt <= TAP_UP_MAX_NS) {
						taps.add(tapperDownAt);
					}
					tapperDownAt = 0;
					break;
				case MotionEvent.ACTION_UP:
					if (gestureLive) {
						endGesture();
					}
					break;
				case MotionEvent.ACTION_CANCEL:
					gestureLive = false;
					break;
				default:
					break;
			}
		}
	}

	/** The holding finger lifted: 1 tap = off, TAP_MIN+ even taps = on (re-tap while on). */
	private void endGesture() {
		gestureLive = false;
		int n = taps.size();
		if (n == 1) {
			clearTap("off gesture");
			return;
		}
		if (n < TAP_MIN) {
			if (n > 0) {
				Log.i(TAG, "tap gesture ignored: " + n + " taps");
			}
			return;
		}
		double[] iv = new double[n - 1];
		for (int i = 0; i < n - 1; i++) {
			iv[i] = taps.get(i + 1) - taps.get(i);
		}
		double[] sorted = iv.clone();
		java.util.Arrays.sort(sorted);
		double med = sorted[sorted.length / 2];
		boolean ok = med > 0;
		for (double v : iv) {
			ok &= Math.abs(v - med) <= TAP_TOL * med;
		}
		if (!ok) {
			Log.i(TAG, "tap gesture ignored: uneven taps");
			return;
		}
		// Least-squares grid through the taps: time = t0 + i * period.
		double sx = 0, sy = 0, sxx = 0, sxy = 0;
		long base = taps.get(0);
		for (int i = 0; i < n; i++) {
			double y = taps.get(i) - base;
			sx += i;
			sy += y;
			sxx += (double) i * i;
			sxy += i * y;
		}
		double period = (n * sxy - sx * sy) / (n * sxx - sx * sx);
		double bpm = 60e9 / period;
		if (bpm < BeatTracker.BPM_MIN || bpm > BeatTracker.BPM_MAX) {
			Log.i(TAG, String.format(Locale.US, "tap gesture ignored: %.1f BPM out of range", bpm));
			return;
		}
		tapPeriodNs = period;
		tapT0 = base + (long) ((sy - period * sx) / n);
		tapActive = true;
		tapLabel = String.format(Locale.US, "tap %.1f BPM (%d taps)", bpm, n);
		Log.i(TAG, tapLabel);
	}

	private void clearTap(String why) {
		if (tapActive) {
			Log.i(TAG, "tap tempo cleared: " + why);
			tapLabel = "tap cleared: " + why;
		}
		tapActive = false;
		taps.clear();
	}

	// --- media session + cache ---

	private void pollSession() {
		loadIndexIfChanged();
		offsets.refresh(OFFSETS, OFFSET);
		long now = System.nanoTime();
		if (routeDirty || now - routeCheckedAt > 5_000_000_000L) {
			routeDirty = false;
			routeCheckedAt = now;
			updateRoute();
		}
		readGo();
		try {
			pollMediaSession();
		} finally {
			Track song = localPlaying() ? matched : desktopActive() ? goTrack : null;
			music.setSong(song != null ? song.ms : null);
		}
	}

	/** The go file (comrade's song): go / pause / stop. Returns true when it changed. */
	private boolean readGo() {
		long mod = GO.lastModified();
		if (mod == 0L || mod == goModified) {
			return false;
		}
		goModified = mod;
		String line;
		try (BufferedReader r = new BufferedReader(new FileReader(GO))) {
			line = r.readLine();
		} catch (IOException e) {
			return false;
		}
		SongClock.GoLine g = SongClock.parseGo(line);
		if (g == null) {
			return false;
		}
		if (g.kind.equals("go")) {
			goStartMs = g.ms;
			goDurS = g.value;
			goPaused = false;
			goTrack = resolveGo(g);
			if (goTrack != null && goDurS <= 0) {
				goDurS = goTrack.entry.durationS;
			}
			goLabel = "desktop '" + g.key + "' " + (goTrack != null
					? String.format(Locale.US, "-> analysis %.1f BPM", goTrack.bpm)
					: "-> not analysed");
		} else if (g.kind.equals("pause")) {
			// v136 (SONG_INPUT_SPEC.md C.3): comrade paused; t freezes at the heard position it sends
			Track t = findByKey(g.key);
			if (t != null) {
				goTrack = t;
			}
			goPaused = true;
			goPausePos = g.value;
			goLabel = "desktop paused at " + String.format(Locale.US, "%.2f s", g.value);
		} else {
			goTrack = null;
			goPaused = false;
			goLabel = "desktop stopped";
		}
		Log.i(TAG, goLabel);
		return true;
	}

	@Nullable
	private Track findByKey(String key) {
		return index == null ? null : trackFor(index.byKey(key));
	}

	private String lastGoMatch = "";

	/** v147: the go's song -- the desktop's pack (side file), else the exact key, else the phone's own name match. */
	@Nullable
	private Track resolveGo(SongClock.GoLine g) {
		String[] side = null;
		try (BufferedReader r = new BufferedReader(new FileReader(GO_SONG))) {
			String l = r.readLine();
			String[] f = l == null ? null : l.split("\t", -1);
			if (f != null && f.length >= 7 && f[0].equals("song") && f[1].equals(g.key)) {
				side = f;
			}
		} catch (IOException ignored) {
			// an old desktop: no side file
		}
		SongIndex.Entry e = null;
		String via = null;
		if (index != null) {
			if (side != null && !side[2].isEmpty()) {
				e = index.byPack(side[2]);
				via = "pack";
			}
			if (e == null) {
				e = index.byKey(g.key);
				via = "key";
			}
			if (e == null && side != null) {
				e = index.byKey(side[6]);
				via = "key";
			}
			if (e == null && side != null) {
				double d = 0;
				try {
					d = Double.parseDouble(side[5]);
				} catch (NumberFormatException ignored) {
					// unknown
				}
				SongIndex.Match m = index.matchFull(side[3], side[4], d, null);
				e = m.entry;
				via = m.via + (m.entry != null && !m.confident ? " unsure(" + m.candidates + ")" : "");
			}
		}
		String who = side != null ? "'" + side[3] + " - " + side[4] + "' " : "";
		String line = e != null
				? "SongInput match HIT go " + who + "key=" + g.key + " via " + via + " -> " + e.pack
				: "SongInput match MISS go " + who + "key=" + g.key + (side != null ? " dur=" + side[5]
				+ (side[2].isEmpty() ? "" : " desktop pack '" + side[2] + "' not in the index") : "")
				+ (index == null ? " (no index)" : "");
		if (!line.equals(lastGoMatch)) {       // a seek / resume re-sends the same go: log it once
			lastGoMatch = line;
			SongRuntime.log(line);
		}
		return trackFor(e);
	}

	private void pollMediaSession() {
		MediaController playing = null;
		MediaController paused = null;
		try {
			MediaSessionManager msm = context.getSystemService(MediaSessionManager.class);
			List<MediaController> sessions = msm.getActiveSessions(
					new ComponentName(context, NotificationService.class));
			for (MediaController c : sessions) {
				if (MIRROR_PKG.equals(c.getPackageName())
						// 2026-11-08: comrade's card moved into the Float player (session tag "comrade")
						|| ("com.termux.window".equals(c.getPackageName()) && "comrade".equals(c.getTag()))) {
					continue;
				}
				PlaybackState s = c.getPlaybackState();
				if (s != null && s.getState() == PlaybackState.STATE_PLAYING) {
					playing = c;
					break;
				}
				// v136: the matched song's session while PAUSED keeps the song (C.3)
				if (paused == null && s != null && s.getState() == PlaybackState.STATE_PAUSED
						&& sessionKey != null && sessionKey.equals(keyOf(c))) {
					paused = c;
				}
			}
		} catch (SecurityException e) {
			// Notification access not granted: live tracker only.
		}
		MediaController active = playing != null ? playing : paused;
		watch(active);
		if (active == null) {
			playback = null;
			if (sessionKey != null) {
				sessionKey = null;
				matched = null;
				matchedLabel = "";
			}
			return;
		}
		playback = active.getPlaybackState();
		MediaMetadata md = active.getMetadata();
		String key = keyOf(active);
		if (key.equals(sessionKey)) {
			return;
		}
		String artist = md != null ? nz(md.getString(MediaMetadata.METADATA_KEY_ARTIST)) : "";
		String title = md != null ? nz(md.getString(MediaMetadata.METADATA_KEY_TITLE)) : "";
		String mediaId = md != null ? nz(md.getString(MediaMetadata.METADATA_KEY_MEDIA_ID)) : "";
		long durMs = md != null ? md.getLong(MediaMetadata.METADATA_KEY_DURATION) : 0;
		sessionKey = key;
		sessionPkg = active.getPackageName();
		SongIndex.Match m = index == null ? null : index.matchFull(artist, title, durMs / 1000.0, mediaId);
		matched = m == null ? null : trackFor(m.entry);
		// v147: one line per track change in ~/.shader/song_input.log, misses too (logcat-only before)
		String who = active.getPackageName() + " '" + artist + " - " + title + "'"
				+ String.format(Locale.US, " dur=%.1f", durMs / 1000.0) + (mediaId.isEmpty() ? "" : " id=" + mediaId);
		SongRuntime.log(m != null && m.entry != null
				? "SongInput match HIT " + who + " via " + m.via
				+ (m.confident ? "" : " unsure(" + m.candidates + ")") + " -> " + m.entry.pack
				: "SongInput match MISS " + who + (index == null ? " (no index)" : ""));
		matchedLabel = active.getPackageName() + " '" + artist + " - " + title + "' " +
				(matched != null
						? String.format(Locale.US, "-> pack %.1f BPM (%s - %s)", matched.bpm, matched.artist, matched.title)
						: "-> no pack, live") +
				(matched != null && matched.ms != null ? " +analysis" : "");
		Log.i(TAG, matchedLabel);
	}

	@NonNull
	private static String keyOf(@NonNull MediaController c) {
		MediaMetadata md = c.getMetadata();
		String artist = md != null ? nz(md.getString(MediaMetadata.METADATA_KEY_ARTIST)) : "";
		String title = md != null ? nz(md.getString(MediaMetadata.METADATA_KEY_TITLE)) : "";
		long durMs = md != null ? md.getLong(MediaMetadata.METADATA_KEY_DURATION) : 0;
		// v148: the media id too -- metadata can update piecewise (id after title); a late id must re-match
		String mediaId = md != null ? nz(md.getString(MediaMetadata.METADATA_KEY_MEDIA_ID)) : "";
		return c.getPackageName() + "|" + artist + "|" + title + "|" + durMs + "|" + mediaId;
	}

	/** v136: a callback on the active session sees pause / seek / track change at once (C.3). */
	private void watch(@Nullable MediaController c) {
		if (c == watched || (c != null && watched != null
				&& c.getSessionToken().equals(watched.getSessionToken()))) {
			return;
		}
		if (watched != null) {
			watched.unregisterCallback(sessionCallback);
		}
		watched = c;
		if (c != null) {
			c.registerCallback(sessionCallback, new Handler(Looper.getMainLooper()));
		}
	}

	/** A Track for an index row; its pack loads asynchronously (grid + u_ms_* song when ready). */
	@Nullable
	private Track trackFor(@Nullable SongIndex.Entry e) {
		if (e == null) {
			return null;
		}
		Track t = new Track();
		t.entry = e;
		t.artist = e.artist;
		t.title = e.title;
		t.durationS = e.durationS;
		t.bpm = e.bpm;
		SongLoader l = SongRuntime.loader(context);
		if (l != null) {
			l.request(e, 0);
		}
		fillLoaded(t);
		return t;
	}

	private void loadIndexIfChanged() {
		long mod = INDEX.lastModified();
		if (mod == 0L || mod == indexModified) {
			return;
		}
		indexModified = mod;
		try {
			long t0 = System.nanoTime();
			index = SongIndex.load(INDEX);
			SongRuntime.log(String.format(Locale.US, "SongInput index %d tracks %.0f ms", index.entries.size(),
					(System.nanoTime() - t0) / 1e6));
			sessionKey = null;   // re-match the playing song against the new index
		} catch (Exception | OutOfMemoryError e) {
			Log.w(TAG, "cannot load " + INDEX, e);
		}
	}

	/** The active media output (C.2 route key), re-read on AudioDeviceCallback and every 5 s. */
	private void updateRoute() {
		AudioManager am = context.getSystemService(AudioManager.class);
		if (am == null) {
			return;
		}
		if (!routeCallbackSet) {
			routeCallbackSet = true;
			am.registerAudioDeviceCallback(new AudioDeviceCallback() {
				@Override
				public void onAudioDevicesAdded(AudioDeviceInfo[] added) {
					routeDirty = true;
				}

				@Override
				public void onAudioDevicesRemoved(AudioDeviceInfo[] removed) {
					routeDirty = true;
				}
			}, new Handler(Looper.getMainLooper()));
		}
		String r = null;
		if (Build.VERSION.SDK_INT >= 33) {
			List<AudioDeviceInfo> devs = am.getAudioDevicesForAttributes(
					new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build());
			if (!devs.isEmpty()) {
				AudioDeviceInfo d = devs.get(0);
				r = SongClock.routeKey(d.getType(), String.valueOf(d.getProductName()));
			}
		}
		if (r == null) {
			AudioDeviceInfo best = null;
			for (AudioDeviceInfo d : am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
				int ty = d.getType();
				if (ty == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || ty == AudioDeviceInfo.TYPE_WIRED_HEADPHONES
						|| ty == AudioDeviceInfo.TYPE_WIRED_HEADSET || ty == AudioDeviceInfo.TYPE_USB_HEADSET) {
					best = d;
					break;
				}
			}
			r = best != null ? SongClock.routeKey(best.getType(), String.valueOf(best.getProductName()))
					: "phone:speaker";
		}
		if (!r.equals(route)) {
			SongRuntime.log("SongInput clock route " + route + " -> " + r);
			route = r;
		}
	}

	private boolean routeCallbackSet;

	@NonNull
	private static String nz(@Nullable String s) {
		return s == null ? "" : s;
	}

	// --- debug log: 4 lines/s, for checking the clock numerically ---

	private void openLog() {
		try {
			// Append (a pause/resume restarts this thread), but start over
			// once it passes 1 MB.
			boolean append = LOG.exists() && LOG.length() < 1_000_000L;
			log = new PrintWriter(new OutputStreamWriter(
					new FileOutputStream(LOG, append), StandardCharsets.UTF_8), true);
			if (!append) {
				log.println("# t_s\tsource\tbpm\tconf\tcount\tsong_pos_s\tmatch");
			}
			log.println("# clock thread started");
		} catch (IOException e) {
			log = null;
		}
	}

	private void writeLog(long now) {
		if (log == null || now - lastLog < 250_000_000L) {
			return;
		}
		lastLog = now;
		State s = state;
		double pos = heardPosition();
		MusicState.Snapshot m = music.snapshot();
		log.printf(Locale.US, "%.3f\t%d\t%.2f\t%.3f\t%.3f\t%.3f\t%s\t%s\tms src=%.0f chg=%.0f cur=%.2f,%.2f,%.2f,%.2f sec=%.2f,%.2f,%.2f,%.2f next_in=%.1f drop_in=%.1f%n",
				now / 1e9, s.source, s.bpm, s.conf, s.count, pos,
				desktopActive() && !localPlaying() ? goLabel : matchedLabel, tapLabel,
				m.source, m.change, m.curA[0], m.curA[1], m.curA[2], m.curA[3],
				m.secA[0], m.secA[1], m.secA[2], m.secA[3], m.nextIn, m.dropIn);
	}
}
