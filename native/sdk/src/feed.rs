//! Helpers for the two feed layouts (SimFeed.java; same bytes as the old files). Ported brains can keep their own
//! writer / reader code and simply point it at `host.feed_out()` / `host.inbox()`; new modules can use these.

use crate::Region;

pub const FEED_MAGIC: &[u8; 4] = b"RBF1";
pub const INBOX_MAGIC: u32 = 0x3149_4252; // "RBI1"
pub const HDR: usize = 64;
pub const REC: usize = 80;
pub const MAX_REC: usize = 256;

/// Writes uniform records into `<name>.bin`'s layout: each record becomes a uniform of that name in every pass.
/// `interp` records are blended from the previous to the current value (Catmull-Rom over the last snapshots) and
/// shown DELAY later (SimFeed: 0.120 s for files; in memory the same), others jump.
pub struct FeedWriter {
    region: Region,
    seq: u32,
    names: Vec<String>,
    cur: Vec<([f32; 4], u8, bool, u8)>, // values, ncomp, interp, kind (0 float, 1 int)
    prev: Vec<[f32; 4]>,
    t_prev: f64,
    t_cur: f64,
    cut: bool,
}

impl FeedWriter {
    pub fn new(region: Region) -> FeedWriter {
        FeedWriter { region, seq: 0, names: Vec::new(), cur: Vec::new(), prev: Vec::new(), t_prev: 0.0, t_cur: 0.0, cut: true }
    }

    fn slot(&mut self, name: &str) -> usize {
        if let Some(i) = self.names.iter().position(|n| n == name) {
            return i;
        }
        self.names.push(name.chars().take(31).collect());
        self.cur.push(([0.0; 4], 1, false, 0));
        self.prev.push([0.0; 4]);
        self.cut = true; // a new layout: no blending on this snapshot
        self.names.len() - 1
    }

    /// float / vec2 / vec3 / vec4 uniform (1..4 values).
    pub fn set(&mut self, name: &str, v: &[f32], interp: bool) {
        let i = self.slot(name);
        let mut a = [0.0f32; 4];
        for (k, x) in v.iter().take(4).enumerate() { a[k] = *x; }
        self.cur[i] = (a, v.len().clamp(1, 4) as u8, interp, 0);
    }

    /// int uniform.
    pub fn set_int(&mut self, name: &str, v: i32) {
        let i = self.slot(name);
        self.cur[i] = ([v as f32, 0.0, 0.0, 0.0], 1, false, 1);
    }

    /// Write one snapshot taken at `t_s` (CLOCK_MONOTONIC seconds, e.g. `host.now_ns() as f64 / 1e9`).
    pub fn publish(&mut self, t_s: f64) {
        let n = self.names.len().min(MAX_REC);
        self.seq = self.seq.wrapping_add(1) | 1; // odd = writing
        self.region.store_u32(8, self.seq);
        for i in 0..n {
            let (v, nc, ip, kind) = self.cur[i];
            let ip = ip && !self.cut;
            let mut rec = [0u8; REC];
            let nb = self.names[i].as_bytes();
            rec[..nb.len().min(31)].copy_from_slice(&nb[..nb.len().min(31)]);
            rec[32] = kind;
            rec[33] = nc;
            rec[34] = ip as u8;
            let src = if ip { self.prev[i] } else { v };
            for k in 0..4 {
                rec[36 + 4 * k..40 + 4 * k].copy_from_slice(&src[k].to_le_bytes());
                rec[52 + 4 * k..56 + 4 * k].copy_from_slice(&v[k].to_le_bytes());
            }
            self.region.write_bytes(HDR + i * REC, &rec);
            self.prev[i] = v;
        }
        self.t_prev = if self.cut { t_s } else { self.t_cur };
        self.t_cur = t_s;
        self.cut = false;
        let mut h = [0u8; 32];
        h[0..4].copy_from_slice(FEED_MAGIC);
        h[4..8].copy_from_slice(&1u32.to_le_bytes());
        h[12..16].copy_from_slice(&(n as u32).to_le_bytes());
        h[16..24].copy_from_slice(&self.t_prev.to_le_bytes());
        h[24..32].copy_from_slice(&self.t_cur.to_le_bytes());
        self.region.write_bytes(0, &h[0..8]);
        self.region.write_bytes(12, &h[12..32]);
        self.seq = self.seq.wrapping_add(1); // even = complete
        self.region.store_u32(8, self.seq);
    }
}

