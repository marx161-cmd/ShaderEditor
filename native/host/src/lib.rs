//! ShaderEditor MODULE HOST (MODULE_HOST.md). One [`Session`] = one loaded module = one worker thread.
//!
//! Threads:
//! - the caller (Java main thread / GL thread through JNI) only flips flags, swaps buffers and copies small values;
//!   it never waits for the module (the only lock it takes is held by host code for a few copies).
//! - the module's worker thread: create, events, steps, destroy. The step clock lives here.
//! - the GL thread reads the feed / inbox regions with the old seqlock protocol and takes finished texture buffers
//!   through a lock-free triple buffer ([`TexSlot::acquire`]).
//!
//! Memory: everything shared with Java lives in [`Shared`] and is freed only by [`Session::release`] (after the
//! module stopped AND the GL side let go), so a pointer handed out is never dangling while anyone can use it.

pub mod jni;

use shader_module::ffi::{self, SmControl, SmEvent, SmHost, SmHostApi, SmModuleApi, SmParam, SmStep, SmTexture,
                         SmTextureInfo};
use std::cell::UnsafeCell;
use std::ffi::{CStr, CString};
use std::os::raw::{c_char, c_int, c_void};
use std::sync::atomic::{AtomicBool, AtomicU32, AtomicU64, Ordering};
use std::sync::{Arc, Condvar, Mutex};
use std::time::Duration;

pub const HOME: &str = "/data/data/com.termux/files/home";

// ------------------------------------------------------------------------------------------------- logging

#[cfg(target_os = "android")]
#[link(name = "log")]
extern "C" {
    fn __android_log_write(prio: c_int, tag: *const c_char, text: *const c_char) -> c_int;
}

pub fn log(tag: &str, level: i32, msg: &str) {
    #[cfg(target_os = "android")]
    {
        let t = CString::new(tag).unwrap_or_default();
        let m = CString::new(msg.replace('\0', " ")).unwrap_or_default();
        unsafe { __android_log_write(level.clamp(2, 7) as c_int, t.as_ptr(), m.as_ptr()) };
    }
    #[cfg(not(target_os = "android"))]
    eprintln!("[{tag} {level}] {msg}");
}

pub fn now_ns() -> i64 {
    let mut ts = libc::timespec { tv_sec: 0, tv_nsec: 0 };
    unsafe { libc::clock_gettime(libc::CLOCK_MONOTONIC, &mut ts) };
    ts.tv_sec as i64 * 1_000_000_000 + ts.tv_nsec as i64
}

// ------------------------------------------------------------------------------------------------- shared memory

/// 8-byte aligned, zeroed bytes with a stable address.
pub struct Mem {
    words: Box<[UnsafeCell<u64>]>,
    len: usize,
}
unsafe impl Send for Mem {}
unsafe impl Sync for Mem {}

impl Mem {
    pub fn new(len: usize) -> Mem {
        let n = len.div_ceil(8).max(1);
        Mem { words: (0..n).map(|_| UnsafeCell::new(0u64)).collect(), len }
    }
    pub fn ptr(&self) -> *mut u8 { self.words[0].get() as *mut u8 }
    pub fn len(&self) -> usize { self.len }
    pub fn is_empty(&self) -> bool { self.len == 0 }
}

/// Bytes per texel of an EXT_TEXTURE format (SM_TEX_*).
pub fn texel_bytes(fmt: u32) -> u32 {
    match fmt { 1 => 4, 2 => 4, 3 => 8, 4 => 2, 5 => 1, _ => 0 }
}

/// One shader-declared texture: three buffers; the module fills `back`, the GL thread uploads `front`.
pub struct TexSlot {
    pub name: String,
    pub info: SmTextureInfo,
    bufs: [Mem; 3],
    /// index | NEW (bit 31) of the newest finished buffer
    ready: AtomicU32,
    back: AtomicU32,
    front: AtomicU32,
    pub published: AtomicBool,
    pub frames: AtomicU64,
}

const NEW: u32 = 1 << 31;

