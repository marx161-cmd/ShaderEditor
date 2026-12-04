package com.termux.shadereditor.beat;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * song_input_names.json (SONG_INPUT_SPEC.md S1): THE source of names, layouts and constants.
 * Nothing in the song layer retypes a name or a constant; it is all read from here.
 * Plain Java (assets on the phone, the shared file in the JVM tests).
 */
public final class SongNames {
	public static final class Uniform {
		public final String name;
		public final String type;
		public final int array;           // 0 = scalar
		public final String cls;          // T M C flag counter value
		public final double absent;       // NaN when the class has none
		public final boolean highp;
		public final int offset;          // first float in the flat value vector

		Uniform(String name, String type, int array, String cls, double absent, boolean highp, int offset) {
			this.name = name;
			this.type = type;
			this.array = array;
			this.cls = cls;
			this.absent = absent;
			this.highp = highp;
			this.offset = offset;
		}

		public int floats() {
			return array == 0 ? 1 : array;
		}
	}

	public static final class Table {
		public final int T;
		public final String name;
		public final int texels;
		public final int itemsPerRow;

		Table(int T, String name, int texels, int itemsPerRow) {
			this.T = T;
			this.name = name;
			this.texels = texels;
			this.itemsPerRow = itemsPerRow;
		}
	}

	public final Map<String, Object> root;
	public final int version;
	public final String namesSha256;
	public final List<Uniform> uniforms;
	public final Map<String, Uniform> byName;
	public final int floats;              // 242 (names v1), 345 (v2)
	public final List<Table> tables;
	public final List<String> textures;
	public final Map<String, Integer> defines;   // file order
	public final Map<String, Object> constants;
	public final Map<String, String> messages;
	public final List<Map<String, Object>> selfcheckLayout;
	public final List<String> keyNames;
	public final Map<String, Integer> keyQuality;
	public final List<String> whyCodes;
	public final List<String> stems;
	public final List<String> noteTables;
	public final List<String> curveRules;
	public final List<String> curveNames;
	public final List<String> curve200Rules;
	public final String helperGlsl;
	public final String helperCurveDefinesGlsl;
	public final String selfcheckBodyGlsl;

	public final double absentT, absentM, absentC;
	public final int tableWidth, tableCapRows;

	public SongNames(String json) {
		this(json, null);
	}

	/**
	 * The names file plus an APPEND-ONLY overlay (the phone's ~/.shader/song_input_names.json, SONG_READ.md): extra
	 * uniforms / textures / defines and extra-or-overridden constants are merged in before anything is parsed, so a
	 * new name on disk needs no build. A name already in the bundled file keeps its type and array size.
	 */
	public SongNames(String json, String overlayJson) {
		root = MiniJson.obj(MiniJson.parse(json));
		if (overlayJson != null && !overlayJson.trim().isEmpty()) {
			mergeOverlay(root, MiniJson.obj(MiniJson.parse(overlayJson)));
		}
		version = (int) MiniJson.num(root.get("version"));
		namesSha256 = (String) root.get("names_sha256");
		constants = MiniJson.obj(root.get("constants"));
		absentT = MiniJson.num(constants.get("absent_T"));
		absentM = MiniJson.num(constants.get("absent_M"));
		absentC = MiniJson.num(constants.get("absent_C"));
		tableWidth = (int) MiniJson.num(constants.get("table_width"));
		tableCapRows = (int) MiniJson.num(constants.get("table_cap_rows"));
		List<Uniform> us = new ArrayList<>();
		Map<String, Uniform> by = new HashMap<>();
		int off = 0;
		for (Object o : MiniJson.arr(root.get("uniforms"))) {
			Map<String, Object> u = MiniJson.obj(o);
			Object ab = u.get("absent");
			Uniform x = new Uniform((String) u.get("name"), (String) u.get("type"),
					(int) MiniJson.num(u.get("array")), (String) u.get("class"),
					ab == null ? Double.NaN : MiniJson.num(ab), Boolean.TRUE.equals(u.get("highp_required")), off);
			off += x.floats();
			us.add(x);
			by.put(x.name, x);
		}
		uniforms = Collections.unmodifiableList(us);
		byName = Collections.unmodifiableMap(by);
		floats = off;
		List<Table> ts = new ArrayList<>();
		for (Object o : MiniJson.arr(root.get("tables"))) {
			Map<String, Object> t = MiniJson.obj(o);
			ts.add(new Table((int) MiniJson.num(t.get("T")), (String) t.get("name"),
					(int) MiniJson.num(t.get("texels")), (int) MiniJson.num(t.get("items_per_row"))));
		}
		tables = Collections.unmodifiableList(ts);
		List<String> tx = new ArrayList<>();
		for (Object o : MiniJson.arr(root.get("textures"))) {
			tx.add((String) MiniJson.obj(o).get("name"));
		}
		textures = Collections.unmodifiableList(tx);
		Map<String, Integer> defs = new LinkedHashMap<>();
		for (Map.Entry<String, Object> e : MiniJson.obj(root.get("defines")).entrySet()) {
			defs.put(e.getKey(), (int) MiniJson.num(e.getValue()));
		}
		defines = Collections.unmodifiableMap(defs);
		Map<String, String> msg = new HashMap<>();
		for (Map.Entry<String, Object> e : MiniJson.obj(MiniJson.obj(root.get("validation")).get("messages"))
				.entrySet()) {
			msg.put(e.getKey(), (String) e.getValue());
		}
		messages = Collections.unmodifiableMap(msg);
		List<Map<String, Object>> lay = new ArrayList<>();
		for (Object o : MiniJson.arr(root.get("selfcheck_layout"))) {
			lay.add(MiniJson.obj(o));
		}
		selfcheckLayout = Collections.unmodifiableList(lay);
		keyNames = strings(root.get("key_names"));
		Map<String, Integer> kq = new HashMap<>();
		Object kqo = root.get("key_quality");
		if (kqo instanceof Map) {
			for (Map.Entry<String, Object> e : MiniJson.obj(kqo).entrySet()) {
				kq.put(e.getKey(), (int) MiniJson.num(e.getValue()));
			}
		} else {
			List<String> l = strings(kqo);
			for (int i = 0; i < l.size(); i++) {
				kq.put(l.get(i), i);
			}
		}
		keyQuality = Collections.unmodifiableMap(kq);
		whyCodes = strings(root.get("why_codes"));
		stems = strings(root.get("stems_order"));
		noteTables = strings(root.get("note_tables_order"));
		List<String> cr = new ArrayList<>(), cn = new ArrayList<>();
		for (Object o : MiniJson.arr(root.get("curves"))) {
			cr.add((String) MiniJson.obj(o).get("rule"));
			cn.add((String) MiniJson.obj(o).get("name"));
		}
		curveRules = Collections.unmodifiableList(cr);
		curveNames = Collections.unmodifiableList(cn);
		List<String> c2 = new ArrayList<>();
		for (Object o : MiniJson.arr(root.get("curves200"))) {
			c2.add((String) MiniJson.obj(o).get("rule"));
		}
		curve200Rules = Collections.unmodifiableList(c2);
		helperGlsl = (String) root.get("helper_glsl");
		helperCurveDefinesGlsl = (String) root.get("helper_curve_defines_glsl");
		selfcheckBodyGlsl = (String) root.get("selfcheck_body_glsl");
	}

