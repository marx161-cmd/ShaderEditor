package com.termux.shadereditor.beat;

import java.io.File;
import java.util.ArrayDeque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Loads one song's v2 pack off the GL and beat-clock threads (SONG_INPUT_SPEC.md D.1): identity check
 * against the song index (A.5), the song model, and what the declared names need (now-value curves,
 * bands, whole-song texture data). LRU by bytes (64 MB, at most 2 songs); an OutOfMemoryError = live
 * mode for that song + one log line. Plain Java (one daemon thread).
 */
public final class SongLoader {
	public static final int NEED_CURVES_NOW = 1, NEED_BANDS = 2, NEED_CURVES_TEX = 4, NEED_SPECTRUM_TEX = 8,
			NEED_CURVES200_TEX = 16, NEED_SPECTRUM200_TEX = 32, NEED_READS = 64, NEED_STEMBANDS = 128;
	private static final long CAP_BYTES = 64L << 20;
	private static final int CAP_SONGS = 2;

	public interface Log {
		void line(String s);
	}

	/** A loaded (or refused) song. Fields are final once {@link #ready} is true for that need. */
	public static final class Loaded {
		public final SongIndex.Entry entry;
		public volatile SongModel model;          // null while loading / when stale or failed
		public volatile String failed;            // "stale ..." / "error ..." -> live mode
		public volatile int have;                 // NEED_* bits done
		public volatile SongModel.CurveTex curves, curves200;
		public volatile SongModel.SpecTex spectrum, spectrum200;
		public volatile MusicState.Song music;    // the u_ms_* song (BeatClock)
		public volatile SongRead.Reader read;     // the `// READ` declarations of the shader, prepared for this pack
		public volatile double[] beats;
		public volatile double medianIv;
		long bytes;

		Loaded(SongIndex.Entry entry) {
			this.entry = entry;
		}

		public boolean has(int needs) {
			return model != null && (have & needs) == needs;
		}
	}

	private static SongLoader instance;

	private final SongNames names;
	private final File packs;
	private final Log log;
	private volatile java.util.List<SongRead.Decl> reads = java.util.Collections.emptyList();
	private final LinkedHashMap<String, Loaded> lru = new LinkedHashMap<>(4, 0.75f, true);
	private final ArrayDeque<Object[]> queue = new ArrayDeque<>();
	private Thread thread;

	public SongLoader(SongNames names, File packs, Log log) {
		this.names = names;
		this.packs = packs;
		this.log = log;
	}

	/** The pack file of an index entry (v143: handed to the Rust audio process, which loads it itself). */
	public File packFile(SongIndex.Entry e) {
		return new File(packs, e.pack);
	}

	public static synchronized SongLoader get(SongNames names, File packs, Log log) {
		if (instance == null) {
			instance = new SongLoader(names, packs, log);
		}
		return instance;
	}

	public static synchronized SongLoader peek() {
		return instance;
	}

	public SongNames names() {
		return names;
	}

	/**
	 * The `// READ` declarations of the shader being configured (SONG_READ.md): the loader prepares exactly those
	 * arrays off the GL thread for every song it loads. Passing an empty list turns the reader off.
	 */
	public synchronized void setReads(java.util.List<SongRead.Decl> decls) {
		reads = decls == null ? java.util.Collections.<SongRead.Decl>emptyList()
				: new java.util.ArrayList<>(decls);
		for (Loaded l : lru.values()) {
			l.read = null;
			l.have &= ~NEED_READS;
		}
	}

	/** The song if loaded with at least the requested needs (else null); never blocks. */
	public synchronized Loaded ready(SongIndex.Entry e, int needs) {
		Loaded l = lru.get(e.pack);
		return l != null && l.failed == null && l.has(needs) ? l : null;
	}

	/** The entry's state (loading / loaded / failed) or null if never requested. */
	public synchronized Loaded state(SongIndex.Entry e) {
		return e == null ? null : lru.get(e.pack);
	}

	/** Ask for the song with these needs; returns at once (a worker thread loads). */
	public synchronized void request(SongIndex.Entry e, int needs) {
		Loaded l = lru.get(e.pack);
		if (l != null && (l.failed != null || l.has(needs))) {
			return;
		}
		for (Object[] q : queue) {
			if (q[0] == e && ((Integer) q[1] | needs) == (Integer) q[1]) {
				return;
			}
		}
		queue.add(new Object[]{e, needs});
		notifyAll();
		if (thread == null) {
			thread = new Thread(this::run, "SongLoader");
			thread.setDaemon(true);
			thread.start();
		}
	}

	private void run() {
		while (true) {
			Object[] job;
			synchronized (this) {
				while (queue.isEmpty()) {
					try {
						wait();
					} catch (InterruptedException ex) {
						return;
					}
				}
				job = queue.poll();
			}
			load((SongIndex.Entry) job[0], (Integer) job[1]);
		}
	}

