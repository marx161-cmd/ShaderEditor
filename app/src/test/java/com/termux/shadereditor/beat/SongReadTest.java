package com.termux.shadereditor.beat;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.Test;

/**
 * The phone half of the `// READ` reader's proof (analysis/song_read/SONG_READ.md): the SAME declarations and the
 * SAME song at the SAME times as the desktop test (analysis/song_read/test_song_read.py), which wrote
 * src/test/resources/songread/fixture.json from its own independent numpy reference.
 */
public class SongReadTest {
	private static final String SONG = "Green Day - Westbound Sign";
	private static final String PACKS = System.getProperty("songinput.packs",
			System.getProperty("user.home") + "/.local/share/shader-backdrop/features_v2");

	private Map<String, Object> fixture() throws Exception {
		try (InputStream in = getClass().getClassLoader().getResourceAsStream("songread/fixture.json")) {
			assertTrue("fixture.json missing (run: python3 analysis/song_read/test_song_read.py --fixture)", in != null);
			String s = new String(in.readAllBytes(), StandardCharsets.UTF_8);
			return MiniJson.obj(MiniJson.parse(s));
		}
	}

	private SongNames names() throws Exception {
		File asset = new File("src/main/assets/song_input_names.json");
		return new SongNames(new String(Files.readAllBytes(asset.toPath()), StandardCharsets.UTF_8));
	}

	@Test
	public void sameNumbersAsTheDesktop() throws Exception {
		Map<String, Object> fx = fixture();
		List<String> decls = new ArrayList<>();
		for (Object o : MiniJson.arr(fx.get("decls"))) {
			decls.add(String.valueOf(o));
		}
		SongRead.Parse p = SongRead.parse(decls);
		assertTrue("parse errors: " + p.errors, p.errors.isEmpty());
		assertEquals(10, p.decls.size());
		assertEquals("vec3", p.decls.get(6).type);
		assertEquals(3, p.decls.get(6).floats);
		assertEquals(90.0, p.decls.get(2).pct, 0.0);
		assertEquals(1.5, p.decls.get(7).atOffset, 0.0);

		SongPack pack = SongPack.open(new File(PACKS, String.valueOf(fx.get("song")) + ".npz"));
		SongModel model = new SongModel(names(), pack, String.valueOf(fx.get("song")));
		final List<String> log = new ArrayList<>();
		SongRead.Reader r = new SongRead.Reader(names(), p.decls, log::add);
		r.prepare(model);
		for (String l : log) {
			System.out.println(l);
		}
		double[] out = new double[r.floats()];
		int checked = 0;
		for (Object ro : MiniJson.arr(fx.get("rows"))) {
			Map<String, Object> row = MiniJson.obj(ro);
			double t = MiniJson.num(row.get("t"));
			r.eval(t, out);
			Map<String, Object> want = MiniJson.obj(row.get("values"));
			for (SongRead.Decl d : p.decls) {
				Object w = want.get(d.name);
				assertTrue("fixture has no " + d.name, w != null);
				int o = offsetOf(r, d);
				if (d.floats > 1) {
					List<Object> l = MiniJson.arr(w);
					for (int k = 0; k < d.floats; k++) {
						double g = out[o + k];
						assertEquals(d.name + "[" + k + "] t=" + t, MiniJson.num(l.get(k)), g, 2e-6);
						checked++;
					}
				} else {
					assertEquals(d.name + " t=" + t, MiniJson.num(w), out[o], 2e-6);
					checked++;
				}
				assertEquals(d.name + "_known t=" + t, MiniJson.num(want.get(d.knownName())), out[o + d.floats],
						0.0);
				checked++;
			}
		}
		System.out.println("SongReadTest: " + checked + " values match the desktop fixture at "
				+ MiniJson.arr(fx.get("rows")).size() + " times");
		pack.close();
	}

	private static int offsetOf(SongRead.Reader r, SongRead.Decl d) {
		for (int i = 0; i < r.decls.size(); i++) {
			if (r.decl(i) == d) {
				return r.offset(i);
			}
		}
		throw new IllegalStateException();
	}

	@Test
	public void wrongArrayNameTeachesAndReadsNotKnown() throws Exception {
		SongRead.Parse p = SongRead.parse("// READ nope float : pack.not_an_array, at t");
		assertTrue(p.errors.isEmpty());
		SongPack pack = SongPack.open(new File(PACKS, SONG + ".npz"));
		SongModel model = new SongModel(names(), pack, SONG);
		final List<String> log = new ArrayList<>();
		SongRead.Reader r = new SongRead.Reader(names(), p.decls, log::add);
		r.prepare(model);
		double[] out = new double[r.floats()];
		r.eval(10.0, out);
		assertEquals(0.0, out[1], 0.0);                 // _known
		String all = String.join("\n", log);
		assertTrue(all, all.contains("rel_energy") && all.contains("Available"));
		pack.close();
	}

	@Test
	public void listDumpsTheReadableArrays() throws Exception {
		final List<String> log = new ArrayList<>();
		List<String> lines = SongRead.list(new File(PACKS, SONG + ".npz"), log::add);
		String all = String.join("\n", lines);
		assertTrue(all, all.contains("pack.rel_energy"));
		assertTrue(all, all.contains("pack.chroma_beats"));
		assertTrue(all, all.contains("emb.emb"));
		assertTrue(all, all.contains("genre steps"));
	}

	@Test
	public void namesOverlayIsAppendOnly() throws Exception {
		String baseJson = new String(Files.readAllBytes(new File("src/main/assets/song_input_names.json").toPath()),
				StandardCharsets.UTF_8);
		SongNames base = new SongNames(baseJson);
		String overlay = "{\"uniforms\":[{\"name\":\"my_extra\",\"type\":\"float\",\"array\":0,"
				+ "\"class\":\"M\",\"absent\":0.0,\"highp_required\":false},"
				+ "{\"name\":\"song_cache_mode\",\"type\":\"float\",\"array\":0,\"class\":\"M\","
				+ "\"absent\":0.0,\"highp_required\":false}],\"defines\":{\"SONG_MY_EXTRA\":7},"
				+ "\"constants\":{\"my_tau_s\":1.5}}";
		SongNames m = new SongNames(baseJson, overlay);
		assertTrue(m.byName.containsKey("my_extra"));
		assertEquals(base.uniforms.size() + 2, m.uniforms.size());   // my_extra + song_cache_mode
		assertEquals(base.floats + 2, m.floats);
		assertEquals(7, (int) m.defines.get("SONG_MY_EXTRA"));
		assertEquals(1.5, m.constant("my_tau_s"), 1e-12);
		// an existing name keeps the bundled definition (append-only)
		assertEquals(base.u("song_time").offset, m.u("song_time").offset);
	}

	@Test
	public void teachingErrors() {
		assertTrue(SongRead.parse("// READ x float : pack.rel_energy, at frobnicate").errors.get(0)
				.contains("at 'frobnicate'"));
		assertTrue(SongRead.parse("// READ song_x float : pack.rel_energy").errors.get(0).contains("song_"));
		assertTrue(SongRead.parse("// READ x vec5 : pack.rel_energy").errors.get(0).contains("vec5"));
		assertTrue(SongRead.parse("// READ x float : pack.rel_energy, clamp 1 0").errors.get(0).contains("hi < lo"));
		SongRead.Parse twice = SongRead.parse("// READ x float : pack.rel_energy, at t\n"
				+ "// READ x float : pack.rel_energy");
		assertEquals(1, twice.decls.size());
		assertTrue(twice.errors.get(0).contains("twice"));
	}
}
