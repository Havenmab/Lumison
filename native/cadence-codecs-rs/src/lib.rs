//! JNI bridge for the pure-Rust ALAC and E-AC-3 decoders (`libcadence-codecs.so`).
//!
//! Exports exactly the codec entry points bound by `app.cadence.backend.engine.media.NativeAlac`
//! and `NativeEac3`. The JNI implementations are adapted from the codec section of
//! `native/cadence-native-rs/src/lib.rs` in dstdoll/cadence at commit
//! 63cdde0d682d86605dbe36b958a6d5481ca6af31; no Apple StoreServices/FairPlay code is included.

#![allow(non_snake_case)]

use jni::objects::{JByteArray, JByteBuffer, JClass};
use jni::sys::{jboolean, jint, jlong, JNI_TRUE};
use jni::JNIEnv;
use std::collections::HashMap;
use std::sync::atomic::{AtomicI64, Ordering};
use std::sync::{Arc, Mutex, OnceLock};

static NEXT_HANDLE: AtomicI64 = AtomicI64::new(1);

fn next_handle() -> jlong {
    let mut id = NEXT_HANDLE.fetch_add(1, Ordering::Relaxed);
    if id <= 0 {
        id = NEXT_HANDLE.fetch_add(1, Ordering::Relaxed).abs().max(1);
    }
    id
}

fn alac_handles() -> &'static Mutex<HashMap<jlong, Arc<Mutex<cadence_alac::AlacSession>>>> {
    static MAP: OnceLock<Mutex<HashMap<jlong, Arc<Mutex<cadence_alac::AlacSession>>>>> = OnceLock::new();
    MAP.get_or_init(|| Mutex::new(HashMap::new()))
}

fn eac3_handles() -> &'static Mutex<HashMap<jlong, Arc<Mutex<cadence_eac3::Eac3Session>>>> {
    static MAP: OnceLock<Mutex<HashMap<jlong, Arc<Mutex<cadence_eac3::Eac3Session>>>>> = OnceLock::new();
    MAP.get_or_init(|| Mutex::new(HashMap::new()))
}

// --- NativeAlac JNI bridge ---

#[no_mangle]
pub extern "system" fn Java_app_cadence_backend_engine_media_NativeAlac_create(
    env: JNIEnv,
    _class: JClass,
    cookie: JByteArray,
) -> jlong {
    let bytes = match env.convert_byte_array(&cookie) {
        Ok(b) => b,
        Err(_) => return 0,
    };
    match cadence_alac::AlacSession::from_cookie(&bytes) {
        Ok(session) => {
            let handle = next_handle();
            alac_handles()
                .lock()
                .unwrap_or_else(|e| e.into_inner())
                .insert(handle, Arc::new(Mutex::new(session)));
            handle
        }
        Err(_) => 0,
    }
}

#[no_mangle]
pub extern "system" fn Java_app_cadence_backend_engine_media_NativeAlac_maxOutputBytes(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    float_out: jboolean,
) -> jint {
    let Some(entry) = alac_handles().lock().unwrap_or_else(|e| e.into_inner()).get(&handle).cloned() else {
        return -1;
    };
    let session = entry.lock().unwrap_or_else(|e| e.into_inner());
    session.max_output_bytes(float_out == JNI_TRUE) as jint
}

#[no_mangle]
pub extern "system" fn Java_app_cadence_backend_engine_media_NativeAlac_decode(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    packet: JByteBuffer,
    in_offset: jint,
    in_len: jint,
    out: JByteBuffer,
    float_out: jboolean,
) -> jint {
    let Some(entry) = alac_handles().lock().unwrap_or_else(|e| e.into_inner()).get(&handle).cloned() else {
        return -1;
    };
    if in_offset < 0 || in_len < 0 {
        return -2;
    }
    let (Ok(in_ptr), Ok(in_cap), Ok(out_ptr), Ok(out_cap)) = (
        env.get_direct_buffer_address(&packet),
        env.get_direct_buffer_capacity(&packet),
        env.get_direct_buffer_address(&out),
        env.get_direct_buffer_capacity(&out),
    ) else {
        return -2;
    };
    let (off, len) = (in_offset as usize, in_len as usize);
    if off.saturating_add(len) > in_cap {
        return -2;
    }
    let pkt_slice = unsafe { std::slice::from_raw_parts(in_ptr.add(off), len) };
    let out_slice = unsafe { std::slice::from_raw_parts_mut(out_ptr, out_cap) };
    let mut session = entry.lock().unwrap_or_else(|e| e.into_inner());
    let res = if float_out == JNI_TRUE {
        session.decode_to_f32(pkt_slice, out_slice)
    } else {
        session.decode_to_pcm16(pkt_slice, out_slice)
    };
    match res {
        Ok(written) => written as jint,
        Err(cadence_alac::AlacError::BufferTooSmall { .. }) => -2,
        Err(_) => -3,
    }
}

