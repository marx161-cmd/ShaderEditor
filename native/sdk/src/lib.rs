//! Write a ShaderEditor module in Rust (MODULE_HOST.md). A module is a cdylib crate under `native/modules/<name>/`
//! named `module_<name>` that implements [`Module`] and calls [`export_module!`] once.
//!
//! ```ignore
//! use shader_module::{export_module, Event, Host, Module, Params, Step};
//! struct Hello { n: u64 }
//! impl Module for Hello {
//!     fn create(host: &Host, _p: &Params) -> Result<Self, String> { host.set_rate(30.0); Ok(Hello { n: 0 }) }
//!     fn step(&mut self, host: &Host, _s: &Step) { self.n += 1; host.set_status(&format!("steps {}", self.n)); }
//! }
//! export_module!(Hello, "hello");
//! ```
//!
//! Every call (create / event / step / drop) runs on the module's own worker thread. A panic is caught at the C
//! boundary: the host logs it, shows it as the status text and stops calling the module (the wallpaper keeps running).

pub mod feed;
pub mod ffi;

use std::ffi::{CStr, CString};
use std::os::raw::c_char;

pub use ffi::{SmControl, SmEvent, SmHost, SmHostApi, SmModuleApi, SmParam, SmStep, SmTextureInfo, SM_ABI_VERSION,
              SM_FEED_BYTES};

/// Control kinds (ShelfControls.java numbers).
pub const CTL_CHOICE: u32 = 0;
pub const CTL_SLIDER: u32 = 1;
pub const CTL_TOGGLE: u32 = 2;
pub const CTL_TEXT: u32 = 3;
pub const CTL_IMAGE: u32 = 4;
pub const CTL_BUTTON: u32 = 5;

/// Texture formats (EXT_TEXTURE formats).
pub const TEX_R32F: u32 = 1;
pub const TEX_RGBA8: u32 = 2;
pub const TEX_RGBA16F: u32 = 3;
pub const TEX_R16: u32 = 4;
pub const TEX_R8: u32 = 5;

pub const POWER_SAVER: u32 = 1;
pub const POWER_HOT: u32 = 2;
pub const POWER_LOW_BATTERY: u32 = 4;

/// The host as seen by a module. Cheap to copy, usable from any thread of the module.
#[derive(Clone, Copy)]
pub struct Host {
    api: *const SmHostApi,
    h: *mut SmHost,
}
unsafe impl Send for Host {}
unsafe impl Sync for Host {}

/// A piece of memory shared with the render thread: the feed (`<name>.bin`) or the inbox (`<name>.in.bin`).
/// The same bytes and offsets as the old memory-mapped files; little endian.
#[derive(Clone, Copy)]
pub struct Region {
    ptr: *mut u8,
    len: usize,
}
unsafe impl Send for Region {}
unsafe impl Sync for Region {}

impl Region {
    pub fn len(&self) -> usize { self.len }
    pub fn is_empty(&self) -> bool { self.len == 0 }
    /// Raw pointer (what a ported brain's mmap pointer was).
    pub fn as_ptr(&self) -> *mut u8 { self.ptr }
    /// The whole region as a slice. Safety: the render thread reads (feed) or writes (inbox) it concurrently,
    /// exactly as with the old shared file mapping; keep the seqlock protocol.
    #[allow(clippy::mut_from_ref)]
    pub unsafe fn as_mut_slice(&self) -> &mut [u8] { std::slice::from_raw_parts_mut(self.ptr, self.len) }
    pub fn read_bytes(&self, off: usize, dst: &mut [u8]) -> bool {
        if off + dst.len() > self.len { return false; }
        unsafe { std::ptr::copy_nonoverlapping(self.ptr.add(off), dst.as_mut_ptr(), dst.len()) };
        true
    }
    pub fn write_bytes(&self, off: usize, src: &[u8]) -> bool {
        if off + src.len() > self.len { return false; }
        unsafe { std::ptr::copy_nonoverlapping(src.as_ptr(), self.ptr.add(off), src.len()) };
        true
    }
    /// Seqlock word at `off` (offset 8 in both layouts), with acquire / release ordering.
    pub fn load_u32(&self, off: usize) -> u32 {
        assert!(off + 4 <= self.len && off % 4 == 0);
        unsafe { (*(self.ptr.add(off) as *const std::sync::atomic::AtomicU32)).load(std::sync::atomic::Ordering::Acquire) }
    }
    pub fn store_u32(&self, off: usize, v: u32) {
        assert!(off + 4 <= self.len && off % 4 == 0);
        unsafe { (*(self.ptr.add(off) as *const std::sync::atomic::AtomicU32)).store(v, std::sync::atomic::Ordering::Release) }
    }
    pub fn get_i32(&self, off: usize) -> i32 { let mut b = [0u8; 4]; self.read_bytes(off, &mut b); i32::from_le_bytes(b) }
    pub fn get_f32(&self, off: usize) -> f32 { let mut b = [0u8; 4]; self.read_bytes(off, &mut b); f32::from_le_bytes(b) }
    pub fn get_f64(&self, off: usize) -> f64 { let mut b = [0u8; 8]; self.read_bytes(off, &mut b); f64::from_le_bytes(b) }
    pub fn put_i32(&self, off: usize, v: i32) { self.write_bytes(off, &v.to_le_bytes()); }
    pub fn put_f32(&self, off: usize, v: f32) { self.write_bytes(off, &v.to_le_bytes()); }
    pub fn put_f64(&self, off: usize, v: f64) { self.write_bytes(off, &v.to_le_bytes()); }
}

