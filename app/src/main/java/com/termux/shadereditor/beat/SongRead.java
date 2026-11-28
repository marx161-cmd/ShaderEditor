package com.termux.shadereditor.beat;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.Inflater;

/**
 * THE DECLARATIVE RAW READER (analysis/song_read/SONG_READ.md): a shader names what it wants from the song cache in
 * its header and gets a uniform -- no app change for a new value afterwards.
 *
 * <pre>
 *   // READ &lt;name&gt; [float|vec2|vec3|vec4] : &lt;source&gt; [, &lt;clause&gt;]*
 *
 *   source   pack.&lt;array&gt;    an array of the playing song's v2 pack, by its real name
 *            &lt;store&gt;.&lt;array&gt; arrays of a SIDE FILE store (song_read_stores.json): emb.emb, emb.emb_mean, emb.hop
 *            genre "&lt;a&gt; | &lt;b&gt; | Family---*"   the tagger's reading (share of the listed styles / families)
 *   clause   at t | at t+2.5 | at beat | at beat-0.5   sample (default at t; `beat` for per-beat arrays)
 *            mean | min | max | pNN    whole-song statistic, IN THE VALUE THE SHADER SEES (affine first)
 *            hop &lt;s&gt; | rate &lt;hz&gt;        step seconds / steps per second
 *            [i] | [a..b]              one row / a small range of the first axis (vec2..vec4)
 *            dot &lt;file&gt;[#key]          dot with a vector loaded from a named file (an axis in embedding space)
 *            scale &lt;s&gt; | offset &lt;o&gt;      v = v*scale + offset
 *            clamp &lt;lo&gt; &lt;hi&gt;
 *            smooth &lt;s&gt;                one-pole EMA over song time (tau, seconds)
 * </pre>
 *
 * Every declaration also gets {@code <name>_known} (2 = from the cache, 0 = not available): a wrong array name is a
 * teaching line in the log and a 0 in the shader, never a crash. The one thing outside the app is the names file's
 * appended entries and the store registry -- the app reads both from ~/.shader when they exist.
 *
 * Plain Java (no Android imports): the loader thread calls {@link Reader#prepare}, the GL thread only calls
 * {@link Reader#eval}, which reads memory (nothing per frame from disk).
 */
public final class SongRead {
	public static final String REGISTRY = "song_read_stores.json";
	public static final String[] ROOTS = {"~/.shader", "~/.local/share/shader-backdrop"};
	static final String[] DOT_DIRS = {"~/.shader/read", "~/.local/share/shader-backdrop/read"};
	public static final File HOME = new File(new File("/data/data/com.termux/files/home").isDirectory()
			? "/data/data/com.termux/files/home" : System.getProperty("user.home", "/data/data/com.termux/files/home"));

	private SongRead() {
	}

	/** Where teaching lines go (SongRuntime.log in the app, stdout in the JVM tests). */
	public interface Log {
		void line(String s);
	}

	// ------------------------------------------------------------------------------------------------ parsing

	static final Pattern HEAD = Pattern.compile("^\\s*//\\s*READ\\s+(.+?)\\s*$");
	static final Pattern IDENT = Pattern.compile("^[A-Za-z_]\\w*$");
	static final Pattern STAT = Pattern.compile("^p(\\d+(?:\\.\\d+)?)$");
	static final Pattern SOURCE_RANGE = Pattern.compile("^(.*?)\\s*\\[\\s*(\\d+)\\s*(?:\\.\\.\\s*(\\d+)\\s*)?\\]$");
	static final Pattern CLAUSE_RANGE = Pattern.compile("^\\[\\s*(\\d+)\\s*(?:\\.\\.\\s*(\\d+)\\s*)?\\]$");
	static final Pattern AT = Pattern.compile("^(t|beat)(?:\\s*([+-])\\s*(.*))?$");
	static final String[] TYPES = {"float", "vec2", "vec3", "vec4"};
	static final String[] CLAUSE_WORDS = {"at", "mean", "min", "max", "hop", "rate", "dot", "scale", "offset",
			"clamp", "smooth"};

	/** One parsed `// READ` line. kind: PACK / STORE / GENRE. */
	public static final class Decl {
		public static final int PACK = 0, STORE = 1, GENRE = 2;
		public String name;
		public int floats = 1;
		public String type = "float";
		public int kind;
		public String store, array, genre;
		public int first = -1, last = -1;
		public String stat = "at";
		public double pct = 50.0;
		public boolean atBeat;
		public double atOffset;
		public double hop, rate, smooth;
		public double scale = 1.0, offset;
		public boolean hasClamp;
		public double clampLo, clampHi;
		public String dotPath, dotKey;
		public String line = "";

		public String knownName() {
			return name + "_known";
		}

		public String describe() {
			StringBuilder b = new StringBuilder();
			b.append(kind == GENRE ? "genre \"" + genre + "\"" : kind == PACK ? "pack." + array : store + "." + array);
			b.append(' ').append(stat.equals("at") ? (atBeat ? "at beat" : "at t") : stat.equals("pct")
					? String.format(Locale.US, "p%.6g", pct) : stat);
			if (first >= 0) {
				b.append(first == last ? "[" + first + "]" : "[" + first + ".." + last + "]");
			}
			if (dotPath != null) {
				b.append(" dot ").append(new File(dotPath).getName());
			}
			if (smooth > 0) {
				b.append(" smooth ").append(fmt(smooth));
			}
			return b.toString();
		}
	}

	public static final class Parse {
		public final List<Decl> decls = new ArrayList<>();
		public final List<String> errors = new ArrayList<>();
	}

	public static Parse parse(List<String> units) {
		Parse out = new Parse();
		Set<String> seen = new LinkedHashSet<>();
		for (String src : units) {
			for (String line : src.split("\n", -1)) {
				Matcher m = HEAD.matcher(line);
				if (!m.matches()) {
					continue;
				}
				try {
					Decl d = parseLine(m.group(1));
					if (!seen.add(d.name)) {
						out.errors.add("// READ " + d.name + ": declared twice (the first line wins)");
						continue;
					}
					out.decls.add(d);
				} catch (ReadError e) {
					out.errors.add("// READ " + e.getMessage());
				}
			}
		}
		return out;
	}

	public static Parse parse(String source) {
		return parse(Arrays.asList(source.split("\n", -1)));
	}

	static final class ReadError extends Exception {
		ReadError(String m) {
			super(m);
		}
	}