#[no_mangle]
pub extern "system" fn Java_app_cadence_backend_engine_media_NativeAlac_destroy(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    if handle != 0 {
        alac_handles().lock().unwrap_or_else(|e| e.into_inner()).remove(&handle);
    }
}

#[no_mangle]
pub extern "system" fn Java_app_cadence_backend_engine_media_NativeAlac_analyzeFrames(
    env: JNIEnv,
    _class: JClass,
    cookie: JByteArray,
    data: JByteArray,
    offsets: jni::objects::JIntArray,
    sizes: jni::objects::JIntArray,
) -> jni::sys::jintArray {
    let Ok(cookie_bytes) = env.convert_byte_array(&cookie) else {
        return std::ptr::null_mut();
    };
    let Ok(data_bytes) = env.convert_byte_array(&data) else {
        return std::ptr::null_mut();
    };
    let Ok(off_len) = env.get_array_length(&offsets) else {
        return std::ptr::null_mut();
    };
    let Ok(sz_len) = env.get_array_length(&sizes) else {
        return std::ptr::null_mut();
    };
    if off_len != sz_len || off_len <= 0 {
        return std::ptr::null_mut();
    }
    let count = off_len as usize;
    let mut off_vec = vec![0i32; count];
    let mut sz_vec = vec![0i32; count];
    if env.get_int_array_region(&offsets, 0, &mut off_vec).is_err()
        || env.get_int_array_region(&sizes, 0, &mut sz_vec).is_err()
    {
        return std::ptr::null_mut();
    }
    let mut slices: Vec<&[u8]> = Vec::with_capacity(count);
    for (&o, &s) in off_vec.iter().zip(sz_vec.iter()) {
        if o < 0 || s <= 0 {
            continue;
        }
        let start = o as usize;
        let end = start.saturating_add(s as usize);
        if end > data_bytes.len() {
            return std::ptr::null_mut();
        }
        slices.push(&data_bytes[start..end]);
    }
    let Ok(res) = cadence_alac::analysis::analyze_frames(&cookie_bytes, &slices) else {
        return std::ptr::null_mut();
    };
    let Ok(out) = env.new_int_array(4) else {
        return std::ptr::null_mut();
    };
    let vals = [
        res.effective_bits as i32,
        res.bandwidth_hz as i32,
        if res.upsampled_suspect { 1 } else { 0 },
        res.frames_analyzed as i32,
    ];
    if env.set_int_array_region(&out, 0, &vals).is_err() {
        return std::ptr::null_mut();
    }
    out.into_raw()
}

// --- NativeEac3 JNI bridge ---

#[no_mangle]
pub unsafe extern "system" fn Java_app_cadence_backend_engine_media_NativeEac3_create(
    _env: jni::JNIEnv,
    _class: jni::objects::JClass,
    sample_rate: jni::sys::jint,
    channels: jni::sys::jint,
) -> jni::sys::jlong {
    let sr = if sample_rate > 0 { sample_rate as u32 } else { 48_000 };
    let ch = if channels > 0 { channels as usize } else { 2 };
    match cadence_eac3::Eac3Session::new(sr, ch) {
        Ok(session) => {
            let handle = next_handle();
            eac3_handles()
                .lock()
                .unwrap_or_else(|e| e.into_inner())
                .insert(handle, Arc::new(Mutex::new(session)));
            handle
        }
        Err(_) => 0,
    }
}

