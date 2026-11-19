package com.termux.shadereditor.beat;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

import java.io.File;
import java.io.PrintWriter;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The device half of the self-check (song_input/README.md step 2, "on the GPU"): writes the request the
 * phone's SONG_SELFCHECK intent executes (every point check of both packs, the self-check frames of
 * scenarios b / d / e), and -- when the phone's read-back file is present -- compares its 1024 floats per
 * job with the vectors (tolerances of the vectors file; selfcheck_alt accepted).
 * Files: build/songin/selfcheck_request.txt (written), build/songin/device.bin + device.txt (pulled from
 * the phone; absent = the comparison is skipped and says so).
 */
public class SongDeviceReadbackTest {
	private static final File DIR = new File("build/songin");

	private static final class Job {
		String label;
		String line;
		List<Object> want;
		Map<String, Object> alts;
		boolean jumpsCompared;
	}

	private static List<Job> jobs() throws Exception {
		Map<String, Object> v = VectorsSupport.vectors();
		List<Job> out = new ArrayList<>();
		Map<String, Object> pts = MiniJson.obj(v.get("points"));
		for (Object o : MiniJson.arr(v.get("packs"))) {
			Map<String, Object> id = MiniJson.obj(o);
			String stem = (String) id.get("stem");
			int i = 0;
			for (Object po : MiniJson.arr(pts.get(stem))) {
				Map<String, Object> p = MiniJson.obj(po);
				Job j = new Job();
				j.label = "point " + stem + " #" + (i++) + " t=" + p.get("t");
				j.line = "P\t" + j.label + "\t" + id.get("file") + "\t" + MiniJson.num(p.get("t"));
				j.want = MiniJson.arr(p.get("selfcheck"));
				j.alts = p.get("selfcheck_alt") == null ? null : MiniJson.obj(p.get("selfcheck_alt"));
				out.add(j);
			}
		}
		Map<String, Object> sc = MiniJson.obj(v.get("scenarios"));
		for (String name : new String[]{"b_seek", "d_song_change", "e_live"}) {
			Map<String, Object> s = MiniJson.obj(sc.get(name));
			for (Object o : MiniJson.arr(s.get("frames"))) {
				Map<String, Object> f = MiniJson.obj(o);
				if (!f.containsKey("selfcheck")) {
					continue;
				}
				Job j = new Job();
				j.label = "scenario " + name + " f" + f.get("frame");
				if (f.containsKey("live_inputs")) {
					Map<String, Object> li = MiniJson.obj(f.get("live_inputs"));
					double slow = MiniJson.num(MiniJson.obj(li.get("mix")).get("slow"));
					j.line = "L\t" + j.label + "\t" + slow + "\t" + MiniJson.write(li);
				} else {
					String stem = f.containsKey("song") ? (String) f.get("song") : (String) s.get("pack");
					j.line = "P\t" + j.label + "\t" + stem + ".npz\t" + MiniJson.num(f.get("t"));
				}
				j.want = MiniJson.arr(f.get("selfcheck"));
				j.alts = f.get("selfcheck_alt") == null ? null : MiniJson.obj(f.get("selfcheck_alt"));
				out.add(j);
			}
		}
		// the song that plays NOW by the real song clock, 6 frames 1.5 s apart (compared with the same pack on
		// comrade, evaluated at the song_time the shader received)
		for (int i = 0; i < 6; i++) {
			Job j = new Job();
			j.label = "playing now #" + i;
			j.line = "S\t" + j.label;
			out.add(j);
			if (i < 5) {
				Job w = new Job();
				w.line = "W\twait\t1500";
				out.add(w);
			}
		}
		return out;
	}

