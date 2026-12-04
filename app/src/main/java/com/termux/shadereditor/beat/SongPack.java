package com.termux.shadereditor.beat;

import java.io.Closeable;
import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * One song's v2 pack (features_v2/&lt;stem&gt;.npz, SONG_INPUT_SPEC.md P1). java.util.zip.ZipFile
 * reads the central directory (the packs' local headers are ZIP64 with sizes only in the
 * central directory). Arrays are inflated lazily, one entry at a time, and kept as their raw
 * little-endian bytes (f16 stays 2 bytes per value, decoded exactly by {@link Half}).
 * Plain Java, no Android imports.
 */
public final class SongPack implements Closeable {
	public static final int F8 = 1, F4 = 2, F2 = 3, I8 = 4, I4 = 5, I2 = 6, I1 = 7, U1 = 8, B1 = 9, U2 = 10;

	/** One .npy array: raw little-endian data, C order. */
	public static final class Arr {
		public final String name;
		public final int type;
		public final int size;      // bytes per item
		public final int[] shape;
		public final int length;
		final byte[] data;

		Arr(String name, int type, int size, int[] shape, byte[] data) {
			this.name = name;
			this.type = type;
			this.size = size;
			this.shape = shape;
			int n = 1;
			for (int s : shape) {
				n *= s;
			}
			this.length = n;
			this.data = data;
		}

		public int rows() {
			return shape.length == 0 ? 1 : shape[0];
		}

		public int cols() {
			return shape.length < 2 ? 1 : length / Math.max(shape[0], 1);
		}

		private int le16(int o) {
			return (data[o] & 0xff) | ((data[o + 1] & 0xff) << 8);
		}

		private int le32(int o) {
			return (data[o] & 0xff) | ((data[o + 1] & 0xff) << 8) | ((data[o + 2] & 0xff) << 16)
					| ((data[o + 3] & 0xff) << 24);
		}

		private long le64(int o) {
			return (le32(o) & 0xffffffffL) | ((long) le32(o + 4) << 32);
		}

		/** Item i (flat, C order) widened exactly to double. */
		public double d(int i) {
			int o = i * size;
			switch (type) {
				case F8: return Double.longBitsToDouble(le64(o));
				case F4: return Float.intBitsToFloat(le32(o));
				case F2: return Half.toFloat((short) le16(o));
				case I8: return le64(o);
				case I4: return le32(o);
				case I2: return (short) le16(o);
				case U2: return le16(o);
				case I1: return data[o];
				case U1: return data[o] & 0xff;
				case B1: return data[o] != 0 ? 1.0 : 0.0;
				default: throw new IllegalStateException("dtype");
			}
		}

		public double d(int r, int c) {
			return d(r * cols() + c);
		}

		/** Raw f16 bits of item i (F2 arrays only). */
		public short half(int i) {
			return (short) le16(i * size);
		}

		public int u8(int i) {
			return data[i] & 0xff;
		}

		public double[] doubles() {
			double[] out = new double[length];
			for (int i = 0; i < length; i++) {
				out[i] = d(i);
			}
			return out;
		}

		/** Column c of a 2-D array (or the array itself when 1-D and c == 0). */
		public double[] column(int c) {
			int n = rows(), w = cols();
			double[] out = new double[n];
			for (int r = 0; r < n; r++) {
				out[r] = d(r * w + c);
			}
			return out;
		}

		public int bytes() {
			return data.length;
		}
	}

	public final File file;
	public final long bytes;
	private final ZipFile zip;
	private final Map<String, Arr> cache = new HashMap<>();
	private Map<String, Object> meta;
	private Map<String, Object> prov;

	private SongPack(File file, ZipFile zip) {
		this.file = file;
		this.zip = zip;
		this.bytes = file.length();
	}

	public static SongPack open(File file) throws IOException {
		return new SongPack(file, new ZipFile(file));
	}

	public boolean has(String key) {
		return entry(key) != null;
	}

