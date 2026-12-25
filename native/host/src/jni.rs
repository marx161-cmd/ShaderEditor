//! JNI face of the host for `com.termux.shadereditor.module.ModuleNative` (all static natives).
//! A session handle is `Box<Session>` as a jlong; a texture slot handle is `*const TexSlot` (owned by the session).
#![allow(non_snake_case)]

use crate::{Ctl, Session, TexSlot};
use jni_sys::*;
use std::sync::Mutex;

static LAST_ERROR: Mutex<String> = Mutex::new(String::new());

unsafe fn jstr(env: *mut JNIEnv, s: jstring) -> String {
    if s.is_null() {
        return String::new();
    }
    let n = (**env).GetStringLength.unwrap()(env, s);
    let mut buf = vec![0u16; n.max(0) as usize];
    if n > 0 {
        (**env).GetStringRegion.unwrap()(env, s, 0, n, buf.as_mut_ptr());
    }
    String::from_utf16_lossy(&buf)
}

unsafe fn new_jstr(env: *mut JNIEnv, s: &str) -> jstring {
    let u: Vec<u16> = s.encode_utf16().collect();
    (**env).NewString.unwrap()(env, u.as_ptr(), u.len() as jsize)
}

unsafe fn jstr_array(env: *mut JNIEnv, a: jobjectArray) -> Vec<String> {
    if a.is_null() {
        return Vec::new();
    }
    let n = (**env).GetArrayLength.unwrap()(env, a);
    (0..n)
        .map(|i| {
            let o = (**env).GetObjectArrayElement.unwrap()(env, a, i);
            let s = jstr(env, o);
            if !o.is_null() {
                (**env).DeleteLocalRef.unwrap()(env, o);
            }
            s
        })
        .collect()
}

unsafe fn session<'a>(h: jlong) -> Option<&'a Session> {
    if h == 0 { None } else { Some(&*(h as *const Session)) }
}