	static Decl parseLine(String body) throws ReadError {
		Decl d = new Decl();
		d.line = body;
		int colon = body.indexOf(':');
		if (colon < 0) {
			throw new ReadError("'" + body + "': needs '<name> [type] : <source>'");
		}
		String head = body.substring(0, colon).trim();
		String rest = body.substring(colon + 1);
		String[] hw = head.isEmpty() ? new String[0] : head.split("\\s+");
		if (hw.length == 0) {
			throw new ReadError("a declaration needs a uniform name");
		}
		d.name = hw[0];
		if (!IDENT.matcher(d.name).matches()) {
			throw new ReadError("'" + d.name + "' is not a GLSL identifier");
		}
		if (d.name.startsWith("song_")) {
			throw new ReadError("'" + d.name + "': names starting with song_ are the built-in family; pick another name");
		}
		if (hw.length > 1) {
			int k = Arrays.asList(TYPES).indexOf(hw[1]);
			if (k < 0) {
				throw new ReadError("'" + d.name + "': type '" + hw[1] + "' is not one of float, vec2, vec3, vec4");
			}
			d.type = hw[1];
			d.floats = k + 1;
			if (hw.length > 2) {
				throw new ReadError("'" + d.name + "': unexpected '" + join(hw, 2) + "' after the type");
			}
		}
		List<String> parts = splitTop(rest, ',');
		String src = parts.get(0).trim();
		if (src.isEmpty()) {
			throw new ReadError("'" + d.name + "': no source");
		}
		parseSource(d, src);
		for (int i = 1; i < parts.size(); i++) {
			parseClause(d, parts.get(i).trim());
		}
		if (d.first >= 0 && d.kind == Decl.GENRE) {
			throw new ReadError("'" + d.name + "': a row range [..] is for pack/store arrays; the genre reading is one value");
		}
		if (d.first >= 0 && d.first > d.last) {
			throw new ReadError("'" + d.name + "': range [" + d.first + ".." + d.last + "] is empty");
		}
		if (d.kind == Decl.STORE && d.dotPath != null) {
			// resolved later (needs the dot file); the path string is kept as written
		}
		return d;
	}

	static void parseSource(Decl d, String src) throws ReadError {
		Matcher m = SOURCE_RANGE.matcher(src);
		if (m.matches()) {
			d.first = Integer.parseInt(m.group(2));
			d.last = m.group(3) != null ? Integer.parseInt(m.group(3)) : d.first;
			src = m.group(1).trim();
		}
		if (src.startsWith("genre")) {
			String list = unquote(src.substring(5).trim());
			if (list.isEmpty()) {
				throw new ReadError("'" + d.name + "': genre needs a list, e.g. genre \"Rock---Death Metal | Rock---*\"");
			}
			d.kind = Decl.GENRE;
			d.genre = list;
			return;
		}
		if (src.startsWith("pack.")) {
			d.kind = Decl.PACK;
			d.array = src.substring(5).trim();
			if (d.array.isEmpty()) {
				throw new ReadError("'" + d.name + "': pack. needs the array name");
			}
			return;
		}
		if (src.startsWith("store.")) {
			src = src.substring(6);
		}
		int dot = src.indexOf('.');
		if (dot <= 0 || dot >= src.length() - 1) {
			throw new ReadError("'" + d.name + "': source '" + src
					+ "' must be pack.<array>, <store>.<array> or genre \"<list>\"");
		}
		d.kind = Decl.STORE;
		d.store = src.substring(0, dot);
		d.array = src.substring(dot + 1);
	}

	static void parseClause(Decl d, String cl) throws ReadError {
		if (cl.isEmpty()) {
			return;
		}
		if (cl.equals("mean") || cl.equals("min") || cl.equals("max")) {
			d.stat = cl;
			return;
		}
		Matcher pm = STAT.matcher(cl);
		if (pm.matches()) {
			double q = num(pm.group(1), "'" + d.name + "' percentile");
			if (q < 0 || q > 100) {
				throw new ReadError("'" + d.name + "': percentile " + fmt(q) + " is not within 0..100");
			}
			d.stat = "pct";
			d.pct = q;
			return;
		}
		String[] w = cl.split("\\s+");
		String k = w[0];
		if (k.equals("at")) {
			String what = join(w, 1).replace(" ", "");
			if (what.isEmpty()) {
				what = "t";
			}
			Matcher am = AT.matcher(what);
			if (!am.matches()) {
				throw new ReadError("'" + d.name + "': at '" + join(w, 1)
						+ "' -- write 'at t', 'at t+2.5', 'at beat', 'at beat-0.5'");
			}
			d.atBeat = am.group(1).equals("beat");
			if (am.group(2) != null) {
				double off = num(am.group(3), "'" + d.name + "' at");
				d.atOffset = am.group(2).equals("+") ? off : -off;
			}
			return;
		}
		if (k.equals("hop") || k.equals("rate")) {
			if (w.length != 2) {
				throw new ReadError("'" + d.name + "': " + k + " needs one number");
			}
			double v = num(w[1], "'" + d.name + "' " + k);
			if (v <= 0) {
				throw new ReadError("'" + d.name + "': " + k + " must be > 0");
			}
			if (k.equals("hop")) {
				d.hop = v;
			} else {
				d.rate = v;
			}
			return;
		}
		if (k.equals("dot")) {
			if (w.length != 2) {
				throw new ReadError("'" + d.name + "': dot needs one file (dot <file>[#key])");
			}
			String spec = w[1];
			int hash = spec.indexOf('#');
			d.dotPath = hash >= 0 ? spec.substring(0, hash) : spec;
			d.dotKey = hash >= 0 ? spec.substring(hash + 1) : null;
			return;
		}
		if (k.equals("scale") || k.equals("offset") || k.equals("smooth")) {
			if (w.length != 2) {
				throw new ReadError("'" + d.name + "': " + k + " needs one number");
			}
			double v = num(w[1], "'" + d.name + "' " + k);
			if (k.equals("scale")) {
				d.scale = v;
			} else if (k.equals("offset")) {
				d.offset = v;
			} else {
				if (v < 0) {
					throw new ReadError("'" + d.name + "': smooth must be >= 0");
				}
				d.smooth = v;
			}
			return;
		}
		if (k.equals("clamp")) {
			if (w.length != 3) {
				throw new ReadError("'" + d.name + "': clamp needs two numbers (clamp lo hi)");
			}
			double lo = num(w[1], "'" + d.name + "' clamp"), hi = num(w[2], "'" + d.name + "' clamp");
			if (hi < lo) {
				throw new ReadError("'" + d.name + "': clamp " + fmt(lo) + " " + fmt(hi) + " has hi < lo");
			}
			d.hasClamp = true;
			d.clampLo = lo;
			d.clampHi = hi;
			return;
		}
		Matcher rm = CLAUSE_RANGE.matcher(cl);
		if (rm.matches()) {
			d.first = Integer.parseInt(rm.group(1));
			d.last = rm.group(2) != null ? Integer.parseInt(rm.group(2)) : d.first;
			return;
		}
		String hint = SongInputSpec.suggest(k, Arrays.asList(CLAUSE_WORDS));
		throw new ReadError("'" + d.name + "': unknown clause '" + cl + "'. Clauses: at | mean min max pNN | hop rate | "
				+ "[i] [a..b] | dot | scale offset clamp smooth" + (hint != null ? " (did you mean '" + hint + "'?)" : ""));
	}

