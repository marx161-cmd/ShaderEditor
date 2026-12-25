package com.termux.shadereditor.service;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * v158 HOME-SCREEN WIDGET declarations (SHELF_STATE.md "Widget"): what the live wallpaper puts on ShaderEditor's
 * widget, one line each in the shader source, source order.
 * <pre>
 *   #define WIDGET_READOUT &lt;Label&gt;: &lt;file&gt; [&lt;key&gt;]   a pinned readout (max {@link #MAX_READOUTS}): the file's first
 *                                                    line, or with &lt;key&gt; the rest of its first line starting with &lt;key&gt;;
 *                                                    bare name = ~/.shader/feeds/&lt;file&gt;, "~/..." = Termux home, "/..." absolute
 *   #define WIDGET_CONTROL &lt;id&gt;                    a shelf control (SHELF_CHOICE / TOGGLE / BUTTON with that id) as a widget
 *                                                    button (max {@link #MAX_CONTROLS}): tap = next option / flip / press,
 *                                                    the SAME value as the shelf
 * </pre>
 * Nothing declared = the widget shows only the wallpaper's name. Pure (no Android): unit-tested on the host.
 */
public final class WidgetDecl {
	public static final int MAX_READOUTS = 4;
	public static final int MAX_CONTROLS = 3;
	private static final Pattern READOUT = Pattern.compile(
			"^#define[ \\t]+WIDGET_READOUT[ \\t]+([^:\\n]+):[ \\t]*([A-Za-z0-9_./~-]+)(?:[ \\t]+([A-Za-z0-9_.:-]+))?[ \\t]*(?://.*)?$",
			Pattern.MULTILINE);
	private static final Pattern CONTROL = Pattern.compile(
			"^#define[ \\t]+WIDGET_CONTROL[ \\t]+([A-Za-z][A-Za-z0-9_]*)[ \\t]*(?://.*)?$", Pattern.MULTILINE);

	public static final class Readout {
		public final String label;
		public final File file;
		@Nullable
		public final String key;

		Readout(String label, File file, @Nullable String key) {
			this.label = label;
			this.file = file;
			this.key = key;
		}
	}

	public final List<Readout> readouts = new ArrayList<>();
	public final List<String> controls = new ArrayList<>();

	private WidgetDecl() {
	}

	@NonNull
	public static WidgetDecl parse(@Nullable String src, @NonNull File home, @NonNull File feeds) {
		WidgetDecl d = new WidgetDecl();
		if (src == null) {
			return d;
		}
		Matcher r = READOUT.matcher(src);
		while (r.find() && d.readouts.size() < MAX_READOUTS) {
			String label = r.group(1).trim().replace('_', ' ');
			String f = r.group(2);
			File file = f.startsWith("/") ? new File(f) : f.startsWith("~/") ? new File(home, f.substring(2)) : new File(feeds, f);
			d.readouts.add(new Readout(label, file, r.group(3)));
		}
		Matcher c = CONTROL.matcher(src);
		while (c.find() && d.controls.size() < MAX_CONTROLS) {
			if (!d.controls.contains(c.group(1))) {
				d.controls.add(c.group(1));
			}
		}
		return d;
	}

	/** The readout's text from the file's content: first line, or the rest of the first line starting with key. */
	@NonNull
	public static String pick(@Nullable String content, @Nullable String key) {
		if (content == null) {
			return "–";
		}
		for (String line : content.split("\n", -1)) {
			String l = line.trim();
			if (key == null) {
				if (!l.isEmpty()) {
					return cut(l);
				}
			} else if (l.startsWith(key)) {
				String rest = l.substring(key.length()).trim();
				if (rest.startsWith(":") || rest.startsWith("=")) {
					rest = rest.substring(1).trim();
				}
				return cut(rest);
			}
		}
		return "–";
	}

	private static String cut(String s) {
		return s.length() > 60 ? s.substring(0, 59) + "…" : s;
	}
}
