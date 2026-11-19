#!/usr/bin/env python3
"""Synthetic v2 pack for what song_input_vectors.json does not exercise (P1 own tests): a 21.7-min song
(curves/spectrum decimation, m = 2; 200/s m = 3), a build (table 15, song_build_*), a silence, an entry.
Expected values come from the REFERENCE implementation (gen_vectors.py Pack) run on the same pack.
usage: make_synthetic.py <song_input dir> <out dir>"""
import hashlib, json, os, sys
import numpy as np

SI, OUT = sys.argv[1], sys.argv[2]
sys.path.insert(0, SI)
import gen_vectors as G  # noqa: E402

rng = np.random.default_rng(1119)
STEM = "synthetic long"
dur = 1300.0
F = int(dur * 60)
F200 = int(dur * 200)
F50 = int(dur * 50)
beats = np.arange(0.31, dur - 0.5, 0.5) + rng.normal(0, 0.004, size=len(np.arange(0.31, dur - 0.5, 0.5)))
beats = np.sort(beats)
nb = len(beats)
bar_db_idx, blen = [], []
j = 0
while j < nb - 1:
    L = 4 if (j // 4) % 9 else 3
    if j + L > nb - 1:
        L = nb - 1 - j
    bar_db_idx.append(j); blen.append(L); j += L
bar_db_idx = np.array(bar_db_idx, np.int32); blen = np.array(blen, np.int16)
nbar = len(bar_db_idx)
downbeats = beats[bar_db_idx]
segs = [[float(downbeats[0]), 30, 4], [float(downbeats[30]), 2, 3], [float(downbeats[32]), nbar - 32, 4]]
secs = []
cuts = np.linspace(0, dur, 11)
for i in range(10):
    sb = int(np.searchsorted(beats, cuts[i])); eb = int(np.searchsorted(beats, cuts[i + 1]))
    sc = {k: float(rng.uniform()) for k in G.AXES}
    secs.append({"start_s": float(cuts[i]), "end_s": float(cuts[i + 1]) if i < 9 else dur - 1.0, "start_beat": sb,
                 "end_beat": eb, "bars": (eb - sb) / 4.0, "snare_accel": 1.0, "repeat_id": i % 3, "occurrence": i // 3,
                 "score": sc, "raw": {k: float(rng.uniform()) for k in G.AXES},
                 "tension_parts": {k: float(rng.uniform()) for k in ("loud", "roll", "bright", "bass_out", "rise_lu",
                                                                       "roll_x", "bright_oct", "bass_out_db")}})
events = [
    {"type": "build", "t": 300.0, "until": 316.0, "score": 0.8, "into_drop": True, "bars": 8},
    {"type": "drop", "t": 316.0, "strength_lu": 6.0, "void_s": 2.0, "low_jump_db": 9.0, "bass_jump_db": 7.0,
     "drum_jump_db": 5.0, "kicks_before": 0, "kicks_after": 4, "why": "build"},
    {"type": "silence", "t": 600.0, "until": 603.5},
    {"type": "entry", "t": 604.0, "strength_lu": 15.0, "low_jump_db": 3.0, "bass_jump_db": 2.0, "drum_jump_db": 1.0,
     "why": "nonsense"},
    {"type": "build", "t": 900.0, "until": 910.0, "score": 0.5, "bars": 4},
]
meta = {"duration_s": dur, "bpm": 120.0, "beats_per_bar": 4, "meter_conf": 0.9, "key": "F# major",
        "loudness_integrated_lufs": -9.5, "bar_lock_frac": 0.7, "sections": secs, "events": events,
        "meter": {"segments": segs, "changes": [[segs[1][0], 4, 3], [segs[2][0], 3, 4]]}, "fps": 60}
prov = {"pack_ver": 1, "created": "2026-11-19 12:00:00", "song_id": "synthetic0001", "late_s": 0.0005,
        "stems_late_samples": 22, "mix_logits_on_stem_time": True, "test_overlay": False,
        "layers": {"grid": {"ver": 2}, "harmony": {"ver": 1}, "curves": {"ver": 1}, "structure": {"ver": 1}},
        "drum_hits": {"gain_db": -11.0, "lufs": -6.0}, "dropped_before_zero": {"kick": 1, "notes_bass": 2}}
a = {}
a["beats"] = beats; a["downbeats"] = downbeats; a["beats_raw"] = beats
a["bar_db_idx"] = bar_db_idx; a["grid_bar_len"] = blen
a["bar_lock"] = rng.integers(0, 2, nbar).astype(np.uint8)
a["grid_bar_complete"] = rng.integers(0, 2, nbar).astype(np.uint8)
for k in ("struct_novelty_bars", "grid_downbeat_strength", "struct_bar_tension"):
    a[k] = rng.uniform(0, 1, nbar).astype(np.float32)
a["struct_bar_low_db"] = rng.uniform(-60, -10, nbar).astype(np.float32)
for k in ("grid_tempo_bpm", "grid_beat_strength", "grid_drum_presence", "harm_chroma_energy"):
    a[k] = rng.uniform(0, 1, nb).astype(np.float32)
a["grid_gap_after"] = rng.integers(0, 2, nb).astype(bool)
a["novelty_beats"] = rng.uniform(0, 1, nb).astype(np.float16)
a["harm_chord_fit"] = rng.uniform(0, 1, nb).astype(np.float16)
a["harm_chord_root"] = rng.integers(-1, 12, nb).astype(np.int8)
a["harm_chord_qual"] = rng.integers(-1, 2, nb).astype(np.int8)
a["chroma_beats"] = rng.uniform(0, 1, (12, nb)).astype(np.float16)
for k in G.AXES[:6]:
    a["rel_" + k] = rng.uniform(0, 1, F).astype(np.float16)
for k in ("curve_loudness_lufs", "curve_weight", "curve_density_per_s", "curve_brightness_hz", "curve_pulse", "curve_voice"):
    a[k] = rng.uniform(0, 5000 if "hz" in k else 1, F).astype(np.float32)
for sc in ("momentary", "shortterm", "punch_db"):
    a["loud60_" + sc] = rng.uniform(-60, -5, F).astype(np.float32)
    a["loud200_" + sc] = rng.uniform(-60, -5, F200).astype(np.float32)
for s in G.STEMS:
    for sc in ("momentary", "shortterm", "punch_db"):
        x = rng.uniform(-100, -5, F).astype(np.float16)
        x[::997] = -120.0   # below the -95 share floor (finite: real packs are finite, review)
        a[f"stemloud60_{s}_{sc}"] = x
a["bands_u8"] = rng.integers(0, 256, (120, F)).astype(np.uint8)
a["bands200_u8"] = rng.integers(0, 256, (120, F200)).astype(np.uint8)
for k in ("act_mix_b", "act_mix_d", "act_mix_db", "act_dr_b", "act_dr_d", "act_dr_db", "grid_beat_prob", "grid_downbeat_prob"):
    a[k] = rng.uniform(-3, 3, F50).astype(np.float16)
for d, key in G.DRUMS:
    n = 3000 if d == "kick" else 900
    t = np.sort(rng.uniform(0.2, dur - 1, n))
    a[key] = np.stack([t, rng.uniform(0, 1, n), rng.uniform(-50, -10, n)], 1).astype(np.float32)
for i in G.NOTE_INSTR:
    n = 2500
    on = np.sort(rng.uniform(0.1, dur - 2, n))
    off = on + rng.uniform(0.05, 4.0, n)
    a["notes_" + i] = np.stack([rng.integers(28, 90, n), on, off, rng.uniform(0, 1, n)], 1).astype(np.float32)
nc = 300
ct = np.sort(rng.uniform(0, dur, nc)); ct[0] = 0.0
a["harm_chord_seg_t"] = np.stack([ct, np.append(ct[1:], dur)], 1)
a["harm_chord_seg_root"] = rng.integers(-1, 12, nc).astype(np.int8)
a["harm_chord_seg_qual"] = rng.integers(-1, 2, nc).astype(np.int8)
a["harm_chord_seg_beat"] = (np.searchsorted(beats, ct) - 1).astype(np.int32)
a["harm_key_scores"] = rng.uniform(0, 1, 24).astype(np.float32)
a["harm_pc_hist"] = rng.uniform(0, 1, 12).astype(np.float32)
a["curves_density_events"] = np.array([5, 6, 7, 8], np.int32)
a["struct_drop_t"] = np.array([316.0, 500.0]); a["struct_drop_jump_db"] = np.array([12.5, 3.0], np.float32)
a["meta_json"] = np.frombuffer(json.dumps(meta).encode(), np.uint8)
a["provenance_json"] = np.frombuffer(json.dumps(prov).encode(), np.uint8)
os.makedirs(OUT, exist_ok=True)
np.savez_compressed(os.path.join(OUT, STEM + ".npz"), **a)

G.FEAT = OUT
p = G.Pack(STEM)
def sha(b):
    return hashlib.sha256(b).hexdigest()
times = [0.0, 1.0, 299.9, 305.0, 316.001, 450.25, 601.0, 603.9, 604.01, 905.0, 1100.123, dur - 0.5, dur + 20.0]
pts = []
for t in times:
    U, bands = p.now(t)
    pts.append({"t": t, "uniforms": U, "song_bands": bands})
dirs = [[float(x) for x in d] for d in p.dir]
out = {"stem": STEM, "rows": int(p.table.shape[0]), "dir": dirs,
       "table_sha": G.table_checksums(p.table, p.dir),
       "build_items": [[[float(x) for x in tx] for tx in it] for it in p.items[15]],
       "curves": {"rate": p.curves_rate, "frames": int(p.curves_frames),
                  "sha_f16": sha(np.ascontiguousarray(p.curves_tex).astype("<f2").tobytes())},
       "spectrum": {"rate": p.spec_rate, "frames": int(p.spec_frames), "sha": sha(np.ascontiguousarray(p.spec_tex).tobytes())},
       "curves200": {"rate": p.c200_rate, "frames": int(p.c200_frames),
                     "sha_f16": sha(np.ascontiguousarray(p.c200_tex).astype("<f2").tobytes())},
       "spectrum200": {"rate": p.s200_rate, "frames": int(p.s200_frames), "sha": sha(np.ascontiguousarray(p.s200_tex).tobytes())},
       "points": pts}
def nanfind(o, path=""):
    if isinstance(o, float) and o != o: print("NaN at", path)
    elif isinstance(o, dict): [nanfind(v, path + "/" + str(k)) for k, v in o.items()]
    elif isinstance(o, list): [nanfind(v, path + "/" + str(i)) for i, v in enumerate(o)]
nanfind(out)
json.dump(out, open(os.path.join(OUT, "expected.json"), "w"), allow_nan=False)
# raw textures for a per-texel compare (1 f16 ulp allowed): (channels, frames) <f2 and (frames, 120) u8
np.ascontiguousarray(p.curves_tex).astype("<f2").tofile(os.path.join(OUT, "curves.f16"))
np.ascontiguousarray(p.c200_tex).astype("<f2").tofile(os.path.join(OUT, "curves200.f16"))
np.ascontiguousarray(p.spec_tex).tofile(os.path.join(OUT, "spectrum.u8"))
np.ascontiguousarray(p.s200_tex).tofile(os.path.join(OUT, "spectrum200.u8"))
print("synthetic pack + expected values written to", OUT)
