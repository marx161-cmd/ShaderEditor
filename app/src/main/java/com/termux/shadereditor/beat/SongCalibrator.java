package com.termux.shadereditor.beat;

import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.AudioTimestamp;
import android.media.MediaRecorder;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Intent SONG_CALIBRATE (SONG_INPUT_SPEC.md C.2, P5): with a cached song playing on the output to measure,
 * record ~20 s from the phone's microphone, measure how much later the room hears the pack's kicks + snares
 * than the song clock says (SongCalibrate), and add that to the current route's offset in
 * ~/.shader/song_offsets.json -- only when both runs are good and agree. One log line per run.
 */
public final class SongCalibrator {
	private static final int RATE = 44100;
	private static final double SECONDS = 20.0;
	private static volatile boolean busy;

	private SongCalibrator() {
	}

	public static void run(Context context) {
		if (busy) {
			SongRuntime.log("SongInput calibrate: already running");
			return;
		}
		busy = true;
		BeatClock clock = BeatClock.acquire(context);
		AudioRecord rec = null;
		try {
			if (context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
					!= PackageManager.PERMISSION_GRANTED) {
				SongRuntime.log("SongInput calibrate: no microphone permission -- nothing written");
				return;
			}
			Thread.sleep(700);                                   // a fresh clock needs a session poll
			SongClock.Snap s0 = clock.songSnap();
			SongLoader loader = SongRuntime.loader(context);
			SongLoader.Loaded l = s0.entry == null || loader == null ? null : loader.ready(s0.entry, 0);
			if (l == null || !s0.playing) {
				SongRuntime.log("SongInput calibrate: no cached song is playing -- nothing written");
				return;
			}
			String route = s0.route;
			int n = (int) (RATE * SECONDS);
			short[] pcm = new short[n];
			int min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
			rec = new AudioRecord(MediaRecorder.AudioSource.UNPROCESSED, RATE, AudioFormat.CHANNEL_IN_MONO,
					AudioFormat.ENCODING_PCM_16BIT, Math.max(min, RATE));
			rec.startRecording();
			int got = 0;
			long firstSampleNs = 0;
			AudioTimestamp ts = new AudioTimestamp();
			while (got < n) {
				int r = rec.read(pcm, got, Math.min(n - got, RATE / 10));
				if (r <= 0) {
					throw new IllegalStateException("microphone read " + r);
				}
				got += r;
				// when sample 0 hit the microphone, on the System.nanoTime base (best estimate so far)
				if (rec.getTimestamp(ts, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS) {
					firstSampleNs = ts.nanoTime - (long) (ts.framePosition * 1e9 / RATE);
				} else if (firstSampleNs == 0) {
					firstSampleNs = System.nanoTime() - (long) (got * 1e9 / RATE);
				}
			}
			SongClock.Snap s1 = clock.songSnap();
			if (s1.entry == null || !s1.key.equals(s0.key) || !s1.playing || !route.equals(s1.route)) {
				SongRuntime.log("SongInput calibrate " + route + ": the song, play state or output changed"
						+ " during the recording -- nothing written");
				return;
			}
			// heard time of the recording's first sample by the CURRENT clock (the end snapshot, extrapolated back)
			double tStart = s1.t0 + (firstSampleNs - s1.wall0) / 1e9 * s1.speed;
			SongModel m = l.model;
			List<double[]> hits = new ArrayList<>();
			for (int T = 0; T < 2; T++) {                    // kick, snare: (t, activation)
				double[] times = m.timeCol(T);
				for (int i = 0; i < times.length; i++) {
					double rel = (times[i] - tStart) / s1.speed;
					if (rel > -1.0 && rel < SECONDS + 1.0) {
						hits.add(new double[]{rel, m.itemField(T, i, 2)});
					}
				}
			}
			double[] t = new double[hits.size()], w = new double[hits.size()];
			for (int i = 0; i < t.length; i++) {
				t[i] = hits.get(i)[0];
				w[i] = hits.get(i)[1];
			}
			SongCalibrate.Result[] runs = new SongCalibrate.Result[2];
			SongCalibrate.Result res = SongCalibrate.measure(pcm, n, RATE, t, w, runs);
			for (SongCalibrate.Result r : runs) {
				SongRuntime.log(String.format(Locale.US, "SongInput calibrate %s lag=%.1f quality=%.1f", route, r.lagMs,
						r.quality));
			}
			if (res == null) {
				SongRuntime.log("SongInput calibrate " + route + ": " + hits.size()
						+ " hits, runs weak or apart -- nothing written");
				return;
			}
			double old = clock.offsetMs(route);
			clock.putOffset(route, old + res.lagMs);
			SongRuntime.log(String.format(Locale.US, "SongInput calibrate %s lag=%.1f quality=%.1f -> offset %.1f ms"
					+ " (was %.1f)", route, res.lagMs, res.quality, old + res.lagMs, old));
		} catch (Throwable e) {
			SongRuntime.log("SongInput error calibrate: " + e);
		} finally {
			if (rec != null) {
				try {
					rec.stop();
				} catch (Exception ignored) {
					// not started
				}
				rec.release();
			}
			BeatClock.release();
			busy = false;
		}
	}
}
