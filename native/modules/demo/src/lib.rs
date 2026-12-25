//! module "demo" -- the test module for the host. It touches every part of the interface once:
//! - stream texture: `EXT_TEXTURE_demo_cells r8 <w> <h>` filled and published every step (30 steps/s by default)
//! - shelf controls in memory: `pattern` (choice) picks what is drawn, `speed` (slider) scales motion, `freeze`
//!   (toggle) stops the decay, `burst` (button) drops a big blob, `word` (text) and `photo` (image) show in the status
//! - touches: the inbox's live pointers paint cells; launcher-confirmed taps (boops) are counted
//! - feed records (uniforms): `u_demoStep` (interpolated), `u_demoPtr` (x, y, pointers), `u_demoPattern` (int)
//! - status text for the shelf; pause when hidden (the host stops stepping), slow-down when Android asks
use shader_module::feed::{FeedWriter, Inbox};
use shader_module::{export_module, Event, Host, Module, Params, Step, CTL_BUTTON, TEX_R8};

pub struct Demo {
    feed: FeedWriter,
    cells: Vec<f32>,
    w: usize,
    h: usize,
    steps: u64,
    phase: f32,
    pattern: i32,
    speed: f32,
    freeze: bool,
    burst_seen: Option<f32>,
    bursts: u32,
    word: String,
    photo: String,
    visible: bool,
    slow: f32,
    shown_frames: u64,
    rng: u32,
    pointers: usize,
    boops: i32,
    last_ptr: [f32; 2],
    canvas: [f32; 2],
    paused_times: u32,
}

impl Demo {
    fn rand(&mut self) -> f32 {
        self.rng ^= self.rng << 13;
        self.rng ^= self.rng >> 17;
        self.rng ^= self.rng << 5;
        (self.rng >> 8) as f32 / (1u32 << 24) as f32
    }

    fn disk(&mut self, cx: f32, cy: f32, r: f32, v: f32) {
        let (w, h) = (self.w as i32, self.h as i32);
        let ri = r.ceil() as i32;
        for y in (cy as i32 - ri).max(0)..(cy as i32 + ri + 1).min(h) {
            for x in (cx as i32 - ri).max(0)..(cx as i32 + ri + 1).min(w) {
                let d = ((x as f32 - cx).powi(2) + (y as f32 - cy).powi(2)).sqrt();
                if d <= r {
                    let c = &mut self.cells[y as usize * self.w + x as usize];
                    *c = c.max(v * (1.0 - 0.5 * d / r.max(1.0)));
                }
            }
        }
    }

    fn read_controls(&mut self, host: &Host) {
        for c in host.controls() {
            match c.id.as_str() {
                "pattern" => self.pattern = c.value.round() as i32,
                "speed" => self.speed = c.value,
                "freeze" => self.freeze = c.value.round() != 0.0,
                "burst" if c.kind == CTL_BUTTON => {
                    // a button = a press counter; act when it grows (the first sight only syncs)
                    if let Some(seen) = self.burst_seen {
                        if c.value > seen {
                            self.bursts += 1;
                            let (cx, cy) = (self.w as f32 * 0.5, self.h as f32 * 0.5);
                            self.disk(cx, cy, self.w as f32 * 0.3, 1.0);
                        }
                    }
                    self.burst_seen = Some(c.value);
                }
                "word" => self.word = c.text.clone(),
                "photo" => self.photo = c.text.clone(),
                _ => {}
            }
        }
    }
}

impl Module for Demo {
    fn create(host: &Host, params: &Params) -> Result<Self, String> {
        let rate: f32 = params.parse("rate", 30.0);
        host.set_rate(rate);
        host.log(&format!("demo: create, rate {rate}, params {:?}", params.0));
        let mut d = Demo {
            feed: FeedWriter::new(host.feed_out()),
            cells: Vec::new(),
            w: 0,
            h: 0,
            steps: 0,
            phase: 0.0,
            pattern: 0,
            speed: 1.0,
            freeze: false,
            burst_seen: None,
            bursts: 0,
            word: String::new(),
            photo: String::new(),
            visible: false,
            slow: 1.0,
            shown_frames: 0,
            rng: 0x9E37_79B9,
            pointers: 0,
            boops: 0,
            last_ptr: [0.0; 2],
            canvas: [0.0; 2],
            paused_times: 0,
        };
        d.read_controls(host);
        host.set_status("demo: created, waiting for the first frame");
        Ok(d)
    }

