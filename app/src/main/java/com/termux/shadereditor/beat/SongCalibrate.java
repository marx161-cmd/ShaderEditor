package com.termux.shadereditor.beat;

import java.util.Arrays;

/**
 * Latency measurement by microphone (SONG_INPUT_SPEC.md C.2, step P5), plain Java: the microphone's onset
 * envelope (5 ms hops, positive flux of the log energy) is cross-correlated over lags -600..+600 ms with the
 * pack's kick + snare impulse train (activation-weighted, 20 ms Gaussians) laid out at the heard times the
 * song clock claims for the recording. The peak lag = how much LATER the room hears the song than the clock
 * says = the value to ADD to the route's offset. Accepted only if peak / median >= 4 and two runs agree
 * within 10 ms.
 */
public final class SongCalibrate {
	public static final double HOP_S = 0.005, SIGMA_S = 0.020, MAX_LAG_S = 0.600, MIN_QUALITY = 4.0,
			AGREE_MS = 10.0;

	public static final class Result {
		public final double lagMs, quality;

		Result(double lagMs, double quality) {
			this.lagMs = lagMs;
			this.quality = quality;
		}

		public boolean good() {
			return quality >= MIN_QUALITY;
		}
	}

	private SongCalibrate() {
	}

	/** Onset envelope: positive difference of the log energy of consecutive 5 ms hops. */
	public static double[] onsetEnvelope(short[] pcm, int n, int sampleRate) {
		int hop = (int) Math.round(sampleRate * HOP_S);
		int frames = n / hop;
		double[] env = new double[frames];
		double prev = 0;
		for (int k = 0; k < frames; k++) {
			double e = 0;
			for (int i = k * hop; i < (k + 1) * hop; i++) {
				double x = pcm[i] / 32768.0;
				e += x * x;
			}
			double l = Math.log10(e / hop + 1e-9);
			env[k] = k == 0 ? 0.0 : Math.max(l - prev, 0.0);
			prev = l;
		}
		return env;
	}

	/** The expected onsets: hit i at heard time times[i] (seconds from the recording's first sample), weight w[i]. */
	public static double[] impulseTrain(double[] times, double[] weights, int frames, double hopS) {
		double[] tr = new double[frames];
		int reach = (int) Math.ceil(4 * SIGMA_S / hopS);
		for (int i = 0; i < times.length; i++) {
			int c = (int) Math.round(times[i] / hopS);
			for (int k = Math.max(c - reach, 0); k <= Math.min(c + reach, frames - 1); k++) {
				double d = ((k + 0.5) * hopS - times[i]) / SIGMA_S;   // flux k = the rise INTO hop k (its centre)
				tr[k] += weights[i] * Math.exp(-0.5 * d * d);
			}
		}
		return tr;
	}

	/** Cross-correlation peak over -600..+600 ms (5 ms steps, parabolic refinement); quality = peak / median. */
	public static Result correlate(double[] env, double[] train, double hopS) {
		int L = (int) Math.round(MAX_LAG_S / hopS);
		double[] score = new double[2 * L + 1];
		double me = mean(env), mt = mean(train);
		for (int lag = -L; lag <= L; lag++) {
			double s = 0;
			int a = Math.max(0, -lag), b = Math.min(train.length, env.length - lag);
			for (int k = a; k < b; k++) {
				s += (env[k + lag] - me) * (train[k] - mt);
			}
			score[lag + L] = s;
		}
		int best = 0;
		for (int i = 1; i < score.length; i++) {
			if (score[i] > score[best]) {
				best = i;
			}
		}
		double[] abs = new double[score.length];
		for (int i = 0; i < abs.length; i++) {
			abs[i] = Math.abs(score[i]);
		}
		Arrays.sort(abs);
		double median = abs[abs.length / 2];
		double frac = 0;
		if (best > 0 && best < score.length - 1) {
			double y0 = score[best - 1], y1 = score[best], y2 = score[best + 1];
			double den = y0 - 2 * y1 + y2;
			if (den < 0) {
				frac = 0.5 * (y0 - y2) / den;
			}
		}
		double quality = score[best] <= 0 ? 0.0 : median > 0 ? score[best] / median : Double.POSITIVE_INFINITY;
		return new Result((best - L + frac) * hopS * 1000.0, quality);
	}

	private static double mean(double[] a) {
		double s = 0;
		for (double x : a) {
			s += x;
		}
		return a.length == 0 ? 0 : s / a.length;
	}

	/**
	 * One measurement = two runs (the two halves of the recording). times / weights = the kick + snare hits
	 * relative to the recording's first sample at the clock's CURRENT heard times. Returns the mean lag when
	 * both halves are good and agree within 10 ms, else null (nothing is written).
	 */
	public static Result measure(short[] pcm, int n, int sampleRate, double[] times, double[] weights, Result[] runs) {
		int half = n / 2;
		double halfS = half / (double) sampleRate;
		Result[] r = new Result[2];
		for (int h = 0; h < 2; h++) {
			short[] part = Arrays.copyOfRange(pcm, h * half, (h + 1) * half);
			double[] env = onsetEnvelope(part, half, sampleRate);
			double[] t = new double[times.length];
			for (int i = 0; i < t.length; i++) {
				t[i] = times[i] - h * halfS;
			}
			// the real hop: 44.1 kHz * 5 ms = 220.5 -> 220 samples = 4.989 ms
			double hopS = Math.round(sampleRate * HOP_S) / (double) sampleRate;
			r[h] = correlate(env, impulseTrain(t, weights, env.length, hopS), hopS);
		}
		if (runs != null) {
			runs[0] = r[0];
			runs[1] = r[1];
		}
		if (r[0].good() && r[1].good() && Math.abs(r[0].lagMs - r[1].lagMs) <= AGREE_MS) {
			return new Result(0.5 * (r[0].lagMs + r[1].lagMs), Math.min(r[0].quality, r[1].quality));
		}
		return null;
	}
}