#[no_mangle]
pub unsafe extern "system" fn Java_app_cadence_backend_engine_media_NativeEac3_maxOutputBytes(
    _env: jni::JNIEnv,
    _class: jni::objects::JClass,
    handle: jni::sys::jlong,
    float_out: jni::sys::jboolean,
) -> jni::sys::jint {
    let Some(entry) = eac3_handles().lock().unwrap_or_else(|e| e.into_inner()).get(&handle).cloned() else {
        return -1;
    };
    let session = entry.lock().unwrap_or_else(|e| e.into_inner());
    let f32_bytes = session.max_output_bytes();
    if float_out != 0 {
        f32_bytes as jni::sys::jint
    } else {
        (f32_bytes / 2) as jni::sys::jint
    }
}

#[no_mangle]
pub unsafe extern "system" fn Java_app_cadence_backend_engine_media_NativeEac3_decode(
    env: jni::JNIEnv,
    _class: jni::objects::JClass,
    handle: jni::sys::jlong,
    packet: jni::objects::JByteBuffer,
    in_offset: jni::sys::jint,
    in_len: jni::sys::jint,
    out: jni::objects::JByteBuffer,
    float_out: jni::sys::jboolean,
) -> jni::sys::jint {
    if in_offset < 0 || in_len <= 0 {
        return -1;
    }
    let Some(entry) = eac3_handles().lock().unwrap_or_else(|e| e.into_inner()).get(&handle).cloned() else {
        return -1;
    };
    let Ok(in_ptr) = env.get_direct_buffer_address(&packet) else {
        return -2;
    };
    let Ok(in_cap) = env.get_direct_buffer_capacity(&packet) else {
        return -2;
    };
    let off = in_offset as usize;
    let len = in_len as usize;
    if off.saturating_add(len) > in_cap {
        return -2;
    }
    let Ok(out_ptr) = env.get_direct_buffer_address(&out) else {
        return -3;
    };
    let Ok(out_cap) = env.get_direct_buffer_capacity(&out) else {
        return -3;
    };

    let mut session = entry.lock().unwrap_or_else(|e| e.into_inner());
    let in_slice = std::slice::from_raw_parts(in_ptr.add(off), len);

    if float_out != 0 {
        let f32_cap = out_cap / 4;
        if f32_cap == 0 || (out_ptr as usize) % 4 != 0 {
            // Unaligned direct ByteBuffer fallback via stack buffer.
            let mut tmp = [0.0f32; 6 * 256 * 2];
            match session.decode_to_f32(in_slice, &mut tmp) {
                Ok(n) => {
                    let bytes = n * 4;
                    if bytes > out_cap {
                        return -3;
                    }
                    std::ptr::copy_nonoverlapping(tmp.as_ptr() as *const u8, out_ptr, bytes);
                    bytes as jni::sys::jint
                }
                Err(_) => -4,
            }
        } else {
            let out_f32 = std::slice::from_raw_parts_mut(out_ptr as *mut f32, f32_cap);
            match session.decode_to_f32(in_slice, out_f32) {
                Ok(n) => (n * 4) as jni::sys::jint,
                Err(_) => -4,
            }
        }
    } else {
        let out_bytes = std::slice::from_raw_parts_mut(out_ptr, out_cap);
        match session.decode_to_pcm16(in_slice, out_bytes) {
            Ok(bytes) => bytes as jni::sys::jint,
            Err(_) => -4,
        }
    }
}

#[no_mangle]
pub unsafe extern "system" fn Java_app_cadence_backend_engine_media_NativeEac3_reset(
    _env: jni::JNIEnv,
    _class: jni::objects::JClass,
    handle: jni::sys::jlong,
) {
    if let Some(entry) = eac3_handles().lock().unwrap_or_else(|e| e.into_inner()).get(&handle).cloned() {
        entry.lock().unwrap_or_else(|e| e.into_inner()).reset();
    }
}

#[no_mangle]
pub unsafe extern "system" fn Java_app_cadence_backend_engine_media_NativeEac3_destroy(
    _env: jni::JNIEnv,
    _class: jni::objects::JClass,
    handle: jni::sys::jlong,
) {
    if handle != 0 {
        eac3_handles().lock().unwrap_or_else(|e| e.into_inner()).remove(&handle);
    }
}