/// `<name>.in.bin` (version 4), read with its seqlock.
#[derive(Clone, Debug, Default)]
pub struct Inbox {
    pub version: i32,
    pub visible: bool,
    /// the app's frame clock (CLOCK_MONOTONIC seconds); grows every drawn frame
    pub heartbeat: f64,
    pub canvas: [f32; 2],
    /// CONTROL NOTIFICATION button presses (header 32..63)
    pub buttons: [i32; 8],
    /// one-finger taps confirmed by the launcher, and where (canvas px, y up)
    pub boops: i32,
    pub boop: [f32; 2],
    pub taps3: i32,
    pub tap3: [f32; 2],
    /// live pointers (canvas px, y up), up to 4; `gesture_seq` steps on every finger-down; `moved` = beyond tap slop
    pub pointers: Vec<[f32; 2]>,
    pub moved: bool,
    pub gesture_seq: i32,
    pub sensors_on: bool,
    pub gravity: [f32; 3],
    pub gyro: [f32; 3],
    /// beat clock (valid when beat_valid)
    pub beat_count: f32,
    pub beat_phase: f32,
    pub beat_conf: f32,
    pub beat_bpm: f32,
    pub drop_in: f32,
    pub bar_phase: f32,
    pub song_pos: f32,
    pub beat_valid: bool,
}

impl Inbox {
    /// One consistent copy, or None (not written yet / torn twice).
    pub fn read(r: &Region) -> Option<Inbox> {
        if r.len() < 196 { return None; }
        for _ in 0..3 {
            let s1 = r.load_u32(8);
            if s1 & 1 != 0 { std::thread::yield_now(); continue; }
            let mut b = vec![0u8; 196];
            r.read_bytes(0, &mut b);
            if r.load_u32(8) != s1 { continue; }
            let i32_at = |o: usize| i32::from_le_bytes(b[o..o + 4].try_into().unwrap());
            let f32_at = |o: usize| f32::from_le_bytes(b[o..o + 4].try_into().unwrap());
            if i32_at(0) as u32 != INBOX_MAGIC { return None; }
            let n = (i32_at(88).max(0) as usize).min(4);
            let mut buttons = [0; 8];
            for (k, bt) in buttons.iter_mut().enumerate() { *bt = i32_at(32 + 4 * k); }
            return Some(Inbox {
                version: i32_at(4),
                visible: i32_at(12) != 0,
                heartbeat: f64::from_le_bytes(b[16..24].try_into().unwrap()),
                canvas: [f32_at(24), f32_at(28)],
                buttons,
                boops: i32_at(64),
                boop: [f32_at(68), f32_at(72)],
                taps3: i32_at(76),
                tap3: [f32_at(80), f32_at(84)],
                pointers: (0..n).map(|k| [f32_at(100 + 8 * k), f32_at(104 + 8 * k)]).collect(),
                moved: i32_at(92) != 0,
                gesture_seq: i32_at(96),
                sensors_on: i32_at(132) != 0,
                gravity: [f32_at(140), f32_at(144), f32_at(148)],
                gyro: [f32_at(152), f32_at(156), f32_at(160)],
                beat_count: f32_at(164),
                beat_phase: f32_at(168),
                beat_conf: f32_at(172),
                beat_bpm: f32_at(176),
                drop_in: f32_at(180),
                bar_phase: f32_at(184),
                song_pos: f32_at(188),
                beat_valid: i32_at(192) == 1,
            });
        }
        None
    }
}