impl TexSlot {
    pub fn new(name: &str, info: SmTextureInfo) -> TexSlot {
        let b = info.bytes as usize;
        TexSlot {
            name: name.to_string(),
            info,
            bufs: [Mem::new(b), Mem::new(b), Mem::new(b)],
            ready: AtomicU32::new(1),
            back: AtomicU32::new(0),
            front: AtomicU32::new(2),
            published: AtomicBool::new(false),
            frames: AtomicU64::new(0),
        }
    }
    /// Producer: the buffer to fill now.
    pub fn back_ptr(&self) -> *mut u8 { self.bufs[self.back.load(Ordering::Relaxed) as usize].ptr() }
    /// Producer: the filled back buffer becomes the newest; the producer gets the old "ready" one.
    pub fn publish(&self) {
        let b = self.back.load(Ordering::Relaxed);
        let old = self.ready.swap(b | NEW, Ordering::AcqRel);
        self.back.store(old & !NEW, Ordering::Relaxed);
        self.published.store(true, Ordering::Release);
        self.frames.fetch_add(1, Ordering::Relaxed);
    }
    /// Consumer (GL thread): index of a newer buffer to upload (it is the consumer's until the next acquire), or -1.
    pub fn acquire(&self) -> i32 {
        if self.ready.load(Ordering::Acquire) & NEW == 0 {
            return -1;
        }
        let f = self.front.load(Ordering::Relaxed);
        let got = self.ready.swap(f, Ordering::AcqRel);
        let idx = got & !NEW;
        self.front.store(idx, Ordering::Relaxed);
        idx as i32
    }
    pub fn buffer(&self, i: usize) -> (*mut u8, usize) { (self.bufs[i].ptr(), self.bufs[i].len()) }
}

#[derive(Clone, Debug, PartialEq)]
pub struct Ctl {
    pub id: String,
    pub kind: u32,
    pub value: f32,
    pub text: String,
}

struct Run {
    visible: bool,
    slow: f32,
    power_flags: u32,
    rate: f32,
    stop: bool,
    shader_gen: u64,
}

/// Everything the module, the worker thread and Java share. `*mut SmHost` handed to the module = `&Shared`.
pub struct Shared {
    pub name: String,
    tag: String,
    feed: Mem,
    inboxes: Mutex<Vec<Arc<Mem>>>,
    inbox_cur: Mutex<Option<Arc<Mem>>>,
    textures: Mutex<Vec<Arc<TexSlot>>>,
    status: Mutex<String>,
    status_seq: AtomicU64,
    controls: Mutex<Vec<Ctl>>,
    controls_seq: AtomicU64,
    run: Mutex<Run>,
    cv: Condvar,
    dead: AtomicBool,
    pub steps: AtomicU64,
    pub last_step_us: AtomicU64,
    pub created: AtomicBool,
    home: CString,
}

impl Shared {
    fn wake(&self) { self.cv.notify_all(); }

    fn set_status_text(&self, s: &str) {
        *self.status.lock().unwrap() = s.to_string();
        self.status_seq.fetch_add(1, Ordering::Release);
    }
}

unsafe fn sh<'a>(h: *mut SmHost) -> &'a Shared { &*(h as *const Shared) }

