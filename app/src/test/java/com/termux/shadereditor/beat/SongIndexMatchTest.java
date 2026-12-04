package com.termux.shadereditor.beat;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * v147 name match (SONG_INPUT_SPEC.md A.7): the SAME cases as shader-backdrop/test_song_match.py -- the desktop and
 * the phone must resolve a song the same way.
 */
public class SongIndexMatchTest {
	/** (title, cleanTitle) -- identical table in test_song_match.py CLEAN. */
	private static final String[][] CLEAN = {
			{"Ma Meilleure Ennemie (from the series Arcane League of Legends)", "ma meilleure ennemie"},
			{"Little Simz - Point And Kill feat. Obongjayar", "point and kill"},
			{"Gnarls Barkley - Crazy (Official Video) [4K Remaster]", "crazy"},
			{"Chris Webby - Raw Thoughts VII Official Video", "raw thoughts vii"},
			{"Who Am I (feat. Pete Davidson)", "who am i"},
			{"Justus, Audio88 - Katzenstreu [T3jgVEqoTuQ]", "katzenstreu"},
			{"Hey Jude (Remastered 2015)", "hey jude"},
			{"Crazy (Single Version)", "crazy"},
			{"Song (Lyric Video)", "song"},
			{"Song (Official Audio)", "song"},
			{"Song - Remastered 2009", "song"},
			{"X ft. Y", "x"},
			// recording-changing words stay
			{"Oslo (Instrumental)", "oslo instrumental"},
			{"Gorgeous (Live – Upstate Sessions)", "gorgeous live – upstate sessions"},
			{"Song - Live at Wembley", "song live at wembley"},
			{"Shake It Off (Taylor's Version)", "shake it off taylor's version"},
			{"Pastel Ghost - Silhouette (slowed + reverb)", "silhouette slowed + reverb"},
			{"Gorgeous (Rerecorded)", "gorgeous rerecorded"},
			{"Song (Acoustic)", "song acoustic"},
			{"Song (Demo)", "song demo"},
			{"Zaubern (Remix)", "zaubern remix"},
	};

	private static SongIndex index() throws Exception {
		String[][] rows = {
				{"Stromae, Pomme", "Ma Meilleure Ennemie (from the series Arcane League of Legends)", "160",
						"/m/Stromae, Pomme - Ma Meilleure Ennemie (from the series Arcane League of Legends).opus"},
				{"Music", "Little Simz - Point And Kill feat. Obongjayar", "250",
						"/m/Music/Little Simz - Point And Kill feat. Obongjayar.mp3"},
				{"Dope", "Crazy", "180", "/m/Dope - Crazy.opus"},
				{"Gnarls Barkley, CeeLo Green, & Danger Mouse", "Crazy", "178",
						"/m/Gnarls Barkley, CeeLo Green, Danger Mouse - Crazy.opus"},
				{"Justus & Audio88", "Oslo", "200", "/m/Justus, Audio88 - Oslo.opus"},
				{"Muse", "Hexagons", "240", "/m/Muse - Hexagons.opus"},
				{"Other", "Hexagons", "100", "/m/Other - Hexagons.opus"},
		};
		List<SongIndex.Entry> es = new ArrayList<>();
		List<List<String>> keys = new ArrayList<>();
		for (String[] r : rows) {
			String base = r[3].substring(r[3].lastIndexOf('/') + 1);
			String pack = base.substring(0, base.lastIndexOf('.')) + ".npz";
			es.add(new SongIndex.Entry(r[0], r[1], Double.parseDouble(r[2]), 120, pack, 1, "c", "s", true));
			keys.add(Collections.singletonList("file:" + URLEncoder.encode(r[3], "UTF-8").replace("+", "%20").replace("%2F", "/")));
		}
		return SongIndex.of(es, keys);
	}

	@Test
	public void cleanTitle() {
		for (String[] c : CLEAN) {
			assertEquals(c[0], c[1], SongIndex.cleanTitle(c[0]));
		}
	}