	static String join(String[] a, int from) {
		StringBuilder b = new StringBuilder();
		for (int i = from; i < a.length; i++) {
			if (b.length() > 0) {
				b.append(' ');
			}
			b.append(a[i]);
		}
		return b.toString();
	}

	/** Split on `sep` outside double quotes. */
	static List<String> splitTop(String text, char sep) {
		List<String> out = new ArrayList<>();
		StringBuilder cur = new StringBuilder();
		boolean q = false;
		for (int i = 0; i < text.length(); i++) {
			char c = text.charAt(i);
			if (c == '"') {
				q = !q;
				cur.append(c);
			} else if (c == sep && !q) {
				out.add(cur.toString());
				cur.setLength(0);
			} else {
				cur.append(c);
			}
		}
		out.add(cur.toString());
		return out;
	}

	static String unquote(String s) {
		s = s.trim();
		if (s.length() >= 2 && s.charAt(0) == '"' && s.charAt(s.length() - 1) == '"') {
			return s.substring(1, s.length() - 1);
		}
		return s;
	}

	static double num(String tok, String what) throws ReadError {
		try {
			return Double.parseDouble(tok.trim());
		} catch (NumberFormatException e) {
			throw new ReadError(what + ": '" + tok + "' is not a number");
		}
	}

	static String fmt(double v) {
		return String.format(Locale.US, "%.6g", v);
	}

	// ------------------------------------------------------------------------------------------------ stores

	/** name -> directory list + file pattern + format; added to ~/.shader/song_read_stores.json, no rebuild. */
	public static final class Store {
		public final String name;
		public final List<File> dirs = new ArrayList<>();
		public final String pattern;
		public final String format;

		Store(String name, String pattern, String format) {
			this.name = name;
			this.pattern = pattern.replace("{stem}", "<stem>");
			this.format = format;
		}

		String rel(String stem) {
			return pattern.replace("<stem>", stem);
		}

		File path(String stem) {
			for (File d : dirs) {
				File f = new File(d, rel(stem));
				if (f.isFile()) {
					return f;
				}
			}
			return null;
		}

		String tried(String stem) {
			StringBuilder b = new StringBuilder();
			for (File d : dirs) {
				if (b.length() > 0) {
					b.append(", ");
				}
				b.append(new File(d, rel(stem)));
			}
			return b.toString();
		}
	}

	public static final class Stores {
		public final Map<String, Store> byName = new LinkedHashMap<>();
		public final File registryFile;

		Stores(File registryFile) {
			this.registryFile = registryFile;
		}

		public Store get(String name) throws ReadError {
			Store s = byName.get(name);
			if (s == null) {
				throw new ReadError("store '" + name + "' is not registered in " + REGISTRY
						+ " (registered: " + String.join(", ", byName.keySet()) + ")");
			}
			return s;
		}
	}

	private static Stores storesCache;

