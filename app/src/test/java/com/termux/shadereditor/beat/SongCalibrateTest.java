package com.termux.shadereditor.beat;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import org.junit.Test;

import java.util.Random;

/** SONG_INPUT_SPEC.md P5: a synthetic mic signal delayed 180 ms measures 180 +- 5 ms; noise writes nothing. */
public class SongCalibrateTest {
	private static final int RATE = 44100;

	private static short[] mic(double[] hits, double[] w, double delayS, double noise, long seed) {
		int n = RATE * 20;
		double[] x = new double[n];
		Random r = new Random(seed);
		for (int i = 0; i < n; i++) {
			x[i] = noise * r.nextGaussian();
		}
		for (int h = 0; h < hits.length; h++) {
			int at = (int) Math.round((hits[h] + delayS) * RATE);
			for (int i = 0; i < RATE / 12 && at + i < n; i++) {     // an 80 ms decaying thump / noise burst
				if (at + i >= 0) {
					double env = Math.exp(-i / (RATE * 0.015));
					x[at + i] += w[h] * env * (0.6 * Math.sin(2 * Math.PI * 70 * i / RATE) + 0.4 * r.nextGaussian());
				}
			}
		}
		short[] pcm = new short[n];
		for (int i = 0; i < n; i++) {
			pcm[i] = (short) Math.max(-32768, Math.min(32767, Math.round(x[i] * 12000)));
		}
		return pcm;
	}

	/** An odd-meter-ish pattern (no constant grid): kick/snare times with varying gaps and strengths. */
	private static double[][] pattern() {
		Random r = new Random(7);
		java.util.List<double[]> l = new java.util.ArrayList<>();
		double t = 0.2;
		while (t < 21.0) {
			l.add(new double[]{t, 0.3 + 0.6 * r.nextDouble()});
			t += new double[]{0.21, 0.32, 0.43, 0.65}[r.nextInt(4)];
		}
		double[] times = new double[l.size()], w = new double[l.size()];
		for (int i = 0; i < times.length; i++) {
			times[i] = l.get(i)[0];
			w[i] = l.get(i)[1];
		}
		return new double[][]{times, w};
	}

	@Test
	public void delayed180msIsMeasured() {
		double[][] p = pattern();
		for (double delay : new double[]{0.180, 0.0, -0.045, 0.2475}) {
			SongCalibrate.Result[] runs = new SongCalibrate.Result[2];
			SongCalibrate.Result r = SongCalibrate.measure(mic(p[0], p[1], delay, 0.02, 1), RATE * 20, RATE, p[0], p[1],
					runs);
			assertNotNull("delay " + delay + " runs " + runs[0].lagMs + "/" + runs[0].quality + " " + runs[1].lagMs + "/"
					+ runs[1].quality, r);
			assertEquals(delay * 1000.0, r.lagMs, 5.0);
		}
	}

	@Test
	public void noiseOnlyWritesNothing() {
		double[][] p = pattern();
		for (long seed = 1; seed <= 5; seed++) {
			SongCalibrate.Result[] runs = new SongCalibrate.Result[2];
			assertNull("seed " + seed, SongCalibrate.measure(mic(new double[0], new double[0], 0, 0.3, seed), RATE * 20,
					RATE, p[0], p[1], runs));
		}
	}

	@Test
	public void otherMusicWritesNothing() {
		double[][] p = pattern();
		Random r = new Random(99);
		double[] other = new double[60], w = new double[60];
		double t = 0.1;
		for (int i = 0; i < 60; i++) {
			other[i] = t;
			w[i] = 0.8;
			t += 0.15 + 0.4 * r.nextDouble();
		}
		assertNull(SongCalibrate.measure(mic(other, w, 0, 0.02, 3), RATE * 20, RATE, p[0], p[1], null));
	}
}
