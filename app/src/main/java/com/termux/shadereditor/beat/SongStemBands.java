package com.termux.shadereditor.beat;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Per-instrument bands (names VERSION 2, 2026-12-03): the stem band side file next to the pack
 * (~/.shader/stem_bands_v2/&lt;pack stem&gt;.npz, &lt;s&gt;_bands_d8 int8 (120, F), 60/s, original timeline,
 * u8 0..255 = -60..0 dB after the pack v2 time-delta decode), summarised ONCE per song on the loader
 * thread. A port of comrade's song_inputs.stem_band_summary / gen_vectors.ref_stem_bands (same constants,
 * same order of operations, float64 maths; the per-frame results are kept as float32 to halve the memory --
 * 6e-8 relative, far inside the vectors' 1e-5 bound). Plain Java, no Android imports.
 */
public final class SongStemBands {
	/** Side file stems in the desktop's SB_STEMS order. */
	public static final String[] STEMS = {"drums", "bass", "guitar", "piano", "vocals", "other"};
	static final double RATE = 60.0;
	static final double GATE_BELOW_P98_DB = 35.0, GATE_FLOOR_DB = -55.0, PRESENT_SPAN_DB = 25.0;
	static final int ATTACK_LAG = 3;                       // frames @ 60/s = 50 ms
	static final double PHRASE_ON = 0.25, PHRASE_QUIET_S = 0.4, PHRASE_GAP_S = 0.35, PHRASE_MIN_S = 0.15;
	static final int PHRASE_STRENGTH_FRAMES = 60;           // int(SB_PHRASE_STRENGTH_S 1.0 * rate)
	private static final int NB = 120;
	private static final double[] DB = new double[256], PW = new double[256];

	static {
		for (int u = 0; u < 256; u++) {
			DB[u] = u * 60.0 / 255.0 - 60.0;               // u.astype(f64) * 60 / 255 - 60
			PW[u] = u <= 2 ? 0.0 : Math.pow(10.0, DB[u] / 10.0);   // linear power, the coded floor -> 0
		}
	}

	/** One stem's per-frame curves (F frames, 60/s) and its phrase list. */
	public static final class Stem {
		public final float[] present, attack, height;
		public final float[][] chroma;                  // [12][F], null for drums
		public final double[] phraseStart, phraseStrength;

		Stem(float[] present, float[] attack, float[] height, float[][] chroma, double[] phraseStart,
				double[] phraseStrength) {
			this.present = present;
			this.attack = attack;
			this.height = height;
			this.chroma = chroma;
			this.phraseStart = phraseStart;
			this.phraseStrength = phraseStrength;
		}
	}

	static final String[] SUFFIXES = {"_chroma", "_present", "_attack", "_height", "_phrase_in", "_phrase_since",
			"_phrase_strength", "_phrase_next_strength"};

	/** A names VERSION 2 name (song_inputs group "stemband"): declaring one makes the loader read the side file. */
	public static boolean isName(String name) {
		if (name.equals("song_stembands_known")) {
			return true;
		}
		for (String s : STEMS) {
			String p = "song_" + s;
			if (name.startsWith(p) && name.length() > p.length()) {
				String rest = name.substring(p.length());
				for (String suf : SUFFIXES) {
					if (rest.equals(suf)) {
						return true;
					}
				}
			}
		}
		return false;
	}

	/** The side file of a pack: stem_bands_v2/&lt;pack stem&gt;.npz beside the packs directory. */
	public static File sideFile(File packsDir, String stem) {
		return new File(new File(packsDir.getParentFile(), "stem_bands_v2"), stem + ".npz");
	}

	/** By STEMS index; null = the side file has no such stem. */
	public final Stem[] stems = new Stem[STEMS.length];
	public final int frames;
	public final long bytes;

	private SongStemBands(Stem[] s, int frames, long bytes) {
		System.arraycopy(s, 0, stems, 0, s.length);
		this.frames = frames;
		this.bytes = bytes;
	}

	/** The side file's summary; null when the file is missing or holds no stem (song_stembands_known = 0). */
	public static SongStemBands load(File side) throws IOException {
		if (side == null || !side.isFile()) {
			return null;
		}
		Stem[] out = new Stem[STEMS.length];
		int any = 0, frames = 0;
		long bytes = 0;
		try (SongPack z = SongPack.open(side)) {
			for (int s = 0; s < STEMS.length; s++) {
				String key = STEMS[s] + "_bands_u8";
				if (!z.has(key)) {
					continue;
				}
				SongPack.Arr a = z.arr(key);
				z.drop(key);
				if (a.shape.length != 2 || a.shape[0] != NB || a.shape[1] == 0) {
					continue;
				}
				int F = a.shape[1];
				out[s] = summarise(a.data, F, !STEMS[s].equals("drums"));
				frames = Math.max(frames, F);
				bytes += (long) F * 4L * (3 + (out[s].chroma != null ? 12 : 0)) + out[s].phraseStart.length * 16L;
				any++;
			}
		}
		return any == 0 ? null : new SongStemBands(out, frames, bytes);
	}