	/** The store registry (first existing ~/.shader / ~/.local/share/shader-backdrop file), else the defaults. */
	public static synchronized Stores stores() {
		if (storesCache != null) {
			return storesCache;
		}
		for (String r : ROOTS) {
			File f = new File(expand(r), REGISTRY);
			if (f.isFile()) {
				try {
					Stores s = parseStores(f, new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
					storesCache = s;
					return s;
				} catch (Exception e) {
					// fall through to the defaults
				}
			}
		}
		Stores s = new Stores(null);
		try {
			s.byName.put("emb", mk("emb", new String[]{"~/.shader/emb_v1", "~/.local/share/shader-backdrop/emb_v1"},
					"<stem>.emb", "emb1"));
			s.byName.put("genre", mk("genre", new String[]{"~/.shader/genre_v1",
					"~/.local/share/shader-backdrop/genre_v1"}, "<stem>.gnr", "gnr1"));
		} catch (ReadError impossible) {
			throw new IllegalStateException(impossible);
		}
		storesCache = s;
		return s;
	}

	static Store mk(String name, String[] dirs, String pattern, String format) throws ReadError {
		Store s = new Store(name, pattern, format);
		for (String d : dirs) {
			s.dirs.add(expand(d));
		}
		return s;
	}

	static Stores parseStores(File f, String json) throws ReadError {
		Stores s = new Stores(f);
		Map<String, Object> root = MiniJson.obj(MiniJson.parse(json));
		for (Map.Entry<String, Object> e : MiniJson.obj(root.get("stores")).entrySet()) {
			Map<String, Object> v = MiniJson.obj(e.getValue());
			Object dirs = v.get("dirs");
			if (!(dirs instanceof List)) {
				throw new ReadError(f + ": store '" + e.getKey() + "' has no dirs list");
			}
			List<Object> dl = MiniJson.arr(dirs);
			String[] ds = new String[dl.size()];
			for (int i = 0; i < ds.length; i++) {
				ds[i] = String.valueOf(dl.get(i));
			}
			Object pat = v.get("pattern");
			Object fmt = v.get("format");
			s.byName.put(e.getKey(), mk(e.getKey(), ds, pat == null ? "{stem}.bin" : String.valueOf(pat),
					fmt == null ? "bin" : String.valueOf(fmt)));
		}
		return s;
	}

	public static File expand(String path) {
		if (path.startsWith("~/")) {
			return new File(HOME, path.substring(2));
		}
		if (path.equals("~")) {
			return HOME;
		}
		return new File(path);
	}

	static File findDot(Decl d) throws ReadError {
		if (d.dotPath == null) {
			return null;
		}
		File direct = expand(d.dotPath);
		if (direct.isAbsolute() && direct.isFile()) {
			return direct;
		}
		List<File> cands = new ArrayList<>();
		if (!direct.isAbsolute()) {
			for (String r : DOT_DIRS) {
				cands.add(new File(expand(r), d.dotPath));
			}
			cands.add(new File(System.getProperty("user.dir", "."), d.dotPath));
		} else {
			cands.add(direct);
		}
		for (File c : cands) {
			if (c.isFile()) {
				return c;
			}
		}
		StringBuilder b = new StringBuilder();
		for (File c : cands) {
			if (b.length() > 0) {
				b.append(", ");
			}
			b.append(c);
		}
		throw new ReadError("dot file '" + d.dotPath + "' not found (looked in: " + b + ")");
	}

	/** The dot vector: .npz (key = #key or the first non-pos array), .f32/.bin (little-endian), .f16. */
	static double[] loadDot(Decl d) throws ReadError, IOException {
		File f = findDot(d);
		if (f == null) {
			return null;
		}
		double[] v;
		if (f.getName().endsWith(".npz")) {
			try (SongPack p = SongPack.open(f)) {
				String key = d.dotKey;
				if (key == null) {
					for (String n : p.arrayNames()) {
						if (!n.equals("pos")) {
							key = n;
							break;
						}
					}
				}
				SongPack.Arr a = key == null ? null : p.arr(key);
				if (a == null) {
					throw new ReadError(f + ": no array '" + key + "' (has: " + String.join(", ", p.arrayNames()) + ")");
				}
				v = a.doubles();
			}
		} else if (f.getName().endsWith(".f16")) {
			byte[] b = Files.readAllBytes(f.toPath());
			v = new double[b.length / 2];
			for (int i = 0; i < v.length; i++) {
				v[i] = Half.toFloat((short) ((b[2 * i] & 0xff) | ((b[2 * i + 1] & 0xff) << 8)));
			}
		} else {
			byte[] b = Files.readAllBytes(f.toPath());
			v = new double[b.length / 4];
			for (int i = 0; i < v.length; i++) {
				int o = 4 * i;
				v[i] = Float.intBitsToFloat((b[o] & 0xff) | ((b[o + 1] & 0xff) << 8) | ((b[o + 2] & 0xff) << 16)
						| ((b[o + 3] & 0xff) << 24));
			}
		}
		if (v.length == 0) {
			throw new ReadError(f + ": empty");
		}
		return v;
	}

	// ------------------------------------------------------------------------------------------------ side files

	static final class Emb {
		double hop, patch, offset;
		int n, dim;
		double[] data;          // rows = dim, steps = n (row-major)
		double[] mean;
	}

	static Emb parseEmb(File f) throws IOException, ReadError {
		byte[] b = Files.readAllBytes(f.toPath());
		if (b.length < 32 || b[0] != 'E' || b[1] != 'M' || b[2] != 'B' || b[3] != '1') {
			throw new ReadError(f + ": not an embedding side file (no EMB1 header)");
		}
		int ver = le16(b, 4), dtype = le16(b, 6);
		long n = le32u(b, 8), dim = le32u(b, 12);
		Emb e = new Emb();
		e.hop = lef32(b, 16);
		e.patch = lef32(b, 20);
		e.offset = lef32(b, 24);
		int flags = (int) le32u(b, 28);
		if (ver != 1) {
			throw new ReadError(f + ": side file version " + ver + ", this reader reads version 1");
		}
		if (dtype != 0 || n <= 0 || dim <= 0 || !(e.hop > 0) || n * dim > Integer.MAX_VALUE - 64) {
			throw new ReadError(f + ": damaged header (dtype " + dtype + ", n " + n + ", dim " + dim + ")");
		}
		e.n = (int) n;
		e.dim = (int) dim;
		long need = n * dim * 2;
		if (b.length < 32 + need) {
			throw new ReadError(f + ": body is " + (b.length - 32) + " bytes, header says " + n + " x " + dim + " f16");
		}
		e.data = new double[(int) need / 2];
		int o = 32;
		for (int k = 0; k < e.n; k++) {
			for (int r = 0; r < e.dim; r++, o += 2) {
				e.data[r * e.n + k] = Half.toFloat((short) ((b[o] & 0xff) | ((b[o + 1] & 0xff) << 8)));
			}
		}
		if ((flags & 1) != 0 && b.length >= 32 + need + dim * 4) {
			e.mean = new double[e.dim];
			for (int r = 0; r < e.dim; r++) {
				e.mean[r] = lef32(b, (int) (32 + need + r * 4));
			}
		}
		return e;
	}

	static final class Genre {
		List<String> labels;
		double hop, patch, offset;
		int n, k;
		int[] idx;              // n*k
		int[] score;            // n*k
		boolean[] mask;
		final double halfS = 1.5;

		double fraction(double t) {
			double x = (t - offset - patch / 2.0) / hop;
			x = Math.min(Math.max(x, 0.0), n - 1.0);
			double h = Math.max(halfS / hop, 0.5);
			int k0 = (int) Math.max(Math.ceil(x - h), 0.0);
			int k1 = (int) Math.min(Math.floor(x + h), n - 1.0);
			double num = 0, den = 0;
			boolean any = false;
			for (int kk = k0; kk <= k1; kk++) {
				double w = 1.0 - Math.abs(kk - x) / h;
				if (w > 0) {
					any = true;
					for (int j = kk * k; j < (kk + 1) * k; j++) {
						double s = score[j] * w;
						den += s;
						if (mask[idx[j]]) {
							num += s;
						}
					}
				}
			}
			if (!any) {
				int kk = (int) Math.round(x);
				for (int j = kk * k; j < (kk + 1) * k; j++) {
					double s = score[j];
					den += s;
					if (mask[idx[j]]) {
						num += s;
					}
				}
			}
			return den <= 0 ? Double.NaN : Math.min(Math.max(num / den, 0.0), 1.0);
		}

		double[] stepShares() {
			double[] out = new double[n];
			for (int kk = 0; kk < n; kk++) {
				double tot = 0;
				for (int j = kk * k; j < (kk + 1) * k; j++) {
					tot += score[j];
				}
				if (tot > 0) {
					double s = 0;
					for (int j = kk * k; j < (kk + 1) * k; j++) {
						if (mask[idx[j]]) {
							s += score[j];
						}
					}
					out[kk] = s / tot;
				}
			}
			return out;
		}
	}

	static Genre parseGnr(File f, List<String> labels, boolean[] mask) throws IOException, ReadError {
		byte[] b = Files.readAllBytes(f.toPath());
		if (b.length < 32 || b[0] != 'G' || b[1] != 'N' || b[2] != 'R' || b[3] != '1') {
			throw new ReadError(f + ": not a genre side file (no GNR1 header)");
		}
		int ver = le16(b, 4), k = le16(b, 6);
		long n = le32u(b, 8);
		Genre g = new Genre();
		g.labels = labels;
		g.hop = lef32(b, 12);
		g.patch = lef32(b, 16);
		g.offset = lef32(b, 20);
		int nLabels = le16(b, 24), flags = le16(b, 26);
		long blen = le32u(b, 28);
		if (ver != 1) {
			throw new ReadError(f + ": side file version " + ver + ", this reader reads version 1");
		}
		if (k == 0 || n == 0 || !(g.hop > 0.05 && g.hop < 60) || b.length < 32 + blen) {
			throw new ReadError(f + ": damaged header (K " + k + ", n " + n + ", hop " + g.hop + ")");
		}
		g.n = (int) n;
		g.k = k;
		byte[] body;
		if ((flags & 1) != 0) {
			body = inflate(b, 32, (int) blen, f);
		} else {
			body = Arrays.copyOfRange(b, 32, 32 + (int) blen);
		}
		if (body.length != n * k * 3) {
			throw new ReadError(f + ": body is " + body.length + " bytes, header says " + n + " x " + k + " x 3");
		}
		g.idx = new int[g.n * g.k];
		g.score = new int[g.n * g.k];
		for (int i = 0; i < g.idx.length; i++) {
			g.idx[i] = (body[2 * i] & 0xff) | ((body[2 * i + 1] & 0xff) << 8);
			if (g.idx[i] >= nLabels) {
				throw new ReadError(f + ": a style index is beyond its " + nLabels + " labels");
			}
			g.score[i] = body[g.idx.length * 2 + i] & 0xff;
		}
		g.mask = mask;
		return g;
	}

	static byte[] inflate(byte[] b, int off, int len, File what) throws ReadError {
		Inflater inf = new Inflater();
		try {
			inf.setInput(b, off, len);
			byte[] out = new byte[len * 4 + 64];
			int have = 0;
			while (!inf.finished()) {
				if (have == out.length) {
					out = Arrays.copyOf(out, out.length * 2);
				}
				int r = inf.inflate(out, have, out.length - have);
				if (r == 0 && inf.needsInput()) {
					break;
				}
				have += r;
			}
			return Arrays.copyOf(out, have);
		} catch (Exception e) {
			throw new ReadError(what + ": body does not inflate: " + e.getMessage());
		} finally {
			inf.end();
		}
	}

	static int le16(byte[] b, int o) {
		return (b[o] & 0xff) | ((b[o + 1] & 0xff) << 8);
	}

	static long le32u(byte[] b, int o) {
		return ((b[o] & 0xffL)) | ((b[o + 1] & 0xffL) << 8) | ((b[o + 2] & 0xffL) << 16) | ((b[o + 3] & 0xffL) << 24);
	}

	static float lef32(byte[] b, int o) {
		return Float.intBitsToFloat((int) le32u(b, o));
	}

	/** Genre style/family resolution (music-hub genre.rs rules: exact, any case, slug, Family---*). */
	static int[] genreEntries(String word, List<String> classes) throws ReadError {
		String w = word.trim();
		for (int i = 0; i < classes.size(); i++) {
			if (classes.get(i).equals(w) || classes.get(i).equalsIgnoreCase(w)) {
				return new int[]{i};
			}
		}
		String sl = w.startsWith("genre.") ? w.substring(6) : w;
		for (int i = 0; i < classes.size(); i++) {
			if (slug(classes.get(i)).equals(sl)) {
				return new int[]{i};
			}
		}
		String fam = null;
		if (w.endsWith("---*")) {
			fam = w.substring(0, w.length() - 4);
		} else if (w.endsWith("---")) {
			fam = w.substring(0, w.length() - 3);
		} else if (w.startsWith("genre.")) {
			fam = w.substring(6);
		}
		if (fam != null) {
			List<Integer> out = new ArrayList<>();
			for (int i = 0; i < classes.size(); i++) {
				String f = classes.get(i).split("---")[0];
				if (f.equalsIgnoreCase(fam) || slug(f).equals(slug(fam))) {
					out.add(i);
				}
			}
			if (!out.isEmpty()) {
				int[] a = new int[out.size()];
				for (int i = 0; i < a.length; i++) {
					a[i] = out.get(i);
				}
				return a;
			}
			Set<String> fams = new LinkedHashSet<>();
			for (String c : classes) {
				fams.add(c.split("---")[0]);
			}
			String hint = SongInputSpec.suggest(fam, new ArrayList<>(fams));
			throw new ReadError("genre family '" + fam + "' does not exist"
					+ (hint != null ? " (did you mean '" + hint + "---*'?)" : " (families: " + String.join(", ", fams) + ")"));
		}
		String part = w.contains("---") ? w.substring(w.lastIndexOf("---") + 3) : w;
		for (String c : classes) {
			if (c.substring(c.lastIndexOf("---") + 3).equalsIgnoreCase(part)) {
				return failStyle(w, c);
			}
		}
		return failStyle(w, SongInputSpec.suggest(w, classes));
	}

	static int[] failStyle(String w, String hint) throws ReadError {
		throw new ReadError("genre style '" + w + "' is not in the label list"
				+ (hint != null ? " (did you mean '" + hint + "'?)" : "")
				+ "; write 'Genre---Style', a family as 'Rock---*', or a slug like rock_death_metal");
	}

	static String slug(String s) {
		StringBuilder b = new StringBuilder();
		boolean gap = false;
		for (char c : s.toLowerCase(Locale.ROOT).toCharArray()) {
			if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) {
				if (gap && b.length() > 0) {
					b.append('_');
				}
				gap = false;
				b.append(c);
			} else {
				gap = true;
			}
		}
		return b.toString();
	}

