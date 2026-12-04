package com.termux.shadereditor.beat;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * SONG_INPUT_SPEC.md P3, plain-Java parts with a fake session / route / clock: the song clock snapshot
 * (pause, resume, seek, extrapolation cap), the go-signal lines incl. "pause", per-output offsets, the song
 * index (what the player reports -> the pack) and the pack identity check (stale pack -> live mode).
 */
public class SongClockIndexTest {
	private static SongIndex.Entry entry(String pack) {
		return new SongIndex.Entry("a", "t", 100, 120, pack, 1, "c", "s", true);
	}

	@Test
	public void snapshotExtrapolatesCapsAndFreezes() {
		SongIndex.Entry e = entry("x.npz");
		long w = 5_000_000_000L;
		SongClock.Snap play = new SongClock.Snap(e, 10.0, w, true, 1.0, true, "phone:speaker", "session p");
		assertEquals(10.25, play.heardAt(w + 250_000_000L), 1e-12);
		assertEquals(11.0, play.heardAt(w + 5_000_000_000L), 1e-12);      // capped at 1 s, then held
		assertEquals(9.9, play.heardAt(w - 100_000_000L), 1e-12);
		SongClock.Snap paused = new SongClock.Snap(e, 10.0, w, false, 1.0, true, "phone:speaker", "session p");
		assertEquals(10.0, paused.heardAt(w + 3_000_000_000L), 0.0);     // frozen
		SongClock.Snap fast = new SongClock.Snap(e, 10.0, w, true, 1.5, true, "phone:speaker", "session p");
		assertEquals(10.75, fast.heardAt(w + 500_000_000L), 1e-12);
		assertNull(SongClock.NONE.key);
	}

	/** Pause 5 s then resume: no jump; a seek: +1; a song change: +1 (the session rules with a fake clock). */
	@Test
	public void pauseResumeSeekWithFakeClock() throws Exception {
		SongInputs si = new SongInputs(VectorsSupport.names());
		SongInputs.Session s = si.newSession();
		SongIndex.Entry e = entry("x.npz");
		long w0 = 1_000_000_000L;
		SongClock.Snap snap = new SongClock.Snap(e, 20.0, w0, true, 1.0, true, "r", "t");
		double j0 = -1;
		for (int f = 0; f < 600; f++) {
			long x = w0 + f * 16_666_667L;
			if (f == 120) {     // pause at the heard position
				snap = new SongClock.Snap(e, snap.heardAt(x), x, false, 1.0, true, "r", "t");
			}
			if (f == 420) {     // resume from the frozen position
				snap = new SongClock.Snap(e, snap.heardAt(x), x, true, 1.0, true, "r", "t");
			}
			s.track(x / 1e9, snap.key, snap.heardAt(x), snap.playing, snap.speed);
			if (f == 0) {
				j0 = s.jumps();
			}
		}
		assertEquals("first song = one jump", 1.0, j0, 0.0);
		assertEquals("pause + resume is not a seek", j0, s.jumps(), 0.0);
		long x = w0 + 600 * 16_666_667L;
		snap = new SongClock.Snap(e, 200.0, x, true, 1.0, true, "r", "t");
		s.track(x / 1e9, snap.key, snap.heardAt(x), true, 1.0);
		assertEquals("seek", j0 + 1, s.jumps(), 0.0);
		// the snapshot refresh every 8 ms with session-position jitter of 30 ms is not a seek
		for (int f = 1; f < 200; f++) {
			long y = x + f * 16_666_667L;
			double jitter = (f % 7 - 3) * 0.01;
			snap = new SongClock.Snap(e, 200.0 + (y - x) / 1e9 + jitter, y, true, 1.0, true, "r", "t");
			s.track(y / 1e9, snap.key, snap.heardAt(y), true, 1.0);
		}
		assertEquals("jitter is not a seek", j0 + 1, s.jumps(), 0.0);
		SongClock.Snap other = new SongClock.Snap(entry("y.npz"), 0.0, x, true, 1.0, true, "r", "t");
		s.track(x / 1e9 + 4, other.key, 0.0, true, 1.0);
		assertEquals("song change", j0 + 2, s.jumps(), 0.0);
		// the debug fixed clock: "playing" with speed 0 stands still without counting seeks
		SongClock.Snap fixed = new SongClock.Snap(entry("y.npz"), 31.5, x, true, 0.0, true, "debug", "debug");
		double before = -1;
		for (int f = 0; f < 120; f++) {
			long y = x + 5_000_000_000L + f * 16_666_667L;
			assertEquals(31.5, fixed.heardAt(y), 0.0);
			s.track(y / 1e9, fixed.key, fixed.heardAt(y), true, fixed.speed);
			if (f == 0) {
				before = s.jumps();
			}
		}
		assertEquals(before, s.jumps(), 0.0);
	}

