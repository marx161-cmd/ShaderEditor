package com.termux.shadereditor.beat;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

/**
 * Which song inputs ONE program declares (B.1 "opt-in by declaration"), built once at configure from
 * the active uniforms. null = the program declares no song_ name: nothing is computed, set or bound for
 * it (SONG_INPUT_SPEC.md "Done (P)": a shader with no song_ name keeps its uniform set and does no song
 * work). Plain Java (the JVM test drives it with a fake "has uniform" predicate).
 */
public final class SongPlan {
	public final List<SongNames.Uniform> scalars = new ArrayList<>();
	public final List<SongNames.Uniform> arrays = new ArrayList<>();
	public final List<String> textures = new ArrayList<>();
	public int needs;              // SongLoader.NEED_* for this program
	public boolean bands;          // song_bands (now)

	private SongPlan() {
	}

	/** null when the program declares no song input. */
	public static SongPlan build(SongNames n, Predicate<String> has) {
		SongPlan p = new SongPlan();
		for (SongNames.Uniform u : n.uniforms) {
			if (has.test(u.name)) {
				(u.array > 0 ? p.arrays : p.scalars).add(u);
			}
		}
		for (String t : n.textures) {
			if (has.test(t)) {
				p.textures.add(t);
			}
		}
		if (p.scalars.isEmpty() && p.arrays.isEmpty() && p.textures.isEmpty()) {
			return null;
		}
		p.needs = SongLoader.NEED_CURVES_NOW;      // levels / shares / rel / probs
		for (List<SongNames.Uniform> l : java.util.Arrays.asList(p.scalars, p.arrays)) {
			for (SongNames.Uniform u : l) {
				if (SongStemBands.isName(u.name)) {
					p.needs |= SongLoader.NEED_STEMBANDS;   // names v2: the stem band side file
				}
			}
		}
		for (String t : p.textures) {
			switch (t) {
				case "song_curves": p.needs |= SongLoader.NEED_CURVES_TEX; break;
				case "song_spectrum": p.needs |= SongLoader.NEED_SPECTRUM_TEX; break;
				case "song_curves200": p.needs |= SongLoader.NEED_CURVES200_TEX; break;
				case "song_spectrum200": p.needs |= SongLoader.NEED_SPECTRUM200_TEX; break;
				case "song_bands": p.needs |= SongLoader.NEED_BANDS; p.bands = true; break;
				default: break;
			}
		}
		return p;
	}
}
