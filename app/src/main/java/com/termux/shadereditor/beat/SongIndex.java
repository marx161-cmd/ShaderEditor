package com.termux.shadereditor.beat;

import java.io.File;
import java.io.IOException;
import java.io.UnsupportedEncodingException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The small song index (~/.shader/song_index.json, ~2.7 MB for 7,151 tracks; written by
 * `beatmaps-sync-pixel --song-index`): which v2 pack belongs to what the player reports. Replaces
 * beatmaps.json on the phone (2026-11-19: a 63 MB beatmaps.json crash-looped the app with an
 * OutOfMemoryError). Matching = BeatClock's rules (normalised title / artist+title, file-name stems,
 * exact desktop keys incl. yt:&lt;id&gt;), the identity fields are SONG_INPUT_SPEC.md A.5.
 * Plain Java; the parsed tree is dropped after the compact entries are built.
 * <p>
 * v147 (2026-12-04, SONG_INPUT_SPEC.md A.7): the name rules are ONE rule set with the desktop's
 * shader-backdrop/song_match.py (keep both in step; SongIndexMatchTest here, test_song_match.py there): exact key,
 * then RAW names, then CLEAN names (cleanTitle strips "(Official Video)", "[4K Remaster]", "feat. X", "[videoId]",
 * "Artist - " prefixes...; never Instrumental / Live / Acoustic / Remix / slowed / Rerecorded / Demo...). A name
 * candidate must agree on duration (max(2 s, 10 %)) when both are known; the reported artist ranks candidates.
 * <p>
 * 2026-12-04 after v149 (song_match.py the same day): a REPORTED artist that no candidate agrees with is no match (only
 * candidates that name no artist stay: a pack named by its file alone does not name its folder as an artist);
 * among the candidates left the closest duration wins, then index order.
 */
public final class SongIndex {
	public static final double DURATION_TOL_S = 2.0;
	public static final double DURATION_TOL_FRAC = 0.10;

	/** One resolution: the row, how (yt / key / name / clean / pack), and whether it was unambiguous. */
	public static final class Match {
		public final Entry entry;
		public final String via;
		public final boolean confident;
		public final int candidates;

		Match(Entry entry, String via, boolean confident, int candidates) {
			this.entry = entry;
			this.via = via;
			this.confident = confident;
			this.candidates = candidates;
		}

		static final Match NONE = new Match(null, null, false, 0);
	}

	public static final class Entry {
		public final String artist, title, pack, packCreated, packSongId;
		public final double durationS, bpm;
		public final long packBytes;
		final boolean exactKey;
		int pos;
		/** every credit: agreement ranks by these */
		final List<String> artists = new ArrayList<>(2);
		/** the credits that can DISAGREE: not a folder name standing in for the artist (song_match Entry.named) */
		final List<String> named = new ArrayList<>(2);

		Entry(String artist, String title, double durationS, double bpm, String pack, long packBytes,
				String packCreated, String packSongId, boolean exactKey) {
			this.artist = artist;
			this.title = title;
			this.durationS = durationS;
			this.bpm = bpm;
			this.pack = pack;
			this.packBytes = packBytes;
			this.packCreated = packCreated;
			this.packSongId = packSongId;
			this.exactKey = exactKey;
		}

		public String label() {
			return artist + " - " + title;
		}
	}

	public final List<Entry> entries;
	public final long modified;
	private final Map<String, List<Entry>> byName = new HashMap<>();
	private final Map<String, List<Entry>> byClean = new HashMap<>();
	private final Map<String, Entry> byKey = new HashMap<>();

	private SongIndex(List<Entry> entries, long modified) {
		this.entries = entries;
		this.modified = modified;
	}

	public static SongIndex load(File f) throws IOException {
		long mod = f.lastModified();
		Map<String, Object> root = MiniJson.obj(MiniJson.parse(new String(Files.readAllBytes(f.toPath()),
				StandardCharsets.UTF_8)));
		List<Object> tracks = MiniJson.arr(root.get("tracks"));
		List<Entry> out = new ArrayList<>(tracks.size());
		SongIndex idx = new SongIndex(Collections.unmodifiableList(out), mod);
		for (Object o : tracks) {
			Map<String, Object> t = MiniJson.obj(o);
			Object pack = t.get("pack");
			if (!(pack instanceof String)) {
				continue;
			}
			List<Object> keys = t.get("keys") instanceof List ? MiniJson.arr(t.get("keys")) : Collections.emptyList();
			boolean exact = false;
			for (Object k : keys) {
				if (String.valueOf(k).startsWith("file:")) {
					exact = true;
				}
			}
			Entry e = new Entry(str(t.get("artist")), str(t.get("title")), num(t.get("duration_s")),
					num(t.get("bpm")), (String) pack, (long) num(t.get("pack_bytes")), str(t.get("pack_created")),
					str(t.get("pack_song_id")), exact);
			e.pos = out.size();
			out.add(e);
			idx.add(e, keys);
		}
		return idx;
	}

