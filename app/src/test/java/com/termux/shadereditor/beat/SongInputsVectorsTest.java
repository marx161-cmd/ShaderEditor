package com.termux.shadereditor.beat;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;

import org.junit.Test;

/**
 * SONG_INPUT_SPEC.md P1 check: every point check, table checksum, scenario a-e and validator case of
 * song_input_vectors.json, against the plain-Java song layer (SongPack / SongModel / SongInputs /
 * SongInputSpec). Prints one summary line per part (pass counts).
 */
public class SongInputsVectorsTest {
	private static final String HEX = "Muse - Hexagons", TRI = "tricot - 18, 19";

	@Test
	public void namesFile() throws Exception {
		SongNames N = VectorsSupport.names();
		Map<String, Object> v = VectorsSupport.vectors();
		String fileSha = SongNames.sha256Hex(Files.readAllBytes(VectorsSupport.ASSET.toPath()));
		assertEquals("asset copy of song_input_names.json differs from the vectors' names file", v.get(
				"names_file_sha256"), fileSha);
		assertEquals(v.get("names_sha256"), N.computeNamesSha256());
		assertEquals(N.namesSha256, N.computeNamesSha256());
		assertEquals(345, N.floats);       // names v2 (2026-12-03): 242 v1 floats + 103 per-instrument band floats
		assertEquals(2, N.version);
		System.out.println(N.logLine() + " (file sha256 " + fileSha.substring(0, 16) + ")");
	}

	@Test
	public void pointChecks() throws Exception {
		SongNames N = VectorsSupport.names();
		Map<String, Object> points = MiniJson.obj(VectorsSupport.vectors().get("points"));
		VectorsSupport.Report all = new VectorsSupport.Report();
		int npts = 0;
		for (String stem : points.keySet()) {
			SongModel m = VectorsSupport.model(stem);
			if (m == null) {
				continue;
			}
			VectorsSupport.Gpu gpu = gpu(m);
			double[] v = new double[N.floats];
			double[] bands = new double[120];
			for (Object o : MiniJson.arr(points.get(stem))) {
				Map<String, Object> p = MiniJson.obj(o);
				double t = MiniJson.num(p.get("t"));
				String where = stem + " t=" + t;
				m.eval(t, 1.0, v, bands);
				VectorsSupport.Report r = new VectorsSupport.Report();
				VectorsSupport.compareUniforms(r, where, MiniJson.obj(p.get("uniforms")), v, N, false);
				List<Object> wb = MiniJson.arr(p.get("song_bands"));
				for (int b = 0; b < 120; b++) {
					r.checked++;
					if (!VectorsSupport.floatClose(MiniJson.num(wb.get(b)), bands[b])) {
						r.fail(where + " song_bands[" + b + "] want " + wb.get(b) + " got " + bands[b]);
					}
				}
				List<Object> dir = MiniJson.arr(p.get("directory"));
				for (int T = 0; T < 19; T++) {
					float[] d = gpu.fetch(T, 0);
					List<Object> w = MiniJson.arr(dir.get(T));
					for (int k = 0; k < 4; k++) {
						r.checked++;
						if (MiniJson.num(w.get(k)) != d[k]) {
							r.fail(where + " dir[" + T + "][" + k + "]");
						}
					}
				}
				Map<String, Object> items = MiniJson.obj(p.get("items"));
				for (int T = 0; T < 18; T++) {
					Map<String, Object> it = MiniJson.obj(items.get(String.valueOf(T)));
					int first = (int) MiniJson.num(it.get("first_index"));
					List<Object> has = MiniJson.arr(it.get("has"));
					List<Object> its = MiniJson.arr(it.get("items"));
					for (int n = 0; n < 4; n++) {
						r.checked++;
						if (gpu.has(T, first + n) != (Boolean) has.get(n)) {
							r.fail(where + " has T" + T + " i" + (first + n));
						}
						List<Object> texels = MiniJson.arr(its.get(n));
						for (int k = 0; k < texels.size(); k++) {
							float[] got = gpu.item(T, first + n, k);
							List<Object> w = MiniJson.arr(texels.get(k));
							for (int c = 0; c < 4; c++) {
								r.checked++;
								double wv = MiniJson.num(w.get(c));
								if (!(wv == got[c] || VectorsSupport.floatClose(wv, got[c]))) {
									r.fail(where + " item T" + T + " i" + (first + n) + " k" + k + " c" + c + " want " + wv
											+ " got " + got[c]);
								}
							}
						}
					}
				}
				for (Object cp : MiniJson.arr(p.get("curve_probes"))) {
					Map<String, Object> c = MiniJson.obj(cp);
					double got = VectorsSupport.curveRead(gpu.curves, (int) MiniJson.num(c.get("c")), (float) t,
							v[N.off("song_curves_rate")], v[N.off("song_curves_frames")], 0.0);
					r.checked++;
					if (!altOk(c, got, true)) {
						r.fail(where + " curve " + c + " got " + got);
					}
				}
				for (Object sp : MiniJson.arr(p.get("spectrum_probes"))) {
					Map<String, Object> c = MiniJson.obj(sp);
					double got = VectorsSupport.specRead(gpu.spec, (int) MiniJson.num(c.get("band")), (float) t,
							v[N.off("song_spectrum_rate")], v[N.off("song_spectrum_frames")]);
					r.checked++;
					if (!altOk(c, got, false)) {
						r.fail(where + " spectrum " + c + " got " + got);
					}
				}
				double[] sc = VectorsSupport.selfcheck(N, v, bands, gpu);
				VectorsSupport.compareSelfcheck(r, where, N, MiniJson.arr(p.get("selfcheck")),
						MiniJson.obj(p.get("selfcheck_alt")), sc);
				all.merge(r);
				npts++;
			}
		}
		summary("point checks: " + npts + " points", all);
	}

