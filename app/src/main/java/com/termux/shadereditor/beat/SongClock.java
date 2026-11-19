package com.termux.shadereditor.beat;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * The song clock (SONG_INPUT_SPEC.md C.1-C.3), plain Java: an immutable snapshot (t0 at wall0, playing,
 * speed) the BeatClock thread refreshes, evaluated ONCE per frame at the frame's presentation instant;
 * the per-output latency table (~/.shader/song_offsets.json); the go-signal lines incl. "pause".
 */
public final class SongClock {
	public static final String GO_ROUTE = "comrade-go";
	public static final double EXTRAPOLATION_CAP_S = 1.0;

	/** What plays, where "now" is: published by the BeatClock thread, read by the GL thread. */
	public static final class Snap {
		public final SongIndex.Entry entry;   // null = no cached song (live mode)
		public final String key;              // song identity for song_jumps (the pack file name)
		public final double t0;               // heard position (offset applied) at wall0, seconds
		public final long wall0;              // System.nanoTime of t0
		public final boolean playing;
		public final double speed;
		public final boolean anchored;
		public final String route;
		public final String source;           // "session <pkg>", "go", "selfcheck"

		public Snap(SongIndex.Entry entry, double t0, long wall0, boolean playing, double speed, boolean anchored,
				String route, String source) {
			this.entry = entry;
			this.key = entry != null ? entry.pack : null;
			this.t0 = t0;
			this.wall0 = wall0;
			this.playing = playing;
			this.speed = speed;
			this.anchored = anchored;
			this.route = route;
			this.source = source;
		}

		/** Heard time at instant x (System.nanoTime): t0 + (x - wall0) * speed while playing, capped at 1 s. */
		public double heardAt(long x) {
			if (!playing) {
				return t0;
			}
			double dt = (x - wall0) / 1e9;
			dt = Math.max(Math.min(dt, EXTRAPOLATION_CAP_S), -EXTRAPOLATION_CAP_S);
			return t0 + dt * speed;
		}
	}

	public static final Snap NONE = new Snap(null, 0.0, 0L, false, 1.0, false, "", "none");

	private SongClock() {
	}

	// ------------------------------------------------------------------ per-output offsets (C.2)

	/** The offsets table: route key -> ms. Missing keys take the legacy beat_offset_ms.txt value (once). */
	public static final class Offsets {
		private final Map<String, Double> ms = new LinkedHashMap<>();
		private double legacyMs;
		private long modified = -1;

		public double seconds(String route) {
			Double v = ms.get(route);
			return (v != null ? v : legacyMs) / 1000.0;
		}

		/** Re-read when the file changed; legacy = beat_offset_ms.txt (initial value of every missing key). */
		public synchronized void refresh(File json, File legacy) {
			long mod = json.exists() ? json.lastModified() : 0L;
			long lmod = legacy.exists() ? legacy.lastModified() : 0L;
			long key = mod * 31 + lmod;
			if (key == modified) {
				return;
			}
			modified = key;
			ms.clear();
			legacyMs = 0.0;
			if (legacy.exists()) {
				try {
					legacyMs = Double.parseDouble(new String(Files.readAllBytes(legacy.toPath()),
							StandardCharsets.UTF_8).trim());
				} catch (Exception ignored) {
					legacyMs = 0.0;
				}
			}
			if (json.exists()) {
				try {
					parse(new String(Files.readAllBytes(json.toPath()), StandardCharsets.UTF_8), ms);
				} catch (Exception ignored) {
					// a broken file = no per-route values (legacy only)
				}
			}
		}

		public synchronized Map<String, Double> snapshot() {
			return new LinkedHashMap<>(ms);
		}

		/** Write one route's value (calibration, P5), keeping the others. */
		public synchronized void put(File json, String route, double valueMs) throws IOException {
			ms.put(route, valueMs);
			StringBuilder b = new StringBuilder("{");
			boolean first = true;
			for (Map.Entry<String, Double> e : ms.entrySet()) {
				if (!first) {
					b.append(", ");
				}
				first = false;
				b.append('"').append(e.getKey().replace("\\", "\\\\").replace("\"", "\\\"")).append("\": ")
						.append(String.format(Locale.US, "%.1f", e.getValue()));
			}
			b.append("}\n");
			File tmp = new File(json.getPath() + ".tmp");
			try (FileOutputStream o = new FileOutputStream(tmp)) {
				o.write(b.toString().getBytes(StandardCharsets.UTF_8));
			}
			if (!tmp.renameTo(json)) {
				throw new IOException("cannot write " + json);
			}
		}
	}

	static void parse(String text, Map<String, Double> out) {
		Object o = MiniJson.parse(text);
		if (!(o instanceof Map)) {
			return;
		}
		for (Map.Entry<String, Object> e : MiniJson.obj(o).entrySet()) {
			if (e.getValue() instanceof Number) {
				out.put(e.getKey(), ((Number) e.getValue()).doubleValue());
			}
		}
	}

	/**
	 * The route key of local playback (C.2): "phone:speaker", "phone:bt:&lt;name&gt;", "phone:wired",
	 * "phone:usb:&lt;name&gt;", "phone:other:&lt;type&gt;". type = AudioDeviceInfo type constant.
	 */
	public static String routeKey(int type, String productName) {
		String name = productName == null ? "" : productName.trim();
		switch (type) {
			case 2:   // TYPE_BUILTIN_SPEAKER
			case 1:   // TYPE_BUILTIN_EARPIECE
			case 24:  // TYPE_BUILTIN_SPEAKER_SAFE
				return "phone:speaker";
			case 7:   // TYPE_BLUETOOTH_SCO
			case 8:   // TYPE_BLUETOOTH_A2DP
			case 26:  // TYPE_BLE_HEADSET
			case 27:  // TYPE_BLE_SPEAKER
			case 30:  // TYPE_BLE_BROADCAST
				return "phone:bt:" + name;
			case 3:   // TYPE_WIRED_HEADSET
			case 4:   // TYPE_WIRED_HEADPHONES
			case 22:  // TYPE_USB_HEADSET
				return type == 22 ? "phone:usb:" + name : "phone:wired";
			case 11:  // TYPE_USB_DEVICE
			case 12:  // TYPE_USB_ACCESSORY
				return "phone:usb:" + name;
			default:
				return "phone:other:" + type;
		}
	}

	// ------------------------------------------------------------------ go signal (comrade)

	/** One parsed go-file line: kind "go" / "pause" / "stop". */
	public static final class GoLine {
		public final String kind;
		public final long ms;          // go: heard_start (phone ms); pause: phone ms of the pause
		public final double value;     // go: duration s; pause: heard position s
		public final String key;

		GoLine(String kind, long ms, double value, String key) {
			this.kind = kind;
			this.ms = ms;
			this.value = value;
			this.key = key;
		}
	}

	/** "go &lt;heard_start_phone_ms&gt; &lt;dur&gt; &lt;key&gt;", "pause &lt;phone_ms&gt; &lt;pos_s&gt; &lt;key&gt;", "stop ...". */
	public static GoLine parseGo(String line) {
		if (line == null) {
			return null;
		}
		String[] f = line.trim().split(" ", 4);
		try {
			if ((f[0].equals("go") || f[0].equals("pause")) && f.length == 4) {
				return new GoLine(f[0], Long.parseLong(f[1]), Double.parseDouble(f[2]), f[3]);
			}
		} catch (NumberFormatException e) {
			return null;
		}
		if (f[0].equals("stop")) {
			return new GoLine("stop", 0L, 0.0, null);
		}
		return null;
	}
}