	private void load(SongIndex.Entry e, int needs) {
		Loaded l;
		synchronized (this) {
			l = lru.get(e.pack);
			if (l == null) {
				l = new Loaded(e);
				lru.put(e.pack, l);
			}
		}
		String stem = e.pack.endsWith(".npz") ? e.pack.substring(0, e.pack.length() - 4) : e.pack;
		long t0 = System.nanoTime();
		try {
			if (l.model == null && l.failed == null) {
				SongPack p = SongPack.open(new File(packs, e.pack));
				String why = SongIndex.identityMismatch(e, p);
				if (why != null) {
					p.close();
					l.failed = "stale " + why;
					log.line("SongInput stale " + stem + " (" + why + ")");
					return;
				}
				SongModel m = new SongModel(names, p, stem);
				l.beats = m.beats.clone();
				double[] iv = new double[m.nb - 1];
				for (int i = 0; i < iv.length; i++) {
					iv[i] = m.beats[i + 1] - m.beats[i];
				}
				java.util.Arrays.sort(iv);
				l.medianIv = iv[iv.length / 2];
				l.music = MusicState.Song.fromModel(m);
				l.model = m;
				if (m.overflowLog != null) {
					log.line("SongInput " + m.overflowLog + " " + stem);
				}
			}
			SongModel m = l.model;
			int todo = needs & ~l.have;
			if ((todo & NEED_CURVES_NOW) != 0) {
				m.prepareCurvesNow();
			}
			if ((todo & NEED_BANDS) != 0) {
				m.prepareBands();
			}
			if ((todo & NEED_CURVES_TEX) != 0) {
				l.curves = m.buildCurves();
			}
			if ((todo & NEED_SPECTRUM_TEX) != 0) {
				l.spectrum = m.buildSpectrum(false);
			}
			if ((todo & NEED_CURVES200_TEX) != 0) {
				l.curves200 = m.buildCurves200();
			}
			if ((todo & NEED_SPECTRUM200_TEX) != 0) {
				l.spectrum200 = m.buildSpectrum(true);
			}
			if ((todo & NEED_STEMBANDS) != 0) {
				long s0 = System.nanoTime();
				File side = SongStemBands.sideFile(packs, stem);
				m.prepareStemBands(side);
				SongStemBands sb = m.stemBands();
				log.line(String.format(Locale.US, "SongInput stembands %.0f %s %s", (System.nanoTime() - s0) / 1e6,
						sb == null ? (side.isFile() ? "empty" : "none") : sb.frames + " frames " + stemsOf(sb), stem));
			}
			if ((todo & NEED_READS) != 0 && !reads.isEmpty()) {
				SongRead.Reader r = new SongRead.Reader(names, reads, log::line);
				r.prepare(m);
				l.read = r;
			}
			l.have |= needs;
			l.bytes = m.pack.inflatedBytes() + m.table.length * 4L
					+ (l.curves != null ? l.curves.data.length * 2L : 0) + (l.spectrum != null ? l.spectrum.data.length : 0)
					+ (l.curves200 != null ? l.curves200.data.length * 2L : 0)
					+ (l.spectrum200 != null ? l.spectrum200.data.length : 0)
					+ (l.read != null ? l.read.floats() * 8L : 0)
					+ (m.stemBands() != null ? m.stemBands().bytes : 0);
			log.line(String.format(Locale.US, "SongInput load %.0f %s (needs %d, %.1f MB)", (System.nanoTime() - t0) / 1e6,
					stem, l.have, l.bytes / 1e6));
			trim(e.pack);
		} catch (OutOfMemoryError oom) {
			l.model = null;
			l.failed = "error OOM";
			synchronized (this) {
				lru.remove(e.pack);
				lru.put(e.pack, l);
			}
			log.line("SongInput error OutOfMemoryError loading " + stem + " (live mode)");
		} catch (Throwable ex) {
			l.failed = "error " + ex;
			log.line("SongInput error " + stem + ": " + ex);
		}
	}

	private static String stemsOf(SongStemBands sb) {
		StringBuilder b = new StringBuilder();
		for (int s = 0; s < SongStemBands.STEMS.length; s++) {
			if (sb.stems[s] != null) {
				b.append(b.length() == 0 ? "" : ",").append(SongStemBands.STEMS[s]);
			}
		}
		return b.toString();
	}

	/** Keep at most CAP_SONGS / CAP_BYTES, never evicting the song just loaded. */
	private synchronized void trim(String keep) {
		long total = 0;
		for (Loaded x : lru.values()) {
			total += x.bytes;
		}
		Iterator<Map.Entry<String, Loaded>> it = lru.entrySet().iterator();
		while (it.hasNext() && (lru.size() > CAP_SONGS || total > CAP_BYTES)) {
			Map.Entry<String, Loaded> x = it.next();
			if (x.getKey().equals(keep)) {
				continue;
			}
			total -= x.getValue().bytes;
			SongModel m = x.getValue().model;
			if (m != null) {
				try {
					m.pack.close();
				} catch (Exception ignored) {
					// closing a zip
				}
			}
			it.remove();
		}
	}
}