    fn event(&mut self, host: &Host, ev: Event) {
        match ev {
            Event::Visible(v) => {
                if !v && self.visible { self.paused_times += 1; }
                self.visible = v;
                host.log(&format!("demo: visible {v} (steps so far {})", self.steps));
            }
            Event::Power { slow, flags, thermal } => {
                self.slow = slow;
                host.log(&format!("demo: power slow {slow} flags {flags} thermal {thermal}"));
            }
            Event::Controls => {
                self.read_controls(host);
                host.log(&format!("demo: controls pattern {} speed {} freeze {} bursts {} word '{}'",
                                  self.pattern, self.speed, self.freeze, self.bursts, self.word));
            }
            Event::Shader => host.log("demo: shader changed"),
        }
    }

    fn step(&mut self, host: &Host, st: &Step) {
        let Some(tex) = host.texture("demo_cells") else {
            host.set_status("demo: the shader declares no EXT_TEXTURE_demo_cells (r8)");
            return;
        };
        if tex.info.format != TEX_R8 {
            host.set_status("demo: EXT_TEXTURE_demo_cells must be r8");
            return;
        }
        let (w, h) = (tex.info.width as usize, tex.info.height as usize);
        if w != self.w || h != self.h {
            self.w = w;
            self.h = h;
            self.cells = vec![0.0; w * h];
        }
        // touches: live pointers from the inbox (canvas px, y up) -> grid cells (row 0 = top, like the .bin rows)
        if let Some(ib) = host.inbox().and_then(|r| Inbox::read(&r)) {
            self.canvas = ib.canvas;
            self.pointers = ib.pointers.len();
            self.boops = ib.boops;
            if ib.canvas[0] > 0.0 && ib.canvas[1] > 0.0 {
                for p in ib.pointers.clone() {
                    let gx = p[0] / ib.canvas[0] * w as f32;
                    let gy = (1.0 - p[1] / ib.canvas[1]) * h as f32;
                    self.last_ptr = p;
                    self.disk(gx, gy, 4.0, 1.0);
                }
            }
        }
        let dt = (st.dt_s as f32).min(0.1);
        self.phase += dt * self.speed;
        if !self.freeze {
            for c in self.cells.iter_mut() { *c *= 0.94; }
            match self.pattern {
                0 => {
                    // a ring that breathes
                    let r = (0.15 + 0.12 * (self.phase * 2.0).sin()) * w as f32;
                    let (cx, cy) = (w as f32 * 0.5, h as f32 * 0.5);
                    for k in 0..64 {
                        let a = k as f32 / 64.0 * std::f32::consts::TAU;
                        self.disk(cx + r * a.cos(), cy + r * a.sin(), 1.5, 0.9);
                    }
                }
                1 => {
                    // rain
                    for _ in 0..6 {
                        let (x, y) = (self.rand() * w as f32, self.rand() * h as f32);
                        self.disk(x, y, 2.0, 1.0);
                    }
                }
                _ => {
                    // a sweeping bar
                    let y = ((self.phase * 0.5).fract()) * h as f32;
                    for x in 0..w { self.disk(x as f32, y, 1.0, 1.0); }
                }
            }
        }
        let cells = &self.cells;
        tex.write(|buf| {
            for (o, c) in buf.iter_mut().zip(cells.iter()) { *o = (c.clamp(0.0, 1.0) * 255.0) as u8; }
        });
        self.steps += 1;
        // uniforms through the feed records (same path a FEED brain uses)
        self.feed.set("u_demoStep", &[self.steps as f32], true);
        self.feed.set("u_demoPtr", &[self.last_ptr[0], self.last_ptr[1], self.pointers as f32], false);
        self.feed.set_int("u_demoPattern", self.pattern);
        self.feed.publish(st.now_ns as f64 / 1e9);
        if self.steps % 10 == 1 {
            let names = ["ring", "rain", "sweep"];
            let photo = if self.photo.is_empty() { "-".to_string() } else { self.photo.rsplit('/').next().unwrap_or("").to_string() };
            host.set_status(&format!(
                "demo module  step {}  {:.0}/s x{:.2}\npattern {}  speed {:.2}  freeze {}  bursts {}\nfingers {}  taps {}  pauses {}\ntext: {}\nphoto: {}\ngrid {}x{} r8  canvas {:.0}x{:.0}",
                self.steps, if st.dt_s > 0.0 { 1.0 / st.dt_s } else { 0.0 }, st.slow,
                names[self.pattern.clamp(0, 2) as usize], self.speed, self.freeze, self.bursts,
                self.pointers, self.boops, self.paused_times,
                if self.word.is_empty() { "-" } else { &self.word }, photo, w, h, self.canvas[0], self.canvas[1]));
        }
        self.shown_frames += 1;
    }
}

impl Drop for Demo {
    fn drop(&mut self) {
        // nothing to free by hand; a real module stops + joins its own threads here
    }
}

export_module!(Demo, "demo");