	private static boolean altOk(Map<String, Object> c, double got, boolean half) {
		double w = MiniJson.num(c.get("value"));
		if (half ? VectorsSupport.halfClose(w, got) : Math.abs(w - got) <= 1e-6) {
			return true;
		}
		Object alt = c.get("alt");
		if (alt != null) {
			for (Object a : MiniJson.arr(alt)) {
				if (half ? VectorsSupport.halfClose(MiniJson.num(a), got) : Math.abs(MiniJson.num(a) - got) <= 1e-6) {
					return true;
				}
			}
		}
		return false;
	}

	private static final Map<String, VectorsSupport.Gpu> gpus = new java.util.HashMap<>();

	static synchronized VectorsSupport.Gpu gpu(SongModel m) throws IOException {
		VectorsSupport.Gpu g = gpus.get(m.stem);
		if (g == null) {
			g = new VectorsSupport.Gpu(m.table, m.tableRows, m.buildCurves(), m.buildSpectrum(false),
					m.buildCurves200(), m.buildSpectrum(true));
			gpus.put(m.stem, g);
		}
		return g;
	}

	@Test
	public void tableChecksums() throws Exception {
		SongNames N = VectorsSupport.names();
		Map<String, Object> tabs = MiniJson.obj(VectorsSupport.vectors().get("tables"));
		int ok = 0, n = 0;
		for (String stem : tabs.keySet()) {
			SongModel m = VectorsSupport.model(stem);
			if (m == null) {
				continue;
			}
			Map<String, Object> want = MiniJson.obj(tabs.get(stem));
			assertEquals(stem + " rows", (int) MiniJson.num(want.get("rows")), m.tableRows);
			n++;
			if (want.get("whole_used_rows").equals(sha(m.table, 0, m.tableRows))) {
				ok++;
			} else {
				System.out.println("whole table checksum differs: " + stem);
			}
			Map<String, Object> per = MiniJson.obj(want.get("per_table_rows"));
			for (int T = 0; T < 19; T++) {
				Object w = per.get(String.valueOf(T));
				int st = (int) m.dir[T][0], cnt = (int) m.dir[T][1];
				int ipr = N.tables.get(T).itemsPerRow;
				int rows = (cnt + ipr - 1) / ipr;
				n++;
				String got = rows == 0 ? null : sha(m.table, st, rows);
				if (w == null ? got == null : w.equals(got)) {
					ok++;
				} else {
					System.out.println("table " + T + " checksum differs: " + stem);
				}
			}
		}
		System.out.println("SongInput test: table checksums " + ok + "/" + n + " equal");
		assertEquals(n, ok);
	}

	private static String sha(float[] table, int row0, int rows) {
		ByteBuffer b = ByteBuffer.allocate(rows * 2048 * 16).order(ByteOrder.LITTLE_ENDIAN);
		for (int i = row0 * 2048 * 4; i < (row0 + rows) * 2048 * 4; i++) {
			b.putFloat(table[i]);
		}
		return SongNames.sha256Hex(b.array());
	}

