package com.termux.shadereditor.beat;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * SONG_INPUT_SPEC.md P2 load probe: open packs from ~/.shader/features_v2, check their identity
 * against the song index, build the song model (tables + the now-value curves) and report inflate
 * time and heap. Plain Java: runs inside the app (intent SONG_PROBE) and standalone on the phone's
 * ART via dalvikvm (main) -- the same libcore ZipFile on the same ZIP64 packs.
 */
public final class SongProbe {
	public interface Out {
		void line(String s);
	}

	public static final String[] DEFAULT_STEMS = {"Muse - Hexagons", "tricot - 18, 19", "06 Decay",
			"Stromae - Multitude, le film (Full concert)"};

	public static List<String> run(SongNames names, File packs, File indexFile, String[] stems, boolean textures,
			Out out) {
		List<String> lines = new ArrayList<>();
		Out o = s -> {
			lines.add(s);
			if (out != null) {
				out.line(s);
			}
		};
		SongIndex index = null;
		try {
			long t0 = System.nanoTime();
			index = SongIndex.load(indexFile);
			o.line(String.format(Locale.US, "SongInput index %d tracks %.1f ms (%s)", index.entries.size(),
					(System.nanoTime() - t0) / 1e6, indexFile));
		} catch (Exception e) {
			o.line("SongInput error index " + indexFile + ": " + e);
		}
		Runtime rt = Runtime.getRuntime();
		for (String stem : stems) {
			SongPack p = null;
			try {
				gc();
				long heap0 = rt.totalMemory() - rt.freeMemory();
				File f = new File(packs, stem + ".npz");
				long t0 = System.nanoTime();
				p = SongPack.open(f);
				String why = "no index entry";
				if (index != null) {
					for (SongIndex.Entry e : index.entries) {
						if (e.pack.equals(f.getName())) {
							why = SongIndex.identityMismatch(e, p);
							break;
						}
					}
				}
				long t1 = System.nanoTime();
				SongModel m = new SongModel(names, p, stem);
				long t2 = System.nanoTime();
				m.prepareCurvesNow();
				long t3 = System.nanoTime();
				long heap1 = rt.totalMemory() - rt.freeMemory();
				double[] v = new double[names.floats];
				long t4 = System.nanoTime();
				int n = 600;
				for (int i = 0; i < n; i++) {
					m.eval(30.0 + i / 60.0, 1.0, v, null);
				}
				double evalUs = (System.nanoTime() - t4) / 1e3 / n;
				String tex = "";
				if (textures) {
					long a = System.nanoTime();
					SongModel.CurveTex c = m.buildCurves();
					long b = System.nanoTime();
					m.prepareBands();
					SongModel.SpecTex s = m.buildSpectrum(false);
					long d = System.nanoTime();
					tex = String.format(Locale.US, " curves %.0f ms (%dx%d) spectrum %.0f ms (%dx%d)", (b - a) / 1e6,
							c.width, c.height, (d - b) / 1e6, s.width, s.height);
				}
				o.line(String.format(Locale.US,
						"SongInput load %.0f %s | open+identity %.1f ms, tables %.1f ms, curves-now %.1f ms, eval %.1f us/frame,"
								+ " %d B file, %d table rows, inflated %.1f MB, heap +%.1f MB%s%s",
						(t3 - t0) / 1e6, stem, (t1 - t0) / 1e6, (t2 - t1) / 1e6, (t3 - t2) / 1e6, evalUs, p.bytes,
						m.tableRows, p.inflatedBytes() / 1e6, (heap1 - heap0) / 1e6, tex,
						m.overflowLog != null ? " " + m.overflowLog : ""));
				if (why != null) {
					o.line("SongInput stale " + stem + " (" + why + ")");
				}
			} catch (OutOfMemoryError e) {
				o.line("SongInput error OOM " + stem);
			} catch (Throwable e) {
				o.line("SongInput error " + stem + ": " + e);
			} finally {
				if (p != null) {
					try {
						p.close();
					} catch (Exception ignored) {
						// probe
					}
				}
			}
		}
		gc();
		o.line(String.format(Locale.US, "SongInput probe done, heap %.1f MB of max %.0f MB",
				(rt.totalMemory() - rt.freeMemory()) / 1e6, rt.maxMemory() / 1e6));
		return lines;
	}

	private static void gc() {
		System.gc();
		System.runFinalization();
		System.gc();
	}

	/** dalvikvm -cp probe.dex com.termux.shadereditor.beat.SongProbe names.json packsDir index.json [textures] */
	public static void main(String[] a) throws Exception {
		SongNames names = new SongNames(new String(java.nio.file.Files.readAllBytes(new File(a[0]).toPath()),
				java.nio.charset.StandardCharsets.UTF_8));
		System.out.println(names.logLine());
		run(names, new File(a[1]), new File(a[2]), DEFAULT_STEMS, a.length > 3, System.out::println);
	}
}