	@Test
	public void realCases() throws Exception {
		SongIndex idx = index();
		SongIndex.Match m = idx.matchFull("Stromae", "Ma Meilleure Ennemie", 0, null);
		assertNotNull(m.entry);
		assertTrue(m.entry.pack.startsWith("Stromae, Pomme"));
		assertEquals("clean", m.via);
		assertTrue(m.confident);
		m = idx.matchFull("Little Simz", "Point and Kill", 0, null);
		assertTrue(m.entry.pack.startsWith("Little Simz"));
		assertTrue(m.confident);
		m = idx.matchFull("Cee-Lo Green", "Gnarls Barkley - Crazy (Official Video) [4K Remaster]", 0, null);
		assertTrue(m.entry.pack, m.entry.pack.startsWith("Gnarls"));     // the artist beats index order (Dope first)
		assertTrue(m.confident);
	}

	@Test
	public void instrumentalNeverMeetsVocal() throws Exception {
		assertNull(index().matchFull("Audio88", "Oslo (Instrumental)", 0, null).entry);
	}

	@Test
	public void ambiguousAndDuration() throws Exception {
		SongIndex idx = index();
		SongIndex.Match m = idx.matchFull("", "Crazy", 0, null);      // two Crazy packs, no artist, no duration
		assertTrue(m.entry.pack.startsWith("Dope"));
		assertFalse(m.confident);
		assertEquals(2, m.candidates);
		m = idx.matchFull("", "Hexagons", 241.0, null);                 // duration decides
		assertTrue(m.entry.pack.startsWith("Muse"));
		assertTrue(m.confident);
		assertEquals(1, m.candidates);
		assertNull(idx.matchFull("Muse", "Hexagons", 300.0, null).entry);   // > max(2 s, 10 %) off
		assertTrue(idx.matchFull("Muse", "Hexagons", 262.0, null).entry.pack.startsWith("Muse"));  // within 10 %
	}

	/** v148: a media id names its own song only; a different reported title (stale id) goes by name. */
	@Test
	public void mediaIdOnlyForItsOwnTitle() throws Exception {
		List<SongIndex.Entry> es = new ArrayList<>();
		List<List<String>> keys = new ArrayList<>();
		es.add(new SongIndex.Entry("Antifuchs, TACKA77", "Bis es klappt", 131, 120, "Bis es klappt.npz", 1, "c", "s", true));
		keys.add(java.util.Arrays.asList("file:/m/Antifuchs%2C%20TACKA77%20-%20Bis%20es%20klappt.m4a", "yt:kHqecpY5OMw"));
		es.add(new SongIndex.Entry("Antifuchs, TACKA77", "Ich hasse Menschen", 166, 120, "Ich hasse Menschen.npz", 1, "c", "s",
				true));
		keys.add(Collections.singletonList("file:/m/Antifuchs%2C%20TACKA77%20-%20Ich%20hasse%20Menschen.m4a"));
		SongIndex idx = SongIndex.of(es, keys);
		SongIndex.Match m = idx.matchFull("Antifuchs & TACKA77", "Bis es klappt", 131, "kHqecpY5OMw");
		assertEquals("yt", m.via);
		assertEquals("Bis es klappt.npz", m.entry.pack);
		m = idx.matchFull("Antifuchs & TACKA77", "Ich hasse Menschen", 166, "kHqecpY5OMw");   // stale id
		assertEquals("name", m.via);
		assertEquals("Ich hasse Menschen.npz", m.entry.pack);
		assertNull(idx.matchFull("D-Bo, Antifuchs, & TACKA77", "Danny 2025 Skit", 31, "kHqecpY5OMw").entry);  // no pack
		assertEquals("Bis es klappt.npz", idx.matchFull("", "", 0, "kHqecpY5OMw").entry.pack);  // no title: the id
		// the id's own video under a longer title (the live-performance upload): still the id
		assertEquals("yt", idx.matchFull("On The Radar", "Bis es klappt (LIVE \"On The Radar\" Performance)", 0,
				"kHqecpY5OMw").via);
	}

	private static String fileKey(String path) throws Exception {
		return "file:" + URLEncoder.encode(path, "UTF-8").replace("+", "%20").replace("%2F", "/");
	}

