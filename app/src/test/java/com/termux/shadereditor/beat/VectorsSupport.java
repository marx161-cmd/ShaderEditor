package com.termux.shadereditor.beat;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Loads names + vectors + packs once for all tests; compares with the vectors' tolerances. */
final class VectorsSupport {
	static final String DIR = System.getProperty("songinput.dir",
			"/home/comrade/builds/amd/shader-backdrop/song_input");
	static final String PACKS = System.getProperty("songinput.packs",
			System.getProperty("user.home") + "/.local/share/shader-backdrop/features_v2");
	/** gen_vectors.py SBDIR: the stem band side files the vectors were made with. */
	static final String STEM_BANDS = System.getProperty("songinput.stembands",
			System.getProperty("user.home") + "/.local/share/shader-backdrop/stem_bands_v2");
	static final File ASSET = new File("src/main/assets/song_input_names.json");

	private static SongNames names;
	private static Map<String, Object> vectors;
	private static final Map<String, SongModel> models = new HashMap<>();

	static synchronized SongNames names() throws IOException {
		if (names == null) {
			names = new SongNames(new String(Files.readAllBytes(ASSET.toPath()), StandardCharsets.UTF_8));
		}
		return names;
	}

	static synchronized Map<String, Object> vectors() throws IOException {
		if (vectors == null) {
			vectors = MiniJson.obj(MiniJson.parse(new String(
					Files.readAllBytes(new File(DIR, "song_input_vectors.json").toPath()), StandardCharsets.UTF_8)));
		}
		return vectors;
	}

	/** The pack model when the local pack is the one the vectors were made from, else null (stale guard). */
	static synchronized SongModel model(String stem) throws IOException {
		if (models.containsKey(stem)) {
			return models.get(stem);
		}
		Map<String, Object> id = null;
		for (Object o : MiniJson.arr(vectors().get("packs"))) {
			if (stem.equals(MiniJson.obj(o).get("stem"))) {
				id = MiniJson.obj(o);
			}
		}
		File f = new File(PACKS, stem + ".npz");
		SongModel m = null;
		if (id != null && f.length() == (long) MiniJson.num(id.get("bytes")) && sha256(f).equals(id.get("sha256"))) {
			SongPack p = SongPack.open(f);
			m = new SongModel(names(), p, stem);
			m.prepareCurvesNow();
			m.prepareBands();
			m.prepareStemBands(new File(STEM_BANDS, stem + ".npz"));   // names v2 (gen_vectors SBDIR)
		} else {
			System.out.println("STALE pack " + f + ": regenerate the vectors");
		}
		models.put(stem, m);
		return m;
	}

	static String sha256(File f) throws IOException {
		try (FileInputStream in = new FileInputStream(f)) {
			MessageDigest md = MessageDigest.getInstance("SHA-256");
			byte[] b = new byte[1 << 16];
			int n;
			while ((n = in.read(b)) > 0) {
				md.update(b, 0, n);
			}
			StringBuilder s = new StringBuilder();
			for (byte x : md.digest()) {
				s.append(String.format(Locale.US, "%02x", x & 0xff));
			}
			return s.toString();
		} catch (java.security.NoSuchAlgorithmException e) {
			throw new IOException(e);
		}
	}

	// ------------------------------------------------------------------ comparison

	static final class Report {
		int checked, failed;
		final List<String> fails = new ArrayList<>();

		void fail(String m) {
			failed++;
			if (fails.size() < 60) {
				fails.add(m);
			}
		}

		void merge(Report r) {
			checked += r.checked;
			failed += r.failed;
			for (String f : r.fails) {
				if (fails.size() < 60) {
					fails.add(f);
				}
			}
		}
	}

	static boolean floatClose(double want, double got) {
		if (Double.isNaN(want) || Double.isNaN(got)) {
			return Double.isNaN(want) && Double.isNaN(got);
		}
		double d = Math.abs(got - want);
		return d <= 1e-4 || d <= 1e-5 * Math.abs(want);
	}

	/** Uniform compare by class: C / flags / counters / cursors exact; absent values exact; else float tol. */
	static boolean uniformClose(SongNames.Uniform u, double want, double got) {
		boolean exact = u.cls.equals("C") || u.cls.equals("flag") || u.cls.equals("counter");
		if (exact) {
			return want == got;
		}
		if (!Double.isNaN(u.absent) && want == u.absent) {
			return got == want;
		}
		return floatClose(want, got);
	}