unsafe extern "C" fn api_log(h: *mut SmHost, level: c_int, msg: *const c_char) {
    let s = sh(h);
    let m = if msg.is_null() { String::new() } else { CStr::from_ptr(msg).to_string_lossy().into_owned() };
    if level >= ffi::SM_LOG_FATAL {
        s.dead.store(true, Ordering::Release);
        s.set_status_text(&format!("module {} stopped: {m}", s.name));
        log(&s.tag, 6, &format!("FATAL, module stopped: {m}"));
    } else {
        log(&s.tag, level, &m);
    }
}
unsafe extern "C" fn api_set_rate(h: *mut SmHost, hz: f32) {
    let s = sh(h);
    s.run.lock().unwrap().rate = if hz.is_finite() { hz.clamp(0.0, 1000.0) } else { 0.0 };
    s.wake();
}
unsafe extern "C" fn api_set_status(h: *mut SmHost, p: *const c_char, n: usize) {
    let s = sh(h);
    let t = if p.is_null() { String::new() } else { String::from_utf8_lossy(std::slice::from_raw_parts(p as *const u8, n)).into_owned() };
    s.set_status_text(&t);
}
unsafe extern "C" fn api_feed_out(h: *mut SmHost, len: *mut usize) -> *mut u8 {
    let s = sh(h);
    if !len.is_null() { *len = s.feed.len(); }
    s.feed.ptr()
}
unsafe extern "C" fn api_inbox(h: *mut SmHost, len: *mut usize) -> *const u8 {
    let s = sh(h);
    match s.inbox_cur.lock().unwrap().as_ref() {
        Some(m) => { if !len.is_null() { *len = m.len(); } m.ptr() }
        None => { if !len.is_null() { *len = 0; } std::ptr::null() }
    }
}
unsafe extern "C" fn api_texture(h: *mut SmHost, name: *const c_char, info: *mut SmTextureInfo) -> *mut SmTexture {
    let s = sh(h);
    if name.is_null() { return std::ptr::null_mut(); }
    let n = CStr::from_ptr(name).to_string_lossy();
    let g = s.textures.lock().unwrap();
    match g.iter().rev().find(|t| t.name == n) {
        Some(t) => { if !info.is_null() { *info = t.info; } Arc::as_ptr(t) as *mut SmTexture }
        None => std::ptr::null_mut(),
    }
}
unsafe extern "C" fn api_texture_back(_h: *mut SmHost, t: *mut SmTexture) -> *mut u8 {
    if t.is_null() { return std::ptr::null_mut(); }
    (*(t as *const TexSlot)).back_ptr()
}
unsafe extern "C" fn api_texture_publish(_h: *mut SmHost, t: *mut SmTexture) {
    if !t.is_null() { (*(t as *const TexSlot)).publish(); }
}
unsafe extern "C" fn api_controls_count(h: *mut SmHost) -> u32 { sh(h).controls.lock().unwrap().len() as u32 }
unsafe extern "C" fn api_controls_seq(h: *mut SmHost) -> u64 { sh(h).controls_seq.load(Ordering::Acquire) }
unsafe extern "C" fn api_control(h: *mut SmHost, i: u32, out: *mut SmControl) -> c_int {
    let g = sh(h).controls.lock().unwrap();
    let Some(c) = g.get(i as usize) else { return 0 };
    if out.is_null() { return 1; }
    let mut id = [0 as c_char; 32];
    for (k, b) in c.id.bytes().take(31).enumerate() { id[k] = b as c_char; }
    *out = SmControl { id, kind: c.kind, value: c.value, text_len: c.text.len() as u32 };
    1
}
unsafe extern "C" fn api_control_text(h: *mut SmHost, i: u32, buf: *mut c_char, cap: usize) -> usize {
    let g = sh(h).controls.lock().unwrap();
    let Some(c) = g.get(i as usize) else { return 0 };
    let b = c.text.as_bytes();
    if !buf.is_null() { std::ptr::copy_nonoverlapping(b.as_ptr(), buf as *mut u8, b.len().min(cap)); }
    b.len()
}
unsafe extern "C" fn api_is_visible(h: *mut SmHost) -> c_int { sh(h).run.lock().unwrap().visible as c_int }
unsafe extern "C" fn api_slow(h: *mut SmHost) -> f32 { sh(h).run.lock().unwrap().slow }
unsafe extern "C" fn api_now_ns(_h: *mut SmHost) -> i64 { now_ns() }
unsafe extern "C" fn api_home_dir(h: *mut SmHost) -> *const c_char { sh(h).home.as_ptr() }