	// ------------------------------------------------------------------------------------------------ the reader

	/** Everything one READ declaration needs from ONE song, prepared off the GL thread. */
	public static final class Reader {
		public final SongNames names;
		public final List<Decl> decls;
		private final Log log;
		private final int[] offsets;
		private final int total;

		// prepared state (index by declaration)
		private double[][] series;      // rows*n, row-major
		private int[] rows, steps;
		private double[] rate, startAt;
		private Genre[] genre;
		private boolean[] ok;
		private double[] stat;
		private double[][] smoothState; // [lastValue, lastT]
		private SongModel model;

		public interface Log {
			void line(String s);
		}

		public Reader(SongNames names, List<Decl> decls, Log log) {
			this.names = names;
			this.decls = decls;
			this.log = log;
			offsets = new int[decls.size()];
			int o = 0;
			for (int i = 0; i < decls.size(); i++) {
				offsets[i] = o;
				o += decls.get(i).floats + 1;      // value(s) + known
			}
			total = o;
		}

		public int floats() {
			return total;
		}

		public int offset(int i) {
			return offsets[i];
		}

		public Decl decl(int i) {
			return decls.get(i);
		}

		public boolean declared(String name) {
			for (Decl d : decls) {
				if (d.name.equals(name) || d.knownName().equals(name)) {
					return true;
				}
			}
			return false;
		}