	// --- pack v2 (2026-12-03, pack_codec.py on comrade): a u8 band array X_u8 may be stored as X_d8 = int8, the
	// change from the previous frame along the last axis, mod 256 (frame 0 = the value). Readers ask for X_u8 and
	// get the decoded array; X_d8 never shows. Exact.

	/** Stored entry for key: key.npy, or the coded X_d8.npy for a missing X_u8. */
	private ZipEntry entry(String key) {
		ZipEntry e = zip.getEntry(key + ".npy");
		if (e == null && key.endsWith("_u8")) {
			e = zip.getEntry(key.substring(0, key.length() - 3) + "_d8.npy");
		}
		return e;
	}

	/** Undo the time-delta coding in place: running sum per row (last axis), wrapping at 256. */
	static Arr decodeD8(String key, Arr d) {
		int cols = d.shape.length == 0 ? 1 : d.shape[d.shape.length - 1];
		int rows = cols == 0 ? 0 : d.length / cols;
		byte[] b = d.data;
		for (int r = 0; r < rows; r++) {
			int o = r * cols;
			for (int k = 1; k < cols; k++) {
				b[o + k] = (byte) (b[o + k] + b[o + k - 1]);
			}
		}
		return new Arr(key, U1, 1, d.shape, b);
	}

	/** Every array name in the pack, sorted (the `// READ --list` discovery aid). */
	public synchronized java.util.List<String> arrayNames() {
		java.util.List<String> out = new java.util.ArrayList<>();
		java.util.Enumeration<? extends ZipEntry> en = zip.entries();
		while (en.hasMoreElements()) {
			String n = en.nextElement().getName();
			if (n.endsWith(".npy") && !n.startsWith("meta_json") && !n.startsWith("provenance_json")) {
				String k = n.substring(0, n.length() - 4);
				out.add(k.endsWith("_d8") ? k.substring(0, k.length() - 3) + "_u8" : k);
			}
		}
		java.util.Collections.sort(out);
		return out;
	}

	/** The array (inflated on first use), null when the pack has no such key. */
	public synchronized Arr arr(String key) throws IOException {
		Arr a = cache.get(key);
		if (a != null) {
			return a;
		}
		ZipEntry e = entry(key);
		if (e == null) {
			return null;
		}
		try (InputStream in = zip.getInputStream(e)) {
			a = readNpy(key, in);
		}
		if (!e.getName().equals(key + ".npy")) {
			if (a.type != I1) {
				throw new IOException(key + ": coded entry " + e.getName() + " is not int8");
			}
			a = decodeD8(key, a);
		}
		cache.put(key, a);
		return a;
	}

	/** The array's shape from its .npy header only (nothing inflated beyond the header); null when absent. */
	public synchronized int[] shape(String key) throws IOException {
		Arr a = cache.get(key);
		if (a != null) {
			return a.shape;
		}
		ZipEntry e = entry(key);
		if (e == null) {
			return null;
		}
		try (InputStream in = zip.getInputStream(e)) {
			return readHeader(key, in).shape;
		}
	}

	/** Forget an inflated array (memory). */
	public synchronized void drop(String key) {
		cache.remove(key);
	}

	public synchronized long inflatedBytes() {
		long n = 0;
		for (Arr a : cache.values()) {
			n += a.bytes();
		}
		return n;
	}

	public Map<String, Object> meta() throws IOException {
		if (meta == null) {
			meta = MiniJson.obj(MiniJson.parse(text("meta_json")));
		}
		return meta;
	}

	public Map<String, Object> provenance() throws IOException {
		if (prov == null) {
			prov = MiniJson.obj(MiniJson.parse(text("provenance_json")));
		}
		return prov;
	}

	public String created() throws IOException {
		Object o = provenance().get("created");
		return o == null ? null : o.toString();
	}

	public String songId() throws IOException {
		Object o = provenance().get("song_id");
		return o == null ? null : o.toString();
	}

	private String text(String key) throws IOException {
		Arr a = arr(key);
		if (a == null) {
			throw new IOException("pack has no " + key);
		}
		String s = new String(a.data, StandardCharsets.UTF_8);
		drop(key);
		return s;
	}

