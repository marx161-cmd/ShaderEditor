package com.termux.shadereditor.service;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;
import android.os.Debug;
import android.os.SystemClock;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * v156 WALLPAPER SHELF live row. Read once a second on the shelf's worker thread, ONLY while the shelf is open.
 * The GPU / NPU maths are copied from our patched Termux btop (Gpu::Pixel in
 * ~/local-repo/termux-custom/btop-pixel-gpu-tpu-20261120/build-recipe/pixel-gpu-tpu-zram.patch, documented in
 * docs-consolidated/60-pixel-blazer.md "btop with GPU / TPU / zram"):
 * - GPU % = growth of the busy ms summed over all UID rows of uid_time_in_state / (seconds * 10), clamped 0..100
 *   (UIDs can overlap); own share = the same for UID 1000 (wallpaper, Termux and SystemUI share it).
 * - GPU clock = devfreq cur_freq (Hz) / 1e6; GPU temperature = thermal zone of type "GPU" (thermal_zone20), which reads
 *   -274000 while the GPU is power-gated: the last real value is kept.
 * - NPU % = growth of all tpu_usage columns (microseconds) / (seconds * 10000); shown only when it grew at all.
 * No root: all of these files are world-readable.
 */
final class ShelfStats {
	private static final File GPU_UID = new File("/sys/devices/platform/34f00000.gpu0/uid_time_in_state");
	private static final File GPU_FREQ = new File("/sys/class/devfreq/34f00000.gpu0/cur_freq");
	private static final File THERMAL = new File("/sys/class/thermal");
	private static final File EDGETPU = new File("/sys/class/edgetpu");
	private static final int OWN_UID = 1000;

	private final Context context;
	private File gpuTemp;
	private boolean gpuTempSearched;
	private File tpuUsage;
	private boolean tpuSearched;
	private long lastT;
	private long lastGpuTotal = -1, lastGpuOwn = -1, lastTpu = -1;
	private int lastGpuTempC = Integer.MIN_VALUE;

	ShelfStats(@NonNull Context context) {
		this.context = context.getApplicationContext();
	}

	/** One line pair for the shelf; frame stats = {frames, sum of intervals ns, longest interval ns} since last call. */
	@NonNull
	String read(@Nullable long[] frames) {
		long now = SystemClock.elapsedRealtime();
		double dt = lastT > 0 ? (now - lastT) / 1000.0 : 0;
		lastT = now;

		StringBuilder a = new StringBuilder();
		if (frames != null && frames[0] > 0) {
			double avgMs = frames[1] / 1e6 / frames[0];
			a.append(String.format(Locale.US, "%.0f fps  %.1f ms  worst %.0f ms",
					1000.0 / avgMs, avgMs, frames[2] / 1e6));
		} else {
			a.append("wallpaper not drawing");
		}
		long hz = readLong(GPU_FREQ, -1);
		if (hz > 0) {
			a.append(String.format(Locale.US, "  ·  %d MHz", hz / 1_000_000));
		}

		StringBuilder b = new StringBuilder();
		long[] gpu = readGpu();
		if (gpu != null) {
			if (lastGpuTotal >= 0 && dt > 0.05) {
				long pct = clamp(Math.round((gpu[0] - lastGpuTotal) / (dt * 10.0)));
				long own = clamp(Math.round((gpu[1] - lastGpuOwn) / (dt * 10.0)));
				b.append("GPU ").append(pct).append(" %  (uid 1000 ").append(own).append(" %)");
			} else {
				b.append("GPU …");
			}
			lastGpuTotal = gpu[0];
			lastGpuOwn = gpu[1];
		}
		int gt = gpuTempC();
		if (gt != Integer.MIN_VALUE) {
			b.append("  ").append(gt).append(" °C");
		}
		int bt = batteryTenthsC();
		if (bt != Integer.MIN_VALUE) {
			b.append(String.format(Locale.US, "  ·  batt %.1f °C", bt / 10.0));
		}
		Debug.MemoryInfo mi = new Debug.MemoryInfo();
		Debug.getMemoryInfo(mi);
		b.append(String.format(Locale.US, "  ·  mem %d MB", mi.getTotalPss() / 1024));
		long tpu = readTpu();
		if (tpu >= 0) {
			if (lastTpu >= 0 && dt > 0.05 && tpu > lastTpu) {
				b.append(String.format(Locale.US, "  ·  NPU %.2f %%", (tpu - lastTpu) / (dt * 10_000.0)));
			}
			lastTpu = tpu;
		}
		return a + "\n" + b;
	}