	@Test
	public void goLines() {
		SongClock.GoLine g = SongClock.parseGo("go 1795061038989 155.973 file:/mnt/a b/c - d.mp3");
		assertEquals("go", g.kind);
		assertEquals(1795061038989L, g.ms);
		assertEquals(155.973, g.value, 0.0);
		assertEquals("file:/mnt/a b/c - d.mp3", g.key);
		SongClock.GoLine p = SongClock.parseGo("pause 1795061050000 11.011 yt:abc");
		assertEquals("pause", p.kind);
		assertEquals(11.011, p.value, 0.0);
		assertEquals("yt:abc", p.key);
		assertEquals("stop", SongClock.parseGo("stop").kind);
		assertEquals("stop", SongClock.parseGo("stop 123").kind);
		assertNull(SongClock.parseGo("go x y z"));
		assertNull(SongClock.parseGo("resume 1 2 3"));
		assertNull(SongClock.parseGo(""));
		assertNull(SongClock.parseGo(null));
	}

	@Test
	public void offsetsPerRouteWithLegacyDefault() throws Exception {
		File dir = Files.createTempDirectory("songoff").toFile();
		File json = new File(dir, "song_offsets.json"), legacy = new File(dir, "beat_offset_ms.txt");
		SongClock.Offsets o = new SongClock.Offsets();
		o.refresh(json, legacy);
		assertEquals(0.0, o.seconds("phone:speaker"), 0.0);              // missing key = 0 ms
		Files.write(legacy.toPath(), "40\n".getBytes(StandardCharsets.UTF_8));
		o.refresh(json, legacy);
		assertEquals(0.040, o.seconds("phone:bt:Buds"), 1e-12);          // legacy = initial value of missing keys
		Files.write(json.toPath(), "{\"phone:bt:Buds\": 180, \"comrade-go\": -25.5}".getBytes(StandardCharsets.UTF_8));
		assertTrue(json.setLastModified(json.lastModified() + 2000));
		o.refresh(json, legacy);
		assertEquals(0.180, o.seconds("phone:bt:Buds"), 1e-12);
		assertEquals(-0.0255, o.seconds(SongClock.GO_ROUTE), 1e-12);
		assertEquals(0.040, o.seconds("phone:speaker"), 1e-12);
		o.put(json, "phone:speaker", 12.0);                              // calibration writes one key, keeps the others
		SongClock.Offsets o2 = new SongClock.Offsets();
		o2.refresh(json, legacy);
		assertEquals(0.012, o2.seconds("phone:speaker"), 1e-12);
		assertEquals(0.180, o2.seconds("phone:bt:Buds"), 1e-12);
		// route change: the same clock position gets the other output's offset
		assertEquals("phone:speaker", SongClock.routeKey(2, "Pixel 10 Pro"));
		assertEquals("phone:bt:Buds", SongClock.routeKey(8, "Buds"));
		assertEquals("phone:wired", SongClock.routeKey(4, "x"));
		assertEquals("phone:usb:DAC", SongClock.routeKey(22, "DAC"));
	}

