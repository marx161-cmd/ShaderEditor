#!/usr/bin/env python3
"""names VERSION 2 reference values for SongStemBandsTest (2026-12-04).

For a fixed, seeded pick of songs that have both a pack (features_v2) and a stem band side file (stem_bands_v2) on
comrade: every names-v2 uniform at ~40 heard times per song (edges, phrase starts +-1/120 s, seeded random times),
computed with gen_vectors.ref_stem_bands (the INDEPENDENT reference of song_input_vectors.json) plus the same
stemband_now rule as gen_vectors Pack.uniforms. Writes stembands_vectors.json next to this script.

usage: python make_stembands.py <shader-backdrop/song_input dir> [n_songs]
"""
import hashlib
import json
import os
import random
import sys

import numpy as np

SI = sys.argv[1]
N_SONGS = int(sys.argv[2]) if len(sys.argv) > 2 else 6
sys.path.insert(0, SI)
import gen_vectors as gv                                       # noqa: E402

FEAT = os.path.expanduser("~/.local/share/shader-backdrop/features_v2")
SBDIR = gv.SBDIR
TA, MA = gv.TA, gv.MA


def sha256(p):
    h = hashlib.sha256()
    with open(p, "rb") as f:
        for b in iter(lambda: f.read(1 << 20), b""):
            h.update(b)
    return h.hexdigest()


def dur_of(stem):
    z = np.load(os.path.join(FEAT, stem + ".npz"))
    return float(json.loads(bytes(z["meta_json"]).decode("utf-8"))["duration_s"])


def interp(arr, t, dur):
    if t < 0 or t > dur or len(arr) == 0:
        return None
    x = t * 60.0
    n = len(arr)
    if x >= n - 1:
        return float(arr[n - 1])
    k = int(np.floor(x))
    a0, a1 = float(arr[k]), float(arr[k + 1])
    return a0 + (x - k) * (a1 - a0)


def now(sb, t, dur):
    U = {}
    for st in gv.SB_ORDER:
        d = sb.get(st) if sb else None
        names2 = [f"song_{st}_{w}" for w in ("present", "attack", "height", "phrase_in", "phrase_since",
                                             "phrase_strength", "phrase_next_strength")]
        if st != "drums":
            names2.append(f"song_{st}_chroma")
        if d is None:
            for n2 in names2:
                U[n2] = [MA] * 12 if n2.endswith("_chroma") else (TA if n2.endswith(("_in", "_since")) else MA)
            continue
        for w in ("present", "attack", "height"):
            v = interp(d[w], t, dur)
            U[f"song_{st}_{w}"] = v if v is not None else MA
        if "chroma" in d:
            U[f"song_{st}_chroma"] = [(lambda v: v if v is not None else 0.0)(interp(d["chroma"][c], t, dur))
                                      for c in range(12)]
        ph = d["phrases"]
        nxt = [q for q in ph if q[0] > t]
        prv = [q for q in ph if q[0] <= t]
        U[f"song_{st}_phrase_in"] = nxt[0][0] - t if nxt else TA
        U[f"song_{st}_phrase_since"] = t - prv[-1][0] if prv else TA
        U[f"song_{st}_phrase_strength"] = prv[-1][1] if prv else MA
        U[f"song_{st}_phrase_next_strength"] = nxt[0][1] if nxt else MA
    U["song_stembands_known"] = 2.0 if sb else 0.0
    return U


def main():
    have = sorted(f[:-4] for f in os.listdir(SBDIR) if f.endswith(".npz"))
    rng = random.Random(20261204)
    rng.shuffle(have)
    picks = []
    for stem in have:
        if len(picks) >= N_SONGS:
            break
        if not os.path.exists(os.path.join(FEAT, stem + ".npz")):
            continue
        sp = os.path.join(SBDIR, stem + ".npz")
        if os.path.getsize(sp) > 40 << 20:
            continue
        picks.append(stem)
    songs = []
    for stem in picks:
        sp = os.path.join(SBDIR, stem + ".npz")
        sb = gv.ref_stem_bands(sp)
        dur = dur_of(stem)
        ts = [-0.5, 0.0, 1.0 / 120.0, dur, dur + 0.5]
        for st in ("vocals", "bass", "drums", "guitar"):
            if sb and st in sb:
                for start, _ in sb[st]["phrases"][:3]:
                    ts += [start - 1.0 / 120.0, start, start + 1.0 / 120.0]
        r = random.Random(stem)
        ts += [r.uniform(0.0, dur) for _ in range(20)]
        F = max((len(d["present"]) for d in sb.values()), default=0) if sb else 0
        if F:
            ts.append((F - 1) / 60.0)
        pts = [{"t": t, "uniforms": now(sb, t, dur)} for t in ts]
        nph = {st: len(d["phrases"]) for st, d in sb.items()} if sb else {}
        songs.append({"stem": stem, "side_sha256": sha256(sp), "side_bytes": os.path.getsize(sp), "duration_s": dur,
                      "phrases": nph, "points": pts})
        print(stem, len(pts), "points", nph, flush=True)
    doc = {"generator": "app/src/test/resources/songinput/make_stembands.py (gen_vectors.ref_stem_bands)",
           "gen_vectors_sha256": sha256(os.path.join(SI, "gen_vectors.py")),
           "names_sha256": json.load(open(os.path.join(SI, "song_input_names.json")))["names_sha256"],
           "songs": songs}
    out = os.path.join(os.path.dirname(os.path.abspath(__file__)), "stembands_vectors.json")
    with open(out, "w") as f:
        json.dump(doc, f, separators=(",", ":"))
    print("wrote", out)


if __name__ == "__main__":
    main()