pub static HOST_API: SmHostApi = SmHostApi {
    abi_version: ffi::SM_ABI_VERSION,
    size: std::mem::size_of::<SmHostApi>() as u32,
    log: api_log,
    set_rate: api_set_rate,
    set_status: api_set_status,
    feed_out: api_feed_out,
    inbox: api_inbox,
    texture: api_texture,
    texture_back: api_texture_back,
    texture_publish: api_texture_publish,
    controls_count: api_controls_count,
    controls_seq: api_controls_seq,
    control: api_control,
    control_text: api_control_text,
    is_visible: api_is_visible,
    slow: api_slow,
    now_ns: api_now_ns,
    home_dir: api_home_dir,
};

// ------------------------------------------------------------------------------------------------- session

struct Lib(*mut c_void);
unsafe impl Send for Lib {}

struct ModPtr(*const SmModuleApi);
unsafe impl Send for ModPtr {}

/// One loaded module.
pub struct Session {
    pub shared: Arc<Shared>,
    thread: Option<std::thread::JoinHandle<()>>,
    lib: Option<Lib>,
}

fn dl_error() -> String {
    unsafe {
        let e = libc::dlerror();
        if e.is_null() { "unknown dlopen error".into() } else { CStr::from_ptr(e).to_string_lossy().into_owned() }
    }
}

impl Session {
    /// Open `lib` (a soname like "libmodule_demo.so" inside the APK, or a path for tests), check its ABI and start
    /// its worker thread, which calls create(). Returns at once; a failing create() shows up as the status text.
    pub fn load(lib: &str, name: &str, params: Vec<(String, String)>) -> Result<Session, String> {
        let c = CString::new(lib).map_err(|_| "bad library name".to_string())?;
        let handle = unsafe { libc::dlopen(c.as_ptr(), libc::RTLD_NOW | libc::RTLD_LOCAL) };
        if handle.is_null() {
            return Err(format!("dlopen {lib}: {}", dl_error()));
        }
        let sym = unsafe { libc::dlsym(handle, b"shader_module_entry_v1\0".as_ptr() as *const c_char) };
        if sym.is_null() {
            unsafe { libc::dlclose(handle) };
            return Err(format!("{lib}: no shader_module_entry_v1"));
        }
        let entry: extern "C" fn() -> *const SmModuleApi = unsafe { std::mem::transmute(sym) };
        let api = entry();
        let ok = !api.is_null() && unsafe { (*api).abi_version == ffi::SM_ABI_VERSION };
        if !ok {
            unsafe { libc::dlclose(handle) };
            return Err(format!("{lib}: module ABI is not version {}", ffi::SM_ABI_VERSION));
        }
        let shared = Arc::new(Shared {
            name: name.to_string(),
            tag: format!("Module.{name}"),
            feed: Mem::new(ffi::SM_FEED_BYTES),
            inboxes: Mutex::new(Vec::new()),
            inbox_cur: Mutex::new(None),
            textures: Mutex::new(Vec::new()),
            status: Mutex::new(String::new()),
            status_seq: AtomicU64::new(0),
            controls: Mutex::new(Vec::new()),
            controls_seq: AtomicU64::new(0),
            run: Mutex::new(Run { visible: false, slow: 1.0, power_flags: 0, rate: 0.0, stop: false, shader_gen: 0 }),
            cv: Condvar::new(),
            dead: AtomicBool::new(false),
            steps: AtomicU64::new(0),
            last_step_us: AtomicU64::new(0),
            created: AtomicBool::new(false),
            home: CString::new(HOME).unwrap(),
        });
        let s2 = shared.clone();
        let mp = ModPtr(api);
        let thread = std::thread::Builder::new()
            .name(format!("mod-{}", name.chars().take(11).collect::<String>()))
            .spawn(move || worker(s2, mp, params))
            .map_err(|e| format!("thread: {e}"))?;
        log(&shared.tag, 4, &format!("loaded {lib}"));
        Ok(Session { shared, thread: Some(thread), lib: Some(Lib(handle)) })
    }