	/** rows {artist, title, duration, path[, yt id]} -> an index in that order (test_song_match.py _entries). */
	private static SongIndex rows(String[][] rows) throws Exception {
		List<SongIndex.Entry> es = new ArrayList<>();
		List<List<String>> keys = new ArrayList<>();
		for (String[] r : rows) {
			String base = r[3].substring(r[3].lastIndexOf('/') + 1);
			String pack = base.substring(0, base.lastIndexOf('.')) + ".npz";
			es.add(new SongIndex.Entry(r[0], r[1], Double.parseDouble(r[2]), 120, pack, 1, "c", "s", true));
			List<String> k = new ArrayList<>();
			k.add(fileKey(r[3]));
			if (r.length > 4) {
				k.add("yt:" + r[4]);
			}
			keys.add(k);
		}
		return SongIndex.of(es, keys);
	}

	/**
	 * 2026-12-04 audit (test_song_match.py test_artist_disagreement_is_no_match): a reported artist that no
	 * candidate agrees with is no match; a pack that names no artist (only a collection folder) still matches.
	 */
	@Test
	public void artistDisagreementIsNoMatch() throws Exception {
		String m0 = "/mnt/DDRXT4/Videos/Music/";
		SongIndex idx = rows(new String[][]{
				{"System Of A Down", "Aerials", "235.05", m0 + "System Of A Down - Aerials.webm", "e-2251_at-k"},
				{"Brass Against", "Aerials ｜ @systemofadown cover｜ ft. Sophia Urista", "239",
						m0 + "Brass Against/Aerials ｜ @systemofadown cover｜ ft. Sophia Urista.mp4"},
				{"Harley's Studio Band", "Jolene", "162.09", m0 + "Harley's Studio Band - Jolene.webm", "z_mYzdWuweA"},
				{"Miley Cyrus", "Miley Cyrus - The Backyard Sessions - Jolene", "179.86",
						m0 + "Miley Cyrus/Miley Cyrus - The Backyard Sessions - Jolene.mp4"},
				{"AI Music Videos", "Gorgeous", "191", m0 + "AI Music Videos/Gorgeous.mp4"},
		});
		assertNull(idx.matchFull("Brass Against", "Aerials", 239, null).entry);
		SongIndex.Match m = idx.matchFull("System Of A Down", "Aerials", 235, null);
		assertTrue(m.entry.pack.startsWith("System Of A Down"));
		assertTrue(m.confident);
		m = idx.matchFull("Miley Cyrus", "Jolene", 180, null);          // her own recording, by clean name
		assertTrue(m.entry.pack, m.entry.pack.startsWith("Miley Cyrus"));
		assertEquals("clean", m.via);
		assertNull(idx.matchFull("Dolly Parton", "Jolene", 162, null).entry);
		m = idx.matchFull("X Ambassadors", "Gorgeous", 191, null);       // folder "AI Music Videos" names no one
		assertTrue(m.entry.pack.startsWith("Gorgeous"));
		assertTrue(idx.matchFull("", "Aerials", 236, null).entry.pack.startsWith("System Of A Down"));
		assertTrue(idx.matchFull("Brass Against feat. System Of A Down", "Aerials", 236, null).entry.pack
				.startsWith("System Of A Down"));
	}

	/** 2026-12-04 (test_closest_duration_wins): "Prof - Tarzan" (205 s) took the live pack (220 s, first in the index). */
	@Test
	public void closestDurationWins() throws Exception {
		String m0 = "/mnt/DDRXT4/Videos/Music/";
		SongIndex idx = rows(new String[][]{
				{"Prof", "Tarzan", "219.89", m0 + "PROF - Tarzan (Live & In Color).webm", "LIVETARZAN1"},
				{"Prof", "Tarzan", "205.29", m0 + "Prof - Tarzan.webm", "ys62H-mP5Ns"},
		});
		assertEquals("Prof - Tarzan.npz", idx.matchFull("Prof", "Tarzan", 205, null).entry.pack);
		assertTrue(idx.matchFull("Prof", "Tarzan", 220, null).entry.pack.startsWith("PROF - Tarzan (Live"));
		SongIndex.Match m = idx.matchFull("Prof", "Tarzan", 0, null);   // no length: index order
		assertTrue(m.entry.pack.startsWith("PROF - Tarzan (Live"));
		assertFalse(m.confident);
	}

	@Test
	public void exactKeysSkipDuration() throws Exception {
		SongIndex idx = index();
		assertEquals("Muse - Hexagons.npz", idx.byKey("file:/m/Muse - Hexagons.opus").pack);
		assertEquals("Muse - Hexagons.npz", idx.byPack("Muse - Hexagons.npz").pack);
	}
}
