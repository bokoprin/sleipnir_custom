pub mod adblock;
pub mod bookmarks;
pub mod engine;
pub mod gesture;
pub mod img_cache;
pub mod site_rules;
pub mod state;
pub mod sync;
pub mod url_utils;

use crate::adblock::BLOOM_WORDS;
use crate::engine::{
    adblock_counter, ensure_engine_and_workers, get_adblocker_snapshot, get_engine,
    get_persist_tx, is_readonly_cmd, DispatchResponse, PersistMsg, StateSummary,
};
pub use crate::engine::BrowserEngine;
use crate::gesture::recognize_sleipnir_gesture;
use crate::url_utils::normalize_input;
use jni::objects::{JClass, JFloatArray, JObjectArray, JString};
use jni::sys::{jboolean, jbyteArray, jfloat, jint, jlong, jlongArray, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use std::path::PathBuf;
use std::sync::mpsc;
use std::time::Duration;

fn to_jstring(env: &mut JNIEnv, s: &str) -> jstring {
    if env.exception_check().unwrap_or(false) {
        let _ = env.exception_clear();
    }
    env.new_string(s)
        .map(|js| js.into_raw())
        .unwrap_or_else(|_| {
            let _ = env.exception_clear();
            std::ptr::null_mut()
        })
}

fn error_json(msg: &str) -> String {
    serde_json::json!({ "ok": false, "error": msg }).to_string()
}

fn get_string(env: &mut JNIEnv, s: &JString) -> Option<String> {
    if s.is_null() {
        return None;
    }
    if env.exception_check().unwrap_or(false) {
        let _ = env.exception_clear();
        return None;
    }
    match env.get_string(s) {
        Ok(js) => Some(js.into()),
        Err(_) => {
            let _ = env.exception_clear();
            None
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_sleipnir_RustBridge_nativeInit<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    storage_path: JString<'local>,
) -> jstring {
    let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let path_str = get_string(&mut env, &storage_path).unwrap_or_default();
        let path = PathBuf::from(path_str);
        let lock = ensure_engine_and_workers(&path);
        let guard = lock.read().map_err(|_| "lock poisoned".to_string())?;
        let resp = DispatchResponse {
            ok: true,
            error: None,
            data: None,
            state: StateSummary::from(&guard.state),
            adblock_blocked_count: guard.adblock_blocked_count(),
        };
        serde_json::to_string(&resp).map_err(|e| e.to_string())
    }));

    match result {
        Ok(Ok(json)) => to_jstring(&mut env, &json),
        Ok(Err(e)) => to_jstring(&mut env, &error_json(&e)),
        Err(_) => to_jstring(&mut env, &error_json("panic in nativeInit")),
    }
}

fn dispatch_jni(env: &mut JNIEnv, command_json: &JString, lite: bool) -> jstring {
    let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let cmd_str = get_string(env, command_json).unwrap_or_default();
        let lock = get_engine().ok_or_else(|| "Engine not initialized".to_string())?;
        if is_readonly_cmd(&cmd_str) {
            let guard = lock.read().map_err(|_| "lock poisoned".to_string())?;
            guard.dispatch_readonly_json(&cmd_str, lite)
        } else {
            let mut guard = lock.write().map_err(|_| "lock poisoned".to_string())?;
            guard.dispatch_command_json(&cmd_str, lite)
        }
    }));

    match result {
        Ok(Ok(json)) => to_jstring(env, &json),
        Ok(Err(e)) => to_jstring(env, &error_json(&e)),
        Err(_) => to_jstring(env, &error_json("panic in nativeDispatch")),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_sleipnir_RustBridge_nativeDispatch<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    command_json: JString<'local>,
) -> jstring {
    dispatch_jni(&mut env, &command_json, false)
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_sleipnir_RustBridge_nativeDispatchLite<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    command_json: JString<'local>,
) -> jstring {
    dispatch_jni(&mut env, &command_json, true)
}