	/** Test hook: an index from rows (artist, title, duration, pack, keys) without a file. */
	static SongIndex of(List<Entry> rows, List<List<String>> keys) {
		List<Entry> out = new ArrayList<>(rows.size());
		SongIndex idx = new SongIndex(Collections.unmodifiableList(out), 0L);
		for (int i = 0; i < rows.size(); i++) {
			Entry e = rows.get(i);
			e.pos = out.size();
			out.add(e);
			idx.add(e, new ArrayList<Object>(keys.get(i)));
		}
		return idx;
	}

	private void add(Entry e, List<Object> keys) {
		String cleanT = cleanTitle(e.title);
		addName(byName, norm(e.title), e);
		addName(byName, norm(e.artist + e.title), e);
		addName(byClean, norm(cleanT), e);
		addName(byClean, norm(e.artist + cleanT), e);
		addArtists(e, e.artist);
		addArtists(e, prefix(e.title));
		if (!folderNamed(e, keys)) {
			addNamed(e, e.artist);
		}
		addNamed(e, prefix(e.title));
		for (Object k : keys) {
			String key = String.valueOf(k);
			byKey.putIfAbsent(normKey(key), e);
			if (key.startsWith("file:")) {
				String base = fileBase(key);
				addName(byName, norm(base), e);
				addName(byClean, norm(cleanTitle(base)), e);
				int dash = base.indexOf(" - ");
				if (dash > 0) {
					addName(byName, norm(base.substring(dash + 3)), e);
					addName(byClean, norm(cleanTitle(base.substring(dash + 3))), e);
					addArtists(e, base.substring(0, dash));
					addNamed(e, base.substring(0, dash));
				}
			}
		}
	}

	private static void addNamed(Entry e, String credit) {
		for (String a : artists(credit)) {
			if (!e.named.contains(a)) {
				e.named.add(a);
			}
		}
	}

	/**
	 * song_match.folder_named: the entry is named by its file alone (artist = the file's folder, title = the file
	 * name). Such an artist ranks a candidate when it agrees, it never rules one out ("Music", "AI Music Videos").
	 */
	static boolean folderNamed(Entry e, List<Object> keys) {
		for (Object k : keys) {
			String key = String.valueOf(k);
			if (key.startsWith("file:")) {
				return e.artist.equals(fileFolder(key)) && e.title.equals(fileBase(key));
			}
		}
		return false;
	}

	private static void addArtists(Entry e, String credit) {
		for (String a : artists(credit)) {
			if (!e.artists.contains(a)) {
				e.artists.add(a);
			}
		}
	}

	private static void addName(Map<String, List<Entry>> table, String n, Entry e) {
		if (n.isEmpty()) {
			return;
		}
		List<Entry> l = table.computeIfAbsent(n, k -> new ArrayList<>(1));
		if (!l.contains(e)) {
			l.add(e);
		}
	}

	private static String str(Object o) {
		return o == null ? "" : o.toString();
	}

	private static double num(Object o) {
		return o instanceof Number ? ((Number) o).doubleValue() : 0.0;
	}

	/** The row of a pack: its file name ("Muse - Hexagons.npz") or stem. */
	public Entry byPack(String pack) {
		String want = pack.endsWith(".npz") ? pack : pack + ".npz";
		for (Entry e : entries) {
			if (e.pack.equals(want)) {
				return e;
			}
		}
		return null;
	}

	/** An exact desktop key (go signal: file:&lt;url-encoded path&gt;, yt:&lt;id&gt;, meta:...). */
	public Entry byKey(String key) {
		return key == null ? null : byKey.get(normKey(key));
	}

	/**
	 * What a media session reports -> the track, null when nothing matches. mediaId: the session's
	 * METADATA_KEY_MEDIA_ID (YouTube Music: the video id) -> yt:&lt;id&gt; first. See matchFull.
	 */
	public Entry match(String artist, String title, double durationS, String mediaId) {
		return matchFull(artist, title, durationS, mediaId).entry;
	}