	// ------------------------------------------------------------------ scenarios

	@Test
	public void scenarioA() throws Exception {
		SongNames N = VectorsSupport.names();
		Map<String, Object> s = MiniJson.obj(MiniJson.obj(VectorsSupport.vectors().get("scenarios")).get("a_play"));
		SongModel m = VectorsSupport.model((String) s.get("pack"));
		if (m == null) {
			return;
		}
		SongInputs si = new SongInputs(N);
		SongInputs.Session ses = si.newSession();
		SongInputs.LiveInputs none = new SongInputs.LiveInputs();
		VectorsSupport.Report r = new VectorsSupport.Report();
		List<Object> curs = MiniJson.arr(s.get("cursors"));
		Map<Integer, Map<String, Object>> full = new java.util.HashMap<>();
		for (Object o : MiniJson.arr(s.get("full"))) {
			full.put((int) MiniJson.num(MiniJson.obj(o).get("frame")), MiniJson.obj(o));
		}
		double j0 = 0;
		int co = N.off("song_cursor"), so = N.off("song_sounding");
		for (int f = 0; f <= 1800; f++) {
			double t = f / 60.0;
			SongInputs.Frame fr = ses.frame(f / 60.0, HEX, t, true, m, none, false);
			if (f == 0) {
				j0 = ses.jumps();
			}
			List<Object> w = MiniJson.arr(curs.get(f));
			for (int k = 0; k < 23; k++) {
				double g = k < 18 ? fr.values[co + k] : fr.values[so + k - 18];
				r.checked++;
				if (MiniJson.num(w.get(k)) != g) {
					r.fail("a f" + f + " cursor " + k);
				}
			}
			r.checked++;
			if (ses.jumps() - j0 != 0) {
				r.fail("a f" + f + " jumps");
			}
			if (full.containsKey(f)) {
				Map<String, Object> u = new java.util.HashMap<>(MiniJson.obj(full.get(f).get("uniforms")));
				u.remove("song_jumps");     // compared as the delta above
				VectorsSupport.compareUniforms(r, "a f" + f, u, fr.values, N, false);
			}
		}
		summary("scenario a (play 0-30 s, 1801 frames)", r);
	}

	@Test
	public void scenarioB() throws Exception {
		SongNames N = VectorsSupport.names();
		Map<String, Object> s = MiniJson.obj(MiniJson.obj(VectorsSupport.vectors().get("scenarios")).get("b_seek"));
		SongModel m = VectorsSupport.model((String) s.get("pack"));
		if (m == null) {
			return;
		}
		VectorsSupport.Gpu gpu = gpu(m);
		SongInputs.Session ses = new SongInputs(N).newSession();
		SongInputs.LiveInputs none = new SongInputs.LiveInputs();
		VectorsSupport.Report r = new VectorsSupport.Report();
		double j0 = 0;
		int co = N.off("song_cursor"), so = N.off("song_sounding");
		for (Object o : MiniJson.arr(s.get("frames"))) {
			Map<String, Object> fw = MiniJson.obj(o);
			int f = (int) MiniJson.num(fw.get("frame"));
			double t = MiniJson.num(fw.get("t"));
			SongInputs.Frame fr = ses.frame(f / 60.0, HEX, t, true, m, none, true);
			if (f == 0) {
				j0 = ses.jumps();
			}
			r.checked++;
			if (ses.jumps() - j0 != MiniJson.num(fw.get("song_jumps_delta"))) {
				r.fail("b f" + f + " jumps " + (ses.jumps() - j0));
			}
			if (fw.containsKey("uniforms")) {
				Map<String, Object> u = new java.util.HashMap<>(MiniJson.obj(fw.get("uniforms")));
				u.remove("song_jumps");
				VectorsSupport.compareUniforms(r, "b f" + f, u, fr.values, N, false);
			}
			if (fw.containsKey("selfcheck")) {
				double[] sc = VectorsSupport.selfcheck(N, fr.values, fr.bands, gpu);
				sc[N.off("song_jumps")] = MiniJson.num(MiniJson.arr(fw.get("selfcheck")).get(N.off("song_jumps")));
				VectorsSupport.compareSelfcheck(r, "b f" + f, N, MiniJson.arr(fw.get("selfcheck")),
						MiniJson.obj(fw.get("selfcheck_alt")), sc);
			}
			if (fw.containsKey("cursors")) {
				List<Object> w = MiniJson.arr(fw.get("cursors"));
				for (int k = 0; k < 23; k++) {
					r.checked++;
					if (MiniJson.num(w.get(k)) != (k < 18 ? fr.values[co + k] : fr.values[so + k - 18])) {
						r.fail("b f" + f + " cursor " + k);
					}
				}
			}
		}
		summary("scenario b (seek 30 -> 200 s)", r);
	}