		/** The pack arrays these declarations need (the loader inflates only these). */
		public Set<String> packArrays() {
			Set<String> out = new LinkedHashSet<>();
			for (Decl d : decls) {
				if (d.kind == Decl.PACK) {
					out.add(d.array);
				}
			}
			return out;
		}

		/** Loader thread: inflate the declared arrays / side files and precompute the whole-song statistics. */
		public synchronized void prepare(SongModel model) {
			this.model = model;
			int n = decls.size();
			series = new double[n][];
			rows = new int[n];
			steps = new int[n];
			rate = new double[n];
			startAt = new double[n];
			genre = new Genre[n];
			ok = new boolean[n];
			stat = new double[n];
			smoothState = new double[n][];
			File packFile = model.pack.file;
			for (int i = 0; i < n; i++) {
				Decl d = decls.get(i);
				smoothState[i] = new double[]{0.0, Double.NaN};
				try {
					prepareOne(d, i, model, packFile);
					ok[i] = true;
				} catch (ReadError e) {
					log.line("SongInput read " + d.name + ": " + e.getMessage());
				} catch (IOException | RuntimeException e) {
					log.line("SongInput read " + d.name + ": " + e);
				}
			}
			log.line("SongInput read prepared " + n + " declarations for " + model.stem);
		}

		private void prepareOne(Decl d, int i, SongModel model, File packFile) throws ReadError, IOException {
			if (d.kind == Decl.PACK) {
				SongPack.Arr a = model.pack.arr(d.array);
				if (a == null) {
					throw new ReadError(packMissing(model.pack, d.array));
				}
				try {
					double r = d.rate != 0 ? d.rate : d.hop != 0 ? 1.0 / d.hop : defaultRate(d.array);
					fillFromArray(d, i, a, r, 0.0);
				} finally {
					model.pack.drop(d.array);
				}
				return;
			}
			if (d.kind == Decl.STORE) {
				Store s = stores().get(d.store);
				File f = s.path(model.stem);
				if (f == null) {
					throw new ReadError("store '" + d.store + "': no file for '" + model.stem + "' (tried "
							+ s.tried(model.stem) + ")");
				}
				if (s.format.equals("gnr1")) {
					throw new ReadError("store '" + d.store + "' is a genre store; write genre \"<list>\"");
				}
				if (s.format.equals("emb1")) {
					Emb e = parseEmb(f);
					if (d.array.equals("emb")) {
						double r = d.rate != 0 ? d.rate : d.hop != 0 ? 1.0 / d.hop : 1.0 / e.hop;
						fillFromRows(d, i, e.data, e.dim, e.n, r, e.offset);
					} else if (d.array.equals("emb_mean") && e.mean != null) {
						fillFromRows(d, i, e.mean, 1, e.dim, 1.0, 0.0);
					} else if (d.array.equals("hop")) {
						fillFromRows(d, i, new double[]{e.hop}, 1, 1, 1.0, 0.0);
					} else {
						throw new ReadError("store 'emb' exposes emb, emb_mean, hop (asked for '" + d.array + "')");
					}
					return;
				}
				if (s.format.equals("npz")) {
					try (SongPack p = SongPack.open(f)) {
						SongPack.Arr a = p.arr(d.array);
						if (a == null) {
							throw new ReadError(f + ": no array '" + d.array + "' (has: "
									+ String.join(", ", p.arrayNames()) + ")");
						}
						double r = d.rate != 0 ? d.rate : d.hop != 0 ? 1.0 / d.hop : 60.0;
						fillFromArray(d, i, a, r, 0.0);
					}
					return;
				}
				throw new ReadError("store '" + d.store + "': format '" + s.format + "' is not readable (emb1, gnr1, npz)");
			}
			// genre
			Store s = stores().get("genre");
			File f = s.path(model.stem);
			if (f == null) {
				throw new ReadError("no genre side file (tried " + s.tried(model.stem) + ")");
			}
			File lab = new File(f.getParentFile(), "labels.json");
			if (!lab.isFile()) {
				throw new ReadError(lab + " is missing (the 400 style names)");
			}
			List<String> classes = labels(lab);
			Set<Integer> entries = new LinkedHashSet<>();
			for (String word : d.genre.split("\\|")) {
				try {
					for (int x : genreEntries(word, classes)) {
						entries.add(x);
					}
				} catch (ReadError e) {
					throw new ReadError(e.getMessage() + " (style list: " + d.genre + ")");
				}
			}
			boolean[] mask = new boolean[classes.size()];
			for (int x : entries) {
				mask[x] = true;
			}
			Genre g = parseGnr(f, classes, mask);
			genre[i] = g;
			series[i] = g.stepShares();       // whole-song statistics use the per-step shares
			rows[i] = 1;
			steps[i] = g.n;
			rate[i] = 1.0 / g.hop;
			startAt[i] = g.offset;
		}

		private void fillFromArray(Decl d, int i, SongPack.Arr a, double r, double start) throws ReadError, IOException {
			int[] shape = a.shape;
			int rs, ns;
			if (shape.length == 0) {
				rs = 1;
				ns = 1;
			} else if (shape.length == 1) {
				rs = 1;
				ns = shape[0];
			} else {
				long heads = 1;
				for (int k = 0; k < shape.length - 1; k++) {
					heads *= shape[k];
				}
				rs = (int) heads;
				ns = shape[shape.length - 1];
			}
			double[] data = new double[rs * ns];
			for (int k = 0; k < rs * ns; k++) {
				data[k] = a.d(k);
			}
			fillFromRows(d, i, data, rs, ns, r, start);
		}

