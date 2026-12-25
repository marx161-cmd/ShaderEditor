//! The C ABI of native/include/shader_module.h, field for field (keep both in step).
#![allow(non_camel_case_types)]
use std::os::raw::{c_char, c_int, c_void};

pub const SM_ABI_VERSION: u32 = 1;
pub const SM_FEED_BYTES: usize = 64 + 256 * 80;
/// log level that means "this module failed, stop calling it" (used for caught panics)
pub const SM_LOG_FATAL: c_int = 7;

#[repr(C)]
pub struct SmHost {
    _p: [u8; 0],
}
#[repr(C)]
pub struct SmTexture {
    _p: [u8; 0],
}

#[repr(C)]
#[derive(Clone, Copy)]
pub struct SmParam {
    pub key: *const c_char,
    pub value: *const c_char,
}

#[repr(C)]
#[derive(Clone, Copy, Debug, Default)]
pub struct SmEvent {
    pub kind: u32,
    pub visible: u32,
    pub slow: f32,
    pub power_flags: u32,
}

#[repr(C)]
#[derive(Clone, Copy, Debug, Default)]
pub struct SmStep {
    pub now_ns: i64,
    pub dt_s: f64,
    pub slow: f32,
    pub reserved: u32,
    pub index: u64,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub struct SmControl {
    pub id: [c_char; 32],
    pub kind: u32,
    pub value: f32,
    pub text_len: u32,
}

#[repr(C)]
#[derive(Clone, Copy, Debug, Default, PartialEq)]
pub struct SmTextureInfo {
    pub width: u32,
    pub height: u32,
    pub format: u32,
    pub bytes: u32,
}

#[repr(C)]
pub struct SmHostApi {
    pub abi_version: u32,
    pub size: u32,
    pub log: unsafe extern "C" fn(*mut SmHost, c_int, *const c_char),
    pub set_rate: unsafe extern "C" fn(*mut SmHost, f32),
    pub set_status: unsafe extern "C" fn(*mut SmHost, *const c_char, usize),
    pub feed_out: unsafe extern "C" fn(*mut SmHost, *mut usize) -> *mut u8,
    pub inbox: unsafe extern "C" fn(*mut SmHost, *mut usize) -> *const u8,
    pub texture: unsafe extern "C" fn(*mut SmHost, *const c_char, *mut SmTextureInfo) -> *mut SmTexture,
    pub texture_back: unsafe extern "C" fn(*mut SmHost, *mut SmTexture) -> *mut u8,
    pub texture_publish: unsafe extern "C" fn(*mut SmHost, *mut SmTexture),
    pub controls_count: unsafe extern "C" fn(*mut SmHost) -> u32,
    pub controls_seq: unsafe extern "C" fn(*mut SmHost) -> u64,
    pub control: unsafe extern "C" fn(*mut SmHost, u32, *mut SmControl) -> c_int,
    pub control_text: unsafe extern "C" fn(*mut SmHost, u32, *mut c_char, usize) -> usize,
    pub is_visible: unsafe extern "C" fn(*mut SmHost) -> c_int,
    pub slow: unsafe extern "C" fn(*mut SmHost) -> f32,
    pub now_ns: unsafe extern "C" fn(*mut SmHost) -> i64,
    pub home_dir: unsafe extern "C" fn(*mut SmHost) -> *const c_char,
}

#[repr(C)]
pub struct SmModuleApi {
    pub abi_version: u32,
    pub size: u32,
    pub name: *const c_char,
    pub create: unsafe extern "C" fn(*const SmHostApi, *mut SmHost, *const SmParam, u32, *mut c_char, usize) -> *mut c_void,
    pub event: unsafe extern "C" fn(*mut c_void, *const SmEvent),
    pub step: unsafe extern "C" fn(*mut c_void, *const SmStep),
    pub destroy: unsafe extern "C" fn(*mut c_void),
}

/// A static SmModuleApi (raw pointers are not Sync by themselves).
pub struct SyncModuleApi(pub SmModuleApi);
unsafe impl Sync for SyncModuleApi {}

/// A caught panic: logged at SM_LOG_FATAL, which makes the host stop calling the module.
pub fn report_panic(host: &crate::Host, msg: &str) {
    host.log_level(SM_LOG_FATAL, &format!("panic: {msg}"));
}