	private static File writeIndex(String tracks) throws Exception {
		File f = File.createTempFile("song_index", ".json");
		Files.write(f.toPath(), ("{\"version\":1,\"exported\":1.0,\"packs_dir\":\".shader/features_v2\",\"tracks\":["
				+ tracks + "]}").getBytes(StandardCharsets.UTF_8));
		return f;
	}

	@Test
	public void indexFindsThePackFromWhatThePlayerReports() throws Exception {
		File f = writeIndex(
				"{\"id\":0,\"artist\":\"Muse\",\"title\":\"Hexagons\",\"keys\":[\"file:/mnt/M/Muse/Muse%20-%20Hexagons.flac\","
						+ "\"yt:AbCdEfGhIjK\"],\"duration_s\":326.613,\"bpm\":139.5,\"pack\":\"Muse - Hexagons.npz\","
						+ "\"pack_bytes\":8324979,\"pack_created\":\"2026-11-18 19:24:51\",\"pack_song_id\":\"e37e46a0fb4b05b5\"},"
						+ "{\"id\":1,\"artist\":\"tricot\",\"title\":\"18, 19\",\"keys\":[\"file:/mnt/M/tricot/tricot%20-%2018%2C%2019.mp3\"],"
						+ "\"duration_s\":241.713,\"bpm\":150.0,\"pack\":\"tricot - 18, 19.npz\",\"pack_bytes\":6416689,"
						+ "\"pack_created\":\"2026-11-18 19:24:51\",\"pack_song_id\":\"e1c25660facff840\"},"
						+ "{\"id\":2,\"artist\":\"x\",\"title\":\"no pack\",\"keys\":[],\"duration_s\":1.0,\"bpm\":1.0}");
		SongIndex idx = SongIndex.load(f);
		assertEquals("rows without a pack are skipped", 2, idx.entries.size());
		assertEquals("Muse - Hexagons.npz", idx.match("Muse", "Hexagons", 326.0, "").pack);
		assertEquals("Muse - Hexagons.npz", idx.match("", "muse - HEXAGONS", 0.0, null).pack);     // file-name stem
		assertEquals("Muse - Hexagons.npz", idx.match("", "", 12.0, "AbCdEfGhIjK").pack);  // yt id (no title)
		assertNull(idx.match("whoever", "whatever", 12.0, "AbCdEfGhIjK"));     // v148: an id under another title
		assertEquals("tricot - 18, 19.npz", idx.match("tricot", "18, 19", 241.0, "").pack);
		assertNull(idx.match("Muse", "Uprising", 300.0, ""));
		assertNull(idx.match("", "", 0.0, ""));
		assertEquals("tricot - 18, 19.npz", idx.byKey("file:/mnt/M/tricot/tricot - 18, 19.mp3").pack);  // go key, decoded
		assertEquals("tricot - 18, 19.npz", idx.byKey("file:/mnt/M/tricot/tricot%20-%2018%2C%2019.mp3").pack);
		assertEquals("Muse - Hexagons.npz", idx.byKey("yt:AbCdEfGhIjK").pack);
		assertNull(idx.byKey("yt:nope"));
		assertEquals("Muse - Hexagons.npz", idx.byPack("Muse - Hexagons").pack);
	}