	static void compareUniforms(Report r, String where, Map<String, Object> want, double[] got, SongNames N,
			boolean asFloat32) {
		for (SongNames.Uniform u : N.uniforms) {
			Object w = want.get(u.name);
			if (w == null) {
				continue;           // song_jumps: not compared here
			}
			if (u.array > 0) {
				List<Object> l = MiniJson.arr(w);
				for (int i = 0; i < u.array; i++) {
					double g = got[u.offset + i];
					if (asFloat32) {
						g = (float) g;
					}
					r.checked++;
					if (!uniformClose(u, MiniJson.num(l.get(i)), g)) {
						r.fail(where + " " + u.name + "[" + i + "] want " + l.get(i) + " got " + g);
					}
				}
			} else {
				double g = got[u.offset];
				if (asFloat32) {
					g = (float) g;
				}
				r.checked++;
				if (!uniformClose(u, MiniJson.num(w), g)) {
					r.fail(where + " " + u.name + " want " + w + " got " + g);
				}
			}
		}
	}

	// ------------------------------------------------------------------ GPU emulation (texelFetch + helpers)

	/** What a shader sees: the uploaded textures (float32 table, f16 curves, u8 spectra). */
	static final class Gpu {
		final float[] table;
		final int tableRows;
		final SongModel.CurveTex curves, c200;
		final SongModel.SpecTex spec, s200;

		Gpu(float[] table, int tableRows, SongModel.CurveTex curves, SongModel.SpecTex spec,
				SongModel.CurveTex c200, SongModel.SpecTex s200) {
			this.table = table;
			this.tableRows = tableRows;
			this.curves = curves;
			this.spec = spec;
			this.c200 = c200;
			this.s200 = s200;
		}

		float[] fetch(int x, int y) {
			if (y >= 0 && y < tableRows && x >= 0 && x < 2048) {
				int o = (y * 2048 + x) * 4;
				return new float[]{table[o], table[o + 1], table[o + 2], table[o + 3]};
			}
			return new float[4];
		}

		boolean has(int T, int i) {
			float[] d = fetch(T, 0);
			return i >= 0 && i < d[1] && d[2] >= 1 && d[3] >= 1;
		}

		float[] item(int T, int i, int k) {
			float[] d = fetch(T, 0);
			if (i < 0 || i >= d[1] || d[2] < 1 || d[3] < 1 || k < 0 || k >= d[2]) {
				return new float[]{1e4f, 1e4f, 1e4f, 1e4f};
			}
			int ipr = (int) d[3], tpi = (int) d[2];
			return fetch((i % ipr) * tpi + k, (int) d[0] + i / ipr);
		}
	}

	/** int(t*rate) as highp GLSL: fp32 add, fp32 multiply, truncate; clamped. Returns {k, near}. */
	static int[] glslK(double t, double rate, double frames, double dt) {
		float tt = (float) ((float) t + (float) dt);
		float x = tt * (float) rate;
		int k = (int) x;    // trunc toward zero
		int n = (int) frames;
		int kc = Math.min(Math.max(k, 0), n - 1);
		double frac = x - Math.floor(x);
		boolean near = Math.min(frac, 1 - frac) < 2e-3 * Math.max(1.0, rate / 60.0) && 0 < x && x < n;
		return new int[]{kc, near ? 1 : 0};
	}

	static double curveRead(SongModel.CurveTex tex, int c, double t, double rate, double frames, double dt) {
		if (tex == null || frames < 1 || rate <= 0) {
			return 0.0;
		}
		return tex.at(c, glslK(t, rate, frames, dt)[0]);
	}

	static double specRead(SongModel.SpecTex tex, int b, double t, double rate, double frames) {
		if (tex == null || frames < 1 || rate <= 0 || b < 0 || b > 119) {
			return 0.0;
		}
		return tex.at(glslK(t, rate, frames, 0.0)[0], b) / 255.0f;
	}