/// One shader-declared texture (`#define EXT_TEXTURE_<name> <fmt> <w> <h>`), served from memory once you publish.
#[derive(Clone, Copy)]
pub struct Texture {
    host: Host,
    t: *mut ffi::SmTexture,
    pub info: SmTextureInfo,
}
unsafe impl Send for Texture {}

impl Texture {
    /// Fill the next buffer (exactly `info.bytes` long, rows top to bottom like the old .bin file) and hand it over.
    /// One producer thread per texture. Never blocks on the render thread.
    pub fn write<F: FnOnce(&mut [u8])>(&self, fill: F) {
        unsafe {
            let p = ((*self.host.api).texture_back)(self.host.h, self.t);
            if p.is_null() { return; }
            fill(std::slice::from_raw_parts_mut(p, self.info.bytes as usize));
            ((*self.host.api).texture_publish)(self.host.h, self.t);
        }
    }
}

/// A shelf control's current value.
#[derive(Clone, Debug, PartialEq)]
pub struct Control {
    pub id: String,
    pub kind: u32,
    pub value: f32,
    /// TEXT: what was typed; IMAGE: absolute path of the photo copy ("" = none)
    pub text: String,
}

impl Host {
    /// For the host / tests only.
    pub unsafe fn from_raw(api: *const SmHostApi, h: *mut SmHost) -> Host { Host { api, h } }
    fn a(&self) -> &SmHostApi { unsafe { &*self.api } }

