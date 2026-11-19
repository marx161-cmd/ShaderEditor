package com.termux.shadereditor.beat;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The song-input validator (SONG_INPUT_SPEC.md B.2 + CLARIFICATIONS 7/8): unknown song_ / SONG_
 * names, stale helper constants, wrong types/array sizes, missing highp. Same rules and messages as
 * the desktop (names file "validation"); plain Java. Also reports which song_ names a source
 * declares (the opt-in set, B.1).
 */
public final class SongInputSpec {
	// \w and \b as Python's re (Unicode). The JVM needs UNICODE_CHARACTER_CLASS for that; Android's regex engine
	// is always Unicode and REJECTS the flag (IllegalArgumentException), so it is only used where it exists.
	private static final int U = unicodeFlag();

	private static int unicodeFlag() {
		try {
			Pattern.compile("\\w", Pattern.UNICODE_CHARACTER_CLASS);
			return Pattern.UNICODE_CHARACTER_CLASS;
		} catch (IllegalArgumentException e) {
			return 0;
		}
	}
	private static final Pattern SONG_ID = Pattern.compile("\\bsong_\\w+", U);
	private static final Pattern SONG_MACRO = Pattern.compile("\\bSONG_\\w+", U);
	private static final Pattern DEFINE = Pattern.compile("^[ \\t]*#[ \\t]*define[ \\t]+(SONG_\\w+)[ \\t]*(.*?)[ \\t]*$",
			Pattern.MULTILINE | U);
	private static final Pattern DECL = Pattern.compile("\\buniform\\s+(?:(lowp|mediump|highp)\\s+)?(\\w+)\\s+([^;]*);",
			U);
	private static final Pattern PART = Pattern.compile("^\\s*(\\w+)\\s*(?:\\[\\s*(\\d+)\\s*\\])?\\s*$", U);
	private static final Pattern PREC_HIGHP = Pattern.compile("\\bprecision\\s+highp\\s+float\\s*;", U);

	private final SongNames N;
	private final List<String> uniformThenTextures = new ArrayList<>();
	private final List<String> defines;
	private final Set<String> textures;

	public SongInputSpec(SongNames names) {
		this.N = names;
		for (SongNames.Uniform u : names.uniforms) {
			uniformThenTextures.add(u.name);
		}
		uniformThenTextures.addAll(names.textures);
		defines = new ArrayList<>(names.defines.keySet());
		textures = new HashSet<>(names.textures);
	}

	/** Comment strip: block and line comments -> one space each; newlines inside block comments kept. */
	public static String stripComments(String src) {
		StringBuilder out = new StringBuilder(src.length());
		int i = 0, n = src.length();
		while (i < n) {
			if (src.startsWith("/*", i)) {
				int j = src.indexOf("*/", i + 2);
				j = j < 0 ? n : j + 2;
				out.append(' ');
				for (int k = i; k < j; k++) {
					if (src.charAt(k) == '\n') {
						out.append('\n');
					}
				}
				i = j;
			} else if (src.startsWith("//", i)) {
				int j = src.indexOf('\n', i);
				j = j < 0 ? n : j;
				out.append(' ');
				i = j;
			} else {
				out.append(src.charAt(i));
				i++;
			}
		}
		return out.toString();
	}