	/** u = (120, F) u8 codes, C order (band b frame k at b * F + k). */
	static Stem summarise(byte[] u, int F, boolean pitched) {
		// per-frame total power (sum over bands in band order) and power-weighted band index
		double[] total = new double[F], wsum = new double[F], rise = new double[F];
		double[][] ch = pitched ? new double[12][F] : null;
		for (int b = 0; b < NB; b++) {
			int row = b * F;
			double[] chb = pitched ? ch[(b + 9) % 12] : null;   // band 0 = A0 (27.5 Hz) -> pitch class 9
			for (int k = 0; k < F; k++) {
				double p = PW[u[row + k] & 0xff];
				total[k] += p;
				wsum[k] += p * b;
				if (chb != null) {
					chb[k] += p;
				}
			}
			for (int k = ATTACK_LAG; k < F; k++) {
				double d = DB[u[row + k] & 0xff] - DB[u[row + k - ATTACK_LAG] & 0xff];
				if (d > 0.0) {
					rise[k] += d;
				}
			}
		}
		// presence: clamp((body dB - gate) / 25), gate = p98 - 35 dB (>= -55)
		double[] L = new double[F];
		for (int k = 0; k < F; k++) {
			L[k] = 10.0 * Math.log10(total[k] + 1e-9);
		}
		double gate = Math.max(percentile(L, F, 98.0) - GATE_BELOW_P98_DB, GATE_FLOOR_DB);
		double[] pres = new double[F];
		for (int k = 0; k < F; k++) {
			pres[k] = Math.min(Math.max((L[k] - gate) / PRESENT_SPAN_DB, 0.0), 1.0);
		}
		// attack: mean positive dB rise over 50 ms / the song's p99 of it (frames with presence > 0.05)
		int nAct = 0;
		double[] actRise = new double[F];
		for (int k = 0; k < F; k++) {
			rise[k] /= NB;
			if (pres[k] > 0.05) {
				actRise[nAct++] = rise[k];
			}
		}
		double ref = nAct > 30 ? percentile(actRise, nAct, 99.0) : 1.0;
		ref = Math.max(ref, 1e-3);
		float[] attack = new float[F];
		for (int k = 0; k < F; k++) {
			attack[k] = (float) (Math.min(Math.max(rise[k] / ref, 0.0), 1.0) * Math.min(pres[k] * 4.0, 1.0));
		}
		// height: power-weighted mean band / 119, held at the last value while silent, ~150 ms smoothed
		double[] held = new double[F];
		int first = -1;
		for (int k = 0; k < F; k++) {
			if (pres[k] > 0.05) {
				first = k;
				break;
			}
		}
		if (first >= 0) {
			double last = cen(wsum, total, first);
			for (int k = 0; k < F; k++) {
				if (pres[k] > 0.05) {
					last = cen(wsum, total, k);
				}
				held[k] = last;
			}
		}
		float[] height = toFloat(smooth(held, 9));
		// chroma: 12 pitch classes, ~50 ms smoothed, / the strongest class, x presence
		float[][] chroma = null;
		if (pitched) {
			double[][] E = new double[12][];
			for (int c = 0; c < 12; c++) {
				E[c] = smooth(ch[c], 3);
				ch[c] = null;
			}
			chroma = new float[12][F];
			for (int k = 0; k < F; k++) {
				double mx = E[0][k];
				for (int c = 1; c < 12; c++) {
					mx = Math.max(mx, E[c][k]);
				}
				for (int c = 0; c < 12; c++) {
					chroma[c][k] = mx > 1e-12 ? (float) (E[c][k] / Math.max(mx, 1e-12) * pres[k]) : 0.0f;
				}
			}
		}
		// phrases: presence above 0.25, gaps < 0.35 s closed (not at the edges), runs < 0.15 s dropped, a phrase
		// starts after >= 0.4 s quiet; strength = mean presence over its first 1 s (at most the run)
		boolean[] on = new boolean[F];
		for (int k = 0; k < F; k++) {
			on[k] = pres[k] > PHRASE_ON;
		}
		int k = 0;
		while (k < F) {
			if (!on[k]) {
				int j = k;
				while (j < F && !on[j]) {
					j++;
				}
				if (k > 0 && j < F && (j - k) / RATE < PHRASE_GAP_S) {
					Arrays.fill(on, k, j, true);
				}
				k = j;
			} else {
				k++;
			}
		}
		List<double[]> ph = new ArrayList<>();
		int prevEnd = -1;
		k = 0;
		while (k < F) {
			if (on[k]) {
				int j = k;
				while (j < F && on[j]) {
					j++;
				}
				if ((j - k) / RATE >= PHRASE_MIN_S) {
					if (prevEnd < 0 || (k - prevEnd) / RATE >= PHRASE_QUIET_S) {
						int n = Math.max(1, Math.min(j - k, PHRASE_STRENGTH_FRAMES));
						double s = 0.0;
						for (int q = k; q < k + n; q++) {
							s += pres[q];
						}
						ph.add(new double[]{k / RATE, s / n});
					}
					prevEnd = j;
				}
				k = j;
			} else {
				k++;
			}
		}
		double[] ps = new double[ph.size()], pst = new double[ph.size()];
		for (int i = 0; i < ps.length; i++) {
			ps[i] = ph.get(i)[0];
			pst[i] = ph.get(i)[1];
		}
		return new Stem(toFloat(pres), attack, height, chroma, ps, pst);
	}

