package com.termux.shadereditor.beat;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;

import org.junit.Test;

/**
 * P1 own tests for what the vectors do not exercise (song_input/README: builds, decimation, table
 * overflow) + exact half floats. The synthetic 21.7-min pack and its expected values come from the
 * REFERENCE implementation (gen_vectors.py Pack) via src/test/resources/songinput/make_synthetic.py.
 */
public class SongOwnTest {
	private static final String VENV_PY = "/home/comrade/builds/amd/shader-backdrop/analysis/rework/notes/venv/bin/python";

	/** Every half -> float exactly as the JDK's Float.float16ToFloat; floats -> half round-to-nearest-even. */
	@Test
	public void halfFloatsExact() throws Exception {
		Method toF, toH;
		try {
			toF = Float.class.getMethod("float16ToFloat", short.class);
			toH = Float.class.getMethod("floatToFloat16", float.class);
		} catch (NoSuchMethodException e) {
			System.out.println("SongInput test: JDK < 20, half float cross-check skipped");
			return;
		}
		int n = 0;
		for (int h = 0; h < 65536; h++) {
			float want = (Float) toF.invoke(null, (short) h);
			float got = Half.toFloat((short) h);
			assertTrue("half " + h, Float.floatToRawIntBits(want) == Float.floatToRawIntBits(got)
					|| (Float.isNaN(want) && Float.isNaN(got)));
			n++;
		}
		Random r = new Random(20261119);
		List<Float> probes = new ArrayList<>();
		for (int h = 0; h < 65536; h++) {       // every half, its neighbours and the exact midpoints
			float f = Half.toFloat((short) h);
			if (Float.isNaN(f) || Float.isInfinite(f)) {
				continue;
			}
			probes.add(f);
			probes.add(Math.nextUp(f));
			probes.add(Math.nextDown(f));
			float g = Half.toFloat((short) (h + 1));
			if (!Float.isNaN(g) && !Float.isInfinite(g) && Math.signum(g) == Math.signum(f)) {
				float mid = (float) ((f + (double) g) / 2.0);
				probes.add(mid);
				probes.add(Math.nextUp(mid));
				probes.add(Math.nextDown(mid));
			}
		}
		for (int i = 0; i < 2_000_000; i++) {
			probes.add(Float.intBitsToFloat(r.nextInt()));
		}
		probes.add(65504f);
		probes.add(65520f);
		probes.add(65519.996f);
		probes.add(Float.MAX_VALUE);
		probes.add(Float.MIN_VALUE);
		probes.add(-0f);
		for (float f : probes) {
			short want = (Short) toH.invoke(null, f);
			short got = Half.fromFloat(f);
			if (Float.isNaN(f)) {
				assertTrue(Float.isNaN(Half.toFloat(got)));
			} else {
				assertEquals("float " + f + " bits " + Integer.toHexString(Float.floatToRawIntBits(f)), want, got);
			}
			n++;
		}
		System.out.println("SongInput test: half floats " + n + "/" + n + " exact (JDK reference)");
	}

	/** Rule table_rows overflow: cut the note table with the most items, one row at a time; log it. */
	@Test
	public void tableOverflow() throws Exception {
		SongNames N = VectorsSupport.names();
		List<List<double[]>> items = new ArrayList<>();
		for (int T = 0; T < 19; T++) {
			items.add(new ArrayList<>());
		}
		int[] notes = {1500, 70_000, 69_000, 10, 60_000};      // tables 5..9 (1024 items per row)
		for (int k = 0; k < 5; k++) {
			for (int i = 0; i < notes[k]; i++) {
				items.get(5 + k).add(new double[]{i, i + 1, i, i + 1, 60, 0.5, 0, 0});
			}
		}
		for (int i = 0; i < 3000; i++) {
			items.get(0).add(new double[]{i * 0.1, i, 1, -20});
		}
		items.get(18).add(new double[64]);
		// rows: T0 2, T5 2, T6 69, T7 68, T8 1, T9 59, T18 1 = 202 + row 0 = 203 > 160 -> cut 43 rows
		SongModel.Packed p = SongModel.packTable(items, N, 160);
		assertTrue(p.rows <= 160);
		int[] counts = new int[19];
		for (int T = 0; T < 19; T++) {
			counts[T] = (int) p.dir[T][1];
		}
		// expected by hand: repeatedly cut the largest of 5..9 (ties lowest T) to (rows-1)*1024
		int[] want = notes.clone();
		int rows = 1 + 3 + 1 + 0;  // T0 (3000/2048 -> 2 rows) + facts 1 + row 0
		rows = 1 + 2 + 1;
		while (true) {
			int r = rows;
			for (int c : want) {
				r += (c + 1023) / 1024;
			}
			if (r <= 160) {
				break;
			}
			int best = 0;
			for (int k = 1; k < 5; k++) {
				if (want[k] > want[best]) {
					best = k;
				}
			}
			want[best] = ((want[best] + 1023) / 1024 - 1) * 1024;
		}
		for (int k = 0; k < 5; k++) {
			assertEquals("note table " + (5 + k), want[k], counts[5 + k]);
		}
		assertTrue(p.log != null && p.log.startsWith("table overflow"));
		// the kept items are the list heads, laid out by the normal rule
		int st = (int) p.dir[6][0];
		assertEquals(0f, p.data[(st * 2048) * 4], 0f);
		System.out.println("SongInput test: table overflow cut to " + p.rows + " rows; " + p.log);
	}

