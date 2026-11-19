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

/**
 * The small song index (~/.shader/song_index.json, ~2.7 MB for 7,151 tracks; written by
 * `beatmaps-sync-pixel --song-index`): which v2 pack belongs to what the player reports. Replaces
 * beatmaps.json on the phone (2026-11-19: a 63 MB beatmaps.json crash-looped the app with an
 * OutOfMemoryError). Matching = BeatClock's rules (normalised title / artist+title, file-name stems,
 * exact desktop keys incl. yt:&lt;id&gt;), the identity fields are SONG_INPUT_SPEC.md A.5.
 * Plain Java; the parsed tree is dropped after the compact entries are built.
 */
public final class SongIndex {
	public static final double DURATION_TOL_S = 2.0;

	public static final class Entry {
		public final String artist, title, pack, packCreated, packSongId;
		public final double durationS, bpm;
		public final long packBytes;
		final boolean exactKey;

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
			out.add(e);
			idx.addName(norm(e.title), e);
			idx.addName(norm(e.artist + e.title), e);
			for (Object k : keys) {
				String key = String.valueOf(k);
				idx.byKey.putIfAbsent(normKey(key), e);
				if (key.startsWith("file:")) {
					String base = fileBase(key);
					idx.addName(norm(base), e);
					int dash = base.indexOf(" - ");
					if (dash > 0) {
						idx.addName(norm(base.substring(dash + 3)), e);
					}
				}
			}
		}
		return idx;
	}

	private void addName(String n, Entry e) {
		if (n.isEmpty()) {
			return;
		}
		List<Entry> l = byName.computeIfAbsent(n, k -> new ArrayList<>(1));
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
	 * What a media session reports -> the track (BeatClock.match rules), null when nothing matches.
	 * mediaId: the session's METADATA_KEY_MEDIA_ID (YouTube Music: the video id) -> yt:&lt;id&gt; first.
	 */
	public Entry match(String artist, String title, double durationS, String mediaId) {
		if (mediaId != null && !mediaId.isEmpty()) {
			Entry e = byKey.get("yt:" + mediaId);
			if (e != null) {
				return e;
			}
		}
		if (title == null || title.isEmpty()) {
			return null;
		}
		String[] want = artist == null || artist.isEmpty() ? new String[]{norm(title)}
				: new String[]{norm(title), norm(artist + title)};
		Entry best = null;
		int bestPos = Integer.MAX_VALUE;
		for (String n : want) {
			List<Entry> l = byName.get(n);
			if (l == null) {
				continue;
			}
			for (Entry e : l) {
				if (!e.exactKey && durationS > 0
						&& Math.abs(durationS - e.durationS) > Math.max(DURATION_TOL_S, 0.1 * durationS)) {
					continue;
				}
				int pos = entries.indexOf(e);   // index order decides, like the old linear scan
				if (pos < bestPos) {
					best = e;
					bestPos = pos;
				}
				break;
			}
		}
		return best;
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
