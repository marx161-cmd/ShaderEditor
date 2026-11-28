package com.termux.shadereditor.beat;

import android.content.Context;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Process-wide song-input runtime (SONG_INPUT_SPEC.md P2-P4): the names file (asset, loaded once,
 * logged as "SongInput names v1 &lt;sha16&gt;"), the pack loader, and the log (logcat tag SongInput +
 * ~/.shader/song_input.log, which also carries load errors -- the app logs no compile errors otherwise).
 */
public final class SongRuntime {
	public static final String TAG = "SongInput";
	private static final File LOG = new File("/data/data/com.termux/files/home/.shader/song_input.log");
	private static final long LOG_MAX = 1_000_000L;
	private static SongNames names;
	private static boolean namesFailed;
	/** The names file additionally read from ~/.shader (SONG_READ.md): appended uniforms / constants, no build. */
	public static final File NAMES_OVERLAY = new File(SongRead.HOME, ".shader/song_input_names.json");
	/** The pack stem of the song the last cached frame used (the --list debug dump's default). */
	public static volatile String lastPack;

	private SongRuntime() {
	}

	/** The names file from the APK's assets (null when it cannot be read: song inputs then stay off). */
	@Nullable
	public static synchronized SongNames names(@NonNull Context context) {
		if (names == null && !namesFailed) {
			try (InputStream in = context.getApplicationContext().getAssets().open("song_input_names.json")) {
				java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
				byte[] buf = new byte[1 << 16];
				int n;
				while ((n = in.read(buf)) > 0) {
					bo.write(buf, 0, n);
				}
				byte[] b = bo.toByteArray();
				String overlay = null;
				if (NAMES_OVERLAY.isFile()) {
					try {
						overlay = new String(java.nio.file.Files.readAllBytes(NAMES_OVERLAY.toPath()),
								StandardCharsets.UTF_8);
					} catch (Exception e) {
						log("SongInput error names overlay " + NAMES_OVERLAY + ": " + e);
					}
				}
				names = new SongNames(new String(b, StandardCharsets.UTF_8), overlay);
				String sha = names.computeNamesSha256();
				if (overlay != null) {
					// the sha is computed over the merged list, so it differs from the bundled stored value by design
					log(names.logLine() + " + overlay " + NAMES_OVERLAY + " " + names.uniforms.size() + " uniforms");
				} else {
					log(names.logLine() + (sha.equals(names.namesSha256) ? "" : " MISMATCH " + names.namesSha256));
				}
			} catch (Exception e) {
				namesFailed = true;
				log("SongInput error names file: " + e);
			}
		}
		return names;
	}

	/** Names only if already loaded (no context needed). */
	@Nullable
	public static synchronized SongNames namesIfLoaded() {
		return names;
	}

	@Nullable
	public static SongLoader loader(@NonNull Context context) {
		SongNames n = names(context);
		return n == null ? null : SongLoader.get(n, BeatClock.PACKS, SongRuntime::log);
	}

	private static SongIndex index;

	/** The song index (~/.shader/song_index.json), re-read when the file changed; null when it cannot be read. */
	@Nullable
	public static synchronized SongIndex index() {
		long mod = BeatClock.INDEX.lastModified();
		if (mod != 0L && (index == null || index.modified != mod)) {
			try {
				index = SongIndex.load(BeatClock.INDEX);
			} catch (Exception | OutOfMemoryError e) {
				log("SongInput error index: " + e);
			}
		}
		return index;
	}

	public static synchronized void log(@NonNull String line) {
		Log.i(TAG, line);
		try {
			boolean append = LOG.exists() && LOG.length() < LOG_MAX;
			try (PrintWriter w = new PrintWriter(new OutputStreamWriter(new FileOutputStream(LOG, append),
					StandardCharsets.UTF_8))) {
				w.println(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(new Date()) + " " + line);
			}
		} catch (Exception ignored) {
			// logcat has it
		}
	}
}