	private static File synth() throws Exception {
		File out = new File("build/tmp/songinput-synthetic");
		File exp = new File(out, "expected.json");
		File script = new File("src/test/resources/songinput/make_synthetic.py");
		File reference = new File(VectorsSupport.DIR, "gen_vectors.py");   // 2026-11-28: a rule change there
		if (exp.exists() && exp.lastModified() > script.lastModified()            // must rebuild the expected values
				&& exp.lastModified() > reference.lastModified()) {
			return out;
		}
		if (!new File(VENV_PY).canExecute()) {
			return null;
		}
		Process pr = new ProcessBuilder(VENV_PY, script.getAbsolutePath(), VectorsSupport.DIR, out.getAbsolutePath())
				.inheritIO().start();
		assertEquals("make_synthetic.py", 0, pr.waitFor());
		return out;
	}

	@Test
	public void syntheticLongPack() throws Exception {
		File dir = synth();
		if (dir == null) {
			System.out.println("SongInput test: reference venv missing, synthetic pack skipped");
			return;
		}
		SongNames N = VectorsSupport.names();
		Map<String, Object> e = MiniJson.obj(MiniJson.parse(new String(Files.readAllBytes(
				new File(dir, "expected.json").toPath()), StandardCharsets.UTF_8)));
		String stem = (String) e.get("stem");
		SongModel m = new SongModel(N, SongPack.open(new File(dir, stem + ".npz")), stem);
		m.prepareCurvesNow();
		m.prepareBands();
		VectorsSupport.Report r = new VectorsSupport.Report();
		r.checked++;
		if (m.tableRows != (int) MiniJson.num(e.get("rows"))) {
			r.fail("rows " + m.tableRows);
		}
		List<Object> dir2 = MiniJson.arr(e.get("dir"));
		for (int T = 0; T < 19; T++) {
			for (int k = 0; k < 4; k++) {
				r.checked++;
				if (MiniJson.num(MiniJson.arr(dir2.get(T)).get(k)) != m.dir[T][k]) {
					r.fail("dir " + T);
				}
			}
		}
		// table checksums (whole + per table), builds table 15 included
		Map<String, Object> ts = MiniJson.obj(e.get("table_sha"));
		r.checked++;
		if (!ts.get("whole_used_rows").equals(sha(m.table, 0, m.tableRows))) {
			r.fail("whole table checksum");
		}
		Map<String, Object> per = MiniJson.obj(ts.get("per_table_rows"));
		for (int T = 0; T < 19; T++) {
			int ipr = N.tables.get(T).itemsPerRow;
			int rows = ((int) m.dir[T][1] + ipr - 1) / ipr;
			Object w = per.get(String.valueOf(T));
			String g = rows == 0 ? null : sha(m.table, (int) m.dir[T][0], rows);
			r.checked++;
			if (w == null ? g != null : !w.equals(g)) {
				r.fail("table " + T + " checksum");
			}
		}
		assertEquals(2.0, m.dir[15][1], 0.0);    // two builds exercised
		// textures: facts + every texel (1 f16 ulp; u8 exact)
		checkCurves(r, "curves", MiniJson.obj(e.get("curves")), m.buildCurves(), new File(dir, "curves.f16"), m.curvesRate,
				m.curvesFrames);
		checkCurves(r, "curves200", MiniJson.obj(e.get("curves200")), m.buildCurves200(),
				new File(dir, "curves200.f16"), m.curves200Rate, m.curves200Frames);
		checkSpec(r, "spectrum", MiniJson.obj(e.get("spectrum")), m.buildSpectrum(false), new File(dir, "spectrum.u8"),
				m.spectrumRate, m.spectrumFrames);
		checkSpec(r, "spectrum200", MiniJson.obj(e.get("spectrum200")), m.buildSpectrum(true),
				new File(dir, "spectrum200.u8"), m.spectrum200Rate, m.spectrum200Frames);
		// now-values (incl. song_build_*, song_silence_*, entries, decimated texture facts)
		double[] v = new double[N.floats];
		double[] bands = new double[120];
		for (Object o : MiniJson.arr(e.get("points"))) {
			Map<String, Object> p = MiniJson.obj(o);
			double t = MiniJson.num(p.get("t"));
			m.eval(t, 1.0, v, bands);
			VectorsSupport.compareUniforms(r, "synthetic t=" + t, MiniJson.obj(p.get("uniforms")), v, N, false);
			List<Object> wb = MiniJson.arr(p.get("song_bands"));
			for (int b = 0; b < 120; b++) {
				r.checked++;
				if (!VectorsSupport.floatClose(MiniJson.num(wb.get(b)), bands[b])) {
					r.fail("synthetic t=" + t + " bands " + b);
				}
			}
		}
		SongInputsVectorsTest.summary("synthetic 21.7-min pack (decimation, builds, silence, entry)", r);
	}

