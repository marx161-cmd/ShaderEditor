package com.termux.shadereditor.beat;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * Everything the song layer derives from ONE pack (SONG_INPUT_SPEC.md A.1-A.4): the 19 tables
 * of song_table, the cursors, every "now" value at a heard time t, and the whole-song textures.
 * A literal port of song_input/gen_vectors.py class Pack (the reference); plain Java, driven by
 * the names file. Thread use: built on a loader thread, then read-only ({@link #eval} allocates
 * nothing and may run on the GL thread).
 */
public final class SongModel {
	static final String[] AXES = {"energy", "weight", "density", "brightness", "pulse", "voice", "tension",
			"impact"};
	static final String[] DRUM_NAMES = {"kick", "snare", "tom", "hat", "cymbal"};
	static final String[] DRUM_KEYS = {"drum_kick", "drum_snare", "drum_toms", "drum_hh", "drum_cymbals"};
	private static final String[] TP_A = {"loud", "roll", "bright", "bass_out"};
	private static final String[] TP_B = {"rise_lu", "roll_x", "bright_oct", "bass_out_db"};
	private static final String[] LEVEL_U = {"level", "level_fast", "level_slow"};
	private static final String[] LEVEL_SCALE = {"momentary", "punch_db", "shortterm"};
	private static final String[] MIX_KEYS = {"loud60_momentary", "loud60_punch_db", "loud60_shortterm"};

	final SongNames N;
	public final SongPack pack;
	public final String stem;
	final double TA, MA, CA;

	// grid
	public final double dur;
	final double[] beats;
	final int nb;
	final double[] db;
	final int[] bidx, blen;
	final int nbar;
	final int usual;
	final int F;
	// meter segments (t_start, n_bars, beats_per_bar)
	final double[] segT;
	final int[] segBars, segBpb;
	// sections
	final List<Map<String, Object>> sec;
	final double[] secT, secEnd, secStartBeat;
	final int[] secFirst;
	final double[][] secShare;
	// chords
	final double[] chT0, chT1;
	final int[] chRoot, chQual, chBeat;
	// events
	final List<Map<String, Object>> drops, builds, sil;
	final double[] dropT, buildT, silT;
	// drums [5][n] and notes [5][n]
	final double[][] drumT = new double[5][], drumAct = new double[5][], drumPeak = new double[5][];
	final double[][] notePitch = new double[5][], noteOn = new double[5][], noteOff = new double[5][],
			noteStr = new double[5][], prefmax = new double[5][];
	final double[] tempoIv;
	final double keyRoot, keyQual;
	final double bpm;
	// per-beat / per-bar arrays (pack native, widened on read)
	private final SongPack.Arr aBeatStrength, aDrumPresence, aChordFit, aChroma, aBarLock, aBarComplete,
			aDownbeatStrength, aBarTension, aNoveltyBars, aBarLowDb;
	// frame curves (lazy group "curves now")
	private SongPack.Arr aBeatProb, aDownbeatProb;
	private final SongPack.Arr[][] aStemLoud = new SongPack.Arr[6][3];
	private final SongPack.Arr[] aMix = new SongPack.Arr[3];
	private final SongPack.Arr[] aRel = new SongPack.Arr[6];
	private boolean curvesNowReady;
	private SongPack.Arr aBands;
	// table
	public final float[] table;          // rows * width * 4, RGBA32F
	public final int tableRows;
	public final double[][] dir = new double[19][4];
	public String overflowLog;           // non-null when note lists were cut (rule table_rows)
	// texture facts (set whenever a pack is loaded)
	public final double curvesRate, curvesFrames, spectrumRate, spectrumFrames, curves200Rate, curves200Frames,
			spectrum200Rate, spectrum200Frames;

	private final double[] shareTmp = new double[6];

	public SongModel(SongNames names, SongPack pack, String stem) throws IOException {
		this.N = names;
		this.pack = pack;
		this.stem = stem;
		TA = N.absentT;
		MA = N.absentM;
		CA = N.absentC;
		Map<String, Object> m = pack.meta();
		Map<String, Object> p = pack.provenance();
		dur = MiniJson.num(m.get("duration_s"));
		beats = req("beats").doubles();
		nb = beats.length;
		if (nb < 2) {
			throw new IOException("pack has fewer than 2 beats");
		}
		db = req("downbeats").doubles();
		bidx = ints(req("bar_db_idx"));
		blen = ints(req("grid_bar_len"));
		nbar = db.length;
		usual = (int) MiniJson.num(m.get("beats_per_bar"));
		F = req("rel_energy").length;
		pack.drop("rel_energy");
		bpm = MiniJson.g(m, "bpm");
		// meter segments
		List<Object> segs = MiniJson.arr(MiniJson.obj(m.get("meter")).get("segments"));
		segT = new double[segs.size()];
		segBars = new int[segs.size()];
		segBpb = new int[segs.size()];
		for (int i = 0; i < segs.size(); i++) {
			List<Object> s = MiniJson.arr(segs.get(i));
			segT[i] = MiniJson.num(s.get(0));
			segBars[i] = (int) MiniJson.num(s.get(1));
			segBpb[i] = (int) MiniJson.num(s.get(2));
		}
		// sections
		sec = new ArrayList<>();
		for (Object o : MiniJson.arr(m.get("sections"))) {
			sec.add(MiniJson.obj(o));
		}
		int ns = sec.size();
		secT = new double[ns];
		secEnd = new double[ns];
		secStartBeat = new double[ns];
		secFirst = new int[ns];
		for (int i = 0; i < ns; i++) {
			Map<String, Object> s = sec.get(i);
			secT[i] = MiniJson.num(s.get("start_s"));
			secEnd[i] = MiniJson.num(s.get("end_s"));
			secStartBeat[i] = MiniJson.num(s.get("start_beat"));
			Object r = s.get("repeat_id");
			int first = i;
			for (int k = 0; k < i; k++) {
				if (java.util.Objects.equals(sec.get(k).get("repeat_id"), r)) {
					first = k;
					break;
				}
			}
			secFirst[i] = first;
		}
		// chords
		SongPack.Arr ct = req("harm_chord_seg_t");
		int nc = ct.rows();
		chT0 = new double[nc];
		chT1 = new double[nc];
		for (int i = 0; i < nc; i++) {
			chT0[i] = ct.d(i, 0);
			chT1[i] = ct.d(i, 1);
		}
		chRoot = ints(req("harm_chord_seg_root"));
		chQual = ints(req("harm_chord_seg_qual"));
		chBeat = ints(req("harm_chord_seg_beat"));
		// events (stable sort by t)
		List<Map<String, Object>> dr = new ArrayList<>(), bu = new ArrayList<>(), si = new ArrayList<>();
		for (Object o : MiniJson.arr(m.get("events"))) {
			Map<String, Object> e = MiniJson.obj(o);
			String ty = String.valueOf(e.get("type"));
			if (ty.equals("drop") || ty.equals("entry")) {
				dr.add(e);
			} else if (ty.equals("build")) {
				bu.add(e);
			} else if (ty.equals("silence")) {
				si.add(e);
			}
		}
		java.util.Comparator<Map<String, Object>> byT = (a, b) -> Double.compare(MiniJson.num(a.get("t")),
				MiniJson.num(b.get("t")));
		dr.sort(byT);           // List.sort is stable
		bu.sort(byT);
		si.sort(byT);
		drops = dr;
		builds = bu;
		sil = si;
		dropT = times(dr);
		buildT = times(bu);
		silT = times(si);
		// drums + notes
		for (int T = 0; T < 5; T++) {
			SongPack.Arr h = pack.arr(DRUM_KEYS[T]);
			if (h == null || h.length == 0) {
				drumT[T] = drumAct[T] = drumPeak[T] = new double[0];
			} else {
				drumT[T] = h.column(0);
				drumAct[T] = h.column(1);
				drumPeak[T] = h.column(2);
			}
			pack.drop(DRUM_KEYS[T]);
		}
		for (int n = 0; n < 5; n++) {
			String key = "notes_" + N.noteTables.get(n);
			SongPack.Arr x = pack.arr(key);
			if (x == null || x.length == 0) {
				notePitch[n] = noteOn[n] = noteOff[n] = noteStr[n] = prefmax[n] = new double[0];
			} else {
				notePitch[n] = x.column(0);
				noteOn[n] = x.column(1);
				noteOff[n] = x.column(2);
				noteStr[n] = x.column(3);
				cleanNotes(n, req("stemloud60_" + N.noteTables.get(n) + "_momentary"),
						req("stemloud60_" + N.noteTables.get(n) + "_punch_db"));
				double[] pm = new double[noteOff[n].length];
				double run = Double.NEGATIVE_INFINITY;
				for (int i = 0; i < pm.length; i++) {
					run = Math.max(run, noteOff[n][i]);
					pm[i] = run;
				}
				prefmax[n] = pm;
			}
			pack.drop(key);
		}
		// per-beat / per-bar
		aBeatStrength = req("grid_beat_strength");
		aDrumPresence = req("grid_drum_presence");
		aChordFit = req("harm_chord_fit");
		aChroma = req("chroma_beats");
		aBarLock = req("bar_lock");
		aBarComplete = req("grid_bar_complete");
		aDownbeatStrength = req("grid_downbeat_strength");
		aBarTension = req("struct_bar_tension");
		aNoveltyBars = req("struct_novelty_bars");
		aBarLowDb = req("struct_bar_low_db");
		// section mean shares (algorithms.section_share) from the per-frame shares
		for (int s = 0; s < 6; s++) {
			aStemLoud[s][0] = req("stemloud60_" + N.stems.get(s) + "_momentary");
		}
		secShare = new double[ns][6];
		for (int i = 0; i < ns; i++) {
			int k0 = Math.max((int) Math.ceil(secT[i] * 60.0), 0);
			int k1 = Math.min((int) Math.ceil(secEnd[i] * 60.0), F);
			if (k1 <= k0) {
				continue;
			}
			double[] sum = new double[6];
			for (int k = k0; k < k1; k++) {
				shareAt(k, shareTmp);
				for (int s = 0; s < 6; s++) {
					sum[s] += shareTmp[s];
				}
			}
			for (int s = 0; s < 6; s++) {
				secShare[i][s] = sum[s] / (k1 - k0);
			}
		}
		// smoothed tempo per interval (algorithms.smoothed_tempo)
		int n = nb - 1;
		double[] iv = new double[n];
		for (int i = 0; i < n; i++) {
			iv[i] = beats[i + 1] - beats[i];
		}
		tempoIv = new double[n];
		double[] w = new double[9];
		for (int J = 0; J < n; J++) {
			int lo = J - 4, hi = J + 4;
			if (lo < 0) {
				lo = 0;
				hi = Math.min(8, n - 1);
			}
			if (hi > n - 1) {
				hi = n - 1;
				lo = Math.max(0, n - 1 - 8);
			}
			int c = hi - lo + 1;
			System.arraycopy(iv, lo, w, 0, c);
			Arrays.sort(w, 0, c);
			double med = (c % 2 == 1) ? w[c / 2] : 0.5 * (w[c / 2 - 1] + w[c / 2]);
			tempoIv[J] = 60.0 / med;
		}
		double[] kq = key(m);
		keyRoot = kq[0];
		keyQual = kq[1];
		// texture facts (from the array shapes; nothing inflated for them)
		double[] r;
		r = decimationFacts(F, 60.0, (int) N.constant("curves_cap_frames"));
		curvesRate = r[0];
		curvesFrames = r[1];
		int specF = lastDim(pack.shape("bands_u8"));
		r = decimationFacts(specF, 60.0, (int) N.constant("spectrum_cap_frames"));
		spectrumRate = specF > 0 ? r[0] : 0.0;
		spectrumFrames = specF > 0 ? r[1] : 0.0;
		int c200 = lastDim(pack.shape(N.curve200Rules.get(0)));
		r = decimationFacts(c200, 200.0, (int) N.constant("curves200_cap_frames"));
		curves200Rate = c200 > 0 ? r[0] : 0.0;
		curves200Frames = c200 > 0 ? r[1] : 0.0;
		// pack v2 has no bands200_u8: song_spectrum200 then = the 60/s bands, rate 60 (desktop does the same)
		boolean has200 = pack.has("bands200_u8");
		int s200 = lastDim(pack.shape(has200 ? "bands200_u8" : "bands_u8"));
		r = decimationFacts(s200, has200 ? 200.0 : 60.0, (int) N.constant("spectrum200_cap_frames"));
		spectrum200Rate = s200 > 0 ? r[0] : 0.0;
		spectrum200Frames = s200 > 0 ? r[1] : 0.0;
		// tables
		List<List<double[]>> items = buildItems(m, p);
		Packed pk = packTable(items, N, N.tableCapRows);
		table = pk.data;
		tableRows = pk.rows;
		for (int T = 0; T < 19; T++) {
			dir[T] = pk.dir[T];
		}
		overflowLog = pk.log;
	}

	// 2026-11-28 note cleanup -- EXACT twin of song_inputs.clean_notes() on comrade (same constants, same int
	// truncation, same order). Gate: drop a note whose stem's momentary LUFS never reaches NOTE_GATE_LUFS while it
	// sounds (bleed / phantom notes). Join: a same-pitch follower starting within NOTE_JOIN_GAP_S becomes part of the
	// note when the stem's FAST loudness (punch_db) dips less than NOTE_JOIN_DIP_DB in the gap (a chop, not a
	// re-attack). The checked vectors (song_input_vectors.json) are generated with this rule.
	private static final double NOTE_GATE_LUFS = -40.0;
	private static final double NOTE_JOIN_GAP_S = 0.15;
	private static final double NOTE_JOIN_DIP_DB = 3.0;

	private static double[] finiteOr(SongPack.Arr a) {
		double[] v = new double[a.length];
		for (int i = 0; i < v.length; i++) {
			double x = a.d(i);
			v[i] = (Double.isNaN(x) || Double.isInfinite(x)) ? -200.0 : x;
		}
		return v;
	}

	private static double peakOf(double[] L, int n, double t0, double t1) {
		int i0 = Math.min(Math.max((int) (t0 * 60.0), 0), n - 1);
		int i1 = Math.min(Math.max((int) (t1 * 60.0) + 1, i0 + 1), n);
		double m = Double.NEGATIVE_INFINITY;
		for (int i = i0; i < i1; i++) {
			m = Math.max(m, L[i]);
		}
		return m;
	}

	private void cleanNotes(int tab, SongPack.Arr mom, SongPack.Arr fast) {
		int k = notePitch[tab].length;
		if (k == 0) {
			return;
		}
		double[] L = finiteOr(mom), Fa = finiteOr(fast);
		int n = Math.min(L.length, Fa.length);
		// gate (keeps the original order)
		List<double[]> kept = new ArrayList<>();
		for (int i = 0; i < k; i++) {
			double[] r = {notePitch[tab][i], noteOn[tab][i], noteOff[tab][i], noteStr[tab][i]};
			if (n == 0 || peakOf(L, n, r[1], r[2]) >= NOTE_GATE_LUFS) {
				kept.add(r);
			}
		}
		// join per pitch, pitches ascending (= np.unique), each in stable t_on order
		java.util.TreeMap<Double, List<double[]>> byPitch = new java.util.TreeMap<>();
		for (double[] r : kept) {
			byPitch.computeIfAbsent(r[0], p -> new ArrayList<>()).add(r);
		}
		List<double[]> out = new ArrayList<>();
		for (List<double[]> q : byPitch.values()) {
			q.sort((a, b) -> Double.compare(a[1], b[1]));          // List.sort is stable
			double[] cur = q.get(0).clone();
			for (int j = 1; j < q.size(); j++) {
				double[] r = q.get(j);
				double gap = r[1] - cur[2];
				if (gap >= -0.05 && gap < NOTE_JOIN_GAP_S && n > 0) {
					int g0 = Math.min(Math.max((int) (cur[2] * 60.0), 0), n - 1);
					int g1 = Math.min(Math.max((int) (r[1] * 60.0) + 1, g0 + 1), n);
					double level = Math.max(peakOf(Fa, n, cur[1], cur[2]), peakOf(Fa, n, r[1], r[2]));
					double lo = Double.POSITIVE_INFINITY;
					for (int i = g0; i < g1; i++) {
						lo = Math.min(lo, Fa[i]);
					}
					if (level - lo < NOTE_JOIN_DIP_DB) {
						cur[2] = Math.max(cur[2], r[2]);
						cur[3] = Math.max(cur[3], r[3]);
						continue;
					}
				}
				out.add(cur);
				cur = r.clone();
			}
			out.add(cur);
		}
		out.sort((a, b) -> Double.compare(a[1], b[1]));                // stable, like np.argsort(kind="stable")
		int m = out.size();
		notePitch[tab] = new double[m];
		noteOn[tab] = new double[m];
		noteOff[tab] = new double[m];
		noteStr[tab] = new double[m];
		for (int i = 0; i < m; i++) {
			double[] r = out.get(i);
			notePitch[tab][i] = r[0];
			noteOn[tab][i] = r[1];
			noteOff[tab][i] = r[2];
			noteStr[tab][i] = r[3];
		}
	}

	private SongPack.Arr req(String key) throws IOException {
		SongPack.Arr a = pack.arr(key);
		if (a == null) {
			throw new IOException("pack has no " + key);
		}
		return a;
	}

	private static int lastDim(int[] shape) {
		return shape == null || shape.length == 0 ? 0 : shape[shape.length - 1];
	}

	private static int[] ints(SongPack.Arr a) {
		int[] o = new int[a.length];
		for (int i = 0; i < o.length; i++) {
			o[i] = (int) a.d(i);
		}
		return o;
	}

	private static double[] times(List<Map<String, Object>> l) {
		double[] o = new double[l.size()];
		for (int i = 0; i < o.length; i++) {
			o[i] = MiniJson.num(l.get(i).get("t"));
		}
		return o;
	}

	private double[] key(Map<String, Object> m) {
		Object k = m.get("key");
		if (!(k instanceof String)) {
			return new double[]{-1.0, -1.0};
		}
		String[] parts = ((String) k).trim().split("\\s+");
		if (parts.length != 2) {
			return new double[]{-1.0, -1.0};
		}
		int r = N.keyNames.indexOf(parts[0]);
		Integer q = N.keyQuality.get(parts[1]);
		if (r < 0 || q == null) {
			return new double[]{-1.0, -1.0};
		}
		return new double[]{r, q};
	}

	/** {rate, frames} after algorithms.decimation. */
	static double[] decimationFacts(int frames, double base, int cap) {
		if (frames <= cap) {
			return new double[]{base, frames};
		}
		int mm = (int) Math.ceil(frames / (double) cap);
		int n = (int) Math.ceil(frames / (double) mm);
		return new double[]{base / mm, n};
	}

	// ------------------------------------------------------------------------------- time maps

	public double bi(double t) {
		double[] b = beats;
		int n = nb;
		if (t <= b[0]) {
			return (t - b[0]) / Math.max(b[1] - b[0], 1e-3);
		}
		int i = upper(b, t) - 1;
		if (i >= n - 1) {
			return (n - 1) + (t - b[n - 1]) / Math.max(b[n - 1] - b[n - 2], 1e-3);
		}
		return i + (t - b[i]) / Math.max(b[i + 1] - b[i], 1e-6);
	}

	double beatLen(double t) {
		double[] b = beats;
		int n = nb;
		if (t <= b[0]) {
			return Math.max(b[1] - b[0], 1e-3);
		}
		int i = upper(b, t) - 1;
		if (i >= n - 1) {
			return Math.max(b[n - 1] - b[n - 2], 1e-3);
		}
		return Math.max(b[i + 1] - b[i], 1e-6);
	}

	public double bt(double x) {
		double[] b = beats;
		int n = nb;
		if (x <= 0) {
			return b[0] + x * Math.max(b[1] - b[0], 1e-3);
		}
		if (x >= n - 1) {
			return b[n - 1] + (x - (n - 1)) * Math.max(b[n - 1] - b[n - 2], 1e-3);
		}
		int i = (int) Math.floor(x);
		return b[i] + (x - i) * (b[i + 1] - b[i]);
	}

	/** searchsorted(a, t, side=right): number of items <= t. */
	public static int upper(double[] a, double t) {
		int lo = 0, hi = a.length;
		while (lo < hi) {
			int mid = (lo + hi) >>> 1;
			if (a[mid] <= t) {
				lo = mid + 1;
			} else {
				hi = mid;
			}
		}
		return lo;
	}

	/** algorithms.interp; NaN = absent. */
	double interp(SongPack.Arr a, double rate, double t) {
		if (a == null || t < 0 || t > dur || a.length == 0) {
			return Double.NaN;
		}
		double x = t * rate;
		int n = a.length;
		if (x >= n - 1) {
			return a.d(n - 1);
		}
		int k = (int) Math.floor(x);
		double a0 = a.d(k), a1 = a.d(k + 1);
		return a0 + (x - k) * (a1 - a0);
	}

	double level(double L) {
		return Math.min(Math.max((L + 40.0) / 40.0, 0.0), 1.0);
	}

	/** Per-frame stem shares (algorithms.share) of frame k into out[6]. */
	void shareAt(int k, double[] out) {
		double floor = N.constant("lufs_floor_share");
		double tot = 0.0;
		for (int s = 0; s < 6; s++) {
			double L = aStemLoud[s][0].d(k);
			if (!(L >= floor) || Double.isInfinite(L)) {   // non-finite or below the floor
				L = floor;
			}
			out[s] = Math.pow(10.0, L / 10.0);
		}
		tot = out[0] + out[1] + out[2] + out[3] + out[4] + out[5];
		for (int s = 0; s < 6; s++) {
			out[s] /= tot;
		}
	}

	private final double[] sh0 = new double[6], sh1 = new double[6];

	double shareInterp(int s, double t) {
		int n = aStemLoud[s][0].length;
		if (t < 0 || t > dur || n == 0) {
			return Double.NaN;
		}
		double x = t * 60.0;
		if (x >= n - 1) {
			shareAt(n - 1, sh0);
			return sh0[s];
		}
		int k = (int) Math.floor(x);
		shareAt(k, sh0);
		shareAt(k + 1, sh1);
		return sh0[s] + (x - k) * (sh1[s] - sh0[s]);
	}

	// ------------------------------------------------------------------------------- tables

	private List<List<double[]>> buildItems(Map<String, Object> m, Map<String, Object> p) throws IOException {
		List<List<double[]>> items = new ArrayList<>();
		for (int T = 0; T < 19; T++) {
			items.add(new ArrayList<>());
		}
		for (int T = 0; T < 5; T++) {
			double[] t = drumT[T];
			for (int i = 0; i < t.length; i++) {
				items.get(T).add(new double[]{t[i], bi(t[i]), drumAct[T][i], drumPeak[T][i]});
			}
		}
		for (int n = 0; n < 5; n++) {
			for (int i = 0; i < noteOn[n].length; i++) {
				double pitch = notePitch[n][i];
				items.get(5 + n).add(new double[]{noteOn[n][i], noteOff[n][i], bi(noteOn[n][i]), bi(noteOff[n][i]),
						pitch, noteStr[n][i], Math.floorMod((int) pitch, 12), 0.0});
			}
		}
		// beats
		SongPack.Arr tempo = req("grid_tempo_bpm"), gap = req("grid_gap_after"), nov = req("novelty_beats"),
				che = req("harm_chroma_energy"), cr = req("harm_chord_root"), cq = req("harm_chord_qual");
		double[] bidxD = new double[nbar];
		for (int i = 0; i < nbar; i++) {
			bidxD[i] = bidx[i];
		}
		for (int j = 0; j < nb; j++) {
			int bb = upper(bidxD, j) - 1;
			double[] it = new double[24];
			it[0] = beats[j];
			it[1] = aBeatStrength.d(j);
			it[2] = tempo.d(j);
			it[3] = gap.d(j) != 0 ? 1.0 : 0.0;
			it[4] = aDrumPresence.d(j);
			it[5] = nov.d(j);
			it[6] = che.d(j);
			it[7] = aChordFit.d(j);
			it[8] = cr.d(j);
			it[9] = cq.d(j);
			it[10] = bb;
			it[11] = bb >= 0 ? j - bidx[bb] : -1;
			for (int c = 0; c < 12; c++) {
				it[12 + c] = aChroma.d(c * nb + j);
			}
			items.get(10).add(it);
		}
		for (String k : new String[]{"grid_tempo_bpm", "grid_gap_after", "novelty_beats", "harm_chroma_energy",
				"harm_chord_root", "harm_chord_qual"}) {
			pack.drop(k);
		}
		// bars
		for (int i = 0; i < nbar; i++) {
			int eb = bidx[i] + blen[i];
			int ms = upper(segT, db[i]) - 1;
			items.get(11).add(new double[]{db[i], bidx[i], blen[i], aBarComplete.d(i),
					aBarLock.d(i), aDownbeatStrength.d(i), aNoveltyBars.d(i), aBarTension.d(i),
					aBarLowDb.d(i), bt(eb), eb, ms});
		}
		// sections
		for (int i = 0; i < sec.size(); i++) {
			Map<String, Object> s = sec.get(i);
			Object sc = s.get("score"), raw = s.get("raw"), tp = s.get("tension_parts");
			double[] sh = secShare[i];
			double[] it = new double[40];
			int q = 0;
			it[q++] = MiniJson.g(s, "start_s");
			it[q++] = MiniJson.g(s, "end_s");
			it[q++] = MiniJson.g(s, "start_beat");
			it[q++] = MiniJson.g(s, "end_beat");
			it[q++] = MiniJson.g(s, "repeat_id");
			it[q++] = MiniJson.g(s, "occurrence");
			it[q++] = secFirst[i];
			it[q++] = MiniJson.g(s, "bars");
			for (String ax : AXES) {
				it[q++] = MiniJson.g(sc == null ? null : sc, ax);
			}
			for (String ax : AXES) {
				it[q++] = MiniJson.g(raw, ax);
			}
			for (String k : TP_A) {
				it[q++] = MiniJson.g(tp, k);
			}
			for (String k : TP_B) {
				it[q++] = MiniJson.g(tp, k);
			}
			for (int k = 0; k < 4; k++) {
				it[q++] = sh[k];
			}
			it[q++] = sh[4];
			it[q++] = sh[5];
			it[q++] = MiniJson.g(s, "snare_accel");
			it[q] = 0.0;
			items.get(12).add(it);
		}
		// chords
		int nc = chT0.length;
		for (int i = 0; i < nc; i++) {
			int sb = chBeat[i];
			int eb = i + 1 < nc ? chBeat[i + 1] : nb;
			int j0 = Math.max(sb, 0), j1 = Math.min(eb, nb);
			double mf = 0.0;
			if (j1 > j0) {
				double sum = 0.0;
				for (int j = j0; j < j1; j++) {
					sum += aChordFit.d(j);
				}
				mf = sum / (j1 - j0);
			}
			items.get(13).add(new double[]{chT0[i], chT1[i], chRoot[i], chQual[i], sb, eb, mf, 0.0});
		}
		// drops + entries
		SongPack.Arr sdtA = pack.arr("struct_drop_t"), sdjA = pack.arr("struct_drop_jump_db");
		double[] sdt = sdtA == null ? new double[0] : sdtA.doubles();
		double[] sdj = sdjA == null ? new double[0] : sdjA.doubles();
		double match = N.constant("drop_jump_match_s");
		for (Map<String, Object> e : drops) {
			double t = MiniJson.num(e.get("t"));
			double kind = "drop".equals(e.get("type")) ? 0.0 : 1.0;
			double jump = -1.0;
			if (kind == 0.0 && sdt.length > 0) {
				int k = 0;
				for (int i = 1; i < sdt.length; i++) {
					if (Math.abs(sdt[i] - t) < Math.abs(sdt[k] - t)) {
						k = i;
					}
				}
				if (Math.abs(sdt[k] - t) < match) {
					jump = sdj[k];
				}
			}
			Object why = e.get("why");
			int w = why instanceof String ? N.whyCodes.indexOf(why) : -1;
			items.get(14).add(new double[]{t, kind, MiniJson.g(e, "strength_lu"), jump,
					MiniJson.g(e, "void_s"), MiniJson.g(e, "low_jump_db"), MiniJson.g(e, "bass_jump_db"),
					MiniJson.g(e, "drum_jump_db"),
					MiniJson.g(e, "kicks_before"), MiniJson.g(e, "kicks_after"), bi(t), w});
		}
		for (Map<String, Object> e : builds) {
			double t = MiniJson.num(e.get("t")), until = MiniJson.num(e.get("until"));
			double into = e.containsKey("into_drop") ? (truthy(e.get("into_drop")) ? 1.0 : 0.0) : -1.0;
			items.get(15).add(new double[]{t, until, MiniJson.g(e, "score"), into,
					MiniJson.g(e, "bars"), bi(t), bi(until), 0.0});
		}
		for (Map<String, Object> e : sil) {
			double t = MiniJson.num(e.get("t")), until = MiniJson.num(e.get("until"));
			items.get(16).add(new double[]{t, until, bi(t), bi(until)});
		}
		for (int i = 0; i < segT.length; i++) {
			items.get(17).add(new double[]{segT[i], segBars[i], segBpb[i], bi(segT[i])});
		}
		// facts
		Object layers = p.get("layers");
		double[] f = new double[64];
		int q = 0;
		f[q++] = dur;
		f[q++] = MiniJson.g(m, "bpm");
		f[q++] = MiniJson.g(m, "beats_per_bar");
		f[q++] = MiniJson.g(m, "meter_conf");
		f[q++] = keyRoot;
		f[q++] = keyQual;
		f[q++] = MiniJson.g(m, "loudness_integrated_lufs");
		f[q++] = MiniJson.g(p, "late_s");
		f[q++] = MiniJson.g(m, "bar_lock_frac");
		f[q++] = MiniJson.g(p, "pack_ver");
		f[q++] = nb;
		f[q++] = nbar;
		for (String ln : new String[]{"grid", "harmony", "curves", "structure"}) {
			double v = -1.0;
			if (layers instanceof Map && MiniJson.obj(layers).get(ln) instanceof Map) {
				Map<String, Object> L = MiniJson.obj(MiniJson.obj(layers).get(ln));
				if (L.containsKey("ver")) {
					v = MiniJson.num(L.get("ver"));
				}
			}
			f[q++] = v;
		}
		Object dh = p.get("drum_hits");
		f[q++] = MiniJson.g(dh, "gain_db");
		f[q++] = MiniJson.g(dh, "lufs");
		f[q++] = MiniJson.g(p, "stems_late_samples");
		f[q++] = p.containsKey("mix_logits_on_stem_time") ? (truthy(p.get("mix_logits_on_stem_time")) ? 1.0 : 0.0)
				: -1.0;
		SongPack.Arr de = pack.arr("curves_density_events");
		for (int k = 0; k < 4; k++) {
			f[q++] = de != null && k < de.length ? de.d(k) : 0.0;
		}
		SongPack.Arr ks = pack.arr("harm_key_scores");
		for (int k = 0; k < 24; k++) {
			f[q++] = ks != null && k < ks.length ? ks.d(k) : 0.0;
		}
		SongPack.Arr pc = pack.arr("harm_pc_hist");
		for (int k = 0; k < 12; k++) {
			f[q++] = pc != null && k < pc.length ? pc.d(k) : 0.0;
		}
		Object dbz = p.get("dropped_before_zero");
		if (dbz instanceof Map) {
			double sum = 0;
			for (Object v : MiniJson.obj(dbz).values()) {
				sum += MiniJson.num(v);
			}
			f[q++] = sum;
		} else {
			f[q++] = -1.0;
		}
		f[q++] = p.containsKey("test_overlay") ? (truthy(p.get("test_overlay")) ? 1.0 : 0.0) : -1.0;
		f[q++] = 0.0;
		f[q] = 0.0;
		items.get(18).add(f);
		for (String k : new String[]{"curves_density_events", "harm_key_scores", "harm_pc_hist", "struct_drop_t",
				"struct_drop_jump_db"}) {
			pack.drop(k);
		}
		return items;
	}

	private static boolean truthy(Object o) {
		if (o instanceof Boolean) {
			return (Boolean) o;
		}
		if (o instanceof Number) {
			return ((Number) o).doubleValue() != 0.0;
		}
		return o != null && !(o instanceof String && ((String) o).isEmpty());
	}

	public static final class Packed {
		public float[] data;
		public int rows;
		public double[][] dir;
		public String log;
	}

	/**
	 * algorithms.table_rows: tables in T order on fresh rows from row 1; an empty table uses no row;
	 * more than capRows rows -> cut the note table (5..9) with the most items, one row at a time.
	 */
	public static Packed packTable(List<List<double[]>> items, SongNames N, int capRows) {
		int W = N.tableWidth;
		int[] counts = new int[19];
		for (int T = 0; T < 19; T++) {
			counts[T] = items.get(T).size();
		}
		int[] before = counts.clone();
		boolean cutAny = false;
		while (true) {
			int row = 1;
			for (int T = 0; T < 19; T++) {
				int ipr = N.tables.get(T).itemsPerRow;
				row += (counts[T] + ipr - 1) / ipr;
			}
			if (row <= capRows) {
				break;
			}
			int best = -1;
			for (int T = 5; T <= 9; T++) {
				if (best < 0 || counts[T] > counts[best]) {
					best = T;
				}
			}
			int ipr = N.tables.get(best).itemsPerRow;
			int rowsOf = (counts[best] + ipr - 1) / ipr;
			if (rowsOf == 0) {
				break;    // nothing left to cut (cannot happen with a 160-row cap)
			}
			counts[best] = (rowsOf - 1) * ipr;
			cutAny = true;
		}
		int[] starts = new int[19];
		int row = 1;
		for (int T = 0; T < 19; T++) {
			starts[T] = row;
			int ipr = N.tables.get(T).itemsPerRow;
			row += (counts[T] + ipr - 1) / ipr;
		}
		Packed out = new Packed();
		out.rows = row;
		out.data = new float[row * W * 4];
		out.dir = new double[19][];
		for (int T = 0; T < 19; T++) {
			SongNames.Table tb = N.tables.get(T);
			int tpi = tb.texels, ipr = tb.itemsPerRow;
			out.dir[T] = new double[]{starts[T], counts[T], tpi, ipr};
			int o = T * 4;
			out.data[o] = starts[T];
			out.data[o + 1] = counts[T];
			out.data[o + 2] = tpi;
			out.data[o + 3] = ipr;
			List<double[]> l = items.get(T);
			for (int i = 0; i < counts[T]; i++) {
				double[] it = l.get(i);
				int r = starts[T] + i / ipr;
				int base = (r * W + (i % ipr) * tpi) * 4;
				for (int k = 0; k < tpi * 4; k++) {
					out.data[base + k] = (float) it[k];
				}
			}
		}
		if (cutAny) {
			StringBuilder log = new StringBuilder("table overflow (cap " + capRows + " rows):");
			for (int T = 5; T <= 9; T++) {
				if (counts[T] != before[T]) {
					log.append(' ').append(N.tables.get(T).name).append(' ').append(before[T]).append("->")
							.append(counts[T]);
				}
			}
			out.log = log.toString();
		}
		return out;
	}

	public double[] timeCol(int T) {
		if (T < 5) {
			return drumT[T];
		}
		if (T < 10) {
			return noteOn[T - 5];
		}
		switch (T) {
			case 10: return beats;
			case 11: return db;
			case 12: return secT;
			case 13: return chT0;
			case 14: return dropT;
			case 15: return buildT;
			case 16: return silT;
			default: return segT;
		}
	}

	/** Field f (0 = texel 0 r, 1 = g, ... 4 = texel 1 r ...) of item i of table T, as uploaded. */
	public double itemField(int T, int i, int f) {
		int ipr = (int) dir[T][3], tpi = (int) dir[T][2];
		return table[(((int) dir[T][0] + i / ipr) * N.tableWidth + (i % ipr) * tpi + f / 4) * 4 + f % 4];
	}

	/** Items in the (possibly cut) table: the cursor counts only those (overflow keeps the list's head). */
	private int tableCount(int T) {
		return (int) dir[T][1];
	}

	public void cursors(double t, int[] cur, int[] snd) {
		for (int T = 0; T < 18; T++) {
			cur[T] = Math.min(upper(timeCol(T), t), tableCount(T));
		}
		for (int n = 0; n < 5; n++) {
			snd[n] = Math.min(upper(prefmax[n], t), cur[5 + n]);
		}
	}

	// ------------------------------------------------------------------------------- curves for "now"

	/** Inflate the frame curves the now-values read (levels, shares, rel_*, beat/bar prob). Loader thread. */
	public synchronized void prepareCurvesNow() throws IOException {
		if (curvesNowReady) {
			return;
		}
		for (int s = 0; s < 6; s++) {
			for (int c = 0; c < 3; c++) {
				aStemLoud[s][c] = req("stemloud60_" + N.stems.get(s) + "_" + LEVEL_SCALE[c]);
			}
		}
		for (int c = 0; c < 3; c++) {
			aMix[c] = req(MIX_KEYS[c]);
		}
		for (int k = 0; k < 6; k++) {
			aRel[k] = req("rel_" + AXES[k]);
		}
		aBeatProb = req("grid_beat_prob");
		aDownbeatProb = req("grid_downbeat_prob");
		curvesNowReady = true;
	}

	public synchronized void prepareBands() throws IOException {
		if (aBands == null) {
			aBands = req("bands_u8");
		}
	}

	public boolean bandsReady() {
		return aBands != null;
	}

	// ------------------------------------------------------------------------------- per-instrument bands (names v2)

	private SongStemBands stemBands;     // null = no side file (song_stembands_known 0, every v2 name absent)
	private boolean stemBandsTried;

	/**
	 * names VERSION 2: summarise the stem band side file (stem_bands_v2/&lt;stem&gt;.npz next to the packs) once.
	 * Loader thread, only when a shader declares a v2 name. A missing / unreadable side file = absent values.
	 */
	public synchronized void prepareStemBands(java.io.File side) throws IOException {
		if (!stemBandsTried) {
			stemBandsTried = true;
			stemBands = SongStemBands.load(side);
		}
	}

	public synchronized SongStemBands stemBands() {
		return stemBands;
	}

	/** stemband_now(t): the v2 values at heard time t into v (absent without a side file). */
	private void evalStemBands(double t, double[] v) {
		SongStemBands.eval(stemBands, N, t, dur, v);
	}

	// ------------------------------------------------------------------------------- "now"

	private final int[] cur = new int[18], snd = new int[5];

	/**
	 * Every uniform of the names file at heard time t (algorithms + A.1) into v (flat, names-file
	 * order; song_jumps is left alone: it is the session's). bands (120) is filled when non-null and
	 * the bands are prepared. Not thread-safe (scratch state); call from one thread.
	 */
	public synchronized void eval(double t, double playing, double[] v, double[] bands) {
		SongNames n = N;
		int[] cur = this.cur, snd = this.snd;
		cursors(t, cur, snd);
		set(v, "song_cached", 1.0);
		set(v, "song_playing", playing);
		set(v, "song_time", t);
		set(v, "song_duration", dur);
		set(v, "song_phase", Math.min(Math.max(t / dur, 0.0), 1.0));
		double bi = bi(t);
		int J = Math.min(Math.max((int) Math.floor(bi), 0), nb - 2);
		set(v, "song_tempo", tempoIv[J]);
		set(v, "song_tempo_usual", bpm);
		int j = (int) Math.floor(bi);
		boolean jv = j >= 0 && j < nb;
		set(v, "song_beat", bi);
		set(v, "song_beat_phase", bi - Math.floor(bi));
		set(v, "song_beat_length", beatLen(t));
		set(v, "song_beat_strength", jv ? aBeatStrength.d(j) : MA);
		set(v, "song_beat_prob", orAbsent(interp(aBeatProb, 50.0, t), MA));
		set(v, "song_drums_presence", jv ? aDrumPresence.d(j) : MA);
		set(v, "song_beat_known", 2.0);
		// bar
		int cb = cur[11] - 1;
		double bar = -1.0, phase = MA, len = TA, lenB = TA, since = TA, sinceB = TA, in = TA, inB = TA;
		double regular = MA, complete = MA, strength = MA, tension = MA, novelty = MA, low = MA;
		int lastEnd = bidx[nbar - 1] + blen[nbar - 1];
		if (cb < 0) {
			in = db[0] - t;
			inB = bidx[0] - bi;
		} else {
			boolean real = t < bt(bidx[cb] + blen[cb]);
			double first, ln, start, idx;
			if (real) {
				first = bidx[cb];
				ln = blen[cb];
				start = db[cb];
				idx = cb;
			} else {
				int u = usual;
				int vv = (int) Math.floor((bi - lastEnd) / u);
				idx = nbar + vv;
				first = lastEnd + (double) vv * u;
				ln = u;
				start = bt(first);
			}
			double endT = bt(first + ln);
			bar = idx;
			phase = (t - start) / (endT - start);
			len = endT - start;
			lenB = ln;
			since = t - start;
			sinceB = bi - first;
			in = endT - t;
			inB = (first + ln) - bi;
			if (real) {
				regular = aBarLock.d(cb);
				complete = aBarComplete.d(cb);
				strength = aDownbeatStrength.d(cb);
				tension = aBarTension.d(cb) / n.constant("tension_divisor");
				novelty = aNoveltyBars.d(cb);
				low = level(aBarLowDb.d(cb));
			}
		}
		set(v, "song_bar", bar);
		set(v, "song_bar_phase", phase);
		set(v, "song_bar_length", len);
		set(v, "song_bar_length_beats", lenB);
		set(v, "song_bar_since", since);
		set(v, "song_bar_since_beats", sinceB);
		set(v, "song_bar_in", in);
		set(v, "song_bar_in_beats", inB);
		set(v, "song_bar_regular", regular);
		set(v, "song_bar_complete", complete);
		set(v, "song_bar_strength", strength);
		set(v, "song_bar_tension", tension);
		set(v, "song_bar_novelty", novelty);
		set(v, "song_bar_low", low);
		set(v, "song_bar_prob", orAbsent(interp(aDownbeatProb, 50.0, t), MA));
		set(v, "song_bar_known", 2.0);
		// meter
		int sg = cur[17] - 1;
		set(v, "song_meter", sg >= 0 ? segBpb[sg] : CA);
		set(v, "song_meter_usual", usual);
		set(v, "song_meter_next", sg + 1 < segT.length ? segBpb[sg + 1] : CA);
		set(v, "song_meter_in", sg + 1 < segT.length ? segT[sg + 1] - t : TA);
		set(v, "song_meter_known", 2.0);
		// section
		int s = cur[12] - 1;
		boolean has = s >= 0 && t < secEnd[s];
		int nx = cur[12] < sec.size() ? cur[12] : -1;
		Map<String, Object> S = has ? sec.get(s) : null;
		Map<String, Object> Nx = nx >= 0 ? sec.get(nx) : null;
		set(v, "song_section", has ? s : CA);
		set(v, "song_section_repeat", has ? MiniJson.num(S.get("repeat_id")) : CA);
		set(v, "song_section_first", has ? secFirst[s] : CA);
		set(v, "song_section_occurrence", has ? MiniJson.num(S.get("occurrence")) : CA);
		set(v, "song_section_since", has ? t - secT[s] : TA);
		set(v, "song_section_in", Nx != null ? secT[nx] - t : TA);
		set(v, "song_section_length", has ? secEnd[s] - secT[s] : TA);
		set(v, "song_section_in_beats", Nx != null ? secStartBeat[nx] - bi : TA);
		set(v, "song_section_phase", has ? (t - secT[s]) / (secEnd[s] - secT[s]) : MA);
		for (int k = 0; k < 8; k++) {
			set(v, SEC_AX[k], has ? MiniJson.num(MiniJson.obj(S.get("score")).get(AXES[k])) : MA);
		}
		for (int k = 0; k < 8; k++) {
			set(v, SEC_NEXT_AX[k], Nx != null ? MiniJson.num(MiniJson.obj(Nx.get("score")).get(AXES[k])) : MA);
		}
		set(v, "song_section_next_repeat", Nx != null ? MiniJson.num(Nx.get("repeat_id")) : CA);
		set(v, "song_section_next_first", Nx != null ? secFirst[nx] : CA);
		for (int k = 0; k < 6; k++) {
			set(v, secShareName(k, false), has ? secShare[s][k] : MA);
		}
		for (int k = 0; k < 6; k++) {
			set(v, secShareName(k, true), Nx != null ? secShare[nx][k] : MA);
		}
		set(v, "song_section_known", 2.0);
		// harmony
		int c = cur[13] - 1;
		boolean hc = c >= 0 && t < chT1[c];
		int cn = cur[13] < chT0.length ? cur[13] : -1;
		set(v, "song_chord_root", hc ? chRoot[c] : CA);
		set(v, "song_chord_quality", hc ? chQual[c] : CA);
		set(v, "song_chord_fit", jv ? aChordFit.d(j) : MA);
		set(v, "song_chord_since", hc ? t - chT0[c] : TA);
		set(v, "song_chord_in", cn >= 0 ? chT0[cn] - t : TA);
		set(v, "song_chord_next_root", cn >= 0 ? chRoot[cn] : CA);
		set(v, "song_chord_next_quality", cn >= 0 ? chQual[cn] : CA);
		set(v, "song_chord_known", 2.0);
		set(v, "song_key_root", keyRoot);
		set(v, "song_key_quality", keyQual);
		set(v, "song_key_known", 2.0);
		int chroma = n.off("song_chroma");
		for (int k = 0; k < 12; k++) {
			v[chroma + k] = jv ? aChroma.d(k * nb + j) : MA;
		}
		// moments
		int d = cur[14];
		Map<String, Object> L = d > 0 ? drops.get(d - 1) : null;
		Map<String, Object> Nd = d < drops.size() ? drops.get(d) : null;
		set(v, "song_drop_in", Nd != null ? dropT[d] - t : TA);
		set(v, "song_drop_since", L != null ? t - dropT[d - 1] : TA);
		set(v, "song_drop_strength", L != null ? dropStrength(L) : MA);
		set(v, "song_drop_kind", L != null ? dropKind(L) : CA);
		set(v, "song_drop_next_strength", Nd != null ? dropStrength(Nd) : MA);
		set(v, "song_drop_next_kind", Nd != null ? dropKind(Nd) : CA);
		onPhase(v, t, builds, buildT, cur[15], "song_build_on", "song_build_phase", "song_build_in",
				"song_build_since");
		onPhase(v, t, sil, silT, cur[16], "song_silence_on", "song_silence_phase", "song_silence_in",
				"song_silence_since");
		set(v, "song_drop_known", 2.0);
		set(v, "song_build_known", 2.0);
		set(v, "song_silence_known", 2.0);
		// drums
		for (int T = 0; T < 5; T++) {
			double[] h = drumT[T];
			int ci = cur[T];
			int o = n.off(DRUM_U[T][0]);
			boolean nxt = ci < tableCount(T), lst = ci > 0;
			v[n.off(DRUM_U[T][0])] = nxt ? h[ci] - t : TA;
			v[n.off(DRUM_U[T][1])] = nxt ? bi(h[ci]) - bi : TA;
			v[n.off(DRUM_U[T][2])] = lst ? t - h[ci - 1] : TA;
			v[n.off(DRUM_U[T][3])] = lst ? bi - bi(h[ci - 1]) : TA;
			v[n.off(DRUM_U[T][4])] = lst ? drumAct[T][ci - 1] : MA;
			v[n.off(DRUM_U[T][5])] = 2.0;
		}
		// instruments
		for (int si = 0; si < 6; si++) {
			String st = n.stems.get(si);
			String[] nm = STEM_U[si];
			if (!st.equals("drums")) {
				int k = n.noteTables.indexOf(st);
				int ci = cur[5 + k], sd = snd[k];
				double[] on = noteOn[k], off = noteOff[k], str = noteStr[k];
				v[n.off(nm[0])] = ci < tableCount(5 + k) ? on[ci] - t : TA;
				v[n.off(nm[1])] = ci > 0 ? t - on[ci - 1] : TA;
				v[n.off(nm[2])] = ci > 0 ? str[ci - 1] : MA;
				int best = -1, cnt = 0;
				for (int i = sd; i < ci; i++) {
					if (off[i] > t) {
						cnt++;
						if (best < 0 || str[i] > str[best]) {
							best = i;
						}
					}
				}
				v[n.off(nm[3])] = best >= 0 ? notePitch[k][best] : CA;
				v[n.off(nm[4])] = cnt;
			}
			for (int c3 = 0; c3 < 3; c3++) {
				double x = curvesNowReady ? interp(aStemLoud[si][c3], 60.0, t) : Double.NaN;
				v[n.off(nm[5 + c3])] = Double.isNaN(x) ? MA : level(x);
			}
			double sh = shareInterp(si, t);
			v[n.off(nm[8])] = Double.isNaN(sh) ? MA : sh;
			v[n.off(nm[9])] = 2.0;
		}
		for (int c3 = 0; c3 < 3; c3++) {
			double x = curvesNowReady ? interp(aMix[c3], 60.0, t) : Double.NaN;
			v[n.off(MIX_U[c3])] = Double.isNaN(x) ? MA : level(x);
		}
		for (int k = 0; k < 6; k++) {
			double x = curvesNowReady ? interp(aRel[k], 60.0, t) : Double.NaN;
			v[n.off(MIX_U[3 + k])] = Double.isNaN(x) ? MA : x;
		}
		set(v, "song_mix_known", 2.0);
		evalStemBands(t, v);
		int co = n.off("song_cursor"), so = n.off("song_sounding");
		for (int T = 0; T < 18; T++) {
			v[co + T] = cur[T];
		}
		for (int k = 0; k < 5; k++) {
			v[so + k] = snd[k];
		}
		set(v, "song_curves_rate", curvesRate);
		set(v, "song_curves_frames", curvesFrames);
		set(v, "song_spectrum_rate", spectrumRate);
		set(v, "song_spectrum_frames", spectrumFrames);
		set(v, "song_curves200_frames", curves200Frames);
		set(v, "song_spectrum200_frames", spectrum200Frames);
		set(v, "song_curves200_rate", curves200Rate);
		set(v, "song_spectrum200_rate", spectrum200Rate);
		if (bands != null) {
			if (aBands != null && t >= 0 && t <= dur) {
				int fr = aBands.cols();
				double x = t * 60.0;
				for (int b = 0; b < 120; b++) {
					int row = b * fr;
					if (x >= fr - 1) {
						bands[b] = aBands.u8(row + fr - 1) / 255.0;
					} else {
						int k = (int) Math.floor(x);
						double a0 = aBands.u8(row + k) / 255.0, a1 = aBands.u8(row + k + 1) / 255.0;
						bands[b] = a0 + (x - k) * (a1 - a0);
					}
				}
			} else {
				Arrays.fill(bands, 0.0);
			}
		}
	}

	private static final String[] SEC_AX = new String[8], SEC_NEXT_AX = new String[8];
	private static final String[][] DRUM_U = new String[5][];
	private static final String[] MIX_U = {"song_mix_level", "song_mix_level_fast", "song_mix_level_slow",
			"song_mix_energy", "song_mix_weight", "song_mix_density", "song_mix_brightness", "song_mix_pulse",
			"song_mix_voice"};
	private static final String[] STEM_NAMES = {"drums", "bass", "guitar", "piano", "vocals", "other"};
	private static final String[][] STEM_U = new String[6][];
	private static final String[][] SEC_SHARE = new String[2][6];

	static {
		for (int k = 0; k < 8; k++) {
			SEC_AX[k] = "song_section_" + AXES[k];
			SEC_NEXT_AX[k] = "song_section_next_" + AXES[k];
		}
		for (int T = 0; T < 5; T++) {
			String d = "song_" + DRUM_NAMES[T];
			DRUM_U[T] = new String[]{d + "_in", d + "_in_beats", d + "_since", d + "_since_beats", d + "_strength",
					d + "_known"};
		}
		for (int s = 0; s < 6; s++) {
			String p = "song_" + STEM_NAMES[s];
			STEM_U[s] = new String[]{p + "_in", p + "_since", p + "_strength", p + "_pitch", p + "_notes",
					p + "_" + LEVEL_U[0], p + "_" + LEVEL_U[1], p + "_" + LEVEL_U[2], p + "_share", p + "_known"};
			SEC_SHARE[0][s] = "song_section_" + STEM_NAMES[s] + "_share";
			SEC_SHARE[1][s] = "song_section_next_" + STEM_NAMES[s] + "_share";
		}
	}

	private String secShareName(int k, boolean next) {
		return SEC_SHARE[next ? 1 : 0][N.stems.indexOf(STEM_NAMES[k])];
	}

	private void onPhase(double[] v, double t, List<Map<String, Object>> lst, double[] ts, int cursor, String on,
			String phase, String in, String since) {
		int b = cursor - 1;
		double until = b >= 0 ? MiniJson.num(lst.get(b).get("until")) : 0.0;
		boolean isOn = b >= 0 && t < until;
		set(v, on, isOn ? 1.0 : 0.0);
		set(v, phase, isOn ? (t - ts[b]) / (until - ts[b]) : 0.0);
		set(v, in, b + 1 < lst.size() ? ts[b + 1] - t : TA);
		set(v, since, b >= 0 ? t - ts[b] : TA);
	}

	private double dropStrength(Map<String, Object> e) {
		return Math.min(Math.max(MiniJson.g(e, "strength_lu") / N.constant("drop_strength_divisor_lu"), 0.0), 1.0);
	}

	private static double dropKind(Map<String, Object> e) {
		return "drop".equals(e.get("type")) ? 0.0 : 1.0;
	}

	private static double orAbsent(double x, double absent) {
		return Double.isNaN(x) ? absent : x;
	}

	private void set(double[] v, String name, double x) {
		v[N.off(name)] = x;
	}

	// ------------------------------------------------------------------------------- whole-song textures

	/** song_curves: R16F, width 2048, channel c frame k at (k % 2048, c * rows + k / 2048). */
	public static final class CurveTex {
		public final short[] data;
		public final int width = 2048, height, frames, channels, rowsPerChannel;
		public final double rate;

		CurveTex(int channels, int frames, double rate) {
			this.channels = channels;
			this.frames = frames;
			this.rate = rate;
			this.rowsPerChannel = Math.max((frames + 2047) / 2048, 1);
			this.height = channels * rowsPerChannel;
			this.data = new short[width * height];
		}

		void put(int c, double[] vals) {
			for (int k = 0; k < frames; k++) {
				data[(c * rowsPerChannel + k / 2048) * 2048 + k % 2048] = Half.fromDouble(vals[k]);
			}
		}

		public float at(int c, int k) {
			return Half.toFloat(data[(c * rowsPerChannel + k / 2048) * 2048 + k % 2048]);
		}
	}

	/** song_spectrum: R8, width 1920, frame k band b at ((k % 16) * 120 + b, k / 16). */
	public static final class SpecTex {
		public final byte[] data;
		public final int width = 1920, height, frames;
		public final double rate;

		SpecTex(int frames, double rate) {
			this.frames = frames;
			this.rate = rate;
			this.height = Math.max((frames + 15) / 16, 1);
			this.data = new byte[width * height];
		}

		public int at(int k, int b) {
			return data[k * 120 + b] & 0xff;
		}
	}

	private static double[] decimate(double[] r, int cap) {
		int frames = r.length;
		if (frames <= cap) {
			return r;
		}
		int mm = (int) Math.ceil(frames / (double) cap);
		int n = (int) Math.ceil(frames / (double) mm);
		double[] out = new double[n];
		for (int j = 0; j < n; j++) {
			int a = j * mm, b = Math.min((j + 1) * mm, frames);
			double s = 0.0;
			for (int k = a; k < b; k++) {
				s += r[k];
			}
			out[j] = s / (b - a);
		}
		return out;
	}

	static double[] resample50to60(SongPack.Arr src, double[] srcD, int F) {
		int n = srcD != null ? srcD.length : src.length;
		double[] out = new double[F];
		for (int k = 0; k < F; k++) {
			double x = k * 50.0 / 60.0;
			if (x >= n - 1) {
				out[k] = srcD != null ? srcD[n - 1] : src.d(n - 1);
			} else {
				int i = (int) Math.floor(x);
				double a = srcD != null ? srcD[i] : src.d(i), b = srcD != null ? srcD[i + 1] : src.d(i + 1);
				out[k] = a + (x - i) * (b - a);
			}
		}
		return out;
	}

	/** Build song_curves (48 channels, decimated above the cap). Loader thread; one channel of f64 at a time. */
	public synchronized CurveTex buildCurves() throws IOException {
		int cap = (int) N.constant("curves_cap_frames");
		double[] fr = decimationFacts(F, 60.0, cap);
		CurveTex tex = new CurveTex(N.curveRules.size(), (int) fr[1], fr[0]);
		double[] sh = new double[6];
		for (int c = 0; c < tex.channels; c++) {
			double[] full;
			if (c < 33) {
				String key = N.curveRules.get(c);
				SongPack.Arr a = req(key);
				full = a.doubles();
			} else if (c < 39) {
				full = new double[F];
				for (int k = 0; k < F; k++) {
					shareAt(k, sh);
					full[k] = sh[c - 33];
				}
			} else if (c < 45) {
				full = resample50to60(req(N.curveNames.get(c)), null, F);
			} else if (c == 45) {
				full = resample50to60(req("grid_beat_prob"), null, F);
			} else if (c == 46) {
				full = resample50to60(req("grid_downbeat_prob"), null, F);
			} else {
				SongPack.Arr dr = req("act_dr_db"), mx = req("act_mix_db");
				double[] diff = new double[dr.length];
				for (int k = 0; k < diff.length; k++) {
					diff[k] = dr.d(k) - mx.d(k);
				}
				full = resample50to60(null, diff, F);
			}
			tex.put(c, decimate(full, cap));
		}
		for (int c = 0; c < 33; c++) {
			String key = N.curveRules.get(c);
			boolean momentary = key.startsWith("stemloud60_") && key.endsWith("_momentary");   // shares need them
			boolean nowCurve = curvesNowReady && (key.startsWith("stemloud60_") || key.startsWith("loud60_")
					|| key.startsWith("rel_"));
			if (!momentary && !nowCurve) {
				pack.drop(key);
			}
		}
		if (!curvesNowReady) {
			pack.drop("grid_beat_prob");
			pack.drop("grid_downbeat_prob");
		}
		for (String k : new String[]{"act_mix_b", "act_mix_d", "act_dr_b", "act_dr_d", "act_mix_db", "act_dr_db"}) {
			pack.drop(k);
		}
		return tex;
	}

	public CurveTex buildCurves200() throws IOException {
		int cap = (int) N.constant("curves200_cap_frames");
		SongPack.Arr first = req(N.curve200Rules.get(0));
		double[] fr = decimationFacts(first.length, 200.0, cap);
		CurveTex tex = new CurveTex(N.curve200Rules.size(), (int) fr[1], fr[0]);
		for (int c = 0; c < tex.channels; c++) {
			String key = N.curve200Rules.get(c);
			tex.put(c, decimate(req(key).doubles(), cap));
			pack.drop(key);
		}
		return tex;
	}

	public SpecTex buildSpectrum(boolean is200) throws IOException {
		String key = is200 && pack.has("bands200_u8") ? "bands200_u8" : "bands_u8";
		SongPack.Arr a = req(key);
		int frames = a.cols();
		int cap = (int) N.constant(is200 ? "spectrum200_cap_frames" : "spectrum_cap_frames");
		double[] fr = decimationFacts(frames, key.equals("bands200_u8") ? 200.0 : 60.0, cap);
		SpecTex tex = new SpecTex((int) fr[1], fr[0]);
		if (frames <= cap) {
			for (int b = 0; b < 120; b++) {
				int row = b * frames;
				for (int k = 0; k < frames; k++) {
					tex.data[k * 120 + b] = (byte) a.u8(row + k);
				}
			}
		} else {
			int mm = (int) Math.ceil(frames / (double) cap);
			for (int j = 0; j < tex.frames; j++) {
				int lo = j * mm, hi = Math.min((j + 1) * mm, frames);
				for (int b = 0; b < 120; b++) {
					int row = b * frames;
					double s = 0.0;
					for (int k = lo; k < hi; k++) {
						s += a.u8(row + k);
					}
					tex.data[j * 120 + b] = (byte) (int) Math.floor(s / (hi - lo) + 0.5);
				}
			}
		}
		if (key.equals("bands200_u8") || aBands == null) {
			pack.drop(key);
		}
		return tex;
	}
}