	@SuppressWarnings("unchecked")
	private static void mergeOverlay(Map<String, Object> base, Map<String, Object> add) {
		String[][] lists = {{"uniforms", "name"}, {"textures", "name"}};
		for (String[] l : lists) {
			Object ao = add.get(l[0]);
			if (!(ao instanceof List)) {
				continue;
			}
			List<Object> target = base.get(l[0]) instanceof List ? MiniJson.arr(base.get(l[0])) : new ArrayList<>();
			for (Object o : MiniJson.arr(ao)) {
				Map<String, Object> u = MiniJson.obj(o);
				Object nm = u.get(l[1]);
				boolean have = false;
				for (Object x : target) {
					if (nm != null && nm.equals(MiniJson.obj(x).get(l[1]))) {
						have = true;
						break;
					}
				}
				if (!have) {
					target.add(o);
				}
			}
			base.put(l[0], target);
		}
		Object ad = add.get("defines");
		if (ad instanceof Map) {
			Map<String, Object> target = base.get("defines") instanceof Map
					? MiniJson.obj(base.get("defines")) : new LinkedHashMap<>();
			for (Map.Entry<String, Object> e : MiniJson.obj(ad).entrySet()) {
				if (!target.containsKey(e.getKey())) {
					target.put(e.getKey(), e.getValue());
				}
			}
			base.put("defines", target);
		}
		Object ac = add.get("constants");
		if (ac instanceof Map) {
			Map<String, Object> target = base.get("constants") instanceof Map
					? MiniJson.obj(base.get("constants")) : new LinkedHashMap<>();
			target.putAll(MiniJson.obj(ac));
			base.put("constants", target);
		}
	}

	private static List<String> strings(Object o) {
		List<String> out = new ArrayList<>();
		for (Object x : MiniJson.arr(o)) {
			out.add((String) x);
		}
		return Collections.unmodifiableList(out);
	}

	public double constant(String k) {
		return MiniJson.num(constants.get(k));
	}

	public int liveCapacity(String k) {
		return (int) MiniJson.num(MiniJson.obj(constants.get("live_capacity")).get(k));
	}

	public Uniform u(String name) {
		Uniform u = byName.get(name);
		if (u == null) {
			throw new IllegalArgumentException("not in the names file: " + name);
		}
		return u;
	}

	public int off(String name) {
		return u(name).offset;
	}

	/** names_sha256 by the names file's own rule (logged as "SongInput names v1 &lt;16 hex&gt;"). */
	public String computeNamesSha256() {
		StringBuilder b = new StringBuilder();
		for (Uniform u : uniforms) {
			b.append("uniform ").append(u.name).append(' ').append(u.type).append(' ').append(u.array).append('\n');
		}
		for (String t : textures) {
			b.append("texture ").append(t).append('\n');
		}
		for (Map.Entry<String, Integer> e : defines.entrySet()) {
			b.append("define ").append(e.getKey()).append(' ').append(e.getValue()).append('\n');
		}
		return sha256Hex(b.toString().getBytes(StandardCharsets.UTF_8));
	}

	public String logLine() {
		return String.format(Locale.US, "SongInput names v%d %s", version, computeNamesSha256().substring(0, 16));
	}

	public static String sha256Hex(byte[] data) {
		try {
			MessageDigest md = MessageDigest.getInstance("SHA-256");
			byte[] h = md.digest(data);
			StringBuilder s = new StringBuilder();
			for (byte x : h) {
				s.append(String.format(Locale.US, "%02x", x & 0xff));
			}
			return s.toString();
		} catch (Exception e) {
			throw new IllegalStateException(e);
		}
	}
}