		private void fillFromRows(Decl d, int i, double[] data, int rs, int ns, double r, double start)
				throws ReadError, IOException {
			if (d.first >= 0) {
				if (d.last >= rs) {
					throw new ReadError("'" + d.array + "' has " + rs + " rows; rows " + d.first + ".." + d.last
							+ " do not exist");
				}
				int k = d.last - d.first + 1;
				double[] sub = new double[k * ns];
				for (int rr = 0; rr < k; rr++) {
					System.arraycopy(data, (d.first + rr) * ns, sub, rr * ns, ns);
				}
				data = sub;
				rs = k;
			} else if (d.floats > 1) {
				if (rs < d.floats) {
					throw new ReadError("'" + d.type + "' needs " + d.floats + " rows of '" + d.array + "', which has "
							+ rs);
				}
				rs = d.floats;
			}
			if (d.floats > 1 && rs != d.floats) {
				throw new ReadError("'" + d.type + "' needs exactly " + d.floats + " rows, the selection has " + rs);
			}
			if (d.dotPath != null) {
				double[] vec = loadDot(d);
				if (vec.length != rs) {
					throw new ReadError("dot vector '" + d.dotPath + "' has " + vec.length + " numbers, '" + d.array
							+ "' has " + rs + " rows");
				}
				double[] out = new double[ns];
				for (int k = 0; k < ns; k++) {
					double s = 0;
					for (int rr = 0; rr < rs; rr++) {
						s += data[rr * ns + k] * vec[rr];
					}
					out[k] = s;
				}
				data = out;
				rs = 1;
			}
			series[i] = data;
			rows[i] = rs;
			steps[i] = ns;
			rate[i] = r;
			startAt[i] = start;
			if (d.stat != null && !d.stat.equals("at")) {
				stat[i] = statistic(d, data, ns);
				series[i] = new double[0];     // only the statistic is needed; free the series
			}
		}

		private String packMissing(SongPack p, String name) throws IOException {
			List<String> avail = new ArrayList<>(p.arrayNames());
			String hint = SongInputSpec.suggest(name, avail);
			return "the pack has no array '" + name + "'" + (hint != null ? " (did you mean '" + hint + "'?)" : "")
					+ ". Available: " + String.join(", ", avail);
		}

		private static double defaultRate(String name) {
			return name.startsWith("loud200_") || name.startsWith("bands200") ? 200.0 : 60.0;
		}

		/** The whole-song statistic IN THE VALUE THE SHADER SEES (affine applied first; a negative scale flips it). */
		private double statistic(Decl d, double[] data, int ns) {
			double[] v = Arrays.copyOf(data, ns);
			if (v.length == 0) {
				return 0.0;
			}
			boolean neg = d.scale < 0;
			double x;
			if (d.stat.equals("mean")) {
				double s = 0;
				for (double y : v) {
					s += y;
				}
				x = s / v.length;
			} else if (d.stat.equals("min") || d.stat.equals("max")) {
				Arrays.sort(v);
				x = d.stat.equals("min") == !neg ? v[0] : v[v.length - 1];
			} else {
				Arrays.sort(v);
				double q = neg ? 100.0 - d.pct : d.pct;
				double pos = (v.length - 1) * (q / 100.0);
				int lo = (int) Math.floor(pos);
				x = lo >= v.length - 1 ? v[v.length - 1] : v[lo] + (pos - lo) * (v[lo + 1] - v[lo]);
			}
			return affine(d, x);
		}

		private static double affine(Decl d, double v) {
			v = v * d.scale + d.offset;
			if (d.hasClamp) {
				v = Math.min(Math.max(v, d.clampLo), d.clampHi);
			}
			return v;
		}

		/** GL thread: the declared values at heard time t (null = no verified pack -> every known is 0). */
		public synchronized void eval(double t, double[] out) {
			Arrays.fill(out, 0.0);
			if (series == null) {
				return;
			}
			for (int i = 0; i < decls.size(); i++) {
				Decl d = decls.get(i);
				int o = offsets[i];
				if (!ok[i] || t < 0 || Double.isNaN(t)) {
					continue;
				}
				if (!d.stat.equals("at")) {
					double v = stat[i];
					out[o] = v;
					out[o + d.floats] = 2.0;
					continue;
				}
				double v;
				if (genre[i] != null) {
					v = genre[i].fraction(t);
					if (Double.isNaN(v)) {
						continue;
					}
				} else {
					double[] sample = sample(d, i, t);
					if (sample == null) {
						continue;
					}
					v = sample[0];
					if (d.floats > 1) {
						for (int f = 0; f < d.floats; f++) {
							out[o + f] = affine(d, sample[f]);
						}
						out[o + d.floats] = 2.0;
						continue;
					}
				}
				v = affine(d, v);
				if (d.smooth > 0) {
					double[] st = smoothState[i];
					if (Double.isNaN(st[1]) || t < st[1]) {
						st[0] = v;
					} else {
						double a = 1.0 - Math.exp(-Math.max(t - st[1], 0.0) / d.smooth);
						st[0] = st[0] + a * (v - st[0]);
					}
					st[1] = t;
					v = st[0];
				}
				out[o] = v;
				out[o + d.floats] = 2.0;
			}
		}

		/** One sample: rows -> the vector, or {scalar}. null = outside the song. */
		private double[] sample(Decl d, int i, double t) {
			double x = d.atBeat ? model.bi(t) + d.atOffset : (t + d.atOffset - startAt[i]) * rate[i];
			int n = steps[i];
			if (n == 0) {
				return null;
			}
			x = Math.min(Math.max(x, 0.0), n - 1.0);
			int k = (int) Math.floor(x);
			double f = k >= n - 1 ? 0.0 : x - k;
			int k1 = Math.min(k + 1, n - 1);
			double[] s = new double[rows[i]];
			for (int r = 0; r < rows[i]; r++) {
				double a0 = series[i][r * n + k], a1 = series[i][r * n + k1];
				s[r] = a0 + f * (a1 - a0);
			}
			return s;
		}
	}