	@Test
	public void scenarioC() throws Exception {
		SongNames N = VectorsSupport.names();
		Map<String, Object> s = MiniJson.obj(MiniJson.obj(VectorsSupport.vectors().get("scenarios")).get("c_pause"));
		SongModel m = VectorsSupport.model((String) s.get("pack"));
		if (m == null) {
			return;
		}
		SongInputs.Session ses = new SongInputs(N).newSession();
		SongInputs.LiveInputs none = new SongInputs.LiveInputs();
		VectorsSupport.Report r = new VectorsSupport.Report();
		Map<Integer, Map<String, Object>> want = new java.util.HashMap<>();
		for (Object o : MiniJson.arr(s.get("frames"))) {
			want.put((int) MiniJson.num(MiniJson.obj(o).get("frame")), MiniJson.obj(o));
		}
		double j0 = 0;
		for (int f = 0; f <= 420; f++) {
			double t;
			boolean pl;
			if (f <= 60) {
				t = 5.0 + f / 60.0;
				pl = true;
			} else if (f <= 360) {
				t = 6.0;
				pl = false;
			} else {
				t = 6.0 + (f - 360) / 60.0;
				pl = true;
			}
			SongInputs.Frame fr = ses.frame(f / 60.0, HEX, t, pl, m, none, false);
			if (f == 0) {
				j0 = ses.jumps();
			}
			r.checked++;
			if (ses.jumps() != j0) {
				r.fail("c f" + f + " jump");
			}
			Map<String, Object> w = want.get(f);
			if (w != null) {
				Map<String, Object> u = new java.util.HashMap<>(MiniJson.obj(w.get("uniforms")));
				u.remove("song_jumps");
				VectorsSupport.compareUniforms(r, "c f" + f, u, fr.values, N, false);
			}
		}
		summary("scenario c (pause 5 s, resume)", r);
	}

	static void nothingLive(SongInputs.LiveInputs in, double t) {
		in.clear();
		in.t = t;
		in.changeAge = t;
	}

	static void fromJson(SongInputs.LiveInputs in, Map<String, Object> j) {
		in.clear();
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
	}

	@Test
	public void scenarioD() throws Exception {
		SongNames N = VectorsSupport.names();
		Map<String, Object> s = MiniJson.obj(MiniJson.obj(VectorsSupport.vectors().get("scenarios")).get(
				"d_song_change"));
		SongModel hex = VectorsSupport.model(HEX), tri = VectorsSupport.model(TRI);
		if (hex == null || tri == null) {
			return;
		}
		SongInputs.Session ses = new SongInputs(N).newSession();
		SongInputs.LiveInputs in = new SongInputs.LiveInputs();
		VectorsSupport.Report r = new VectorsSupport.Report();
		Map<Integer, Map<String, Object>> want = new java.util.HashMap<>();
		for (Object o : MiniJson.arr(s.get("frames"))) {
			want.put((int) MiniJson.num(MiniJson.obj(o).get("frame")), MiniJson.obj(o));
		}
		double j0 = 0;
		for (int f = 0; f <= 120; f++) {
			double wall = f / 60.0;
			SongInputs.Frame fr;
			if (f < 60) {
				nothingLive(in, 0);
				fr = ses.frame(wall, HEX, 100.0 + f / 60.0, true, hex, in, true);
			} else if (f < 66) {
				double tt = (f - 60) / 60.0;
				ses.track(wall, TRI, tt, true);   // the song is known (and changed) before its pack is ready
				double lt = ses.liveTime(wall);
				r.checked++;
				if (!VectorsSupport.floatClose(tt, lt)) {
					r.fail("d f" + f + " live clock " + lt);
				}
				nothingLive(in, lt);
				Map<String, Object> w = want.get(f);
				if (w != null) {
					SongInputs.LiveInputs ref = new SongInputs.LiveInputs();
					fromJson(ref, MiniJson.obj(w.get("live_inputs")));
					r.checked++;
					if (!VectorsSupport.floatClose(ref.t, in.t) || ref.running || !VectorsSupport.floatClose(ref.changeAge, in.changeAge)) {
						r.fail("d f" + f + " live inputs differ from the vectors'");
					}
				}
				fr = ses.frame(wall, TRI, tt, true, null, in, true);
			} else {
				nothingLive(in, 0);
				fr = ses.frame(wall, TRI, (f - 60) / 60.0, true, tri, in, true);
			}
			if (f == 0) {
				j0 = ses.jumps();
			}
			Map<String, Object> w = want.get(f);
			if (w == null) {
				continue;
			}
			r.checked++;
			if (ses.jumps() - j0 != MiniJson.num(w.get("song_jumps_delta"))) {
				r.fail("d f" + f + " jumps " + (ses.jumps() - j0));
			}
			Map<String, Object> u = new java.util.HashMap<>(MiniJson.obj(w.get("uniforms")));
			u.remove("song_jumps");
			VectorsSupport.compareUniforms(r, "d f" + f, u, fr.values, N, false);
			if (w.containsKey("selfcheck")) {
				VectorsSupport.Gpu g = fr.cached ? gpu(fr.model)
						: new VectorsSupport.Gpu(fr.live.data, SongInputs.LiveTable.ROWS, null, null, null, null);
				double[] vals = fr.values.clone();
				vals[N.off("song_jumps")] = MiniJson.num(MiniJson.obj(w.get("uniforms")).get("song_jumps"));
				double[] sc = VectorsSupport.selfcheck(N, vals, fr.bands, g);
				VectorsSupport.compareSelfcheck(r, "d f" + f, N, MiniJson.arr(w.get("selfcheck")),
						MiniJson.obj(w.get("selfcheck_alt")), sc);
				compareDirectory(r, "d f" + f, MiniJson.arr(w.get("directory")), g);
			}
		}
		summary("scenario d (song change, pack not ready until f66)", r);
	}