	/** song_match.NameIndex.match: exact yt id, then RAW names, then CLEAN names (class comment). */
	public Match matchFull(String artist, String title, double durationS, String mediaId) {
		if (mediaId != null && !mediaId.isEmpty()) {
			Entry e = byKey.get("yt:" + mediaId);
			// v148: a media id is trusted only for its own song -- the reported title must name it (a player can
			// publish the new title before the new id, and browsers keep an album's first id; 2026-12-04)
			if (e != null && (title == null || title.isEmpty() || titleAgrees(e, artist, title))) {
				return new Match(e, "yt", true, 1);
			}
		}
		if (title == null || title.isEmpty()) {
			return Match.NONE;
		}
		String a = artist == null ? "" : artist;
		List<String> want = artists(a);
		boolean strict = !want.isEmpty();             // the player reported an artist: it must not disagree
		for (String p : artists(prefix(title))) {     // "Gnarls Barkley - Crazy (...)": the title names the artist
			if (!want.contains(p)) {
				want.add(p);
			}
		}
		for (int tier = 0; tier < 2; tier++) {
			String t = tier == 0 ? title : cleanTitle(title);
			List<String> names = new ArrayList<>(2);
			String n1 = norm(t);
			if (!n1.isEmpty()) {
				names.add(n1);
			}
			if (!a.isEmpty()) {
				String n2 = norm(a + t);
				if (!n2.isEmpty()) {
					names.add(n2);
				}
			}
			Match m = tier(tier == 0 ? byName : byClean, names, durationS, want, strict, tier == 0 ? "name" : "clean");
			if (m != null) {
				return m;
			}
		}
		return Match.NONE;
	}

	/** namesInclude, or one cleaned title contains the other (>= 4 chars: "X (LIVE ... Performance)" vs "X"). */
	boolean titleAgrees(Entry e, String artist, String title) {
		if (namesInclude(e, artist, title)) {
			return true;
		}
		return containsEither(norm(cleanTitle(title)), norm(cleanTitle(e.title)));
	}

	static boolean containsEither(String a, String b) {
		return a.length() >= 4 && b.length() >= 4 && (a.contains(b) || b.contains(a));
	}

	/** The reported artist / title name this entry in the raw or the clean tier. */
	boolean namesInclude(Entry e, String artist, String title) {
		String a = artist == null ? "" : artist;
		String c = cleanTitle(title);
		for (String n : new String[]{norm(title), norm(a + title)}) {
			List<Entry> l = byName.get(n);
			if (!n.isEmpty() && l != null && l.contains(e)) {
				return true;
			}
		}
		for (String n : new String[]{norm(c), norm(a + c)}) {
			List<Entry> l = byClean.get(n);
			if (!n.isEmpty() && l != null && l.contains(e)) {
				return true;
			}
		}
		return false;
	}

	/**
	 * song_match.NameIndex._tier: every candidate whose duration fits; the reported artist narrows them to the ones
	 * it agrees with; with none agreeing and strict (an artist was REPORTED) only candidates that name no artist
	 * stay (none: no match); then the closest duration, then index order.
	 */
	private static Match tier(Map<String, List<Entry>> table, List<String> names, double durationS,
			List<String> want, boolean strict, String via) {
		List<Entry> passing = new ArrayList<>();
		for (String n : names) {
			List<Entry> l = table.get(n);
			if (l == null) {
				continue;
			}
			for (Entry e : l) {
				if (durationOk(durationS, e.durationS) && !passing.contains(e)) {
					passing.add(e);
				}
			}
		}
		if (passing.isEmpty()) {
			return null;
		}
		List<Entry> agree = new ArrayList<>();
		if (!want.isEmpty()) {
			for (Entry e : passing) {
				if (artistAgrees(want, e.artists)) {
					agree.add(e);
				}
			}
		}
		if (!agree.isEmpty()) {
			passing = agree;
		} else if (strict) {
			List<Entry> unnamed = new ArrayList<>();
			for (Entry e : passing) {
				if (e.named.isEmpty()) {
					unnamed.add(e);
				}
			}
			if (unnamed.isEmpty()) {
				return null;
			}
			passing = unnamed;
		}
		Entry best = null;
		for (Entry e : passing) {
			if (best == null || closer(durationS, e, best)) {
				best = e;
			}
		}
		List<String> packs = new ArrayList<>();
		for (Entry e : passing) {
			if (!packs.contains(e.pack)) {
				packs.add(e.pack);
			}
		}
		boolean checked = durationS > 0 && best.durationS > 0;
		return new Match(best, via, packs.size() == 1 && (checked || !agree.isEmpty()), packs.size());
	}

