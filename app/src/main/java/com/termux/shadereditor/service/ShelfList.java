package com.termux.shadereditor.service;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shadereditor.database.DataRecords;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * v156 WALLPAPER SHELF: the owner's OWN picked list of wallpapers (never the full shader list). Stored in ShaderEditor's
 * shared prefs file "wallpaper_shelf" (key "picked", one "id TAB name" line per row, in shelf order). The id is
 * ShaderDao's numeric id (kept when a shader is renamed in the editor); the name is the last name seen, used to show a
 * missing row and to find the shader again by name if its id is gone (index rebuilt, file re-created).
 * Main thread for edits; {@link #resolve} may run on any thread.
 */
public final class ShelfList {
	private static final String PREFS = "wallpaper_shelf";
	private static final String KEY = "picked";

	public static final class Entry {
		public final long id;
		public final String name;
		public final boolean missing;

		Entry(long id, String name, boolean missing) {
			this.id = id;
			this.name = name;
			this.missing = missing;
		}
	}

	private ShelfList() {
	}

	@NonNull
	public static List<Entry> load(@NonNull Context context) {
		List<Entry> out = new ArrayList<>();
		for (String line : prefs(context).getString(KEY, "").split("\n")) {
			int tab = line.indexOf('\t');
			if (tab <= 0) {
				continue;
			}
			try {
				out.add(new Entry(Long.parseLong(line.substring(0, tab)), line.substring(tab + 1), false));
			} catch (NumberFormatException ignored) {
				// not ours
			}
		}
		return out;
	}

	public static void save(@NonNull Context context, @NonNull List<Entry> list) {
		StringBuilder sb = new StringBuilder();
		for (Entry e : list) {
			sb.append(e.id).append('\t').append(e.name).append('\n');
		}
		prefs(context).edit().putString(KEY, sb.toString()).apply();
	}

	/**
	 * Current names for the stored rows: by id first, else by the stored name (re-bound to the new id), else missing.
	 * Saves the list when a name or id changed.
	 */
	@NonNull
	public static List<Entry> resolve(@NonNull Context context, @NonNull List<DataRecords.ShaderInfo> all) {
		Map<Long, String> byId = new HashMap<>();
		Map<String, Long> byName = new HashMap<>();
		for (DataRecords.ShaderInfo s : all) {
			if (s.name() != null) {
				byId.put(s.id(), s.name());
				byName.put(s.name(), s.id());
			}
		}
		List<Entry> stored = load(context);
		List<Entry> out = new ArrayList<>();
		boolean changed = false;
		for (Entry e : stored) {
			String now = byId.get(e.id);
			if (now != null) {
				changed |= !now.equals(e.name);
				out.add(new Entry(e.id, now, false));
				continue;
			}
			Long id = byName.get(e.name);
			if (id != null) {
				changed = true;
				out.add(new Entry(id, e.name, false));
			} else {
				out.add(new Entry(e.id, e.name, true));
			}
		}
		if (changed) {
			save(context, out);
		}
		return out;
	}

	/** Puts a shader at row [at] (replace), or appends when at < 0 / past the end. */
	public static void put(@NonNull Context context, int at, long id, @NonNull String name) {
		List<Entry> list = load(context);
		Entry e = new Entry(id, name, false);
		if (at >= 0 && at < list.size()) {
			list.set(at, e);
		} else {
			list.add(e);
		}
		save(context, list);
	}

	public static void remove(@NonNull Context context, int at) {
		List<Entry> list = load(context);
		if (at >= 0 && at < list.size()) {
			list.remove(at);
			save(context, list);
		}
	}

	public static void move(@NonNull Context context, int at, int by) {
		List<Entry> list = load(context);
		int to = at + by;
		if (at >= 0 && at < list.size() && to >= 0 && to < list.size()) {
			list.add(to, list.remove(at));
			save(context, list);
		}
	}

	@Nullable
	public static DataRecords.ShaderInfo byName(@NonNull List<DataRecords.ShaderInfo> all, @NonNull String name) {
		String want = name.endsWith(".glsl") ? name.substring(0, name.length() - 5) : name;
		for (DataRecords.ShaderInfo s : all) {
			if (want.equals(s.name())) {
				return s;
			}
		}
		return null;
	}

	private static SharedPreferences prefs(Context context) {
		return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
	}
}