// =========================================================================
// Zero-JSON Direct Primitive JNI Exports (Hot-Path State Mutations)
// =========================================================================

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_sleipnir_RustBridge_nativeSelectTab<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    tab_id: jlong,
) -> jboolean {
    if tab_id < 0 {
        return JNI_FALSE;
    }
    let Some(lock) = get_engine() else {
        return JNI_FALSE;
    };
    let Ok(mut guard) = lock.write() else {
        return JNI_FALSE;
    };
    let tid = tab_id as u64;
    if guard.state.select_tab(tid) {
        let is_incog = guard
            .state
            .tabs
            .iter()
            .find(|t| t.id == tid)
            .map(|t| t.is_incognito)
            .unwrap_or(false);
        if !is_incog {
            guard.mark_persist_dirty();
        }
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_sleipnir_RustBridge_nativeSwitchRelativeTab<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    delta: jint,
    persist: jboolean,
) -> jlong {
    let Some(lock) = get_engine() else {
        return -1;
    };
    let Ok(mut guard) = lock.write() else {
        return -1;
    };
    if let Some(tid) = guard.state.switch_relative_tab(delta as isize) {
        if persist == JNI_TRUE {
            let is_incog = guard
                .state
                .tabs
                .iter()
                .find(|t| t.id == tid)
                .map(|t| t.is_incognito)
                .unwrap_or(false);
            if !is_incog {
                guard.mark_persist_dirty();
            }
        }
        tid as jlong
    } else {
        -1
    }
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_sleipnir_RustBridge_nativeUpdateTabScroll<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    tab_id: jlong,
    scroll_y: jint,
) {
    if tab_id < 0 {
        return;
    }
    let Some(lock) = get_engine() else {
        return;
    };
    let Ok(mut guard) = lock.write() else {
        return;
    };
    let tid = tab_id as u64;
    let clamped = scroll_y.max(0);
    let mut dirty = false;
    if let Some(t) = guard.state.tabs.iter_mut().find(|t| t.id == tid) {
        if t.scroll_y != clamped {
            t.scroll_y = clamped;
            if !t.is_incognito {
                dirty = true;
            }
        }
    }
    if dirty {
        guard.mark_persist_dirty();
    }
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_sleipnir_RustBridge_nativeUpdateTabMeta<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    tab_id: jlong,
    url: JString<'local>,
    title: JString<'local>,
    record_history: jboolean,
) {
    if tab_id < 0 {
        return;
    }
    let url_opt = get_string(&mut env, &url);
    let title_opt = get_string(&mut env, &title);
    let Some(lock) = get_engine() else {
        return;
    };
    let Ok(mut guard) = lock.write() else {
        return;
    };
    let rec = record_history == JNI_TRUE;
    let tid = tab_id as u64;
    let is_incog = guard
        .state
        .tabs
        .iter()
        .find(|t| t.id == tid)
        .map(|t| t.is_incognito)
        .unwrap_or(false);
    guard
        .state
        .update_tab_meta(tid, url_opt, title_opt, rec && !is_incog);
    if rec && !is_incog {
        guard.mark_persist_dirty();
    }
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_sleipnir_RustBridge_nativeFlushState<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    timeout_ms: jlong,
) -> jboolean {
    let Some(tx) = get_persist_tx() else {
        return JNI_FALSE;
    };
    let (reply_tx, reply_rx) = mpsc::channel();
    if tx.send(PersistMsg::RequestFlush { reply: reply_tx }).is_err() {
        return JNI_FALSE;
    }
    let ms = timeout_ms.clamp(0, 1000) as u64;
    if reply_rx.recv_timeout(Duration::from_millis(ms)).is_ok() {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

/// Completely decoupled from `ENGINE` lock: reads only the immutable `Arc<AdBlocker>`.
#[no_mangle]
pub extern "system" fn Java_com_shinsuke_sleipnir_RustBridge_nativeShouldBlockUrl<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    url: JString<'local>,
    page_host: JString<'local>,
) -> jboolean {
    let Some(blocker) = get_adblocker_snapshot() else {
        return JNI_FALSE;
    };
    let req_url = get_string(&mut env, &url).unwrap_or_default();
    let host = get_string(&mut env, &page_host).unwrap_or_default();
    if blocker.should_block(&req_url, &host) {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_sleipnir_RustBridge_nativeIsAdblockEnabled<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jboolean {
    let enabled = get_adblocker_snapshot()
        .map(|b| b.is_enabled())
        .unwrap_or(false);
    if enabled {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

/// Exports the 16KB Bloom filter words (2048 longs) for zero-JNI fast-path rejection in Kotlin.
#[no_mangle]
pub extern "system" fn Java_com_shinsuke_sleipnir_RustBridge_nativeGetAdblockBloom<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jlongArray {
    let Some(blocker) = get_adblocker_snapshot() else {
        return std::ptr::null_mut();
    };
    let words = blocker.export_bloom_words();
    let mut buf = [0i64; BLOOM_WORDS];
    for (dst, &src) in buf.iter_mut().zip(words.iter()) {
        *dst = src as i64;
    }
    let Ok(arr) = env.new_long_array(BLOOM_WORDS as i32) else {
        return std::ptr::null_mut();
    };
    if env.set_long_array_region(&arr, 0, &buf).is_err() {
        return std::ptr::null_mut();
    }
    arr.into_raw()
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_sleipnir_RustBridge_nativeRecognizeGesture<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    points_flat: JFloatArray<'local>,
) -> jstring {
    recognize_gesture_jni(&mut env, &points_flat, 360.0, 720.0, false)
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_sleipnir_RustBridge_nativeRecognizeGestureWithBounds<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    points_flat: JFloatArray<'local>,
    view_w_dp: jfloat,
    view_h_dp: jfloat,
) -> jstring {
    recognize_gesture_jni(&mut env, &points_flat, view_w_dp, view_h_dp, false)
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_sleipnir_RustBridge_nativeRecognizeGestureForRecord<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    points_flat: JFloatArray<'local>,
    view_w_dp: jfloat,
    view_h_dp: jfloat,
) -> jstring {
    recognize_gesture_jni(&mut env, &points_flat, view_w_dp, view_h_dp, true)
}

fn recognize_gesture_jni<'local>(
    env: &mut JNIEnv<'local>,
    points_flat: &JFloatArray<'local>,
    view_w_dp: f32,
    view_h_dp: f32,
    allow_disabled_for_record: bool,
) -> jstring {
    let result: Result<String, String> = (|| {
        if points_flat.is_null() {
            return Ok(
                "{\"pattern\":\"\",\"action\":\"none\",\"label\":\"未割り当て\"}".to_string(),
            );
        }
        if env.exception_check().unwrap_or(false) {
            return Err("pending JNI exception".to_string());
        }
        let len = env.get_array_length(points_flat).unwrap_or(0).max(0) as usize;
        if len < 4 || len > 1024 || len % 2 != 0 {
            return Ok(
                "{\"pattern\":\"\",\"action\":\"none\",\"label\":\"未割り当て\"}".to_string(),
            );
        }
        let mut buf = vec![0.0_f32; len];
        env.get_float_array_region(points_flat, 0, &mut buf)
            .map_err(|e| format!("get_float_array_region failed: {e}"))?;
        let lock = get_engine().ok_or_else(|| "Engine not initialized".to_string())?;
        let guard = lock.read().map_err(|_| "lock poisoned".to_string())?;
        let res = recognize_sleipnir_gesture(
            &buf,
            view_w_dp,
            view_h_dp,
            guard.state.settings.gesture_sensitivity,
            &guard.state.settings.gesture_map,
            &guard.state.settings.gesture_toggles,
            allow_disabled_for_record,
        );
        serde_json::to_string(&res).map_err(|e| e.to_string())
    })();

    match result {
        Ok(json) => to_jstring(env, &json),
        Err(_) => to_jstring(
            env,
            "{\"pattern\":\"\",\"action\":\"none\",\"label\":\"未割り当て\"}",
        ),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_sleipnir_RustBridge_nativeNormalizeInput<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    input: JString<'local>,
) -> jstring {
    let raw = get_string(&mut env, &input).unwrap_or_default();
    let tmpl = if let Some(lock) = get_engine() {
        lock.read()
            .map(|g| g.state.active_search_template())
            .unwrap_or_else(|_| "https://www.google.com/search?q=%s".to_string())
    } else {
        "https://www.google.com/search?q=%s".to_string()
    };
    let out = normalize_input(&raw, &tmpl);
    to_jstring(&mut env, &out)
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_sleipnir_RustBridge_nativeGetAdblockCount<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jlong {
    adblock_counter().load(std::sync::atomic::Ordering::Relaxed) as jlong
}

// =========================================================================
// High-speed Image Cache & Site Rules JNI (Pixiv / X static CDNs)
// =========================================================================

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_sleipnir_RustBridge_nativeInitImgCache<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    cache_dir: JString<'local>,
) {
    if let Some(dir) = get_string(&mut env, &cache_dir) {
        if !dir.is_empty() {
            img_cache::init_img_cache(PathBuf::from(dir));
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_sleipnir_RustBridge_nativeIsCacheableImageUrl<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    url: JString<'local>,
) -> jboolean {
    let Some(u) = get_string(&mut env, &url) else {
        return JNI_FALSE;
    };
    if site_rules::is_supported_image_host(&u) {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_sleipnir_RustBridge_nativeRewriteImageUrl<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    url: JString<'local>,
) -> jstring {
    let Some(u) = get_string(&mut env, &url) else {
        return std::ptr::null_mut();
    };
    match site_rules::rewrite_image_url_for_webview(&u) {
        Some(rewritten) => to_jstring(&mut env, &rewritten),
        None => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_sleipnir_RustBridge_nativeGetCachedImagePath<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    url: JString<'local>,
) -> jstring {
    let Some(mgr) = img_cache::get_img_cache() else {
        return std::ptr::null_mut();
    };
    let Some(u) = get_string(&mut env, &url) else {
        return std::ptr::null_mut();
    };
    match mgr.get_cached_disk_path(&u) {
        Some(path) => to_jstring(&mut env, &path),
        None => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_sleipnir_RustBridge_nativeFetchImageBytes<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    url: JString<'local>,
) -> jbyteArray {
    let Some(mgr) = img_cache::get_img_cache() else {
        return std::ptr::null_mut();
    };
    let Some(u) = get_string(&mut env, &url) else {
        return std::ptr::null_mut();
    };
    let Some((arc, _mime)) = mgr.fetch_image(&u) else {
        return std::ptr::null_mut();
    };
    match env.byte_array_from_slice(&arc) {
        Ok(arr) => arr.into_raw(),
        Err(_) => {
            let _ = env.exception_clear();
            std::ptr::null_mut()
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_sleipnir_RustBridge_nativePrefetchImages<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    urls: JObjectArray<'local>,
    generation: jlong,
    high_priority: jboolean,
) {
    if urls.is_null() {
        return;
    }
    let Some(mgr) = img_cache::get_img_cache() else {
        return;
    };
    if env.exception_check().unwrap_or(false) {
        let _ = env.exception_clear();
        return;
    }
    let len = env.get_array_length(&urls).unwrap_or(0).clamp(0, 64);
    let mut list = Vec::with_capacity(len as usize);
    for i in 0..len {
        if let Ok(obj) = env.get_object_array_element(&urls, i) {
            let js = JString::from(obj);
            if let Some(s) = get_string(&mut env, &js) {
                if !s.is_empty() {
                    list.push(s);
                }
            }
        }
    }
    if !list.is_empty() {
        mgr.enqueue_prefetch(list, generation.max(0) as u64, high_priority == JNI_TRUE);
    }
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_sleipnir_RustBridge_nativeAdvancePrefetchGen<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jlong {
    img_cache::get_img_cache()
        .map(|m| m.advance_generation() as jlong)
        .unwrap_or(1)
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_sleipnir_RustBridge_nativeTrimImgCache<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    aggressive: jboolean,
) {
    if let Some(mgr) = img_cache::get_img_cache() {
        mgr.trim_ram(aggressive == JNI_TRUE);
    }
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_sleipnir_RustBridge_nativeClearImgCache<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
) {
    if let Some(mgr) = img_cache::get_img_cache() {
        mgr.clear_all();
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::adblock::AdBlocker;
    use crate::bookmarks::{record_history_entry, BookmarkItem};
    use crate::state::{append_wal_record, now_unix_secs, BrowserState};
    use std::sync::Arc;

    #[test]
    fn test_engine_dispatch_lifecycle() {
        let dir = std::env::temp_dir().join(format!(
            "sleipnir_engine_test_{}_{}",
            std::process::id(),
            now_unix_secs()
        ));
        let _ = std::fs::remove_dir_all(&dir);
        let mut engine = BrowserEngine::init(dir.clone());
        engine.local_adblocker = Some(Arc::new(AdBlocker::new(true, vec![], vec![])));

        let r1_json = engine
            .dispatch_command_json(
                r#"{"cmd":"open_tab","url":"https://example.org","title":"Ex","background":false}"#,
                false,
            )
            .unwrap();
        let r1: serde_json::Value = serde_json::from_str(&r1_json).unwrap();
        assert_eq!(r1["ok"], true);
        let tid = r1["data"]["tab_id"].as_u64().unwrap();

        let r2_json = engine
            .dispatch_command_json(
                &format!(r#"{{"cmd":"toggle_protect_tab","tab_id":{tid}}}"#),
                false,
            )
            .unwrap();
        let r2: serde_json::Value = serde_json::from_str(&r2_json).unwrap();
        assert_eq!(r2["ok"], true);
        assert_eq!(r2["data"]["is_protected"], true);

        let r3_json = engine
            .dispatch_command_json(
                &format!(r#"{{"cmd":"close_tab","tab_id":{tid},"force":false}}"#),
                false,
            )
            .unwrap();
        let r3: serde_json::Value = serde_json::from_str(&r3_json).unwrap();
        assert_eq!(r3["ok"], true);
        assert_eq!(r3["data"]["closed"], false);

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn test_wal_append_replay_and_corruption_tolerance() {
        let dir = std::env::temp_dir().join(format!(
            "sleipnir_wal_test_{}_{}",
            std::process::id(),
            now_unix_secs()
        ));
        let _ = std::fs::remove_dir_all(&dir);
        let engine = BrowserEngine::init(dir.clone());
        engine.persist().unwrap();

        let wal_path = dir.join("state.wal");
        append_wal_record(
            &wal_path,
            r#"{"cmd":"open_tab","url":"https://wal.example/1","title":"WAL1","background":false}"#,
        )
        .unwrap();
        // Append corrupt trailing bytes
        {
            use std::io::Write;
            let mut f = std::fs::OpenOptions::new()
                .append(true)
                .open(&wal_path)
                .unwrap();
            f.write_all(b"GARBAGE").unwrap();
        }

        let reloaded = BrowserEngine::init(dir.clone());
        assert!(reloaded.state.tabs.iter().any(|t| t.url == "https://wal.example/1"));
        assert!(!wal_path.exists());

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn test_incognito_ephemeral_id_preserves_persistent_next_id() {
        let mut st = BrowserState::default();
        let before_next = st.next_id;
        let incog_id = st.open_tab("https://secret.example".to_string(), None, false, true, None);
        assert!(incog_id >= crate::state::EPHEMERAL_ID_BASE);
        assert_eq!(st.next_id, before_next);
        let normal_id = st.open_tab("https://normal.example".to_string(), None, false, false, None);
        assert_eq!(normal_id, before_next);
    }

    #[test]
    fn test_record_history_entry_filters_non_http_schemes() {
        let mut history = Vec::new();
        let mut next_id = 1u64;
        for bad in [
            "about:blank",
            "javascript:alert(1)",
            "data:text/html,hi",
            "blob:https://example.com/1234",
            "file:///sdcard/test.html",
            "content://media/external/images/1",
            "",
        ] {
            record_history_entry(&mut history, &mut next_id, "bad", bad, 1000);
        }
        assert!(history.is_empty());
        record_history_entry(&mut history, &mut next_id, "OK", "https://example.com/", 1001);
        assert_eq!(history.len(), 1);
        assert_eq!(history[0].url, "https://example.com/");
    }

    #[test]
    fn test_incognito_commands_do_not_persist_or_record_history() {
        let dir = std::env::temp_dir().join(format!(
            "sleipnir_incog_wal_{}_{}",
            std::process::id(),
            now_unix_secs()
        ));
        let _ = std::fs::remove_dir_all(&dir);
        let mut engine = BrowserEngine::init(dir.clone());
        engine.persist().unwrap();

        let incog_id = engine
            .state
            .open_tab("https://secret.example/a".to_string(), None, false, true, None);
        let _ = engine
            .dispatch_command_json(
                &format!(
                    r#"{{"cmd":"update_tab_meta","tab_id":{incog_id},"url":"https://secret.example/b","title":"Secret","record_history":true}}"#
                ),
                true,
            )
            .unwrap();
        let _ = engine
            .dispatch_command_json(
                &format!(r#"{{"cmd":"select_tab","tab_id":{incog_id}}}"#),
                true,
            )
            .unwrap();
        assert!(engine.state.history.is_empty());
        let saved = std::fs::read_to_string(&engine.state_path).unwrap_or_default();
        assert!(!saved.contains("secret.example"));
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn test_adblock_trailing_dot_and_group_delete_closed_tabs() {
        let blocker = AdBlocker::new(true, vec![], vec![]);
        assert!(blocker.should_block("https://doubleclick.net./ad.js", "news.example.com"));

        let mut st = BrowserState::default();
        let g2 = st.create_group("Sub".to_string(), "#FF0000".to_string());
        st.open_tab("https://keepme.example/page".to_string(), Some("Keep".to_string()), false, false, Some(g2));
        assert!(st.delete_group(g2));
        assert!(st.closed_tabs.iter().any(|c| c.url == "https://keepme.example/page"));
    }

    #[test]
    fn test_hot_path_json_vs_primitive_bench() {
        let dir = std::env::temp_dir().join(format!(
            "sleipnir_bench_test_{}_{}",
            std::process::id(),
            now_unix_secs()
        ));
        let _ = std::fs::remove_dir_all(&dir);
        let mut engine = BrowserEngine::init(dir.clone());
        engine.local_adblocker = Some(Arc::new(AdBlocker::new(true, vec![], vec![])));

        for i in 0..20 {
            engine.state.open_tab(
                format!("https://example.org/article/{i}"),
                Some(format!("Article Title Number {i} - Sleipnir")),
                false,
                false,
                None,
            );
        }
        for i in 0..50 {
            let id = engine.state.alloc_id();
            engine.state.bookmarks.push(BookmarkItem {
                id,
                title: format!("Bookmark {i}"),
                url: format!("https://bookmark.example/{i}"),
                folder_id: 1,
                created_at: 1700000000,
            });
        }

        assert!(is_readonly_cmd(r#"{"cmd":"get_state"}"#));
        assert!(is_readonly_cmd(r#" { "cmd" : "get_history" } "#));
        assert!(!is_readonly_cmd(r#"{"cmd":"switch_relative_tab","delta":1}"#));
        assert!(!is_readonly_cmd(r#"{"title":"\"cmd\":\"get_state\"","cmd":"open_tab","url":"https://x.com"}"#));

        let iters = 2_000u32;
        let t0 = std::time::Instant::now();
        for _ in 0..iters {
            let resp = engine
                .apply_command_str(
                    r#"{"cmd":"switch_relative_tab","delta":1,"persist":false}"#,
                    false,
                    false,
                )
                .unwrap();
            std::hint::black_box(resp);
        }
        let json_ns = t0.elapsed().as_nanos() / iters as u128;

        let t1 = std::time::Instant::now();
        for _ in 0..iters {
            let tid = engine.state.switch_relative_tab(1);
            std::hint::black_box(tid);
        }
        let prim_ns = t1.elapsed().as_nanos() / iters as u128;

        println!(
            "switch_relative_tab JSON dispatch: {} ns/op vs primitive: {} ns/op ({:.1}x faster)",
            json_ns,
            prim_ns,
            json_ns as f64 / prim_ns.max(1) as f64
        );
        assert!(prim_ns < json_ns);
        let _ = std::fs::remove_dir_all(&dir);
    }
}