    pub fn set_visible(&self, v: bool) {
        self.shared.run.lock().unwrap().visible = v;
        self.shared.wake();
    }
    pub fn set_power(&self, slow: f32, flags: u32) {
        {
            let mut r = self.shared.run.lock().unwrap();
            r.slow = if slow.is_finite() { slow.clamp(0.0, 1.0) } else { 1.0 };
            r.power_flags = flags;
        }
        self.shared.wake();
    }
    pub fn set_controls(&self, v: Vec<Ctl>) {
        let mut g = self.shared.controls.lock().unwrap();
        if *g == v { return; }
        *g = v;
        drop(g);
        self.shared.controls_seq.fetch_add(1, Ordering::Release);
        self.shared.wake();
    }
    pub fn feed_out(&self) -> (*mut u8, usize) { (self.shared.feed.ptr(), self.shared.feed.len()) }
    /// The inbox of `size` bytes (a new one when the size changed; old ones stay valid until release).
    pub fn inbox(&self, size: usize) -> (*mut u8, usize) {
        let mut cur = self.shared.inbox_cur.lock().unwrap();
        if let Some(m) = cur.as_ref() {
            if m.len() == size { return (m.ptr(), m.len()); }
        }
        let m = Arc::new(Mem::new(size));
        self.shared.inboxes.lock().unwrap().push(m.clone());
        let r = (m.ptr(), m.len());
        *cur = Some(m);
        drop(cur);
        self.shader_changed();
        r
    }
    /// A texture the shader declares; same name + size = the same slot as before (frames keep flowing).
    pub fn declare_texture(&self, name: &str, w: u32, h: u32, fmt: u32) -> Option<Arc<TexSlot>> {
        let tb = texel_bytes(fmt);
        if tb == 0 || w == 0 || h == 0 { return None; }
        let bytes = (w as u64) * (h as u64) * tb as u64;
        if bytes > (1u64 << 30) { return None; }
        let info = SmTextureInfo { width: w, height: h, format: fmt, bytes: bytes as u32 };
        let mut g = self.shared.textures.lock().unwrap();
        if let Some(t) = g.iter().rev().find(|t| t.name == name) {
            if t.info == info { return Some(t.clone()); }
        }
        let t = Arc::new(TexSlot::new(name, info));
        g.push(t.clone());
        drop(g);
        self.shader_changed();
        Some(t)
    }
    pub fn shader_changed(&self) {
        self.shared.run.lock().unwrap().shader_gen += 1;
        self.shared.wake();
    }
    pub fn status(&self) -> (String, u64) {
        let seq = self.shared.status_seq.load(Ordering::Acquire);
        (self.shared.status.lock().unwrap().clone(), seq)
    }
    pub fn info(&self) -> String {
        let r = self.shared.run.lock().unwrap();
        format!("{} created={} dead={} visible={} rate={} slow={} steps={} last_step_us={} textures={}",
                self.shared.name, self.shared.created.load(Ordering::Relaxed), self.shared.dead.load(Ordering::Relaxed),
                r.visible, r.rate, r.slow, self.shared.steps.load(Ordering::Relaxed),
                self.shared.last_step_us.load(Ordering::Relaxed), self.shared.textures.lock().unwrap().len())
    }
    /// Stop the worker (destroy runs on it), join it, unload the library. Blocks: call it off the main thread.
    pub fn stop(&mut self) {
        self.shared.run.lock().unwrap().stop = true;
        self.shared.wake();
        if let Some(t) = self.thread.take() {
            let _ = t.join();
        }
        if let Some(Lib(h)) = self.lib.take() {
            unsafe { libc::dlclose(h) };
        }
        log(&self.shared.tag, 4, "unloaded");
    }
}

impl Drop for Session {
    fn drop(&mut self) { self.stop(); }
}