	/** a before b: smaller |duration difference| (both known; unknown = infinity), then index order. */
	private static boolean closer(double want, Entry a, Entry b) {
		double ga = durationGap(want, a.durationS), gb = durationGap(want, b.durationS);
		return ga < gb || (ga == gb && a.pos < b.pos);
	}

	static double durationGap(double want, double have) {
		return want <= 0 || have <= 0 ? Double.POSITIVE_INFINITY : Math.abs(want - have);
	}

	public static boolean durationOk(double want, double have) {
		if (want <= 0 || have <= 0) {
			return true;
		}
		return Math.abs(want - have) <= Math.max(DURATION_TOL_S, DURATION_TOL_FRAC * want);
	}

	// ------------------------------------------------------------------ title cleaning (song_match.py)

	private static final Pattern KEEP = Pattern.compile(
			"\\b(?:instrumental|inst|live|acoustic|unplugged|remix|rmx|mix|slowed|reverb|sped|nightcore"
					+ "|re-?recorded|taylor'?s version|demo|cover|karaoke|acapella|a cappella|session|sessions"
					+ "|extended|reprise|orchestral|piano version|chopped|screwed|8d|bass boosted)\\b");
	private static final Pattern EXTRA = Pattern.compile("^(?:official\\b.*"
			+ "|(?:music |lyrics? |animated |visuali[sz]er |hd |hq |4k |audio )*"
			+ "(?:video|audio|visuali[sz]er|lyrics?)"
			+ "|lyrics?|hd|hq|4k|explicit|clean|audio only|color coded lyrics"
			+ "|(?:4k |hd )?(?:\\d{4} )?(?:digital(?:ly)? )?remaster(?:ed)?(?: version)?(?: \\d{4})?(?: 4k| hd)?"
			+ "|(?:single|album|radio|original) version"
			+ "|(?:feat|ft|featuring|with)\\b.*|prod\\b.*|from\\b.*)$");
	private static final Pattern GROUP = Pattern.compile("[(\\[]([^()\\[\\]]*)[)\\]]");
	private static final Pattern VIDEO_ID = Pattern.compile("\\s*\\[[a-z0-9_-]{11}\\]\\s*$");
	private static final Pattern FEAT = Pattern.compile("\\s(?:feat\\.?|ft\\.?|featuring)\\s[^()\\[\\]]*");
	private static final Pattern DASH = Pattern.compile("\\s[-\\u2013\\u2014]\\s");
	private static final Pattern TAIL = Pattern.compile("\\s(?:official\\s(?:music\\s)?(?:video|audio|lyric video|visuali[sz]er)"
			+ "|lyric video|lyrics|official)\\s*$");
	private static final Pattern SPACES = Pattern.compile("\\s+");
	private static final Pattern ARTIST_SPLIT = Pattern.compile(
			"\\s*(?:,|&|\\+|/|;|\\band\\b|\\bx\\b|\\bvs\\.?|\\bfeat\\.?|\\bft\\.?|\\bfeaturing\\b|\\bwith\\b)\\s*");

	private static String spaces(String s) {
		return SPACES.matcher(s).replaceAll(" ").trim();
	}

	private static String stripGroups(String s) {
		Matcher m = GROUP.matcher(s);
		StringBuffer b = new StringBuffer(s.length());
		while (m.find()) {
			String inner = m.group(1).trim();
			String rep = KEEP.matcher(inner).find() || !EXTRA.matcher(inner).matches() ? " " + inner + " " : " ";
			m.appendReplacement(b, Matcher.quoteReplacement(rep));
		}
		m.appendTail(b);
		return b.toString();
	}

	private static String bare(String s) {
		return spaces(GROUP.matcher(s).replaceAll(" "));
	}

	/** Start/end of the first " - " (or en/em dash) outside brackets, or null. */
	private static int[] dashOutside(String s) {
		Matcher m = DASH.matcher(s);
		while (m.find()) {
			int depth = 0;
			for (int i = 0; i < m.start(); i++) {
				char c = s.charAt(i);
				if (c == '(' || c == '[') {
					depth++;
				} else if ((c == ')' || c == ']') && depth > 0) {
					depth--;
				}
			}
			if (depth == 0) {
				return new int[]{m.start(), m.end()};
			}
		}
		return null;
	}

