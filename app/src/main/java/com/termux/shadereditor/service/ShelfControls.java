package com.termux.shadereditor.service;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * WALLPAPER SHELF controls (v156, text / photo / button + the brain path v157; ShaderEditor SHELF_STATE.md): what the
 * live wallpaper's source declares, one line each, in source order (max {@link #MAX}). Label = text before the colon,
 * '_' shown as a space.
 * <pre>
 *   #define SHELF_CHOICE_&lt;id&gt; &lt;label&gt;: &lt;option&gt; | &lt;option&gt; | ...   -> uniform int   u_ctl_&lt;id&gt;  (0 = first option)
 *   #define SHELF_SLIDER_&lt;id&gt; &lt;label&gt;: &lt;min&gt; &lt;max&gt; &lt;start&gt;          -> uniform float u_ctl_&lt;id&gt;
 *   #define SHELF_TOGGLE_&lt;id&gt; &lt;label&gt;[: on]                           -> uniform int   u_ctl_&lt;id&gt;  (0 / 1; ": on" = starts on)
 *   #define SHELF_TEXT_&lt;id&gt;   &lt;label&gt;[: &lt;hint&gt;]                       a text field (no uniform: brains read it)
 *   #define SHELF_IMAGE_&lt;id&gt;  &lt;label&gt;                                  photo picker -> uniform int u_ctl_&lt;id&gt; (1 = a photo is set)
 *   #define SHELF_BUTTON_&lt;id&gt; &lt;label&gt;                                  -> uniform int   u_ctl_&lt;id&gt;  (presses so far, kept)
 *   #define SHELF_STATUS &lt;file&gt;      text file shown in the shelf (bare name = ~/.shader/feeds/&lt;file&gt;)
 * </pre>
 * The shelf only changes VALUES: they are set as uniforms every frame (no recompile, no switchable code paths -- the
 * PowerVR rule). A value is kept per shader (by shader id) across restarts. Without SHELF_STATUS a FEED shader's
 * &lt;feed&gt;.status (the control notification's file, v116) is shown when it exists.
 * <p>
 * BRAIN PATH (v157): a "#define FEED &lt;name&gt;" shader's current values are also written to
 * ~/.shader/feeds/&lt;name&gt;.ctl (UTF-8 text, replaced atomically on every change and on every source load):
 * <pre>
 *   shelf-ctl 1
 *   seq &lt;ms since 1970 of this write&gt;
 *   shader &lt;id&gt;
 *   &lt;kind&gt;\t&lt;id&gt;\t&lt;value&gt;      one line per control, source order; kind = choice|slider|toggle|text|image|button
 * </pre>
 * value: choice = "&lt;index&gt;\t&lt;option&gt;", slider = float, toggle = 0 / 1, text = the text (tabs / newlines -&gt; spaces),
 * image = absolute path of the photo (ShaderEditor's own copy, JPEG, long side at most 1024 px, EXIF turned upright:
 * ~/.shader/feeds/&lt;name&gt;.&lt;id&gt;.jpg) or "-", button = presses so far. A brain acts on a button's count changing.
 */
public final class ShelfControls {
	public static final int MAX = 16;
	public static final int CHOICE = 0, SLIDER = 1, TOGGLE = 2, TEXT = 3, IMAGE = 4, BUTTON = 5;
	private static final String TAG = "ShelfControls";
	private static final String[] KIND_WORD = {"choice", "slider", "toggle", "text", "image", "button"};
	private static final Pattern PATTERN = Pattern.compile(
			"^#define[ \\t]+SHELF_(CHOICE|SLIDER|TOGGLE|TEXT|IMAGE|BUTTON)_([A-Za-z_0-9]+)[ \\t]+(.+)$",
			Pattern.MULTILINE);
	private static final Pattern PATTERN_STATUS = Pattern.compile(
			"^#define[ \\t]+SHELF_STATUS[ \\t]+([A-Za-z0-9_./~-]+)[ \\t]*$",
			Pattern.MULTILINE);
	private static final Pattern PATTERN_FEED = Pattern.compile(
			"^#define[ \\t]+FEED[ \\t]+([A-Za-z0-9_.-]+)[ \\t]*$",
			Pattern.MULTILINE);
	static final File HOME = new File("/data/data/com.termux/files/home");
	static final File FEED_DIR = new File(HOME, ".shader/feeds");
	private static final String PREFS = "wallpaper_shelf_values";
	private static final ExecutorService WRITER = Executors.newSingleThreadExecutor();

	public static final class Control {
		public final int kind;
		public final String id;
		public final String uniform;
		public final String label;
		public final String[] options;    // CHOICE
		public final float min, max;      // SLIDER
		public final String hint;         // TEXT
		final float start;

		Control(int kind, String id, String label, String[] options, float min, float max, float start, String hint) {
			this.kind = kind;
			this.id = id;
			this.uniform = "u_ctl_" + id;
			this.label = label;
			this.options = options;
			this.min = min;
			this.max = max;
			this.start = start;
			this.hint = hint;
		}

		/** TEXT has no uniform (GLSL has no strings). */
		public boolean hasUniform() {
			return kind != TEXT;
		}
	}

	// written on the main thread, read by the GL thread (whole arrays are swapped, never edited in place)
	private static volatile Control[] controls = new Control[0];
	private static volatile float[] values = new float[0];
	private static volatile String[] texts = new String[0];   // TEXT: the text, IMAGE: the photo's path ("" = none)
	private static volatile File status;
	private static volatile String feed;
	private static volatile long shaderId;

	private ShelfControls() {
	}

	@NonNull
	public static Control[] controls() {
		return controls;
	}

	public static float value(int i) {
		float[] v = values;
		return i < v.length ? v[i] : 0f;
	}

	@NonNull
	public static String text(int i) {
		String[] t = texts;
		return i < t.length && t[i] != null ? t[i] : "";
	}

	public static long shaderId() {
		return shaderId;
	}

	@Nullable
	public static File statusFile() {
		return status;
	}

	/** Where an IMAGE control's photo copy lives (feeds/&lt;feed&gt;.&lt;id&gt;.jpg; shader&lt;n&gt; without a FEED). */
	@NonNull
	public static File imageFile(@NonNull Control c) {
		String base = feed != null ? feed : "shader" + shaderId;
		return new File(FEED_DIR, base + "." + c.id + ".jpg");
	}

	/** The live wallpaper's source (main thread). */
	public static void update(@NonNull Context context, long id, @Nullable String src) {
		List<Control> list = new ArrayList<>();
		File statusFile = null;
		String feedName = null;
		if (src != null) {
			Matcher m = PATTERN.matcher(src);
			while (m.find() && list.size() < MAX) {
				Control c = parse(m.group(1), m.group(2), m.group(3));
				if (c != null) {
					list.add(c);
				}
			}
			Matcher f = PATTERN_FEED.matcher(src);
			if (f.find()) {
				feedName = f.group(1);
			}
			Matcher s = PATTERN_STATUS.matcher(src);
			if (s.find()) {
				statusFile = resolve(s.group(1));
			} else if (feedName != null) {
				statusFile = new File(FEED_DIR, feedName + ".status");
			}
		}
		Control[] cs = list.toArray(new Control[0]);
		float[] vs = new float[cs.length];
		String[] ts = new String[cs.length];
		SharedPreferences p = prefs(context);
		for (int i = 0; i < cs.length; ++i) {
			vs[i] = clampValue(cs[i], p.getFloat(key(id, cs[i]), cs[i].start));
			if (cs[i].kind == TEXT || cs[i].kind == IMAGE) {
				ts[i] = p.getString(key(id, cs[i]) + ".s", "");
				if (cs[i].kind == IMAGE && !ts[i].isEmpty() && !new File(ts[i]).isFile()) {
					ts[i] = "";   // the copy was deleted
				}
				if (cs[i].kind == IMAGE) {
					vs[i] = ts[i].isEmpty() ? 0 : 1;
				}
			}
		}
		shaderId = id;
		feed = feedName;
		controls = cs;
		values = vs;
		texts = ts;
		status = statusFile;
		publish();
	}

	/** A control was changed on the shelf (main thread). */
	public static void set(@NonNull Context context, int i, float v) {
		Control[] cs = controls;
		float[] old = values;
		if (i < 0 || i >= cs.length || old.length != cs.length) {
			return;
		}
		float[] vs = old.clone();
		vs[i] = clampValue(cs[i], v);
		values = vs;
		prefs(context).edit().putFloat(key(shaderId, cs[i]), vs[i]).apply();
		publish();
	}

	/** A BUTTON was pressed: its count goes up by one (main thread). */
	public static void press(@NonNull Context context, int i) {
		Control[] cs = controls;
		if (i < 0 || i >= cs.length || cs[i].kind != BUTTON) {
			return;
		}
		set(context, i, value(i) + 1);
		Log.i(TAG, "button " + cs[i].id + " -> " + Math.round(value(i)));
	}

	/** TEXT: the text, IMAGE: the photo copy's path or "" (main thread). */
	public static void setText(@NonNull Context context, int i, @NonNull String s) {
		Control[] cs = controls;
		String[] old = texts;
		if (i < 0 || i >= cs.length || old.length != cs.length
				|| (cs[i].kind != TEXT && cs[i].kind != IMAGE) || s.equals(old[i])) {
			return;
		}
		String[] ts = old.clone();
		ts[i] = s;
		texts = ts;
		SharedPreferences.Editor e = prefs(context).edit().putString(key(shaderId, cs[i]) + ".s", s);
		if (cs[i].kind == IMAGE) {
			float[] vs = values.clone();
			vs[i] = s.isEmpty() ? 0 : 1;
			values = vs;
			e.putFloat(key(shaderId, cs[i]), vs[i]);
		}
		e.apply();
		publish();
	}

	/** Index of a control by id, -1 if the live wallpaper has none of that name. */
	public static int indexOf(@NonNull String id) {
		Control[] cs = controls;
		for (int i = 0; i < cs.length; ++i) {
			if (cs[i].id.equals(id)) {
				return i;
			}
		}
		return -1;
	}

	/**
	 * THE ONE PLACE the declared controls and their current values are handed to a brain (swap point: when brains move
	 * into ShaderEditor as in-process modules, this call hands them the arrays directly instead of writing the file).
	 * Today the transport is feeds/&lt;feed&gt;.ctl (only a FEED shader has one), off the main thread, tmp + rename.
	 */
	private static void publish() {
		final String name = feed;
		if (name == null) {
			return;
		}
		Control[] cs = controls;
		float[] vs = values;
		String[] ts = texts;
		StringBuilder b = new StringBuilder("shelf-ctl 1\nseq ").append(System.currentTimeMillis())
				.append("\nshader ").append(shaderId).append('\n');
		for (int i = 0; i < cs.length && i < vs.length && i < ts.length; ++i) {
			Control c = cs[i];
			b.append(KIND_WORD[c.kind]).append('\t').append(c.id).append('\t');
			switch (c.kind) {
				case CHOICE: {
					int k = Math.round(vs[i]);
					b.append(k).append('\t').append(c.options[Math.max(0, Math.min(c.options.length - 1, k))]);
					break;
				}
				case SLIDER:
					b.append(vs[i]);
					break;
				case TEXT:
					b.append(oneLine(ts[i]));
					break;
				case IMAGE:
					b.append(ts[i] == null || ts[i].isEmpty() ? "-" : ts[i]);
					break;
				default:
					b.append(Math.round(vs[i]));
					break;
			}
			b.append('\n');
		}
		final byte[] bytes = b.toString().getBytes(StandardCharsets.UTF_8);
		WRITER.execute(() -> {
			File dst = new File(FEED_DIR, name + ".ctl");
			File tmp = new File(FEED_DIR, "." + name + ".ctl.tmp");
			try (FileOutputStream out = new FileOutputStream(tmp)) {
				out.write(bytes);
			} catch (Exception e) {
				Log.w(TAG, "write " + tmp + ": " + e);
				return;
			}
			if (!tmp.renameTo(dst)) {
				Log.w(TAG, "rename -> " + dst + " failed");
			}
		});
	}

	@NonNull
	private static String oneLine(@Nullable String s) {
		return s == null ? "" : s.replace('\t', ' ').replace('\r', ' ').replace('\n', ' ');
	}

	@Nullable
	private static Control parse(String kind, String id, String rest) {
		int cut = rest.indexOf("//");
		if (cut >= 0) {
			rest = rest.substring(0, cut);
		}
		int colon = rest.indexOf(':');
		String label = (colon < 0 ? rest : rest.substring(0, colon)).trim().replace('_', ' ');
		String args = colon < 0 ? "" : rest.substring(colon + 1).trim();
		if (label.isEmpty()) {
			label = id.replace('_', ' ');
		}
		switch (kind) {
			case "CHOICE": {
				List<String> opts = new ArrayList<>();
				for (String o : args.split("\\|")) {
					String t = o.trim().replace('_', ' ');
					if (!t.isEmpty()) {
						opts.add(t);
					}
				}
				if (opts.isEmpty()) {
					return null;
				}
				return new Control(CHOICE, id, label, opts.toArray(new String[0]), 0, opts.size() - 1, 0, null);
			}
			case "SLIDER": {
				String[] n = args.split("[ \\t]+");
				try {
					float lo = n.length > 0 && !n[0].isEmpty() ? Float.parseFloat(n[0]) : 0f;
					float hi = n.length > 1 ? Float.parseFloat(n[1]) : 1f;
					float st = n.length > 2 ? Float.parseFloat(n[2]) : lo;
					if (!(hi > lo)) {
						return null;
					}
					return new Control(SLIDER, id, label, null, lo, hi, Math.max(lo, Math.min(hi, st)), null);
				} catch (NumberFormatException e) {
					return null;
				}
			}
			case "TEXT":
				return new Control(TEXT, id, label, null, 0, 0, 0, args.replace('_', ' '));
			case "IMAGE":
				return new Control(IMAGE, id, label, null, 0, 1, 0, null);
			case "BUTTON":
				return new Control(BUTTON, id, label, null, 0, Integer.MAX_VALUE, 0, null);
			default:
				return new Control(TOGGLE, id, label, null, 0, 1,
						args.equalsIgnoreCase("on") ? 1 : 0, null);
		}
	}

	private static float clampValue(Control c, float v) {
		if (c.kind != SLIDER) {
			v = Math.round(v);
		}
		return Math.max(c.min, Math.min(c.max, v));
	}

	@NonNull
	private static File resolve(String name) {
		if (name.startsWith("/")) {
			return new File(name);
		}
		if (name.startsWith("~/")) {
			return new File(HOME, name.substring(2));
		}
		return new File(FEED_DIR, name);
	}

	private static String key(long id, Control c) {
		return id + "." + c.id;
	}

	private static SharedPreferences prefs(Context context) {
		return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
	}
}