	/** Every error of B.2, in the names file's order (exact messages). Empty = the source is fine. */
	public List<String> validate(String src) {
		String s = stripComments(src);
		List<String> errs = new ArrayList<>();
		Set<String> seen = new HashSet<>();
		Matcher m = SONG_ID.matcher(s);
		while (m.find()) {
			String nm = m.group();
			if (!seen.add(nm)) {
				continue;
			}
			if (!N.byName.containsKey(nm) && !textures.contains(nm)) {
				errs.add(fmt("unknown", "{name}", nm, "{suggestion}", suggest(nm, uniformThenTextures)));
			}
		}
		m = SONG_MACRO.matcher(s);
		while (m.find()) {
			String nm = m.group();
			if (!seen.add(nm)) {
				continue;
			}
			if (!N.defines.containsKey(nm)) {
				errs.add(fmt("unknown", "{name}", nm, "{suggestion}", suggest(nm, defines)));
			}
		}
		m = DEFINE.matcher(s);
		while (m.find()) {
			String nm = m.group(1), val = m.group(2);
			Integer want = N.defines.get(nm);
			if (want != null) {
				boolean ok;
				try {
					ok = parsePyInt(val) == want;
				} catch (NumberFormatException e) {
					ok = false;
				}
				if (!ok) {
					errs.add(fmt("stale_define", "{name}", nm, "{expected}", String.valueOf(want), "{found}", val));
				}
			}
		}
		m = DECL.matcher(s);
		while (m.find()) {
			String prec = m.group(1), typ = m.group(2), rest = m.group(3);
			for (String part : rest.split(",", -1)) {
				Matcher dm = PART.matcher(part);
				if (!dm.matches() || !dm.group(1).startsWith("song_")) {
					continue;
				}
				String nm = dm.group(1), arr = dm.group(2);
				String found = typ + (arr != null ? "[" + arr + "]" : "");
				if (textures.contains(nm)) {
					if (!found.equals("sampler2D")) {
						errs.add(fmt("type", "{name}", nm, "{expected}", "sampler2D", "{found}", found));
					} else if (!"highp".equals(prec)) {
						errs.add(fmt("precision_sampler", "{name}", nm));
					}
				} else if (N.byName.containsKey(nm)) {
					SongNames.Uniform u = N.byName.get(nm);
					String exp = "float" + (u.array > 0 ? "[" + u.array + "]" : "");
					if (!found.equals(exp)) {
						errs.add(fmt("type", "{name}", nm, "{expected}", exp, "{found}", found));
					} else if (u.highp && !"highp".equals(prec)
							&& !PREC_HIGHP.matcher(s.substring(0, m.start())).find()) {
						errs.add(fmt("precision_float", "{name}", nm));
					}
				}
			}
		}
		return errs;
	}

	/** The song_ uniforms and textures a source declares (comment-stripped), in source order. */
	public Set<String> declared(String src) {
		String s = stripComments(src);
		Set<String> out = new LinkedHashSet<>();
		Matcher m = DECL.matcher(s);
		while (m.find()) {
			for (String part : m.group(3).split(",", -1)) {
				Matcher dm = PART.matcher(part);
				if (dm.matches() && (N.byName.containsKey(dm.group(1)) || textures.contains(dm.group(1)))) {
					out.add(dm.group(1));
				}
			}
		}
		return out;
	}

	/** Python int() on an already-stripped string: optional sign, digits, '_' between digits. */
	private static int parsePyInt(String v) {
		String t = v.trim();
		if (t.isEmpty() || t.startsWith("_") || t.endsWith("_") || t.contains("__")) {
			throw new NumberFormatException(v);
		}
		String body = t.startsWith("+") || t.startsWith("-") ? t.substring(1) : t;
		if (body.isEmpty() || body.startsWith("_")) {
			throw new NumberFormatException(v);
		}
		for (int i = 0; i < body.length(); i++) {
			char c = body.charAt(i);
			if (!(c >= '0' && c <= '9') && c != '_') {
				throw new NumberFormatException(v);
			}
		}
		return Integer.parseInt(t.replace("_", "").replace("+", ""));
	}

	private String fmt(String key, String... kv) {
		String msg = N.messages.get(key);
		for (int i = 0; i < kv.length; i += 2) {
			msg = msg.replace(kv[i], kv[i + 1]);
		}
		return msg;
	}

	static int lev(String a, String b) {
		int[] prev = new int[b.length() + 1];
		for (int j = 0; j <= b.length(); j++) {
			prev[j] = j;
		}
		for (int i = 1; i <= a.length(); i++) {
			int[] cur = new int[b.length() + 1];
			cur[0] = i;
			for (int j = 1; j <= b.length(); j++) {
				cur[j] = Math.min(Math.min(prev[j] + 1, cur[j - 1] + 1),
						prev[j - 1] + (a.charAt(i - 1) != b.charAt(j - 1) ? 1 : 0));
			}
			prev = cur;
		}
		return prev[b.length()];
	}

	static String suggest(String name, List<String> cands) {
		String best = null;
		int bd = Integer.MAX_VALUE;
		for (String c : cands) {
			int d = lev(name, c);
			if (d < bd) {
				best = c;
				bd = d;
			}
		}
		return best;
	}
}
