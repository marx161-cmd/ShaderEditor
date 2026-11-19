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
		return out;
	}

	@Test
	public void requestAndReadback() throws Exception {
		SongNames N = VectorsSupport.names();
		List<Job> jobs = jobs();
		DIR.mkdirs();
		try (PrintWriter w = new PrintWriter(new File(DIR, "selfcheck_request.txt"), "UTF-8")) {
			w.println("# SONG_SELFCHECK request: " + jobs.size() + " jobs (song_input_vectors.json)");
			for (Job j : jobs) {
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
		assertEquals("device jobs failed", 0, failedJobs);
		assertEquals("device self-check mismatches", 0, points.failed + scen.failed);
	}
}