	static List<String> labels(File f) throws IOException, ReadError {
		List<String> out = new ArrayList<>();
		Map<String, Object> root = MiniJson.obj(MiniJson.parse(new String(Files.readAllBytes(f.toPath()),
				StandardCharsets.UTF_8)));
		Object c = root.get("classes");
		if (!(c instanceof List)) {
			throw new ReadError(f + ": no \"classes\" list");
		}
		for (Object o : MiniJson.arr(c)) {
			out.add(String.valueOf(o));
		}
		if (out.isEmpty()) {
			throw new ReadError(f + ": empty class list");
		}
		return out;
	}

	// ------------------------------------------------------------------------------------------------ --list

	/** Every readable array of one pack (shape, rate, a sample value) plus the store files: the discovery aid. */
	public static List<String> list(File packFile, Log log) {
		List<String> lines = new ArrayList<>();
		String stem = packFile.getName().endsWith(".npz")
				? packFile.getName().substring(0, packFile.getName().length() - 4) : packFile.getName();
		lines.add("READ LIST " + stem);
		try (SongPack p = SongPack.open(packFile)) {
			for (String name : p.arrayNames()) {
				try {
					int[] shape = p.shape(name);
					double rate = name.startsWith("loud200_") || name.startsWith("bands200") ? 200.0 : 60.0;
					double sample = 0;
					SongPack.Arr a = p.arr(name);
					if (a != null && a.length > 0) {
						sample = a.d(a.length / 2);
						p.drop(name);
					}
					lines.add(String.format(Locale.US, "  pack.%-40s %-18s %6.0f Hz  %.6g", name, shapeStr(shape),
							rate, sample));
				} catch (Exception e) {
					lines.add("  pack." + name + ": " + e);
				}
			}
		} catch (IOException e) {
			lines.add("  error opening " + packFile + ": " + e);
			return lines;
		}
		for (Store s : stores().byName.values()) {
			File f = s.path(stem);
			if (f == null) {
				lines.add("  " + s.name + ".*: no file (tried " + s.tried(stem) + ")");
				continue;
			}
			lines.add("  " + s.name + ": " + f + " (" + s.format + ")");
			try {
				if (s.format.equals("emb1")) {
					Emb e = parseEmb(f);
					lines.add(String.format(Locale.US, "    %-38s (%d, %d) steps x dim, %.4f s step, mid %.6g",
							s.name + ".emb", e.n, e.dim, e.hop, e.data[(e.n / 2)]));
					lines.add(String.format(Locale.US, "    %-38s scalar   %.6f s per step", s.name + ".hop", e.hop));
					if (e.mean != null) {
						lines.add(String.format(Locale.US, "    %-38s (%d,) f32 mean, first %.6g", s.name + ".emb_mean",
								e.dim, e.mean[0]));
					}
				} else if (s.format.equals("gnr1")) {
					File lab = new File(f.getParentFile(), "labels.json");
					List<String> classes = lab.isFile() ? labels(lab) : new ArrayList<>();
					Genre g = parseGnr(f, classes, new boolean[Math.max(classes.size(), 1)]);
					int k = g.n / 2;
					StringBuilder top = new StringBuilder();
					for (int j = 0; j < Math.min(4, g.k); j++) {
						int id = g.idx[k * g.k + j];
						top.append(id < classes.size() ? classes.get(id) : ("#" + id)).append('=')
								.append(g.score[k * g.k + j]).append("  ");
					}
					lines.add(String.format(Locale.US, "    genre steps %d x %d, hop %.3f s, patch %.3f s; step %d: %s",
							g.n, g.k, g.hop, g.patch, k, top));
				}
			} catch (Exception e) {
				lines.add("    error " + e.getMessage());
			}
		}
		lines.add("  (* the rate shown is the default 60 Hz unless a declaration gives hop/rate; per-beat and per-bar"
				+ " arrays are sampled with 'at beat')");
		lines.add("  dot files: " + String.join(", ", DOT_DIRS));
		return lines;
	}

	/**
	 * Debug CLI (also runs on the phone's ART: `dalvikvm -cp songread.dex com.termux.shadereditor.beat.SongRead ...`):
	 * <pre>
	 *   SongRead &lt;names.json&gt; &lt;packs dir&gt; --list &lt;stem&gt;
	 *   SongRead &lt;names.json&gt; &lt;packs dir&gt; --reads &lt;decls.txt&gt; &lt;stem&gt; [t1,t2,...]
	 * </pre>
	 */
	public static void main(String[] args) throws Exception {
		if (args.length < 3) {
			System.out.println("usage: SongRead <names.json> <packs dir> --list <stem> | --reads <decls.txt> <stem> [times]");
			return;
		}
		SongNames nm = new SongNames(new String(Files.readAllBytes(new File(args[0]).toPath()),
				StandardCharsets.UTF_8));
		File packs = new File(args[1]);
		if (args[2].equals("--list")) {
			for (String line : list(new File(packs, args[3] + ".npz"), System.out::println)) {
				System.out.println(line);
			}
			return;
		}
		if (args[2].equals("--reads")) {
			Parse p = parse(new String(Files.readAllBytes(new File(args[3]).toPath()), StandardCharsets.UTF_8));
			for (String e : p.errors) {
				System.out.println("// READ " + e);
			}
			SongPack pack = SongPack.open(new File(packs, args[4] + ".npz"));
			SongModel model = new SongModel(nm, pack, args[4]);
			Reader r = new Reader(nm, p.decls, System.out::println);
			r.prepare(model);
			String times = args.length > 5 ? args[5] : "0,60,120";
			for (String ts : times.split(",")) {
				if (ts.trim().isEmpty()) {
					continue;
				}
				double t = Double.parseDouble(ts.trim());
				double[] out = new double[r.floats()];
				r.eval(t, out);
				StringBuilder b = new StringBuilder(String.format(Locale.US, "t=%8.3f ", t));
				for (int i = 0; i < p.decls.size(); i++) {
					Decl d = p.decls.get(i);
					int o = r.offset(i);
					b.append(String.format(Locale.US, " %s=%.6f/%d", d.name, out[o], (int) out[o + d.floats]));
				}
				System.out.println(b);
			}
			pack.close();
		}
	}

	static String shapeStr(int[] shape) {
		if (shape == null) {
			return "-";
		}
		StringBuilder b = new StringBuilder("(");
		for (int i = 0; i < shape.length; i++) {
			if (i > 0) {
				b.append(", ");
			}
			b.append(shape[i]);
		}
		return b.append(')').toString();
	}
}