	/** The self-check shader emulated on the CPU (names-file selfcheck_layout). */
	static double[] selfcheck(SongNames N, double[] values, double[] bands, Gpu gpu) {
		double[] out = new double[1024];
		float[] uf = new float[values.length];
		for (int i = 0; i < values.length; i++) {
			uf[i] = (float) values[i];
		}
		float time = uf[N.off("song_time")];
		int idx = 0;
		for (Map<String, Object> e : N.selfcheckLayout) {
			if (e.containsKey("u")) {
				SongNames.Uniform u = N.u((String) e.get("u"));
				out[idx] = uf[u.offset + (e.containsKey("i") ? (int) MiniJson.num(e.get("i")) : 0)];
			} else if (e.containsKey("dir")) {
				out[idx] = gpu.fetch((int) MiniJson.num(e.get("dir")), 0)[(int) MiniJson.num(e.get("c"))];
			} else if (e.containsKey("item")) {
				int T = (int) MiniJson.num(e.get("item"));
				int i = e.containsKey("rel") ? (int) uf[N.off("song_cursor") + T] + (int) MiniJson.num(e.get("rel"))
						: (int) MiniJson.num(e.get("abs"));
				out[idx] = gpu.item(T, i, (int) MiniJson.num(e.get("k")))[(int) MiniJson.num(e.get("c"))];
			} else if (e.containsKey("curve")) {
				out[idx] = curveRead(gpu.curves, (int) MiniJson.num(e.get("curve")), time,
						uf[N.off("song_curves_rate")], uf[N.off("song_curves_frames")], MiniJson.num(e.get("dt")));
			} else if (e.containsKey("curve200")) {
				out[idx] = curveRead(gpu.c200, (int) MiniJson.num(e.get("curve200")), time,
						uf[N.off("song_curves200_rate")], uf[N.off("song_curves200_frames")],
						MiniJson.num(e.get("dt")));
			} else if (e.containsKey("spectrum")) {
				out[idx] = specRead(gpu.spec, (int) MiniJson.num(e.get("spectrum")), time,
						uf[N.off("song_spectrum_rate")], uf[N.off("song_spectrum_frames")]);
			} else if (e.containsKey("spectrum200")) {
				out[idx] = specRead(gpu.s200, (int) MiniJson.num(e.get("spectrum200")), time,
						uf[N.off("song_spectrum200_rate")], uf[N.off("song_spectrum200_frames")]);
			} else if (e.containsKey("bands")) {
				out[idx] = (float) bands[(int) MiniJson.num(e.get("bands"))];
			}
			idx++;
		}
		return out;
	}

	static boolean halfClose(double want, double got) {
		if (want == got) {
			return true;
		}
		int a = Half.fromFloat((float) want) & 0xffff, b = Half.fromFloat((float) got) & 0xffff;
		return (a & 0x8000) == (b & 0x8000) && Math.abs(a - b) <= 1;
	}

	/** Compare a self-check vector: per texel by what it holds; selfcheck_alt alternatives accepted. */
	static void compareSelfcheck(Report r, String where, SongNames N, List<Object> want, Map<String, Object> alts,
			double[] got) {
		int idx = 0;
		for (Map<String, Object> e : N.selfcheckLayout) {
			double w = MiniJson.num(want.get(idx));
			double g = got[idx];
			boolean ok;
			if (e.containsKey("u")) {
				ok = uniformClose(N.u((String) e.get("u")), (float) w, g) || floatClose(w, g);
				SongNames.Uniform u = N.u((String) e.get("u"));
				if (u.cls.equals("C") || u.cls.equals("flag") || u.cls.equals("counter")) {
					ok = (float) w == (float) g;
				}
			} else if (e.containsKey("curve") || e.containsKey("curve200")) {
				ok = halfClose(w, g);
			} else if (e.containsKey("spectrum") || e.containsKey("spectrum200")) {
				ok = Math.abs(w - g) <= 1e-6;
			} else {
				ok = w == g || floatClose(w, g);
			}
			if (!ok && alts != null && alts.containsKey(String.valueOf(idx))) {
				for (Object a : MiniJson.arr(alts.get(String.valueOf(idx)))) {
					if (Math.abs(MiniJson.num(a) - g) <= 1e-6 || halfClose(MiniJson.num(a), g)) {
						ok = true;
					}
				}
			}
			r.checked++;
			if (!ok) {
				r.fail(where + " selfcheck[" + idx + "] " + e + " want " + w + " got " + g);
			}
			idx++;
		}
	}
}