	private static long clamp(long v) {
		return Math.max(0, Math.min(100, v));
	}

	/** {busy ms summed over all UIDs, busy ms of UID 1000}; rows "<uid>: ms ms ..." after a header line. */
	@Nullable
	private static long[] readGpu() {
		String s = readText(GPU_UID, 256 * 1024);
		if (s == null) {
			return null;
		}
		long total = 0, own = 0;
		String[] lines = s.split("\n");
		for (int i = 1; i < lines.length; ++i) {
			String[] f = lines[i].trim().split("\\s+");
			if (f.length < 2 || !f[0].endsWith(":")) {
				continue;
			}
			long uid;
			try {
				uid = Long.parseLong(f[0].substring(0, f[0].length() - 1));
			} catch (NumberFormatException e) {
				continue;
			}
			long sum = 0;
			for (int k = 1; k < f.length; ++k) {
				try {
					sum += Long.parseLong(f[k]);
				} catch (NumberFormatException ignored) {
					// skip
				}
			}
			total += sum;
			if (uid % 100000 == OWN_UID) {
				own += sum;
			}
		}
		return new long[]{total, own};
	}

	/** Microseconds busy summed over every row and column of tpu_usage; -1 = no EdgeTPU. */
	private long readTpu() {
		if (!tpuSearched) {
			tpuSearched = true;
			File[] devs = EDGETPU.listFiles();
			if (devs != null) {
				for (File d : devs) {
					File f = new File(d, "device/tpu_usage");
					if (f.canRead()) {
						tpuUsage = f;
						break;
					}
				}
			}
		}
		if (tpuUsage == null) {
			return -1;
		}
		String s = readText(tpuUsage, 16 * 1024);
		if (s == null) {
			return -1;
		}
		long sum = 0;
		String[] lines = s.split("\n");
		for (int i = 1; i < lines.length; ++i) {
			String[] f = lines[i].trim().split("\\s+");
			for (int k = 1; k < f.length; ++k) {
				try {
					sum += Long.parseLong(f[k]);
				} catch (NumberFormatException ignored) {
					// skip
				}
			}
		}
		return sum;
	}

	private int gpuTempC() {
		if (!gpuTempSearched) {
			gpuTempSearched = true;
			File[] zones = THERMAL.listFiles();
			if (zones != null) {
				for (File z : zones) {
					if (!z.getName().startsWith("thermal_zone")) {
						continue;
					}
					String type = readText(new File(z, "type"), 64);
					if (type != null && type.trim().equals("GPU")) {
						gpuTemp = new File(z, "temp");
						break;
					}
				}
			}
		}
		if (gpuTemp != null) {
			long v = readLong(gpuTemp, -999999);
			if (v > -40000 && v < 150000) {   // -274000 = power-gated: keep the last real value (btop read_temp)
				lastGpuTempC = (int) (v / 1000);
			}
		}
		return lastGpuTempC;
	}

	private int batteryTenthsC() {
		Intent i = context.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
		return i == null ? Integer.MIN_VALUE : i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Integer.MIN_VALUE);
	}

	private static long readLong(File f, long fallback) {
		String s = readText(f, 64);
		if (s == null) {
			return fallback;
		}
		try {
			return Long.parseLong(s.trim());
		} catch (NumberFormatException e) {
			return fallback;
		}
	}

	@Nullable
	static String readText(@NonNull File f, int max) {
		byte[] buf = new byte[max];
		try (FileInputStream in = new FileInputStream(f)) {
			int off = 0;
			while (off < max) {
				int n = in.read(buf, off, max - off);
				if (n < 0) {
					break;
				}
				off += n;
			}
			return new String(buf, 0, off, StandardCharsets.UTF_8);
		} catch (Exception e) {
			return null;
		}
	}
}