	/** A.5: bytes, then created + song_id; a mismatch = "SongInput stale", the song stays in live mode. */
	@Test
	public void identityCheckAndStalePack() throws Exception {
		Map<String, Object> id = MiniJson.obj(MiniJson.arr(VectorsSupport.vectors().get("packs")).get(0));
		String file = (String) id.get("file");
		File pack = new File(VectorsSupport.PACKS, file);
		if (!pack.exists()) {
			System.out.println("identityCheckAndStalePack: pack missing, skipped");
			return;
		}
		String created = (String) id.get("created"), sid = (String) id.get("song_id");
		long bytes = pack.length();
		SongPack p = SongPack.open(pack);
		assertNull(SongIndex.identityMismatch(new SongIndex.Entry("a", "t", 1, 1, file, bytes, created, sid, true), p));
		assertTrue(SongIndex.identityMismatch(new SongIndex.Entry("a", "t", 1, 1, file, bytes + 1, created, sid, true), p)
				.startsWith("bytes"));
		assertTrue(SongIndex.identityMismatch(new SongIndex.Entry("a", "t", 1, 1, file, bytes, "2026-01-01 00:00:00", sid,
				true), p).startsWith("created"));
		assertTrue(SongIndex.identityMismatch(new SongIndex.Entry("a", "t", 1, 1, file, bytes, created, "0000", true), p)
				.startsWith("song_id"));
		p.close();

		List<String> log = new ArrayList<>();
		SongLoader loader = new SongLoader(VectorsSupport.names(), new File(VectorsSupport.PACKS), s -> {
			synchronized (log) {
				log.add(s);
			}
		});
		SongIndex.Entry stale = new SongIndex.Entry("a", "t", 1, 1, file, bytes, created, "0000", true);
		loader.request(stale, 0);
		SongLoader.Loaded st = null;
		for (int i = 0; i < 400 && (st == null || (st.failed == null && st.model == null)); i++) {
			Thread.sleep(25);
			st = loader.state(stale);
		}
		assertNotNull(st);
		assertNotNull("stale pack refused", st.failed);
		assertNull(loader.ready(stale, 0));
		synchronized (log) {
			assertTrue(log.toString(), log.stream().anyMatch(l -> l.startsWith("SongInput stale ")));
		}

		SongLoader good = new SongLoader(VectorsSupport.names(), new File(VectorsSupport.PACKS), s -> {
			synchronized (log) {
				log.add(s);
			}
		});
		SongIndex.Entry ok = new SongIndex.Entry("a", "t", 1, 1, file, bytes, created, sid, true);
		int needs = SongLoader.NEED_CURVES_NOW | SongLoader.NEED_BANDS | SongLoader.NEED_CURVES_TEX
				| SongLoader.NEED_SPECTRUM_TEX;
		good.request(ok, needs);
		SongLoader.Loaded l = null;
		for (int i = 0; i < 800 && l == null; i++) {
			Thread.sleep(25);
			l = good.ready(ok, needs);
		}
		assertNotNull("pack loads", l);
		assertNotNull(l.curves);
		assertNotNull(l.spectrum);
		assertNotNull("the u_ms_* song comes from the pack", l.music);
		assertTrue(l.beats.length > 100 && l.medianIv > 0.1 && l.medianIv < 2.0);
		synchronized (log) {
			assertTrue(log.toString(), log.stream().anyMatch(x -> x.startsWith("SongInput load ")));
		}
	}

	/** "Done (P)": a program with no song_ name has no plan -> nothing is computed, set or bound for it. */
	@Test
	public void noSongNameNoWork() throws Exception {
		SongNames n = VectorsSupport.names();
		assertNull(SongPlan.build(n, name -> false));
		assertNull(SongPlan.build(n, name -> name.equals("beatCount") || name.equals("u_ms_source") || name.equals("bands")));
		SongPlan p = SongPlan.build(n, name -> name.equals("song_kick_in") || name.equals("song_cursor")
				|| name.equals("song_table"));
		assertNotNull(p);
		assertEquals(1, p.scalars.size());
		assertEquals(1, p.arrays.size());
		assertEquals(List.of("song_table"), p.textures);
		assertFalse(p.bands);
		assertEquals(SongLoader.NEED_CURVES_NOW, p.needs);
		SongPlan q = SongPlan.build(n, name -> name.startsWith("song_"));
		assertEquals(n.uniforms.size(), q.scalars.size() + q.arrays.size());
		assertEquals(6, q.textures.size());
		assertEquals(63 | SongLoader.NEED_STEMBANDS, q.needs);   // names v2: a stemband name asks for the side file
	}
}
