package com.termux.shadereditor.receiver;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import com.termux.shadereditor.beat.BeatClock;
import com.termux.shadereditor.beat.SongIndex;
import com.termux.shadereditor.beat.SongNames;
import com.termux.shadereditor.beat.SongProbe;
import com.termux.shadereditor.beat.SongRuntime;
import com.termux.shadereditor.opengl.SongSelfCheck;

import java.io.File;

/**
 * Debug intents of the song inputs (SONG_INPUT_SPEC.md package P; logcat tag SongInput +
 * ~/.shader/song_input.log). Senders need WRITE_SECURE_SETTINGS (adb shell, UID 1000 = Termux):
 * <pre>
 *   am broadcast -n com.termux.shadereditor/.receiver.SongDebugReceiver -a com.termux.shadereditor.action.SONG_PROBE
 *       [--es stems "Muse - Hexagons|06 Decay"] [--ez textures true]
 *   ... -a com.termux.shadereditor.action.SONG_DEBUG_CLOCK --es pack "Muse - Hexagons" --es t 31.5 [--ez run true]
 *   ... -a com.termux.shadereditor.action.SONG_DEBUG_CLOCK          (no pack = back to the player's clock)
 *   ... -a com.termux.shadereditor.action.SONG_SELFCHECK --es request FILE --es out PREFIX
 *   ... -a com.termux.shadereditor.action.SONG_CALIBRATE         (20 s of microphone while a cached song plays)
 * </pre>
 * SONG_DEBUG_CLOCK drives every renderer of this process that declares song inputs (the live wallpaper too).
 * SONG_SELFCHECK runs in its own offscreen GL context with its own clock and touches no wallpaper.
 */
public class SongDebugReceiver extends BroadcastReceiver {
	private static final String P = "com.termux.shadereditor.action.";

	@Override
	public void onReceive(Context context, Intent intent) {
		String action = intent.getAction();
		Context app = context.getApplicationContext();
		if ((P + "SONG_PROBE").equals(action)) {
			String stems = intent.getStringExtra("stems");
			boolean textures = intent.getBooleanExtra("textures", false);
			thread("SongProbe", () -> {
				SongNames names = SongRuntime.names(app);
				if (names != null) {
					SongProbe.run(names, BeatClock.PACKS, BeatClock.INDEX,
							stems != null ? stems.split("\\|") : SongProbe.DEFAULT_STEMS, textures, SongRuntime::log);
				}
			});
		} else if ((P + "SONG_DEBUG_CLOCK").equals(action)) {
			String pack = intent.getStringExtra("pack");
			if (pack == null) {
				BeatClock.debugClock(null, 0, false);
				return;
			}
			double t;
			try {
				t = Double.parseDouble(String.valueOf(intent.getStringExtra("t")));
			} catch (NumberFormatException e) {
				t = 0.0;
			}
			boolean run = intent.getBooleanExtra("run", false);
			double at = t;
			thread("SongDebugClock", () -> {
				SongIndex idx = SongRuntime.index();
				SongIndex.Entry e = idx == null ? null : idx.byPack(pack);
				if (e == null) {
					SongRuntime.log("SongInput error debug clock: no pack '" + pack + "' in the song index");
				} else {
					BeatClock.debugClock(e, at, run);
				}
			});
		} else if ((P + "SONG_SELFCHECK").equals(action)) {
			String request = intent.getStringExtra("request");
			String out = intent.getStringExtra("out");
			if (request == null || out == null) {
				SongRuntime.log("SongInput error selfcheck: needs --es request FILE --es out PREFIX");
				return;
			}
			thread("SongSelfCheck", () -> SongSelfCheck.run(app, new File(request), new File(out)));
		} else if ((P + "SONG_CALIBRATE").equals(action)) {
			// records ~20 s from the microphone while a cached song plays (C.2); writes the route's offset
			thread("SongCalibrate", () -> com.termux.shadereditor.beat.SongCalibrator.run(app));
		}
	}

	private static void thread(String name, Runnable r) {
		Thread t = new Thread(() -> {
			try {
				r.run();
			} catch (Throwable e) {
				SongRuntime.log("SongInput error " + name + ": " + e);
			}
		}, name);
		t.setPriority(Thread.MIN_PRIORITY);
		t.start();
	}
}
