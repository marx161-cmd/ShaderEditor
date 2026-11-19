package com.termux.shadereditor.beat;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A small JSON reader for the song layer (SONG_INPUT_SPEC.md): plain Java, no Android
 * imports (the same classes run in the JVM tests on comrade and, later, in SystemUI).
 * Objects keep the file's key order (the names file's order is significant: suggestions,
 * names_sha256). Numbers: integers that fit become Long, everything else Double
 * (Double.parseDouble = the exact value Python's repr wrote).
 */
public final class MiniJson {
	private final String s;
	private int i;

	private MiniJson(String s) {
		this.s = s;
	}

	public static Object parse(String text) {
		MiniJson p = new MiniJson(text);
		p.ws();
		Object v = p.value();
		p.ws();
		if (p.i != p.s.length()) {
			throw p.err("trailing data");
		}
		return v;
	}

	@SuppressWarnings("unchecked")
	/** Compact JSON text of a parsed tree (maps, lists, strings, numbers, booleans, null). */
	public static String write(Object o) {
		StringBuilder b = new StringBuilder();
		write(o, b);
		return b.toString();
	}

	private static void write(Object o, StringBuilder b) {
		if (o instanceof Map) {
			b.append('{');
			boolean first = true;
			for (Map.Entry<?, ?> e : ((Map<?, ?>) o).entrySet()) {
				if (!first) {
					b.append(',');
				}
				first = false;
				write(String.valueOf(e.getKey()), b);
				b.append(':');
				write(e.getValue(), b);
			}
			b.append('}');
		} else if (o instanceof List) {
			b.append('[');
			boolean first = true;
			for (Object x : (List<?>) o) {
				if (!first) {
					b.append(',');
				}
				first = false;
				write(x, b);
			}
			b.append(']');
		} else if (o instanceof String) {
			b.append('"');
			for (char c : ((String) o).toCharArray()) {
				if (c == '"' || c == '\\') {
					b.append('\\').append(c);
				} else if (c < 0x20) {
					b.append(String.format("\\u%04x", (int) c));
				} else {
					b.append(c);
				}
			}
			b.append('"');
		} else {
			b.append(o);      // numbers (Double.toString round-trips), booleans, null
		}
	}

	public static Map<String, Object> obj(Object o) {
		return (Map<String, Object>) o;
	}

	@SuppressWarnings("unchecked")
	public static List<Object> arr(Object o) {
		return (List<Object>) o;
	}

	public static double num(Object o) {
		if (o instanceof Number) {
			return ((Number) o).doubleValue();
		}
		if (o instanceof Boolean) {
			return (Boolean) o ? 1.0 : 0.0;
		}
		throw new IllegalArgumentException("not a number: " + o);
	}

	/** Python's float(d[k]) if d has k and it is not null, else -1 (gen_vectors.py g()). */
	public static double g(Object d, String k) {
		if (!(d instanceof Map)) {
			return -1.0;
		}
		Object v = obj(d).get(k);
		if (v == null) {
			return -1.0;
		}
		return num(v);
	}

	private RuntimeException err(String m) {
		return new IllegalArgumentException("json: " + m + " at " + i);
	}

	private void ws() {
		while (i < s.length()) {
			char c = s.charAt(i);
			if (c == ' ' || c == '\n' || c == '\r' || c == '\t') {
				i++;
			} else {
				break;
			}
		}
	}

	private Object value() {
		if (i >= s.length()) {
			throw err("eof");
		}
		char c = s.charAt(i);
		switch (c) {
			case '{':
				return object();
			case '[':
				return array();
			case '"':
				return string();
			case 't':
				expect("true");
				return Boolean.TRUE;
			case 'f':
				expect("false");
				return Boolean.FALSE;
			case 'n':
				expect("null");
				return null;
			case 'N':
				expect("NaN");
				return Double.NaN;
			case 'I':
				expect("Infinity");
				return Double.POSITIVE_INFINITY;
			default:
				return number();
		}
	}

	private void expect(String w) {
		if (!s.startsWith(w, i)) {
			throw err("expected " + w);
		}
		i += w.length();
	}

	private Map<String, Object> object() {
		Map<String, Object> m = new LinkedHashMap<>();
		i++;
		ws();
		if (s.charAt(i) == '}') {
			i++;
			return m;
		}
		while (true) {
			ws();
			if (s.charAt(i) != '"') {
				throw err("key expected");
			}
			String k = string();
			ws();
			if (s.charAt(i) != ':') {
				throw err("':' expected");
			}
			i++;
			ws();
			m.put(k, value());
			ws();
			char c = s.charAt(i++);
			if (c == '}') {
				return m;
			}
			if (c != ',') {
				throw err("',' or '}' expected");
			}
		}
	}

	private List<Object> array() {
		List<Object> a = new ArrayList<>();
		i++;
		ws();
		if (s.charAt(i) == ']') {
			i++;
			return a;
		}
		while (true) {
			ws();
			a.add(value());
			ws();
			char c = s.charAt(i++);
			if (c == ']') {
				return a;
			}
			if (c != ',') {
				throw err("',' or ']' expected");
			}
		}
	}

	private String string() {
		i++;
		StringBuilder b = null;
		int start = i;
		while (true) {
			char c = s.charAt(i);
			if (c == '"') {
				String out = b == null ? s.substring(start, i) : b.append(s, start, i).toString();
				i++;
				return out;
			}
			if (c == '\\') {
				if (b == null) {
					b = new StringBuilder();
				}
				b.append(s, start, i);
				char e = s.charAt(i + 1);
				i += 2;
				switch (e) {
					case 'n': b.append('\n'); break;
					case 't': b.append('\t'); break;
					case 'r': b.append('\r'); break;
					case 'b': b.append('\b'); break;
					case 'f': b.append('\f'); break;
					case 'u':
						b.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
						i += 4;
						break;
					default: b.append(e); break;
				}
				start = i;
				continue;
			}
			i++;
		}
	}

	private Object number() {
		int start = i;
		boolean isFloat = false;
		if (s.charAt(i) == '-') {
			i++;
			if (s.startsWith("Infinity", i)) {
				i += 8;
				return Double.NEGATIVE_INFINITY;
			}
		}
		while (i < s.length()) {
			char c = s.charAt(i);
			if (c >= '0' && c <= '9') {
				i++;
			} else if (c == '.' || c == 'e' || c == 'E' || c == '+' || c == '-') {
				isFloat = true;
				i++;
			} else {
				break;
			}
		}
		String t = s.substring(start, i);
		if (t.isEmpty() || t.equals("-")) {
			throw err("bad value");
		}
		if (!isFloat && t.length() < 18) {
			return Long.parseLong(t);
		}
		return Double.parseDouble(t);
	}
}
