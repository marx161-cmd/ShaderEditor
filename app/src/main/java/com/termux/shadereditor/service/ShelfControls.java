package com.termux.shadereditor.service;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * v156 WALLPAPER SHELF controls (ShaderEditor SHELF_STATE.md): what the live wallpaper's source declares, one line each,
 * in source order (max {@link #MAX}). Label = text before the colon, '_' shown as a space.
 * <pre>
 *   #define SHELF_CHOICE_&lt;id&gt; &lt;label&gt;: &lt;option&gt; | &lt;option&gt; | ...   -> uniform int   u_ctl_&lt;id&gt;  (0 = first option)
 *   #define SHELF_SLIDER_&lt;id&gt; &lt;label&gt;: &lt;min&gt; &lt;max&gt; &lt;start&gt;          -> uniform float u_ctl_&lt;id&gt;
 *   #define SHELF_TOGGLE_&lt;id&gt; &lt;label&gt;[: on]                           -> uniform int   u_ctl_&lt;id&gt;  (0 / 1; ": on" = starts on)
 *   #define SHELF_STATUS &lt;file&gt;      text file shown in the shelf (bare name = ~/.shader/feeds/&lt;file&gt;)
 * </pre>
 * The shelf only changes VALUES: they are set as uniforms every frame (no recompile, no switchable code paths -- the
 * PowerVR rule). A value is kept per shader (by shader id) across restarts. Without SHELF_STATUS a FEED shader's
 * &lt;feed&gt;.status (the control notification's file, v116) is shown when it exists.
 */
public final class ShelfControls {
	public static final int MAX = 16;
	public static final int CHOICE = 0, SLIDER = 1, TOGGLE = 2;
	private static final Pattern PATTERN = Pattern.compile(
			"^#define[ \\t]+SHELF_(CHOICE|SLIDER|TOGGLE)_([A-Za-z_0-9]+)[ \\t]+(.+)$",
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

	public static final class Control {
		public final int kind;
		public final String id;
		public final String uniform;
		public final String label;
		public final String[] options;    // CHOICE
		public final float min, max;      // SLIDER
		final float start;

		Control(int kind, String id, String label, String[] options, float min, float max, float start) {
			this.kind = kind;
			this.id = id;
			this.uniform = "u_ctl_" + id;
			this.label = label;
			this.options = options;
			this.min = min;
			this.max = max;
			this.start = start;
		}
	}

	// written on the main thread, read by the GL thread (whole arrays are swapped, never edited in place)
	private static volatile Control[] controls = new Control[0];
	private static volatile float[] values = new float[0];
	private static volatile File status;
	private static long shaderId;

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

	@Nullable
	public static File statusFile() {
		return status;
	}

	/** The live wallpaper's source (main thread). */
	public static void update(@NonNull Context context, long id, @Nullable String src) {
		List<Control> list = new ArrayList<>();
		File statusFile = null;
		if (src != null) {
			Matcher m = PATTERN.matcher(src);
			while (m.find() && list.size() < MAX) {
				Control c = parse(m.group(1), m.group(2), m.group(3));
				if (c != null) {
					list.add(c);
				}
			}
			Matcher s = PATTERN_STATUS.matcher(src);
			if (s.find()) {
				statusFile = resolve(s.group(1));
			} else {
				Matcher f = PATTERN_FEED.matcher(src);
				if (f.find()) {
					statusFile = new File(FEED_DIR, f.group(1) + ".status");
				}
			}
		}
		Control[] cs = list.toArray(new Control[0]);
		float[] vs = new float[cs.length];
		SharedPreferences p = prefs(context);
		for (int i = 0; i < cs.length; ++i) {
			vs[i] = clampValue(cs[i], p.getFloat(key(id, cs[i]), cs[i].start));
		}
		shaderId = id;
		controls = cs;
		values = vs;
		status = statusFile;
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
				return new Control(CHOICE, id, label, opts.toArray(new String[0]), 0, opts.size() - 1, 0);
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
					return new Control(SLIDER, id, label, null, lo, hi, Math.max(lo, Math.min(hi, st)));
				} catch (NumberFormatException e) {
					return null;
				}
			}
			default:
				return new Control(TOGGLE, id, label, null, 0, 1,
						args.equalsIgnoreCase("on") ? 1 : 0);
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