	private static double cen(double[] wsum, double[] total, int k) {
		return total[k] > 0.0 ? wsum[k] / total[k] / 119.0 : 0.0;
	}

	/** numpy.percentile(a[:n], q), method 'linear' (numpy's _lerp included). Sorts a copy. */
	static double percentile(double[] a, int n, double q) {
		if (n == 0) {
			return Double.NaN;
		}
		double[] s = Arrays.copyOf(a, n);
		Arrays.sort(s);
		double idx = (q / 100.0) * (n - 1);
		int lo = (int) Math.floor(idx);
		if (lo >= n - 1) {
			return s[n - 1];
		}
		double g = idx - lo, x = s[lo], y = s[lo + 1], d = y - x;
		return g >= 0.5 ? y - d * (1.0 - g) : x + d * g;
	}

	/** Centred moving mean over n frames, edges with a shrinking window (gen_vectors msmooth / _smooth). */
	static double[] smooth(double[] x, int n) {
		if (n <= 1) {
			return x;
		}
		int h = n / 2, F = x.length;
		double[] y = new double[F];
		for (int k = 0; k < F; k++) {
			int lo = Math.max(0, k - h), hi = Math.min(F, k + h + 1);
			double s = 0.0;
			for (int q = lo; q < hi; q++) {
				s += x[q];
			}
			y[k] = s / (hi - lo);
		}
		return y;
	}

	private static float[] toFloat(double[] x) {
		float[] f = new float[x.length];
		for (int i = 0; i < x.length; i++) {
			f[i] = (float) x[i];
		}
		return f;
	}

	/** names-file interp on a float curve at 60/s; NaN = absent (t outside 0..dur). */
	static double interp(float[] a, double t, double dur) {
		int n = a.length;
		if (t < 0 || t > dur || n == 0) {
			return Double.NaN;
		}
		double x = t * RATE;
		if (x >= n - 1) {
			return a[n - 1];
		}
		int k = (int) Math.floor(x);
		double a0 = a[k];
		return a0 + (x - k) * (a[k + 1] - a0);
	}

	private static final String[][] U = new String[STEMS.length][];

	static {
		for (int s = 0; s < U.length; s++) {
			String p = "song_" + STEMS[s];
			U[s] = new String[]{p + "_present", p + "_attack", p + "_height", p + "_phrase_in", p + "_phrase_since",
					p + "_phrase_strength", p + "_phrase_next_strength", p + "_chroma"};
		}
	}

	/**
	 * song_inputs Pack.stemband_now(t): every names v2 value at heard time t into v (flat, names-file order). sb null
	 * = no side file: every name absent and song_stembands_known 0. dur = the pack's duration (interp range).
	 */
	public static void eval(SongStemBands sb, SongNames n, double t, double dur, double[] v) {
		double TA = n.absentT, MA = n.absentM;
		for (int s = 0; s < U.length; s++) {
			String[] nm = U[s];
			Stem d = sb != null ? sb.stems[s] : null;
			SongNames.Uniform chroma = n.byName.get(nm[7]);
			if (d == null) {
				v[n.off(nm[0])] = MA;
				v[n.off(nm[1])] = MA;
				v[n.off(nm[2])] = MA;
				v[n.off(nm[3])] = TA;
				v[n.off(nm[4])] = TA;
				v[n.off(nm[5])] = MA;
				v[n.off(nm[6])] = MA;
				if (chroma != null) {
					Arrays.fill(v, chroma.offset, chroma.offset + chroma.floats(), MA);
				}
				continue;
			}
			v[n.off(nm[0])] = orAbsent(interp(d.present, t, dur), MA);
			v[n.off(nm[1])] = orAbsent(interp(d.attack, t, dur), MA);
			v[n.off(nm[2])] = orAbsent(interp(d.height, t, dur), MA);
			if (chroma != null && d.chroma != null) {
				for (int c = 0; c < 12; c++) {
					v[chroma.offset + c] = orAbsent(interp(d.chroma[c], t, dur), 0.0);
				}
			}
			double[] ps = d.phraseStart;
			int j = SongModel.upper(ps, t);
			v[n.off(nm[3])] = j < ps.length ? ps[j] - t : TA;
			v[n.off(nm[4])] = j > 0 ? t - ps[j - 1] : TA;
			v[n.off(nm[5])] = j > 0 ? d.phraseStrength[j - 1] : MA;
			v[n.off(nm[6])] = j < ps.length ? d.phraseStrength[j] : MA;
		}
		v[n.off("song_stembands_known")] = sb != null ? 2.0 : 0.0;
	}

	private static double orAbsent(double x, double absent) {
		return Double.isNaN(x) ? absent : x;
	}
}