    pub fn log(&self, msg: &str) { self.log_level(4, msg) }
    pub fn warn(&self, msg: &str) { self.log_level(5, msg) }
    pub fn log_level(&self, level: i32, msg: &str) {
        let c = CString::new(msg.replace('\0', " ")).unwrap_or_default();
        unsafe { (self.a().log)(self.h, level, c.as_ptr()) }
    }
    /// Steps per second while visible (0 = only events). The host multiplies it by the slow-down factor.
    pub fn set_rate(&self, hz: f32) { unsafe { (self.a().set_rate)(self.h, hz) } }
    /// The shelf's report (replaces writing `<name>.status`).
    pub fn set_status(&self, text: &str) { unsafe { (self.a().set_status)(self.h, text.as_ptr() as *const c_char, text.len()) } }
    /// `<name>.bin` in memory (always the same region, SM_FEED_BYTES long).
    pub fn feed_out(&self) -> Region {
        let mut len = 0usize;
        let p = unsafe { (self.a().feed_out)(self.h, &mut len) };
        Region { ptr: p, len }
    }
    /// `<name>.in.bin` in memory; None before the first drawn frame. Look it up again at every step.
    pub fn inbox(&self) -> Option<Region> {
        let mut len = 0usize;
        let p = unsafe { (self.a().inbox)(self.h, &mut len) };
        if p.is_null() { None } else { Some(Region { ptr: p as *mut u8, len }) }
    }
    /// The shader's `EXT_TEXTURE_<name>`; None while it is not declared. Look it up again after `Event::Shader`.
    pub fn texture(&self, name: &str) -> Option<Texture> {
        let c = CString::new(name).ok()?;
        let mut info = SmTextureInfo { width: 0, height: 0, format: 0, bytes: 0 };
        let t = unsafe { (self.a().texture)(self.h, c.as_ptr(), &mut info) };
        if t.is_null() { None } else { Some(Texture { host: *self, t, info }) }
    }
    pub fn controls_seq(&self) -> u64 { unsafe { (self.a().controls_seq)(self.h) } }
    /// The shelf's controls for this wallpaper (snapshot, source order).
    pub fn controls(&self) -> Vec<Control> {
        let n = unsafe { (self.a().controls_count)(self.h) };
        let mut v = Vec::with_capacity(n as usize);
        for i in 0..n {
            let mut c = SmControl { id: [0; 32], kind: 0, value: 0.0, text_len: 0 };
            if unsafe { (self.a().control)(self.h, i, &mut c) } == 0 { continue; }
            let id = unsafe { CStr::from_ptr(c.id.as_ptr()) }.to_string_lossy().into_owned();
            let mut text = String::new();
            if c.text_len > 0 {
                let mut buf = vec![0u8; c.text_len as usize];
                let n = unsafe { (self.a().control_text)(self.h, i, buf.as_mut_ptr() as *mut c_char, buf.len()) };
                buf.truncate(n.min(buf.len()));
                text = String::from_utf8_lossy(&buf).into_owned();
            }
            v.push(Control { id, kind: c.kind, value: c.value, text });
        }
        v
    }
    /// One control by id.
    pub fn control(&self, id: &str) -> Option<Control> { self.controls().into_iter().find(|c| c.id == id) }
    pub fn is_visible(&self) -> bool { unsafe { (self.a().is_visible)(self.h) != 0 } }
    pub fn slow(&self) -> f32 { unsafe { (self.a().slow)(self.h) } }
    pub fn now_ns(&self) -> i64 { unsafe { (self.a().now_ns)(self.h) } }
    /// Termux home, e.g. for `npu_models/...`.
    pub fn home_dir(&self) -> String {
        unsafe { CStr::from_ptr((self.a().home_dir)(self.h)) }.to_string_lossy().into_owned()
    }
}

/// The shader's `#define MODULE_PARAM_<key> <value>` lines, source order.
#[derive(Clone, Debug, Default)]
pub struct Params(pub Vec<(String, String)>);

impl Params {
    pub fn get(&self, key: &str) -> Option<&str> { self.0.iter().find(|(k, _)| k == key).map(|(_, v)| v.as_str()) }
    pub fn get_or<'a>(&'a self, key: &str, def: &'a str) -> &'a str { self.get(key).unwrap_or(def) }
    pub fn parse<T: std::str::FromStr>(&self, key: &str, def: T) -> T {
        self.get(key).and_then(|v| v.parse().ok()).unwrap_or(def)
    }
}

/// What the host tells a module between steps.
#[derive(Clone, Copy, Debug, PartialEq)]
pub enum Event {
    /// true = the wallpaper is drawn and steps run; false = hidden / screen off: no steps until visible again.
    Visible(bool),
    /// Android asked to save power: `slow` (1, 0.5, 0.25, 0.1) already scales your step rate; flags = POWER_*.
    Power { slow: f32, flags: u32, thermal: u32 },
    /// The shelf's values changed: read `host.controls()`.
    Controls,
    /// The shader was (re)compiled: textures / inbox may be new.
    Shader,
}

/// One step.
pub type Step = SmStep;

pub trait Module: Send + Sized + 'static {
    /// Called once on the module's worker thread. Errors are logged and shown in the shelf; the shader then runs
    /// without the module.
    fn create(host: &Host, params: &Params) -> Result<Self, String>;
    fn event(&mut self, _host: &Host, _ev: Event) {}
    fn step(&mut self, host: &Host, step: &Step);
}

#[doc(hidden)]
pub struct Instance<M: Module> {
    pub m: M,
    pub host: Host,
}

#[doc(hidden)]
pub fn panic_text(e: &(dyn std::any::Any + Send)) -> String {
    if let Some(s) = e.downcast_ref::<&str>() { s.to_string() } else if let Some(s) = e.downcast_ref::<String>() { s.clone() } else { "panic".into() }
}

