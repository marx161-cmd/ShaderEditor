package com.termux.shadereditor.service;

import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * v157 PROGRAM HOST (powder-spike STATE.md 2026-12-25 ~03:40 plan points 1 + 2; SHELF_STATE.md "Program host"):
 * ShaderEditor itself starts the live wallpaper's companion program (a brain, a simulation core) when that wallpaper
 * is picked and ends it when another one is picked, when ShaderEditor stops being the wallpaper, or when ShaderEditor's
 * process dies. The program stays a SEPARATE process; data travels as before (the FEED .bin / .in.bin files, mmap +
 * seqlock). Declared in the shader source, one line:
 * <pre>
 *   #define HOST_PROGRAM &lt;command line&gt;      run by Termux's sh (HOME / PREFIX / PATH of Termux), "~/" = Termux home
 * </pre>
 * The program may live ANYWHERE ShaderEditor can reach (owner 2026-12-25: programs "need to be accessible from
 * ShaderEditor and run as ShaderEditor sidecar"; "they weren't mandatory inside Termux"; "ShaderEditor is also
 * Termux"): an absolute path (/data/local/tmp/..., /data/data/com.termux/files/home/.shader/programs/...), "~/..." or
 * a name on Termux's PATH. Nothing here depends on where it lives; only the log / pid files are in ~/.shader/programs.
 * Rules: one program at a time (the live wallpaper's); the next wallpaper declaring the SAME command line keeps it
 * running; a program that ends by itself is started again by the feed's stale wake-up (SimFeed, at most every 15 s,
 * instead of the Cybersyn trigger) or by the shelf's restart button. Output: ~/.shader/programs/&lt;key&gt;.log (replaced
 * at every start).
 * <p>
 * THE GUARANTEED END: the program runs under a small /system/bin/sh wrapper ({@link #WRAPPER}) whose stdin is a pipe
 * from this process. The wrapper starts the program in its own session (setsid), then blocks reading stdin. The read
 * returns when ShaderEditor closes the pipe (stop) OR when ShaderEditor's process dies in any way (the kernel closes the
 * pipe, also on SIGKILL / an LMK kill); the wrapper then sends SIGTERM to the program's whole process group, waits up
 * to 2 s, and sends SIGKILL. Second net: a pid file (~/.shader/programs/&lt;key&gt;.pid = wrapper pid + program group);
 * a new start first ends a leftover group whose wrapper is still alive (only if that wrapper is really ours).
 */
public final class ProgramHost {
	private static final String TAG = "ProgramHost";
	static final String MARKER = "shadereditor-program";
	static final File HOME = new File("/data/data/com.termux/files/home");
	static final File PREFIX = new File("/data/data/com.termux/files/usr");
	static final File DIR = new File(HOME, ".shader/programs");
	private static final Pattern PATTERN = Pattern.compile(
			"^#define[ \\t]+HOST_PROGRAM[ \\t]+(.+)$", Pattern.MULTILINE);
	private static final Pattern PATTERN_FEED = Pattern.compile(
			"^#define[ \\t]+FEED[ \\t]+([A-Za-z0-9_]+)", Pattern.MULTILINE);
	private static final long RESTART_EVERY_MS = 15_000L;

	/**
	 * $0 = MARKER, $1 = pid file, $2 = setsid, $3 = shell, $4 = command line. Ends the program's group when stdin ends.
	 */
	@VisibleForTesting
	// v160: the wrapper WAITS FOR THE PROGRAM (before: it waited on the pipe, so a program that ended by itself left the
	// wrapper running, ShaderEditor took it for alive and never started it again: toybox, 2026-12-25). The pipe is
	// watched by a helper subshell: pipe closed (ShaderEditor stopped the program, or died) = end the program group.
	static final String WRAPPER =
			"pidf=$1; exec 3<&0; \"$2\" \"$3\" -c \"$4\" </dev/null 3<&- & c=$!; "
					+ "echo \"$$ $c\" > \"$pidf\"; "
					+ "( while read -r _; do :; done; "
					+ "kill -s TERM -- -$c 2>/dev/null; kill -s TERM $c 2>/dev/null; "
					+ "i=0; while kill -0 -- -$c 2>/dev/null && [ $i -lt 20 ]; do sleep 0.1; i=$((i+1)); done; "
					+ "kill -s KILL -- -$c 2>/dev/null; kill -s KILL $c 2>/dev/null ) <&3 >/dev/null 2>&1 & r=$!; "
					+ "exec 3<&-; "
					+ "trap 'kill -s TERM -- -$c 2>/dev/null; kill -s TERM $c 2>/dev/null' TERM HUP INT; "
					+ "wait $c; wait $c 2>/dev/null; "
					+ "kill $r 2>/dev/null; rm -f \"$pidf\"";

	@Nullable
	private static Handler main;   // made on first use (host unit tests never touch the Android looper)

	// main thread only
	@Nullable
	private static volatile String command;   // what the live wallpaper wants (null = none); read by the GL thread
	@Nullable
	private static String key;
	@Nullable
	private static Process process;
	@Nullable
	private static OutputStream pipe;
	private static long startedMs;

	private ProgramHost() {
	}

	/** The HOST_PROGRAM command line of a shader source, null when it declares none. Comments ("//") are cut. */
	@Nullable
	static String parse(@Nullable String src) {
		if (src == null) {
			return null;
		}
		Matcher m = PATTERN.matcher(src);
		if (!m.find()) {
			return null;
		}
		String c = m.group(1);
		int cut = c.indexOf("//");
		if (cut >= 0) {
			c = c.substring(0, cut);
		}
		c = c.trim();
		return c.isEmpty() ? null : c;
	}

	/** File-name key for the log / pid file: the FEED name, else "shader&lt;id&gt;". */
	@NonNull
	static String keyFor(@Nullable String src, long shaderId) {
		Matcher f = src == null ? null : PATTERN_FEED.matcher(src);
		return f != null && f.find() ? f.group(1) : "shader" + shaderId;
	}

	/** The argument list that starts the wrapper (pure, unit-tested). */
	@NonNull
	static List<String> wrapperArgs(@NonNull String systemSh, @NonNull String setsid, @NonNull String shell,
			@NonNull File pidFile, @NonNull String cmd) {
		List<String> a = new ArrayList<>();
		a.add(systemSh);
		a.add("-c");
		a.add(WRAPPER);
		a.add(MARKER);
		a.add(pidFile.getAbsolutePath());
		a.add(setsid);
		a.add(shell);
		a.add(cmd);
		return a;
	}

	/** The live wallpaper's source was (re)loaded (main thread). src == null = no wallpaper of ours any more. */
	public static void want(long shaderId, @Nullable String src) {
		String cmd = parse(src);
		if (cmd != null && cmd.equals(command) && alive()) {
			return;   // same program (also across wallpapers that share it): keep it
		}
		stop("wallpaper changed");
		command = cmd;
		key = cmd == null ? null : keyFor(src, shaderId);
		if (cmd != null) {
			start();
		}
	}

	/** The shelf's restart button (main thread): the program starts again (when the wallpaper has one). */
	public static void restart() {
		if (command != null) {
			stop("restart");
			start();
		}
	}

	/** SimFeed's stale wake-up (any thread): true when the live wallpaper has a program (no Cybersyn trigger then). */
	public static boolean wake() {
		if (command == null) {
			return false;
		}
		Handler h = main;
		if (h == null) {
			main = h = new Handler(Looper.getMainLooper());
		}
		h.post(() -> {
			if (command != null && !alive() && System.currentTimeMillis() - startedMs >= RESTART_EVERY_MS) {
				Log.i(TAG, "program of " + key + " is not running -> start again");
				start();
			}
		});
		return true;
	}

	private static boolean alive() {
		Process p = process;
		return p != null && p.isAlive();
	}

	private static void start() {
		String cmd = command;
		String k = key;
		if (cmd == null || k == null) {
			return;
		}
		startedMs = System.currentTimeMillis();
		DIR.mkdirs();
		File pidFile = new File(DIR, k + ".pid");
		endLeftover(pidFile);
		String shell = new File(PREFIX, "bin/sh").canExecute() ? new File(PREFIX, "bin/sh").getPath() : "/system/bin/sh";
		ProcessBuilder pb = new ProcessBuilder(wrapperArgs("/system/bin/sh", "/system/bin/setsid", shell, pidFile, cmd));
		Map<String, String> env = pb.environment();
		env.put("HOME", HOME.getPath());
		env.put("PREFIX", PREFIX.getPath());
		env.put("TMPDIR", new File(PREFIX, "tmp").getPath());
		env.put("PATH", PREFIX.getPath() + "/bin:/system/bin:/system/xbin");
		env.put("LANG", "en_US.UTF-8");
		File exec = new File(PREFIX, "lib/libtermux-exec.so");
		if (exec.isFile()) {
			env.put("LD_PRELOAD", exec.getPath());   // Termux's shebang / path fix-ups, as in a Termux shell
		}
		pb.directory(HOME.isDirectory() ? HOME : null);
		pb.redirectErrorStream(true);
		pb.redirectOutput(new File(DIR, k + ".log"));
		try {
			Process p = pb.start();
			process = p;
			pipe = p.getOutputStream();
			Log.i(TAG, "started " + k + ": " + cmd);
		} catch (IOException | RuntimeException e) {
			process = null;
			pipe = null;
			Log.e(TAG, "cannot start " + k + ": " + cmd, e);
		}
	}

	/** Close the pipe: the wrapper ends the program's group; a helper thread reaps it (main thread). */
	private static void stop(@NonNull String why) {
		Process p = process;
		OutputStream o = pipe;
		process = null;
		pipe = null;
		if (p == null) {
			return;
		}
		Log.i(TAG, "stop " + key + " (" + why + ")");
		try {
			if (o != null) {
				o.close();
			}
		} catch (IOException ignored) {
			// already closed
		}
		Thread t = new Thread(() -> {
			try {
				if (!p.waitFor(4, TimeUnit.SECONDS)) {
					Log.w(TAG, "wrapper did not end in 4 s -> kill");
					p.destroyForcibly();
				}
			} catch (InterruptedException ignored) {
				p.destroyForcibly();
			}
		}, "ProgramHostReap");
		t.setDaemon(true);
		t.start();
	}

	/** A previous ShaderEditor's wrapper that is somehow still alive: end its group before starting again. */
	private static void endLeftover(@NonNull File pidFile) {
		int[] ids = readPids(pidFile);
		if (ids == null) {
			return;
		}
		if (!isOurWrapper(ids[0])) {
			pidFile.delete();
			return;
		}
		Log.w(TAG, "leftover program group " + ids[1] + " (wrapper " + ids[0] + ") -> TERM");
		try {
			android.system.Os.kill(-ids[1], android.system.OsConstants.SIGTERM);
			android.system.Os.kill(ids[0], android.system.OsConstants.SIGTERM);
		} catch (Exception e) {
			Log.w(TAG, "could not end the leftover: " + e);
		}
	}

	/** "wrapperPid programPid" from the pid file, null when missing / malformed. */
	@Nullable
	static int[] readPids(@NonNull File f) {
		try {
			String[] s = new String(Files.readAllBytes(f.toPath()), StandardCharsets.US_ASCII).trim().split("\\s+");
			if (s.length != 2) {
				return null;
			}
			int a = Integer.parseInt(s[0]), b = Integer.parseInt(s[1]);
			return a > 1 && b > 1 ? new int[]{a, b} : null;
		} catch (IOException | RuntimeException e) {
			return null;
		}
	}

	private static boolean isOurWrapper(int pid) {
		try {
			byte[] b = Files.readAllBytes(new File("/proc/" + pid + "/cmdline").toPath());
			return new String(b, StandardCharsets.UTF_8).contains(MARKER);
		} catch (IOException | RuntimeException e) {
			return false;
		}
	}
}