	private static void checkCurves(VectorsSupport.Report r, String what, Map<String, Object> e, SongModel.CurveTex tex,
			File raw, double rate, double frames) throws Exception {
		r.checked += 4;
		if (MiniJson.num(e.get("rate")) != tex.rate || MiniJson.num(e.get("rate")) != rate) {
			r.fail(what + " rate " + tex.rate);
		}
		if (MiniJson.num(e.get("frames")) != tex.frames || MiniJson.num(e.get("frames")) != frames) {
			r.fail(what + " frames " + tex.frames);
		}
		ByteBuffer b = ByteBuffer.wrap(Files.readAllBytes(raw.toPath())).order(ByteOrder.LITTLE_ENDIAN);
		int exact = 0, ulp = 0;
		for (int c = 0; c < tex.channels; c++) {
			for (int k = 0; k < tex.frames; k++) {
				short want = b.getShort((c * tex.frames + k) * 2);
				short got = tex.data[(c * tex.rowsPerChannel + k / 2048) * 2048 + k % 2048];
				r.checked++;
				if (want == got) {
					exact++;
				} else if (VectorsSupport.halfClose(Half.toFloat(want), Half.toFloat(got))) {
					ulp++;
				} else {
					r.fail(what + " c" + c + " k" + k + " want " + Half.toFloat(want) + " got " + Half.toFloat(got));
				}
			}
		}
		System.out.println("SongInput test: " + what + " texels " + exact + " exact, " + ulp + " one f16 ulp apart");
	}

	private static void checkSpec(VectorsSupport.Report r, String what, Map<String, Object> e, SongModel.SpecTex tex,
			File raw, double rate, double frames) throws Exception {
		r.checked += 2;
		if (MiniJson.num(e.get("rate")) != tex.rate || MiniJson.num(e.get("rate")) != rate) {
			r.fail(what + " rate " + tex.rate);
		}
		if (MiniJson.num(e.get("frames")) != tex.frames || MiniJson.num(e.get("frames")) != frames) {
			r.fail(what + " frames " + tex.frames);
		}
		byte[] want = Files.readAllBytes(raw.toPath());
		for (int i = 0; i < tex.frames * 120; i++) {
			r.checked++;
			if (want[i] != tex.data[i]) {
				r.fail(what + " texel " + i);
			}
		}
	}

	private static String sha(float[] table, int row0, int rows) {
		ByteBuffer b = ByteBuffer.allocate(rows * 2048 * 16).order(ByteOrder.LITTLE_ENDIAN);
		for (int i = row0 * 2048 * 4; i < (row0 + rows) * 2048 * 4; i++) {
			b.putFloat(table[i]);
		}
		return SongNames.sha256Hex(b.array());
	}
}