#[doc(hidden)]
pub unsafe fn params_from_raw(p: *const SmParam, n: u32) -> Params {
    let mut v = Vec::new();
    for i in 0..n as usize {
        let e = &*p.add(i);
        let k = if e.key.is_null() { String::new() } else { CStr::from_ptr(e.key).to_string_lossy().into_owned() };
        let val = if e.value.is_null() { String::new() } else { CStr::from_ptr(e.value).to_string_lossy().into_owned() };
        v.push((k, val));
    }
    Params(v)
}

#[doc(hidden)]
pub unsafe fn write_err(err: *mut c_char, cap: usize, msg: &str) {
    if err.is_null() || cap == 0 { return; }
    let b = msg.as_bytes();
    let n = b.len().min(cap - 1);
    std::ptr::copy_nonoverlapping(b.as_ptr(), err as *mut u8, n);
    *err.add(n) = 0;
}

#[doc(hidden)]
pub fn event_from_raw(ev: &SmEvent) -> Option<Event> {
    match ev.kind {
        1 => Some(Event::Visible(ev.visible != 0)),
        2 => Some(Event::Power { slow: ev.slow, flags: ev.power_flags & 0xff, thermal: (ev.power_flags >> 8) & 0xff }),
        3 => Some(Event::Controls),
        4 => Some(Event::Shader),
        _ => None,
    }
}

/// Export a [`Module`] type as `libmodule_<name>.so`'s entry point. Use once per crate.
#[macro_export]
macro_rules! export_module {
    ($ty:ty, $name:literal) => {
        mod __shader_module_export {
            use super::*;
            use std::os::raw::{c_char, c_void};
            use $crate::{ffi, Instance, Module};

            unsafe extern "C" fn create(api: *const ffi::SmHostApi, h: *mut ffi::SmHost, p: *const ffi::SmParam,
                                        n: u32, err: *mut c_char, cap: usize) -> *mut c_void {
                let r = std::panic::catch_unwind(|| {
                    let host = $crate::Host::from_raw(api, h);
                    let params = $crate::params_from_raw(p, n);
                    (<$ty as Module>::create(&host, &params), host)
                });
                match r {
                    Ok((Ok(m), host)) => Box::into_raw(Box::new(Instance::<$ty> { m, host })) as *mut c_void,
                    Ok((Err(e), _)) => { $crate::write_err(err, cap, &e); std::ptr::null_mut() }
                    Err(e) => { $crate::write_err(err, cap, &format!("panic in create: {}", $crate::panic_text(&*e))); std::ptr::null_mut() }
                }
            }
            unsafe extern "C" fn event(s: *mut c_void, ev: *const ffi::SmEvent) {
                let i = &mut *(s as *mut Instance<$ty>);
                if let Some(e) = $crate::event_from_raw(&*ev) {
                    let host = i.host;
                    if let Err(p) = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| i.m.event(&host, e))) {
                        ffi::report_panic(&host, &$crate::panic_text(&*p));
                    }
                }
            }
            unsafe extern "C" fn step(s: *mut c_void, st: *const ffi::SmStep) {
                let i = &mut *(s as *mut Instance<$ty>);
                let host = i.host;
                if let Err(p) = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| i.m.step(&host, &*st))) {
                    ffi::report_panic(&host, &$crate::panic_text(&*p));
                }
            }
            unsafe extern "C" fn destroy(s: *mut c_void) {
                let b = Box::from_raw(s as *mut Instance<$ty>);
                let host = b.host;
                if let Err(p) = std::panic::catch_unwind(std::panic::AssertUnwindSafe(move || drop(b))) {
                    ffi::report_panic(&host, &$crate::panic_text(&*p));
                }
            }
            static NAME: &[u8] = concat!($name, "\0").as_bytes();
            static API: ffi::SyncModuleApi = ffi::SyncModuleApi(ffi::SmModuleApi {
                abi_version: ffi::SM_ABI_VERSION,
                size: std::mem::size_of::<ffi::SmModuleApi>() as u32,
                name: NAME.as_ptr() as *const c_char,
                create,
                event,
                step,
                destroy,
            });
            #[no_mangle]
            pub extern "C" fn shader_module_entry_v1() -> *const ffi::SmModuleApi { &API.0 }
        }
    };
}