unsafe fn buffer(env: *mut JNIEnv, p: *mut u8, len: usize) -> jobject {
    if p.is_null() || len == 0 {
        return std::ptr::null_mut();
    }
    (**env).NewDirectByteBuffer.unwrap()(env, p as *mut std::ffi::c_void, len as jlong)
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_termux_shadereditor_module_ModuleNative_nLoad(
    env: *mut JNIEnv, _c: jclass, lib: jstring, name: jstring, keys: jobjectArray, vals: jobjectArray) -> jlong {
    let lib = jstr(env, lib);
    let name = jstr(env, name);
    let k = jstr_array(env, keys);
    let v = jstr_array(env, vals);
    let params: Vec<(String, String)> = k.into_iter().zip(v.into_iter().chain(std::iter::repeat(String::new()))).collect();
    match Session::load(&lib, &name, params) {
        Ok(s) => Box::into_raw(Box::new(s)) as jlong,
        Err(e) => {
            crate::log("ModuleHost", 6, &e);
            *LAST_ERROR.lock().unwrap() = e;
            0
        }
    }
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_termux_shadereditor_module_ModuleNative_nError(env: *mut JNIEnv, _c: jclass) -> jstring {
    let e = LAST_ERROR.lock().unwrap().clone();
    new_jstr(env, &e)
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_termux_shadereditor_module_ModuleNative_nSetVisible(
    _env: *mut JNIEnv, _c: jclass, h: jlong, v: jboolean) {
    if let Some(s) = session(h) { s.set_visible(v != 0); }
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_termux_shadereditor_module_ModuleNative_nSetPower(
    _env: *mut JNIEnv, _c: jclass, h: jlong, slow: jfloat, flags: jint) {
    if let Some(s) = session(h) { s.set_power(slow, flags as u32); }
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_termux_shadereditor_module_ModuleNative_nSetControls(
    env: *mut JNIEnv, _c: jclass, h: jlong, ids: jobjectArray, kinds: jintArray, values: jfloatArray, texts: jobjectArray) {
    let Some(s) = session(h) else { return };
    let ids = jstr_array(env, ids);
    let texts = jstr_array(env, texts);
    let n = ids.len();
    let mut k = vec![0 as jint; n];
    let mut v = vec![0 as jfloat; n];
    if n > 0 {
        if !kinds.is_null() && (**env).GetArrayLength.unwrap()(env, kinds) as usize >= n {
            (**env).GetIntArrayRegion.unwrap()(env, kinds, 0, n as jsize, k.as_mut_ptr());
        }
        if !values.is_null() && (**env).GetArrayLength.unwrap()(env, values) as usize >= n {
            (**env).GetFloatArrayRegion.unwrap()(env, values, 0, n as jsize, v.as_mut_ptr());
        }
    }
    let list = (0..n)
        .map(|i| Ctl { id: ids[i].clone(), kind: k[i] as u32, value: v[i], text: texts.get(i).cloned().unwrap_or_default() })
        .collect();
    s.set_controls(list);
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_termux_shadereditor_module_ModuleNative_nFeedOut(
    env: *mut JNIEnv, _c: jclass, h: jlong) -> jobject {
    match session(h) {
        Some(s) => { let (p, n) = s.feed_out(); buffer(env, p, n) }
        None => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_termux_shadereditor_module_ModuleNative_nInbox(
    env: *mut JNIEnv, _c: jclass, h: jlong, size: jint) -> jobject {
    match session(h) {
        Some(s) if size > 0 => { let (p, n) = s.inbox(size as usize); buffer(env, p, n) }
        _ => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_termux_shadereditor_module_ModuleNative_nShaderChanged(
    _env: *mut JNIEnv, _c: jclass, h: jlong) {
    if let Some(s) = session(h) { s.shader_changed(); }
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_termux_shadereditor_module_ModuleNative_nDeclareTexture(
    env: *mut JNIEnv, _c: jclass, h: jlong, name: jstring, w: jint, hh: jint, fmt: jint) -> jlong {
    let Some(s) = session(h) else { return 0 };
    let n = jstr(env, name);
    match s.declare_texture(&n, w.max(0) as u32, hh.max(0) as u32, fmt.max(0) as u32) {
        Some(t) => std::sync::Arc::as_ptr(&t) as jlong,
        None => 0,
    }
}

unsafe fn slot<'a>(t: jlong) -> Option<&'a TexSlot> {
    if t == 0 { None } else { Some(&*(t as *const TexSlot)) }
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_termux_shadereditor_module_ModuleNative_nTexBuffer(
    env: *mut JNIEnv, _c: jclass, t: jlong, i: jint) -> jobject {
    match slot(t) {
        Some(s) if (0..3).contains(&i) => { let (p, n) = s.buffer(i as usize); buffer(env, p, n) }
        _ => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_termux_shadereditor_module_ModuleNative_nTexAcquire(
    _env: *mut JNIEnv, _c: jclass, t: jlong) -> jint {
    slot(t).map(|s| s.acquire()).unwrap_or(-1)
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_termux_shadereditor_module_ModuleNative_nTexPublished(
    _env: *mut JNIEnv, _c: jclass, t: jlong) -> jboolean {
    slot(t).map(|s| s.published.load(std::sync::atomic::Ordering::Acquire) as jboolean).unwrap_or(0)
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_termux_shadereditor_module_ModuleNative_nStatusSeq(
    _env: *mut JNIEnv, _c: jclass, h: jlong) -> jlong {
    session(h).map(|s| s.status().1 as jlong).unwrap_or(-1)
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_termux_shadereditor_module_ModuleNative_nStatus(
    env: *mut JNIEnv, _c: jclass, h: jlong) -> jstring {
    match session(h) {
        Some(s) => new_jstr(env, &s.status().0),
        None => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_termux_shadereditor_module_ModuleNative_nInfo(
    env: *mut JNIEnv, _c: jclass, h: jlong) -> jstring {
    match session(h) {
        Some(s) => new_jstr(env, &s.info()),
        None => std::ptr::null_mut(),
    }
}

/// Blocks until the module's thread ended and the library is closed (call off the main thread).
#[no_mangle]
pub unsafe extern "system" fn Java_com_termux_shadereditor_module_ModuleNative_nStop(
    _env: *mut JNIEnv, _c: jclass, h: jlong) {
    if h != 0 { (*(h as *mut Session)).stop(); }
}

/// Frees the session's memory (feed, inboxes, textures). Only after nStop returned and the GL thread let go.
#[no_mangle]
pub unsafe extern "system" fn Java_com_termux_shadereditor_module_ModuleNative_nRelease(
    _env: *mut JNIEnv, _c: jclass, h: jlong) {
    if h != 0 { drop(Box::from_raw(h as *mut Session)); }
}
