package com.termux.shadereditor.beat;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Compares the song layer with song_input_vectors.json (song_input/README.md "Run the self-check"):
 * the tolerances, the stale-pack guard, the point checks on the CPU, and -- through {@link Gpu} -- the
 * self-check shader's 1024 read-back floats. Plain Java: used by the JVM tests, by dalvikvm on the
 * phone and by the app's on-device self-check (intent SONG_SELFCHECK).
 */
public final class SongVectorsCheck {
	/** Renders the self-check shader for the given values/bands/model (null = live table) -> 1024 floats. */
	public interface Gpu {
		float[] selfcheck(double[] values, double[] bands, SongModel model, SongInputs.LiveTable live) throws Exception;
	}

	public static final class Report {
		public int checked, failed;
		public final List<String> fails = new ArrayList<>();

		public void fail(String m) {
			failed++;
			if (fails.size() < 40) {
				fails.add(m);
			}
		}

		public void merge(Report r) {
			checked += r.checked;
			failed += r.failed;
			for (String f : r.fails) {
				if (fails.size() < 40) {
					fails.add(f);
				}
			}
		}

		public String line(String what) {
			return String.format(Locale.US, "%s: %d/%d pass%s", what, checked - failed, checked,
					failed > 0 ? " FAIL " + failed : "");
		}
	}

	public static boolean floatClose(double want, double got) {
		if (Double.isNaN(want) || Double.isNaN(got)) {
			return Double.isNaN(want) && Double.isNaN(got);
		}
		double d = Math.abs(got - want);
		return d <= 1e-4 || d <= 1e-5 * Math.abs(want);
	}

	static boolean exactClass(SongNames.Uniform u) {
		return u.cls.equals("C") || u.cls.equals("flag") || u.cls.equals("counter");
	}

	public static boolean uniformClose(SongNames.Uniform u, double want, double got) {
		if (exactClass(u)) {
			return want == got;
		}
		if (!Double.isNaN(u.absent) && want == u.absent) {
			return got == want;
		}
		return floatClose(want, got);
	}

	public static boolean halfClose(double want, double got) {
		if (want == got) {
			return true;
		}
		int a = Half.fromFloat((float) want) & 0xffff, b = Half.fromFloat((float) got) & 0xffff;
		return (a & 0x8000) == (b & 0x8000) && Math.abs(a - b) <= 1;
	}

	public static void compareUniforms(Report r, String where, Map<String, Object> want, double[] got, SongNames N) {
		for (SongNames.Uniform u : N.uniforms) {
			Object w = want.get(u.name);
			if (w == null) {
				continue;           // song_jumps: not compared at points
			}
			for (int i = 0; i < u.floats(); i++) {
				double wv = u.array > 0 ? MiniJson.num(MiniJson.arr(w).get(i)) : MiniJson.num(w);
				double g = got[u.offset + i];
				r.checked++;
				if (!uniformClose(u, wv, g)) {
					r.fail(where + " " + u.name + (u.array > 0 ? "[" + i + "]" : "") + " want " + wv + " got " + g);
				}
			}
		}
	}