	/** A title without non-recording extras, lowercased (feed it to norm). Same as song_match.clean_title. */
	public static String cleanTitle(String title) {
		String orig = title == null ? "" : title.toLowerCase(Locale.ROOT);
		String s = VIDEO_ID.matcher(orig).replaceAll("");
		int[] d = dashOutside(s);
		if (d != null) {
			String left = s.substring(0, d[0]).trim(), rest = s.substring(d[1]).trim();
			String restBare = bare(rest), leftBare = bare(left);
			if (restBare.isEmpty() || (EXTRA.matcher(restBare).matches() && !KEEP.matcher(restBare).find())) {
				s = left;                                   // "Title - Remastered 2009"
			} else if (KEEP.matcher(restBare).find() && !KEEP.matcher(leftBare).find()) {
				s = left + " " + rest;                      // "Title - Live at Wembley": keep the whole
			} else {
				s = rest;                                   // "Artist - Title (...)"
			}
		}
		s = stripGroups(s);
		s = FEAT.matcher(s).replaceAll(" ");
		s = spaces(s);
		s = TAIL.matcher(s).replaceAll("");
		s = spaces(s);
		return s.isEmpty() ? orig.trim() : s;
	}

	/** Normalised artist names in a credit ("Stromae &amp; Pomme" -&gt; stromae, pomme). */
	public static List<String> artists(String credit) {
		List<String> out = new ArrayList<>(2);
		if (credit == null || credit.isEmpty()) {
			return out;
		}
		for (String a : ARTIST_SPLIT.split(credit.toLowerCase(Locale.ROOT))) {
			String n = norm(a);
			if (!n.isEmpty() && !out.contains(n)) {
				out.add(n);
			}
		}
		return out;
	}

	static boolean artistAgrees(List<String> want, List<String> have) {
		for (String a : want) {
			for (String b : have) {
				if (a.equals(b) || (a.length() >= 4 && b.length() >= 4 && (a.contains(b) || b.contains(a)))) {
					return true;
				}
			}
		}
		return false;
	}

	private static String prefix(String s) {
		if (s == null) {
			return "";
		}
		int d = s.indexOf(" - ");
		return d > 0 ? s.substring(0, d) : "";
	}

	/** BeatClock.norm without a regex (28k names on a cold ART: 3.3 s with replaceAll): lowercase, letters + numbers. */
	public static String norm(String s) {
		if (s == null) {
			return "";
		}
		String l = s.toLowerCase(Locale.ROOT);
		StringBuilder b = new StringBuilder(l.length());
		for (int i = 0; i < l.length(); ) {
			int cp = l.codePointAt(i);
			switch (Character.getType(cp)) {
				case Character.UPPERCASE_LETTER:
				case Character.LOWERCASE_LETTER:
				case Character.TITLECASE_LETTER:
				case Character.MODIFIER_LETTER:
				case Character.OTHER_LETTER:
				case Character.DECIMAL_DIGIT_NUMBER:
				case Character.LETTER_NUMBER:
				case Character.OTHER_NUMBER:
					b.appendCodePoint(cp);
					break;
				default:
					break;
			}
			i += Character.charCount(cp);
		}
		return b.toString();
	}

	static String normKey(String key) {
		if (!key.startsWith("file:")) {
			return key;
		}
		try {
			return "file:" + URLDecoder.decode(key.substring(5).replace("+", "%2B"), "UTF-8");
		} catch (UnsupportedEncodingException | IllegalArgumentException e) {
			return key;
		}
	}

	static String fileFolder(String key) {
		String path = key.substring(5);
		try {
			path = URLDecoder.decode(path.replace("+", "%2B"), "UTF-8");
		} catch (UnsupportedEncodingException | IllegalArgumentException ignored) {
			// keep encoded
		}
		int slash = path.lastIndexOf('/');
		path = slash >= 0 ? path.substring(0, slash) : "";
		return path.substring(path.lastIndexOf('/') + 1);
	}

	static String fileBase(String key) {
		String path = key.substring(5);
		try {
			path = URLDecoder.decode(path.replace("+", "%2B"), "UTF-8");
		} catch (UnsupportedEncodingException | IllegalArgumentException ignored) {
			// keep encoded
		}
		String base = path.substring(path.lastIndexOf('/') + 1);
		int dot = base.lastIndexOf('.');
		return dot > 0 ? base.substring(0, dot) : base;
	}

	/** Pack identity check (A.5): size, then provenance created + song_id. Null = OK, else why not. */
	public static String identityMismatch(Entry e, SongPack p) throws IOException {
		if (p.bytes != e.packBytes) {
			return "bytes " + p.bytes + " != " + e.packBytes;
		}
		String c = p.created(), s = p.songId();
		if (!e.packCreated.equals(c == null ? "" : c)) {
			return "created " + c + " != " + e.packCreated;
		}
		if (!e.packSongId.equals(s == null ? "" : s)) {
			return "song_id " + s + " != " + e.packSongId;
		}
		return null;
	}
}
