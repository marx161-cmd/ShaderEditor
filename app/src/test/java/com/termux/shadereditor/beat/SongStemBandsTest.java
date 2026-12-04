package com.termux.shadereditor.beat;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Map;

import org.junit.Test;

/**
 * names VERSION 2 (per-instrument bands, 2026-12-03): the phone's SongStemBands against the desktop reference
 * (gen_vectors.ref_stem_bands) on real side files of several songs -- src/test/resources/songinput/
 * stembands_vectors.json, made by make_stembands.py next to it. The two songs of song_input_vectors.json are
 * checked in SongInputsVectorsTest (whole uniform set, through SongModel).
 */
public class SongStemBandsTest {
	private static final File REF = new File("src/test/resources/songinput/stembands_vectors.json");

	@Test
	public void severalSongsMatchTheDesktopReference() throws Exception {
		SongNames N = VectorsSupport.names();
		Map<String, Object> doc = MiniJson.obj(MiniJson.parse(new String(Files.readAllBytes(REF.toPath()),
				StandardCharsets.UTF_8)));
		assertEquals("stembands_vectors.json was made with another names file", doc.get("names_sha256"),
				N.namesSha256);
		VectorsSupport.Report all = new VectorsSupport.Report();
		int songs = 0, pts = 0;
		for (Object so : MiniJson.arr(doc.get("songs"))) {
			Map<String, Object> s = MiniJson.obj(so);
			String stem = (String) s.get("stem");
			File side = new File(VectorsSupport.STEM_BANDS, stem + ".npz");
			if (!side.isFile() || side.length() != (long) MiniJson.num(s.get("side_bytes"))
					|| !VectorsSupport.sha256(side).equals(s.get("side_sha256"))) {
				System.out.println("STALE side file " + side + ": rerun make_stembands.py");
				continue;
			}
			long t0 = System.nanoTime();
			SongStemBands sb = SongStemBands.load(side);
			System.out.printf(java.util.Locale.US, "SongInput test: stembands %s: %d frames, %.0f ms, %.1f MB%n", stem,
					sb.frames, (System.nanoTime() - t0) / 1e6, sb.bytes / 1e6);
			Map<String, Object> nph = MiniJson.obj(s.get("phrases"));
			for (int k = 0; k < SongStemBands.STEMS.length; k++) {
				Object want = nph.get(SongStemBands.STEMS[k]);
				if (want != null) {
					all.checked++;
					if (sb.stems[k].phraseStart.length != (int) MiniJson.num(want)) {
						all.fail(stem + " " + SongStemBands.STEMS[k] + " phrases want " + want + " got "
								+ sb.stems[k].phraseStart.length);
					}
				}
			}
			double dur = MiniJson.num(s.get("duration_s"));
			double[] v = new double[N.floats];
			for (Object po : MiniJson.arr(s.get("points"))) {
				Map<String, Object> p = MiniJson.obj(po);
				double t = MiniJson.num(p.get("t"));
				SongStemBands.eval(sb, N, t, dur, v);
				VectorsSupport.compareUniforms(all, stem + " t=" + t, MiniJson.obj(p.get("uniforms")), v, N, false);
				pts++;
			}
			songs++;
		}
		SongInputsVectorsTest.summary("stembands: " + songs + " songs, " + pts + " points", all);
		assertTrue("fewer than 4 songs checked", songs >= 4);
	}

	/** A pack without a side file: every v2 name absent, song_stembands_known 0 (a shader keeps working). */
	@Test
	public void noSideFileIsAbsent() throws Exception {
		SongNames N = VectorsSupport.names();
		assertNull(SongStemBands.load(new File("build/tmp/no-such-side-file.npz")));
		double[] v = new double[N.floats];
		java.util.Arrays.fill(v, 123.0);
		SongStemBands.eval(null, N, 12.0, 100.0, v);
		assertEquals(0.0, v[N.off("song_stembands_known")], 0.0);
		for (SongNames.Uniform u : N.uniforms) {
			if (SongStemBands.isName(u.name) && !u.name.equals("song_stembands_known")) {
				for (int i = 0; i < u.floats(); i++) {
					assertEquals(u.name, u.absent, v[u.offset + i], 0.0);
				}
			}
		}
	}

	/** Exactly the names file's since=2 names are stemband names; declaring one asks the loader for the side file. */
	@Test
	public void namesAndNeeds() throws Exception {
		SongNames N = VectorsSupport.names();
		Map<String, Object> raw = MiniJson.obj(MiniJson.parse(new String(Files.readAllBytes(
				VectorsSupport.ASSET.toPath()), StandardCharsets.UTF_8)));
		int v2 = 0;
		for (Object o : MiniJson.arr(raw.get("uniforms"))) {
			Map<String, Object> u = MiniJson.obj(o);
			boolean since2 = MiniJson.num(u.get("since")) == 2.0;
			assertEquals((String) u.get("name"), since2, SongStemBands.isName((String) u.get("name")));
			v2 += since2 ? 1 : 0;
		}
		assertEquals(48, v2);
		SongPlan p = SongPlan.build(N, n -> n.equals("song_vocals_present"));
		assertTrue((p.needs & SongLoader.NEED_STEMBANDS) != 0);
		SongPlan q = SongPlan.build(N, n -> n.equals("song_vocals_level"));
		assertFalse((q.needs & SongLoader.NEED_STEMBANDS) != 0);
	}

	/** numpy.percentile 'linear' on small cases. */
	@Test
	public void percentileLikeNumpy() {
		assertEquals(3.88, SongStemBands.percentile(new double[]{1, 2, 3, 4}, 4, 96.0), 1e-12);
		assertEquals(2.5, SongStemBands.percentile(new double[]{4, 1, 3, 2}, 4, 50.0), 0.0);
		assertEquals(7.0, SongStemBands.percentile(new double[]{7}, 1, 98.0), 0.0);
	}
}