	/** A self-check vector: per texel by what it holds; selfcheck_alt alternatives accepted. */
	public static void compareSelfcheck(Report r, String where, SongNames N, List<Object> want,
			Map<String, Object> alts, double[] got) {
		int idx = 0;
		for (Map<String, Object> e : N.selfcheckLayout) {
			double w = MiniJson.num(want.get(idx));
			double g = got[idx];
			boolean ok;
			if (e.containsKey("u")) {
				SongNames.Uniform u = N.u((String) e.get("u"));
				ok = exactClass(u) ? (float) w == (float) g : (w == g || floatClose(w, g));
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

	public static String sha256(File f) throws IOException {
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

	public interface Out {
		void line(String s);
	}

	/**
	 * Point checks of every (non-stale) pack: CPU uniforms + bands always; the GPU self-check when gpu
	 * is non-null. Scenario b/d/e self-checks too when gpu is non-null. Returns the overall report.
	 */
	public static Report run(SongNames N, File vectorsFile, File packs, Gpu gpu, Out out) throws Exception {
		Map<String, Object> v = MiniJson.obj(MiniJson.parse(new String(Files.readAllBytes(vectorsFile.toPath()),
				StandardCharsets.UTF_8)));
		Report all = new Report();
		Map<String, Object> pts = MiniJson.obj(v.get("points"));
		java.util.Map<String, SongModel> models = new java.util.HashMap<>();
		for (Object o : MiniJson.arr(v.get("packs"))) {
			Map<String, Object> id = MiniJson.obj(o);
			String stem = (String) id.get("stem");
			File f = new File(packs, (String) id.get("file"));
			if (f.length() != (long) MiniJson.num(id.get("bytes")) || !sha256(f).equals(id.get("sha256"))) {
				out.line("SongInput selfcheck STALE pack " + f + ": regenerate the vectors (skipped)");
				continue;
			}
			SongModel m = new SongModel(N, SongPack.open(f), stem);
			m.prepareCurvesNow();
			m.prepareBands();
			models.put(stem, m);
			Report cpu = new Report(), gpuR = new Report();
			double[] vals = new double[N.floats];
			double[] bands = new double[120];
			for (Object po : MiniJson.arr(pts.get(stem))) {
				Map<String, Object> p = MiniJson.obj(po);
				double t = MiniJson.num(p.get("t"));
				String where = stem + " t=" + t;
				m.eval(t, 1.0, vals, bands);
				compareUniforms(cpu, where, MiniJson.obj(p.get("uniforms")), vals, N);
				List<Object> wb = MiniJson.arr(p.get("song_bands"));
				for (int b = 0; b < 120; b++) {
					cpu.checked++;
					if (!floatClose(MiniJson.num(wb.get(b)), bands[b])) {
						cpu.fail(where + " song_bands[" + b + "]");
					}
				}
				if (gpu != null) {
					vals[N.off("song_jumps")] = 0.0;     // the vectors' points carry song_jumps 0 in the self-check
					float[] g = gpu.selfcheck(vals, bands, m, null);
					double[] gd = new double[g.length];
					for (int i = 0; i < g.length; i++) {
						gd[i] = g[i];
					}
					compareSelfcheck(gpuR, where, N, MiniJson.arr(p.get("selfcheck")),
							MiniJson.obj(p.get("selfcheck_alt")), gd);
				}
			}
			out.line("SongInput selfcheck " + cpu.line(stem + " CPU point checks"));
			all.merge(cpu);
			if (gpu != null) {
				out.line("SongInput selfcheck " + gpuR.line(stem + " GPU self-check read-back"));
				all.merge(gpuR);
			}
		}
		if (gpu != null) {
			Map<String, Object> sc = MiniJson.obj(v.get("scenarios"));
			Report sr = new Report();
			scenarioSelfchecks(N, sc, models, gpu, sr);
			out.line("SongInput selfcheck " + sr.line("GPU self-check scenarios b/d/e"));
			all.merge(sr);
		}
		for (String f : all.fails) {
			out.line("SongInput selfcheck FAIL " + f);
		}
		return all;
	}

	/** The self-check frames of scenarios b (seek), d (song change incl. live frames) and e (live). */
	private static void scenarioSelfchecks(SongNames N, Map<String, Object> sc, Map<String, SongModel> models, Gpu gpu,
			Report r) throws Exception {
		SongInputs si = new SongInputs(N);
		for (String name : new String[]{"b_seek", "d_song_change", "e_live"}) {
			Map<String, Object> s = MiniJson.obj(sc.get(name));
			for (Object o : MiniJson.arr(s.get("frames"))) {
				Map<String, Object> f = MiniJson.obj(o);
				if (!f.containsKey("selfcheck")) {
					continue;
				}
				Map<String, Object> u = MiniJson.obj(f.get("uniforms"));
				double[] vals = new double[N.floats];
				double[] bands = new double[120];
				SongModel m = null;
				SongInputs.LiveTable live = null;
				String stem = f.containsKey("song") ? (String) f.get("song") : (String) s.get("pack");
				boolean isLive = f.containsKey("live_inputs");
				if (isLive) {
					SongInputs.LiveInputs in = liveFromJson(MiniJson.obj(f.get("live_inputs")));
					live = si.newLiveTable();
					double slow = MiniJson.num(MiniJson.obj(MiniJson.obj(f.get("live_inputs")).get("mix")).get("slow"));
					si.liveEval(in, slow, vals, bands, live);
				} else {
					m = models.get(stem);
					if (m == null) {
						continue;     // stale pack: skipped above
					}
					m.eval(MiniJson.num(f.get("t")), 1.0, vals, bands);
				}
				vals[N.off("song_jumps")] = MiniJson.num(u.get("song_jumps"));
				float[] g = gpu.selfcheck(vals, bands, m, live);
				double[] gd = new double[g.length];
				for (int i = 0; i < g.length; i++) {
					gd[i] = g[i];
				}
				compareSelfcheck(r, name + " f" + f.get("frame"), N, MiniJson.arr(f.get("selfcheck")),
						MiniJson.obj(f.get("selfcheck_alt")), gd);
			}
		}
	}

	public static SongInputs.LiveInputs liveFromJson(Map<String, Object> j) {
		SongInputs.LiveInputs in = new SongInputs.LiveInputs();
		in.t = MiniJson.num(j.get("t"));
		Map<String, Object> c = MiniJson.obj(j.get("clock"));
		in.running = Boolean.TRUE.equals(c.get("running"));
		in.count = MiniJson.num(c.get("count"));
		in.bpm = MiniJson.num(c.get("bpm"));
		in.conf = MiniJson.num(c.get("conf"));
		for (Object k : MiniJson.arr(j.get("kicks"))) {
			List<Object> l = MiniJson.arr(k);
			in.kicks.add(new double[]{MiniJson.num(l.get(0)), MiniJson.num(l.get(1)), MiniJson.num(l.get(2))});
		}
		Map<String, Object> sec = MiniJson.obj(j.get("section"));
		in.changes = MiniJson.num(sec.get("changes"));
		in.changeAge = MiniJson.num(sec.get("change_age"));
		List<Object> sv = MiniJson.arr(sec.get("sec"));
		for (int i = 0; i < 8; i++) {
			in.sec[i] = MiniJson.num(sv.get(i));
		}
		for (Object k : MiniJson.arr(sec.get("change_list"))) {
			List<Object> l = MiniJson.arr(k);
			in.changeList.add(new double[]{MiniJson.num(l.get(0)), MiniJson.num(l.get(1))});
		}
		Map<String, Object> mx = MiniJson.obj(j.get("mix"));
		in.rms = MiniJson.num(mx.get("rms"));
		in.rmsRaw = MiniJson.num(mx.get("rms_raw"));
		List<Object> cur = MiniJson.arr(mx.get("cur"));
		for (int i = 0; i < 6; i++) {
			in.cur[i] = MiniJson.num(cur.get(i));
		}
		List<Object> b = MiniJson.arr(j.get("bands"));
		for (int i = 0; i < 120; i++) {
			in.bands[i] = MiniJson.num(b.get(i));
		}
		return in;
	}

	/** dalvikvm: CPU point checks on the phone's ART. args: names.json vectors.json packsDir */
	public static void main(String[] a) throws Exception {
		SongNames N = new SongNames(new String(Files.readAllBytes(new File(a[0]).toPath()), StandardCharsets.UTF_8));
		System.out.println(N.logLine());
		long t0 = System.nanoTime();
		Report r = run(N, new File(a[1]), new File(a[2]), null, System.out::println);
		// the validator cases on THIS runtime's regex engine (Android's differs from the JVM's)
		Map<String, Object> v = MiniJson.obj(MiniJson.parse(new String(Files.readAllBytes(new File(a[1]).toPath()),
				StandardCharsets.UTF_8)));
		SongInputSpec spec = new SongInputSpec(N);
		int ok = 0, n = 0;
		for (Object o : MiniJson.arr(v.get("validator"))) {
			Map<String, Object> c = MiniJson.obj(o);
			List<String> want = new ArrayList<>();
			for (Object e : MiniJson.arr(c.get("errors"))) {
				want.add((String) e);
			}
			List<String> got = spec.validate((String) c.get("source"));
			n++;
			if (want.equals(got)) {
				ok++;
			} else {
				System.out.println("SongInput selfcheck FAIL validator case " + c.get("name") + ": want " + want + " got " + got);
			}
		}
		System.out.println("SongInput selfcheck validator cases: " + ok + "/" + n + " pass");
		System.out.println(r.line(String.format(Locale.US, "SongInput selfcheck CPU total (%.1f s)",
				(System.nanoTime() - t0) / 1e9)));
	}
}