	@Override
	public void close() throws IOException {
		synchronized (this) {
			cache.clear();
		}
		zip.close();
	}

	// --- .npy v1/v2/v3 ---

	private static final Pattern DESCR = Pattern.compile("'descr'\\s*:\\s*'([^']*)'");
	private static final Pattern FORTRAN = Pattern.compile("'fortran_order'\\s*:\\s*(True|False)");
	private static final Pattern SHAPE = Pattern.compile("'shape'\\s*:\\s*\\(([^)]*)\\)");

	private static final class Header {
		int type, size;
		int[] shape;
	}

	static Arr readNpy(String name, InputStream in) throws IOException {
		Header h = readHeader(name, in);
		long n = 1;
		for (int d : h.shape) {
			n *= d;
		}
		long total = n * h.size;
		if (total > Integer.MAX_VALUE - 16) {
			throw new IOException(name + ": too large");
		}
		byte[] data = new byte[(int) total];
		readFully(in, data, data.length);
		return new Arr(name, h.type, h.size, h.shape, data);
	}

	private static Header readHeader(String name, InputStream in) throws IOException {
		byte[] pre = new byte[8];
		readFully(in, pre, pre.length);
		if ((pre[0] & 0xff) != 0x93 || pre[1] != 'N' || pre[2] != 'U' || pre[3] != 'M' || pre[4] != 'P'
				|| pre[5] != 'Y') {
			throw new IOException(name + ": not an npy");
		}
		int major = pre[6];
		int hlen;
		if (major == 1) {
			byte[] l = new byte[2];
			readFully(in, l, 2);
			hlen = (l[0] & 0xff) | ((l[1] & 0xff) << 8);
		} else {
			byte[] l = new byte[4];
			readFully(in, l, 4);
			hlen = (l[0] & 0xff) | ((l[1] & 0xff) << 8) | ((l[2] & 0xff) << 16) | ((l[3] & 0xff) << 24);
		}
		byte[] hb = new byte[hlen];
		readFully(in, hb, hlen);
		String h = new String(hb, major >= 3 ? StandardCharsets.UTF_8 : StandardCharsets.ISO_8859_1);
		Matcher m = DESCR.matcher(h);
		if (!m.find()) {
			throw new IOException(name + ": no descr");
		}
		String descr = m.group(1);
		Matcher f = FORTRAN.matcher(h);
		if (f.find() && f.group(1).equals("True")) {
			throw new IOException(name + ": fortran order not supported");
		}
		Matcher s = SHAPE.matcher(h);
		if (!s.find()) {
			throw new IOException(name + ": no shape");
		}
		String[] parts = s.group(1).split(",");
		int nd = 0;
		int[] tmp = new int[parts.length];
		for (String p : parts) {
			p = p.trim();
			if (!p.isEmpty()) {
				tmp[nd++] = Integer.parseInt(p.replace("L", ""));
			}
		}
		int[] shape = new int[nd];
		System.arraycopy(tmp, 0, shape, 0, nd);
		int type, size;
		switch (descr) {
			case "<f8": type = F8; size = 8; break;
			case "<f4": type = F4; size = 4; break;
			case "<f2": type = F2; size = 2; break;
			case "<i8": type = I8; size = 8; break;
			case "<i4": type = I4; size = 4; break;
			case "<i2": type = I2; size = 2; break;
			case "<u2": type = U2; size = 2; break;
			case "|i1": type = I1; size = 1; break;
			case "|u1": type = U1; size = 1; break;
			case "|b1": type = B1; size = 1; break;
			default: throw new IOException(name + ": dtype " + descr + " not supported");
		}
		Header out = new Header();
		out.type = type;
		out.size = size;
		out.shape = shape;
		return out;
	}

	private static void readFully(InputStream in, byte[] b, int n) throws IOException {
		int off = 0;
		while (off < n) {
			int r = in.read(b, off, n - off);
			if (r < 0) {
				throw new EOFException();
			}
			off += r;
		}
	}
}