	static void compareDirectory(VectorsSupport.Report r, String where, List<Object> dir, VectorsSupport.Gpu g) {
		for (int T = 0; T < 19; T++) {
			float[] d = g.fetch(T, 0);
			List<Object> w = MiniJson.arr(dir.get(T));
			for (int k = 0; k < 4; k++) {
				r.checked++;
				if (MiniJson.num(w.get(k)) != d[k]) {
					r.fail(where + " dir[" + T + "][" + k + "] want " + w.get(k) + " got " + d[k]);
				}
			}
		}
	}

	@Test
	public void scenarioE() throws Exception {
		SongNames N = VectorsSupport.names();
		Map<String, Object> s = MiniJson.obj(MiniJson.obj(VectorsSupport.vectors().get("scenarios")).get("e_live"));
		SongInputs.Session ses = new SongInputs(N).newSession();
		SongInputs.LiveInputs in = new SongInputs.LiveInputs();
		VectorsSupport.Report r = new VectorsSupport.Report();
		Map<Integer, Map<String, Object>> want = new java.util.HashMap<>();
		for (Object o : MiniJson.arr(s.get("frames"))) {
			want.put((int) MiniJson.num(MiniJson.obj(o).get("frame")), MiniJson.obj(o));
		}
		double j0 = 0;
		double[][] kickDef = {{1.0, 0.7}, {1.5, 0.9}, {2.25, 0.5}};
		double[] secVals = {0.5, 0.4, 0.3, 0.6, 0.7, 0.2, 0.9, 0.1};
		for (int f = 0; f <= 210; f++) {
			double wall = f / 60.0;
			double t = ses.liveTime(wall);
			// the scripted live inputs of the scenario text (our own construction, checked against the vectors')
			in.clear();
			in.t = t;
			in.running = t >= 0.5;
			in.count = in.running ? (t - 0.5) * 2.0 : 0.0;
			in.bpm = in.running ? 120.0 : 0.0;
			in.conf = in.running ? (t >= 3.0 ? 0.1 : 0.8) : 0.0;
			in.rms = t < 2.0 ? 0.2 : 0.6;
			in.rmsRaw = in.rms * 1.1;
			for (double[] k : kickDef) {
				if (k[0] <= t + 1e-12) {
					in.kicks.add(new double[]{k[0], k[1], k[0] >= 0.5 ? (k[0] - 0.5) * 2.0 : -1.0});
				}
			}
			boolean changed = t >= 2.0 - 1e-12;
			in.changes = changed ? 1 : 0;
			in.changeAge = changed ? t - 2.0 : t;
			if (changed) {
				System.arraycopy(secVals, 0, in.sec, 0, 8);
				in.changeList.add(new double[]{2.0, 3.0});
			}
			double[] cur = {0.11, 0.22, 0.33, 0.44, 0.55, 0.66};
			System.arraycopy(cur, 0, in.cur, 0, 6);
			for (int b = 0; b < 120; b++) {
				in.bands[b] = (b % 10) / 10.0;
			}
			SongInputs.Frame fr = ses.frame(wall, null, t, in.running, null, in, true);
			if (f == 0) {
				j0 = ses.jumps();
			}
			Map<String, Object> w = want.get(f);
			if (w == null) {
				continue;
			}
			SongInputs.LiveInputs ref = new SongInputs.LiveInputs();
			Map<String, Object> li = MiniJson.obj(w.get("live_inputs"));
			fromJson(ref, li);
			double refSlow = MiniJson.num(MiniJson.obj(li.get("mix")).get("slow"));
			r.checked++;
			if (!VectorsSupport.floatClose(refSlow, fr.values[N.off("song_mix_level_slow")])) {
				r.fail("e f" + f + " slow EMA want " + refSlow + " got " + fr.values[N.off("song_mix_level_slow")]);
			}
			r.checked++;
			if (ses.jumps() != j0) {
				r.fail("e f" + f + " jumps");
			}
			Map<String, Object> u = new java.util.HashMap<>(MiniJson.obj(w.get("uniforms")));
			u.remove("song_jumps");
			VectorsSupport.compareUniforms(r, "e f" + f, u, fr.values, N, false);
			VectorsSupport.Gpu g = new VectorsSupport.Gpu(fr.live.data, SongInputs.LiveTable.ROWS, null, null, null,
					null);
			compareDirectory(r, "e f" + f, MiniJson.arr(w.get("directory")), g);
			Map<String, Object> items = MiniJson.obj(w.get("items"));
			for (int T = 0; T < 18; T++) {
				Map<String, Object> it = MiniJson.obj(items.get(String.valueOf(T)));
				int first = (int) MiniJson.num(it.get("first_index"));
				List<Object> its = MiniJson.arr(it.get("items"));
				for (int n = 0; n < 4; n++) {
					List<Object> texels = MiniJson.arr(its.get(n));
					for (int k = 0; k < texels.size(); k++) {
						float[] got = g.item(T, first + n, k);
						List<Object> wv = MiniJson.arr(texels.get(k));
						for (int c = 0; c < 4; c++) {
							r.checked++;
							if (!VectorsSupport.floatClose(MiniJson.num(wv.get(c)), got[c])) {
								r.fail("e f" + f + " item T" + T + " i" + (first + n) + " k" + k + " c" + c);
							}
						}
					}
				}
			}
			double[] vals = fr.values.clone();
			vals[N.off("song_jumps")] = 0;
			double[] sc = VectorsSupport.selfcheck(N, vals, fr.bands, g);
			VectorsSupport.compareSelfcheck(r, "e f" + f, N, MiniJson.arr(w.get("selfcheck")),
					MiniJson.obj(w.get("selfcheck_alt")), sc);
		}
		summary("scenario e (live mode, scripted inputs)", r);
	}

	@Test
	public void validator() throws Exception {
		SongNames N = VectorsSupport.names();
		SongInputSpec spec = new SongInputSpec(N);
		int ok = 0, n = 0;
		for (Object o : MiniJson.arr(VectorsSupport.vectors().get("validator"))) {
			Map<String, Object> c = MiniJson.obj(o);
			List<String> got = spec.validate((String) c.get("source"));
			List<Object> want = MiniJson.arr(c.get("errors"));
			n++;
			if (got.equals(want)) {
				ok++;
			} else {
				System.out.println("validator case '" + c.get("case") + "': want " + want + " got " + got);
			}
		}
		System.out.println("SongInput test: validator " + ok + "/" + n + " cases");
		assertEquals(n, ok);
	}

	static void summary(String what, VectorsSupport.Report r) {
		System.out.println("SongInput test: " + what + ": " + (r.checked - r.failed) + "/" + r.checked
				+ " values pass");
		for (String f : r.fails) {
			System.out.println("  FAIL " + f);
		}
		assertTrue(what + ": " + r.failed + " failures", r.failed == 0 && r.checked > 0);
	}

	@Test
	public void packsPresent() {
		assertNotNull(new File(VectorsSupport.PACKS).list());
	}
}