fn worker(s: Arc<Shared>, mp: ModPtr, params: Vec<(String, String)>) {
    let api = mp.0;
    let h = Arc::as_ptr(&s) as *mut SmHost;
    // create
    let keys: Vec<CString> = params.iter().map(|(k, _)| CString::new(k.as_str()).unwrap_or_default()).collect();
    let vals: Vec<CString> = params.iter().map(|(_, v)| CString::new(v.as_str()).unwrap_or_default()).collect();
    let raw: Vec<SmParam> = keys.iter().zip(&vals).map(|(k, v)| SmParam { key: k.as_ptr(), value: v.as_ptr() }).collect();
    let mut err = vec![0 as c_char; 512];
    let t0 = now_ns();
    let me = unsafe { ((*api).create)(&HOST_API, h, raw.as_ptr(), raw.len() as u32, err.as_mut_ptr(), err.len()) };
    if me.is_null() {
        let e = unsafe { CStr::from_ptr(err.as_ptr()) }.to_string_lossy().into_owned();
        s.dead.store(true, Ordering::Release);
        s.set_status_text(&format!("module {} did not start: {e}", s.name));
        log(&s.tag, 6, &format!("create failed: {e}"));
        // wait for stop, then leave
        let mut g = s.run.lock().unwrap();
        while !g.stop { g = s.cv.wait(g).unwrap(); }
        return;
    }
    s.created.store(true, Ordering::Release);
    log(&s.tag, 4, &format!("created in {} ms", (now_ns() - t0) / 1_000_000));

    let mut d_visible: Option<bool> = None;
    let mut d_power: Option<(f32, u32)> = None;
    let mut d_ctl = 0u64;
    let mut d_gen = 0u64;
    let mut next_due: i64 = 0;
    let mut last_step: i64 = 0;
    let mut index = 0u64;
    loop {
        // what to do next, decided under the lock; the module is called without it
        let mut evs: Vec<SmEvent> = Vec::new();
        let mut step_now = false;
        let mut slow_now = 1.0f32;
        {
            let mut g = s.run.lock().unwrap();
            loop {
                if g.stop { break; }
                let dead = s.dead.load(Ordering::Acquire);
                if !dead {
                    if d_visible != Some(g.visible) {
                        d_visible = Some(g.visible);
                        evs.push(SmEvent { kind: 1, visible: g.visible as u32, ..Default::default() });
                        if g.visible { next_due = 0; }
                    }
                    if d_power != Some((g.slow, g.power_flags)) {
                        d_power = Some((g.slow, g.power_flags));
                        evs.push(SmEvent { kind: 2, slow: g.slow, power_flags: g.power_flags, ..Default::default() });
                    }
                    let cs = s.controls_seq.load(Ordering::Acquire);
                    if cs != d_ctl {
                        d_ctl = cs;
                        evs.push(SmEvent { kind: 3, ..Default::default() });
                    }
                    if g.shader_gen != d_gen {
                        d_gen = g.shader_gen;
                        evs.push(SmEvent { kind: 4, ..Default::default() });
                    }
                }
                if !evs.is_empty() { break; }
                let hz = g.rate * g.slow;
                if dead || !g.visible || hz <= 0.0 {
                    g = s.cv.wait(g).unwrap();
                    continue;
                }
                let now = now_ns();
                let period = (1e9 / hz as f64) as i64;
                if next_due == 0 { next_due = now; }
                if now >= next_due {
                    // a late step does not trigger a burst of catch-up steps
                    next_due = if now - next_due > period { now + period } else { next_due + period };
                    step_now = true;
                    slow_now = g.slow;
                    break;
                }
                let wait = Duration::from_nanos((next_due - now) as u64);
                g = s.cv.wait_timeout(g, wait).unwrap().0;
            }
            if g.stop { break; }
        }
        for e in &evs {
            if s.dead.load(Ordering::Acquire) { break; }
            unsafe { ((*api).event)(me, e) };
        }
        if step_now && !s.dead.load(Ordering::Acquire) {
            let now = now_ns();
            let st = SmStep {
                now_ns: now,
                dt_s: if last_step == 0 { 0.0 } else { (now - last_step) as f64 / 1e9 },
                slow: slow_now,
                reserved: 0,
                index,
            };
            last_step = now;
            index += 1;
            unsafe { ((*api).step)(me, &st) };
            s.steps.fetch_add(1, Ordering::Relaxed);
            s.last_step_us.store(((now_ns() - now) / 1000) as u64, Ordering::Relaxed);
        }
    }
    unsafe { ((*api).destroy)(me) };
    log(&s.tag, 4, "destroyed");
}