	@Test
	public void requestAndReadback() throws Exception {
		SongNames N = VectorsSupport.names();
		List<Job> all = jobs();
		List<Job> jobs = new ArrayList<>();
		for (Job j : all) {
			if (j.label != null) {
				jobs.add(j);          // W lines write no record
			}
		}
		DIR.mkdirs();
		try (PrintWriter w = new PrintWriter(new File(DIR, "selfcheck_request.txt"), "UTF-8")) {
			w.println("# SONG_SELFCHECK request: " + jobs.size() + " jobs (song_input_vectors.json)");
			for (Job j : all) {
				w.println(j.line);
			}
		}
		System.out.println("device self-check request: " + jobs.size() + " jobs -> " + new File(DIR,
				"selfcheck_request.txt").getAbsolutePath());
		File bin = new File(DIR, "device.bin");
		if (!bin.exists()) {
			System.out.println("device self-check: no " + bin + " (run SONG_SELFCHECK on the phone and pull it) -- SKIPPED");
			return;
		}
		byte[] raw = Files.readAllBytes(bin.toPath());
		assertEquals("one 1024-float record per job", jobs.size() * 4096L, raw.length);
		ByteBuffer b = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
		int jumpsIdx = -1, idx = 0;
		for (Map<String, Object> e : N.selfcheckLayout) {
			if ("song_jumps".equals(e.get("u"))) {
				jumpsIdx = idx;
			}
			idx++;
		}
		List<String> status = new ArrayList<>();
		File txt = new File(DIR, "device.txt");
		if (txt.exists()) {
			for (String l : Files.readAllLines(txt.toPath())) {
				if (!l.startsWith("#")) {
					status.add(l);
				} else {
					System.out.println("device self-check " + l);
				}
			}
		}
		SongVectorsCheck.Report live = new SongVectorsCheck.Report();
		int liveJobs = 0, liveSkipped = 0;
		SongVectorsCheck.Report points = new SongVectorsCheck.Report(), scen = new SongVectorsCheck.Report();
		int failedJobs = 0;
		double[] got = new double[1024];
		for (int k = 0; k < jobs.size(); k++) {
			Job j = jobs.get(k);
			boolean nan = false;
			for (int i = 0; i < 1024; i++) {
				got[i] = b.getFloat((k * 1024 + i) * 4);
			}
			nan = Double.isNaN(got[0]) && Double.isNaN(got[1]);
			if (j.want == null) {                     // "playing now": the real clock + the playing song's pack
				String st = k < status.size() ? status.get(k) : "";
				if (nan) {
					liveSkipped++;
					System.out.println("device self-check " + j.label + ": no cached song was playing -- not compared ("
							+ st + ")");
					continue;
				}
				String pack = null;
				for (String part : st.split("\t")) {
					if (part.startsWith("pack=")) {
						pack = part.substring(5);
					}
				}
				File pf = new File(VectorsSupport.PACKS, pack + ".npz");
				SongModel m = new SongModel(N, SongPack.open(pf), pack);
				m.prepareCurvesNow();
				m.prepareBands();
				VectorsSupport.Gpu gpu = new VectorsSupport.Gpu(m.table, m.tableRows, m.buildCurves(),
						m.buildSpectrum(false), m.buildCurves200(), m.buildSpectrum(true));
				double t = got[N.off("song_time")];     // row 0 = the uniforms in names-file order
				double[] vals = new double[N.floats];
				double[] bands = new double[120];
				m.eval(t, 1.0, vals, bands);
				vals[N.off("song_jumps")] = got[jumpsIdx];
				double[] want = VectorsSupport.selfcheck(N, vals, bands, gpu);
				// The phone evaluated at its float64 heard time; only the float32 song_time comes back. So a texel
				// also passes when it lies between the evaluations half a float32 step before and after (+ tolerance).
				double h = Math.ulp((float) t) / 2.0;
				double[][] side = new double[2][];
				for (int q = 0; q < 2; q++) {
					double[] v2 = new double[N.floats];
					double[] b2 = new double[120];
					m.eval(t + (q == 0 ? -h : h), 1.0, v2, b2);
					v2[N.off("song_jumps")] = got[jumpsIdx];
					v2[N.off("song_time")] = t;
					side[q] = VectorsSupport.selfcheck(N, v2, b2, gpu);
				}
				List<Object> wl = new ArrayList<>();
				for (int i = 0; i < want.length; i++) {
					double lo = Math.min(want[i], Math.min(side[0][i], side[1][i])) - 1e-4;
					double hi = Math.max(want[i], Math.max(side[0][i], side[1][i])) + 1e-4;
					wl.add(got[i] >= lo && got[i] <= hi && lo < hi - 2e-4 ? (Object) got[i] : (Object) want[i]);
				}
				SongVectorsCheck.Report one = new SongVectorsCheck.Report();
				SongVectorsCheck.compareSelfcheck(one, j.label, N, wl, null, got);
				live.merge(one);
				liveJobs++;
				int ck = N.off("song_cursor"), cs = ck + 1;
				System.out.println(String.format(java.util.Locale.US, "device self-check %s: %s at song_time %.3f s: "
						+ "next kick in %.3f s (item %d), next snare in %.3f s (item %d), bar %d, %d/%d texels equal the pack"
						+ " | %s", j.label, pack, t, got[N.off("song_kick_in")], (int) got[ck], got[N.off("song_snare_in")],
						(int) got[cs], (int) got[N.off("song_bar")], one.checked - one.failed, one.checked, st));
				continue;
			}
			if (nan) {
				failedJobs++;
				(j.label.startsWith("point") ? points : scen).fail(j.label + ": the device job failed (NaN record)");
				continue;
			}
			// song_jumps is the device session's own counter (every job is a seek or a song change there):
			// not compared here (README: null at points); its rule is JVM-tested (scenarios a-d, SongClockIndexTest)
			List<Object> want = new ArrayList<>(j.want);
			if (jumpsIdx >= 0) {
				want.set(jumpsIdx, got[jumpsIdx]);
			}
			SongVectorsCheck.compareSelfcheck(j.label.startsWith("point") ? points : scen, j.label, N, want, j.alts, got);
		}
		System.out.println("device self-check " + points.line("GPU read-back, point checks (values)"));
		System.out.println("device self-check " + scen.line("GPU read-back, scenarios b/d/e (values)"));
		for (String f : points.fails) {
			System.out.println("device self-check FAIL " + f);
		}
		for (String f : scen.fails) {
			System.out.println("device self-check FAIL " + f);
		}
		System.out.println("device self-check " + live.line("GPU read-back, the song playing now by the real clock ("
				+ liveJobs + " frames, " + liveSkipped + " without a cached song)"));
		for (String f : live.fails) {
			System.out.println("device self-check FAIL " + f);
		}
		assertEquals("device jobs failed", 0, failedJobs);
		assertEquals("device self-check mismatches", 0, points.failed + scen.failed + live.failed);
	}
}
