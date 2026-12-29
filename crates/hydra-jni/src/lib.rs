//! JNI bridge for HydraNG.
//!
//! A thin layer over the hya-ffi C ABI (crate lib name `hydra`): it converts
//! Java strings and longs to the ABI's types and turns ABI failures into
//! `java.lang.RuntimeException`s carrying `hydra_last_error`'s message.
//!
//! The engine handle crosses into Kotlin as an opaque `long`. Every entry point
//! is wrapped in `catch_unwind`, because a Rust panic must never unwind into
//! the JVM.
//!
//! Scope: an engine with durable state (snapshot/restore), the job lifecycle
//! (create, start, pause, resume, cancel, remove), job snapshots for the list
//! UI, the event queue (hydra_event_wait), the concurrency limit, rate limits
//! (engine-wide and per job), jobs with mirrors / proxy / checksum /
//! credentials / headers / connection count, per-source statistics, and an
//! in-memory ring buffer fed by the engine's log callback (the log viewer).

use std::collections::VecDeque;
use std::ffi::{c_void, CStr, CString};
use std::mem::MaybeUninit;
use std::os::raw::c_char;
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::sync::Mutex;

use hydra::{
    hydra_cancel_mode_t, hydra_checksum_t, hydra_engine_config_init, hydra_engine_config_t,
    hydra_engine_create, hydra_engine_destroy, hydra_engine_list_jobs, hydra_engine_restore,
    hydra_engine_set_log_callback, hydra_engine_set_max_bytes_per_second,
    hydra_engine_set_max_jobs, hydra_engine_shutdown, hydra_engine_snapshot, hydra_engine_t,
    hydra_error_code_t, hydra_error_free, hydra_error_name, hydra_error_t, hydra_event_t,
    hydra_event_wait, hydra_event_wake, hydra_ffi_version_string, hydra_header_t, hydra_job_cancel,
    hydra_job_config_init, hydra_job_config_t, hydra_job_create, hydra_job_create_from_metalink,
    hydra_job_get_snapshot, hydra_job_get_sources, hydra_job_id_array_free, hydra_job_id_array_t,
    hydra_job_id_t, hydra_job_pause, hydra_job_remove, hydra_job_resume, hydra_job_set_credentials,
    hydra_job_set_max_bytes_per_second, hydra_job_set_output_path, hydra_job_set_url,
    hydra_job_snapshot_free, hydra_job_snapshot_t, hydra_job_start, hydra_last_error,
    hydra_metalink_fetch, hydra_metalink_file_array_free, hydra_metalink_file_array_t,
    hydra_metalink_files, hydra_metalink_free, hydra_metalink_open, hydra_metalink_t,
    hydra_progress_t, hydra_proxy_config_t, hydra_source_array_free, hydra_source_array_t,
    hydra_string_t,
};
use jni::objects::{JClass, JLongArray, JObject, JObjectArray, JString};
use jni::sys::{jboolean, jint, jlong, jlongArray, jobjectArray, jstring};
use jni::JNIEnv;

const RUNTIME_EXCEPTION: &str = "java/lang/RuntimeException";

type BridgeResult<T> = Result<T, String>;

/// Describe the most recent failure on this thread, consuming it.
fn last_error(code: hydra_error_code_t) -> String {
    let mut e = MaybeUninit::<hydra_error_t>::uninit();
    // SAFETY: `e` is a writable hydra_error_t; hydra_last_error always writes it.
    let rc = unsafe { hydra_last_error(e.as_mut_ptr()) };
    // SAFETY: written above in both the found and not-found branches.
    let mut e = unsafe { e.assume_init() };
    let name = {
        // SAFETY: hydra_error_name returns a static NUL-terminated string.
        let p = hydra_error_name(code as u32);
        if p.is_null() {
            format!("error {}", code as u32)
        } else {
            unsafe { CStr::from_ptr(p) }.to_string_lossy().into_owned()
        }
    };
    let msg = if rc == hydra_error_code_t::HYDRA_OK && !e.message.data.is_null() {
        // SAFETY: owned NUL-terminated UTF-8 string from the library.
        let m = unsafe { CStr::from_ptr(e.message.data) }
            .to_string_lossy()
            .into_owned();
        if e.http_status != 0 {
            format!("{name}: {m} (HTTP {})", e.http_status)
        } else {
            format!("{name}: {m}")
        }
    } else {
        name
    };
    // SAFETY: `e` came from hydra_last_error; freeing a NULL message is a no-op.
    unsafe { hydra_error_free(&mut e) };
    msg
}

fn check(code: hydra_error_code_t) -> BridgeResult<()> {
    if code == hydra_error_code_t::HYDRA_OK {
        Ok(())
    } else {
        Err(last_error(code))
    }
}

fn engine_ptr(handle: jlong) -> BridgeResult<*mut hydra_engine_t> {
    if handle == 0 {
        Err("engine handle is null".into())
    } else {
        Ok(handle as usize as *mut hydra_engine_t)
    }
}

fn jstring_to_cstring(env: &mut JNIEnv, s: &JString) -> BridgeResult<CString> {
    let value: String = env
        .get_string(s)
        .map_err(|e| format!("invalid string: {e}"))?
        .into();
    CString::new(value).map_err(|_| "string contains a NUL byte".to_string())
}

/// Run `f`, converting an error or a panic into a Java exception and `fallback`.
fn guard<T, F>(env: &mut JNIEnv, fallback: T, f: F) -> T
where
    F: FnOnce(&mut JNIEnv) -> BridgeResult<T>,
{
    let outcome = catch_unwind(AssertUnwindSafe(|| f(env)));
    let message = match outcome {
        Ok(Ok(v)) => return v,
        Ok(Err(m)) => m,
        Err(_) => "panic in hydra-jni".to_string(),
    };
    // If throwing itself fails there is nothing more we can do; the fallback
    // value still returns control to the JVM.
    let _ = env.throw_new(RUNTIME_EXCEPTION, message);
    fallback
}

fn cstr_or(p: *const c_char, fallback: &str) -> String {
    if p.is_null() {
        fallback.to_string()
    } else {
        // SAFETY: callers pass a NUL-terminated string owned by the library.
        unsafe { CStr::from_ptr(p) }.to_string_lossy().into_owned()
    }
}

fn hstr(s: &hydra_string_t) -> String {
    cstr_or(s.data, "")
}

fn progress_values(p: &hydra_progress_t) -> [jlong; 5] {
    [
        p.bytes_downloaded as jlong,
        p.total_bytes as jlong,
        p.bytes_per_second as jlong,
        p.eta_seconds as jlong,
        p.active_connections as jlong,
    ]
}

fn long_array(env: &mut JNIEnv, values: &[jlong]) -> BridgeResult<jlongArray> {
    let arr = env
        .new_long_array(values.len() as i32)
        .map_err(|e| e.to_string())?;
    env.set_long_array_region(&arr, 0, values)
        .map_err(|e| e.to_string())?;
    Ok(arr.into_raw())
}

/// Owned job snapshot, freed on drop.
struct Snapshot(hydra_job_snapshot_t);

impl Drop for Snapshot {
    fn drop(&mut self) {
        // SAFETY: produced by hydra_job_get_snapshot and freed exactly once.
        unsafe { hydra_job_snapshot_free(&mut self.0) };
    }
}

fn take_snapshot(engine: jlong, job: jlong) -> BridgeResult<Snapshot> {
    let e = engine_ptr(engine)?;
    let mut s = MaybeUninit::<hydra_job_snapshot_t>::zeroed();
    // SAFETY: valid engine; `s` is writable.
    check(unsafe { hydra_job_get_snapshot(e, job as hydra_job_id_t, s.as_mut_ptr()) })?;
    // SAFETY: filled in by the call above.
    Ok(Snapshot(unsafe { s.assume_init() }))
}

macro_rules! simple_job_call {
    ($name:ident, $call:ident) => {
        #[no_mangle]
        pub extern "system" fn $name<'local>(
            mut env: JNIEnv<'local>,
            _class: JClass<'local>,
            engine: jlong,
            job: jlong,
        ) {
            guard(&mut env, (), |_| {
                let e = engine_ptr(engine)?;
                // SAFETY: valid engine handle from engineCreate.
                check(unsafe { $call(e, job as hydra_job_id_t) })
            })
        }
    };
}

/// `HydraNative.version(): String` — the libhydra (hya-ffi) version.
#[no_mangle]
pub extern "system" fn Java_io_github_giddyargusfish_hydrang_HydraNative_version<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jstring {
    guard(&mut env, std::ptr::null_mut(), |env| {
        let v = cstr_or(hydra_ffi_version_string(), "unknown");
        env.new_string(v)
            .map(|s| s.into_raw())
            .map_err(|e| e.to_string())
    })
}

/// `HydraNative.engineCreate(userAgent: String, statePath: String,
/// maxConnections: Int, maxBytesPerSecond: Long): Long`
///
/// `statePath` is where hydra keeps every job's range map, so a download can
/// continue after the process dies. `maxConnections` is the per-job ceiling
/// (0 keeps the engine default of 8); `maxBytesPerSecond` the engine-wide
/// rate limit (0 = unlimited).
#[no_mangle]
pub extern "system" fn Java_io_github_giddyargusfish_hydrang_HydraNative_engineCreate<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    user_agent: JString<'local>,
    state_path: JString<'local>,
    max_connections: jint,
    max_bytes_per_second: jlong,
) -> jlong {
    guard(&mut env, 0, |env| {
        let ua = jstring_to_cstring(env, &user_agent)?;
        let state = jstring_to_cstring(env, &state_path)?;
        let mut cfg = MaybeUninit::<hydra_engine_config_t>::zeroed();
        // SAFETY: `cfg` has size_of::<hydra_engine_config_t>() writable bytes.
        check(unsafe {
            hydra_engine_config_init(
                cfg.as_mut_ptr(),
                std::mem::size_of::<hydra_engine_config_t>() as u32,
            )
        })?;
        // SAFETY: fully initialised by hydra_engine_config_init.
        let mut cfg = unsafe { cfg.assume_init() };
        cfg.user_agent = ua.as_ptr();
        cfg.state_path = state.as_ptr();
        if max_connections > 0 {
            cfg.max_connections = max_connections as u32;
        }
        cfg.max_bytes_per_second = max_bytes_per_second.max(0) as u64;
        // SAFETY: cfg initialised by the library; strings outlive the call.
        let engine = unsafe { hydra_engine_create(&cfg) };
        if engine.is_null() {
            return Err(last_error(hydra_error_code_t::HYDRA_ERR_INTERNAL));
        }
        Ok(engine as usize as jlong)
    })
}

/// `HydraNative.engineDestroy(engine: Long)` — shutdown (2 s) then destroy.
#[no_mangle]
pub extern "system" fn Java_io_github_giddyargusfish_hydrang_HydraNative_engineDestroy<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    engine: jlong,
) {
    guard(&mut env, (), |_| {
        let e = engine_ptr(engine)?;
        // SAFETY: handle from hydra_engine_create, not yet destroyed.
        unsafe {
            let _ = hydra_engine_shutdown(e, 2_000);
            hydra_engine_destroy(e);
        }
        Ok(())
    })
}

/// `HydraNative.engineRestore(engine: Long): Int` — jobs loaded from state.
#[no_mangle]
pub extern "system" fn Java_io_github_giddyargusfish_hydrang_HydraNative_engineRestore<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    engine: jlong,
) -> jint {
    guard(&mut env, 0, |_| {
        let e = engine_ptr(engine)?;
        let mut n: usize = 0;
        // SAFETY: valid engine; `n` is writable.
        check(unsafe { hydra_engine_restore(e, &mut n) })?;
        Ok(n as jint)
    })
}

/// `HydraNative.engineSnapshot(engine: Long)` — atomic write of all job state.
#[no_mangle]
pub extern "system" fn Java_io_github_giddyargusfish_hydrang_HydraNative_engineSnapshot<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    engine: jlong,
) {
    guard(&mut env, (), |_| {
        let e = engine_ptr(engine)?;
        // SAFETY: valid engine.
        check(unsafe { hydra_engine_snapshot(e) })
    })
}

/// `HydraNative.setMaxJobs(engine: Long, max: Int)` — simultaneous downloads.
#[no_mangle]
pub extern "system" fn Java_io_github_giddyargusfish_hydrang_HydraNative_setMaxJobs<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    engine: jlong,
    max: jint,
) {
    guard(&mut env, (), |_| {
        let e = engine_ptr(engine)?;
        // SAFETY: valid engine.
        check(unsafe { hydra_engine_set_max_jobs(e, max.max(1) as u32) })
    })
}

/// `HydraNative.listJobs(engine: Long): LongArray`
#[no_mangle]
pub extern "system" fn Java_io_github_giddyargusfish_hydrang_HydraNative_listJobs<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    engine: jlong,
) -> jlongArray {
    guard(&mut env, std::ptr::null_mut(), |env| {
        let e = engine_ptr(engine)?;
        let mut a = hydra_job_id_array_t {
            items: std::ptr::null_mut(),
            len: 0,
        };
        // SAFETY: valid engine; `a` is writable.
        check(unsafe { hydra_engine_list_jobs(e, &mut a) })?;
        let ids: Vec<jlong> = if a.items.is_null() {
            Vec::new()
        } else {
            // SAFETY: library-owned array of `len` ids.
            unsafe { std::slice::from_raw_parts(a.items, a.len) }
                .iter()
                .map(|&id| id as jlong)
                .collect()
        };
        // SAFETY: produced by hydra_engine_list_jobs above.
        unsafe { hydra_job_id_array_free(&mut a) };
        long_array(env, &ids)
    })
}

/// `HydraNative.createJob(engine: Long, url: String, outputPath: String): Long`
///
/// Creates a resumable single-URL job (not started) and returns its id.
#[no_mangle]
pub extern "system" fn Java_io_github_giddyargusfish_hydrang_HydraNative_createJob<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    engine: jlong,
    url: JString<'local>,
    output_path: JString<'local>,
) -> jlong {
    guard(&mut env, 0, |env| {
        let e = engine_ptr(engine)?;
        let url = jstring_to_cstring(env, &url)?;
        let out = jstring_to_cstring(env, &output_path)?;
        let urls = [url.as_ptr()];

        let mut cfg = MaybeUninit::<hydra_job_config_t>::zeroed();
        // SAFETY: `cfg` has size_of::<hydra_job_config_t>() writable bytes.
        check(unsafe {
            hydra_job_config_init(
                cfg.as_mut_ptr(),
                std::mem::size_of::<hydra_job_config_t>() as u32,
            )
        })?;
        // SAFETY: fully initialised by hydra_job_config_init.
        let mut cfg = unsafe { cfg.assume_init() };
        cfg.urls = urls.as_ptr();
        cfg.url_count = urls.len();
        cfg.output_path = out.as_ptr();
        cfg.resume = 1;
        cfg.auto_start = 0;

        let mut id: hydra_job_id_t = 0;
        // SAFETY: valid engine; cfg initialised; strings outlive the call.
        check(unsafe { hydra_job_create(e, &cfg, &mut id) })?;
        Ok(id as jlong)
    })
}

simple_job_call!(
    Java_io_github_giddyargusfish_hydrang_HydraNative_jobStart,
    hydra_job_start
);
simple_job_call!(
    Java_io_github_giddyargusfish_hydrang_HydraNative_jobPause,
    hydra_job_pause
);
simple_job_call!(
    Java_io_github_giddyargusfish_hydrang_HydraNative_jobResume,
    hydra_job_resume
);
simple_job_call!(
    Java_io_github_giddyargusfish_hydrang_HydraNative_jobRemove,
    hydra_job_remove
);

/// `HydraNative.jobCancel(engine: Long, job: Long, deletePartial: Boolean)`
#[no_mangle]
pub extern "system" fn Java_io_github_giddyargusfish_hydrang_HydraNative_jobCancel<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    engine: jlong,
    job: jlong,
    delete_partial: jboolean,
) {
    guard(&mut env, (), |_| {
        let e = engine_ptr(engine)?;
        let mode = if delete_partial != 0 {
            hydra_cancel_mode_t::HYDRA_CANCEL_REMOVE_PARTIAL
        } else {
            hydra_cancel_mode_t::HYDRA_CANCEL_KEEP_PARTIAL
        };
        // SAFETY: valid engine.
        check(unsafe { hydra_job_cancel(e, job as hydra_job_id_t, mode as u32) })
    })
}

/// `HydraNative.jobNumbers(engine: Long, job: Long): LongArray`
///
/// `[state, errorCode, bytesDownloaded, totalBytes, bytesPerSecond,
/// etaSeconds, activeConnections, createdAtMs, finishedAtMs, startedAtMs,
/// averageBytesPerSecond, activeSources, completedRanges, totalRanges,
/// retryCount, stallCount]`
#[no_mangle]
pub extern "system" fn Java_io_github_giddyargusfish_hydrang_HydraNative_jobNumbers<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    engine: jlong,
    job: jlong,
) -> jlongArray {
    guard(&mut env, std::ptr::null_mut(), |env| {
        let s = take_snapshot(engine, job)?;
        let p = progress_values(&s.0.progress);
        let values = [
            s.0.state as jlong,
            s.0.error_code as jlong,
            p[0],
            p[1],
            p[2],
            p[3],
            p[4],
            s.0.created_at_ms as jlong,
            s.0.finished_at_ms as jlong,
            s.0.started_at_ms as jlong,
            s.0.progress.average_bytes_per_second as jlong,
            s.0.progress.active_sources as jlong,
            s.0.progress.completed_ranges as jlong,
            s.0.progress.total_ranges as jlong,
            s.0.progress.retry_count as jlong,
            s.0.progress.stall_count as jlong,
        ];
        long_array(env, &values)
    })
}

/// `HydraNative.jobStrings(engine: Long, job: Long): Array<String>`
///
/// `[url, outputPath, fileName, errorMessage]`
#[no_mangle]
pub extern "system" fn Java_io_github_giddyargusfish_hydrang_HydraNative_jobStrings<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    engine: jlong,
    job: jlong,
) -> jobjectArray {
    guard(&mut env, std::ptr::null_mut(), |env| {
        let s = take_snapshot(engine, job)?;
        let values = [
            hstr(&s.0.url),
            hstr(&s.0.output_path),
            hstr(&s.0.file_name),
            hstr(&s.0.error_message),
        ];
        let arr = env
            .new_object_array(values.len() as i32, "java/lang/String", JObject::null())
            .map_err(|e| e.to_string())?;
        for (i, v) in values.iter().enumerate() {
            let js = env.new_string(v).map_err(|e| e.to_string())?;
            env.set_object_array_element(&arr, i as i32, js)
                .map_err(|e| e.to_string())?;
        }
        Ok(arr.into_raw())
    })
}

/// `HydraNative.eventWait(engine: Long, timeoutMs: Int): LongArray?`
///
/// Returns null when nothing happened within the timeout (or after
/// eventWake), `[-1]` once the engine has shut down, otherwise
/// `[kind, state, jobId, bytesDownloaded, totalBytes, bytesPerSecond,
/// etaSeconds, activeConnections, errorCode, httpStatus]`.
#[no_mangle]
pub extern "system" fn Java_io_github_giddyargusfish_hydrang_HydraNative_eventWait<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    engine: jlong,
    timeout_ms: jint,
) -> jlongArray {
    guard(&mut env, std::ptr::null_mut(), |env| {
        let e = engine_ptr(engine)?;
        let mut ev = MaybeUninit::<hydra_event_t>::zeroed();
        // SAFETY: valid engine; `ev` is writable.
        let rc = unsafe { hydra_event_wait(e, timeout_ms.max(0) as u32, ev.as_mut_ptr()) };
        match rc {
            hydra_error_code_t::HYDRA_OK => {}
            hydra_error_code_t::HYDRA_ERR_AGAIN => return Ok(std::ptr::null_mut()),
            hydra_error_code_t::HYDRA_ERR_SHUTDOWN => return long_array(env, &[-1]),
            other => return Err(last_error(other)),
        }
        // SAFETY: filled in on HYDRA_OK.
        let ev = unsafe { ev.assume_init() };
        let p = progress_values(&ev.progress);
        let values = [
            ev.kind as jlong,
            ev.state as jlong,
            ev.job_id as jlong,
            p[0],
            p[1],
            p[2],
            p[3],
            p[4],
            ev.error as jlong,
            ev.http_status as jlong,
        ];
        long_array(env, &values)
    })
}

/// `HydraNative.eventWake(engine: Long)` — release a blocked eventWait.
#[no_mangle]
pub extern "system" fn Java_io_github_giddyargusfish_hydrang_HydraNative_eventWake<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    engine: jlong,
) {
    guard(&mut env, (), |_| {
        let e = engine_ptr(engine)?;
        // SAFETY: valid engine.
        check(unsafe { hydra_event_wake(e) })
    })
}

fn opt_cstring(env: &mut JNIEnv, s: &JString) -> BridgeResult<Option<CString>> {
    if s.is_null() {
        return Ok(None);
    }
    let c = jstring_to_cstring(env, s)?;
    if c.as_bytes().is_empty() {
        Ok(None)
    } else {
        Ok(Some(c))
    }
}

fn opt_ptr(c: &Option<CString>) -> *const c_char {
    c.as_ref().map_or(std::ptr::null(), |c| c.as_ptr())
}

fn string_array(env: &mut JNIEnv, arr: &JObjectArray) -> BridgeResult<Vec<Option<CString>>> {
    if arr.is_null() {
        return Ok(Vec::new());
    }
    let n = env.get_array_length(arr).map_err(|e| e.to_string())?;
    let mut out = Vec::with_capacity(n as usize);
    for i in 0..n {
        let o = env
            .get_object_array_element(arr, i)
            .map_err(|e| e.to_string())?;
        let js = JString::from(o);
        out.push(opt_cstring(env, &js)?);
    }
    Ok(out)
}

fn hex_bytes(s: &str) -> BridgeResult<Vec<u8>> {
    let s: String = s.chars().filter(|c| !c.is_whitespace()).collect();
    if s.len() % 2 != 0 || !s.is_ascii() {
        return Err("checksum is not a hex digest".into());
    }
    (0..s.len())
        .step_by(2)
        .map(|i| {
            u8::from_str_radix(&s[i..i + 2], 16).map_err(|_| "checksum is not hex".to_string())
        })
        .collect()
}

/// `HydraNative.createJobEx(engine, urls, outputPath, numbers, strings, headers): Long`
///
/// `urls`: the main URL first, then mirrors. `numbers`: `[maxConnections,
/// maxRetries, priority, maxBytesPerSecond, checksumAlgorithm, proxyKind,
/// proxyPort, autoStart]`. `strings`: `[checksumHex, proxyHost, proxyUser,
/// proxyPassword, username, password]` (null or empty = unset). `headers`:
/// flattened `[name0, value0, name1, value1, ...]`.
#[no_mangle]
pub extern "system" fn Java_io_github_giddyargusfish_hydrang_HydraNative_createJobEx<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    engine: jlong,
    urls: JObjectArray<'local>,
    output_path: JString<'local>,
    numbers: JLongArray<'local>,
    strings: JObjectArray<'local>,
    headers: JObjectArray<'local>,
) -> jlong {
    guard(&mut env, 0, |env| {
        let e = engine_ptr(engine)?;
        let url_strings: Vec<CString> = string_array(env, &urls)?.into_iter().flatten().collect();
        if url_strings.is_empty() {
            return Err("no URL given".into());
        }
        let url_ptrs: Vec<*const c_char> = url_strings.iter().map(|u| u.as_ptr()).collect();
        let out = jstring_to_cstring(env, &output_path)?;
        let opts = JobOptions::read(env, &numbers, &strings, &headers)?;
        let parts = opts.parts()?;
        let cfg = opts.config(&out, &url_ptrs, &parts)?;
        let mut id: hydra_job_id_t = 0;
        // SAFETY: valid engine; cfg initialised; every pointer outlives the call.
        check(unsafe { hydra_job_create(e, &cfg, &mut id) })?;
        Ok(id as jlong)
    })
}

/// Job options shared by `createJobEx` and `createFromMetalink`.
struct JobOptions {
    nums: [jlong; 8],
    strs: Vec<Option<CString>>,
    headers: Vec<Option<CString>>,
}

/// Values derived from [`JobOptions`] that the config points into.
struct JobParts {
    digest: Vec<u8>,
    header_pairs: Vec<hydra_header_t>,
    proxy: hydra_proxy_config_t,
}

impl JobOptions {
    fn read(
        env: &mut JNIEnv,
        numbers: &JLongArray,
        strings: &JObjectArray,
        headers: &JObjectArray,
    ) -> BridgeResult<JobOptions> {
        let mut nums = [0 as jlong; 8];
        if !numbers.is_null() {
            let len = env.get_array_length(numbers).map_err(|e| e.to_string())? as usize;
            let take = len.min(nums.len());
            env.get_long_array_region(numbers, 0, &mut nums[..take])
                .map_err(|e| e.to_string())?;
        }
        let mut strs = string_array(env, strings)?;
        strs.resize_with(6, || None);
        let headers = string_array(env, headers)?;
        Ok(JobOptions {
            nums,
            strs,
            headers,
        })
    }

    fn parts(&self) -> BridgeResult<JobParts> {
        let digest = match &self.strs[0] {
            Some(h) if self.nums[4] != 0 => hex_bytes(&h.to_string_lossy())?,
            _ => Vec::new(),
        };
        let header_pairs = self
            .headers
            .chunks(2)
            .filter_map(|c| match c {
                [Some(n), Some(v)] => Some(hydra_header_t {
                    name: n.as_ptr(),
                    value: v.as_ptr(),
                }),
                _ => None,
            })
            .collect();
        let proxy = hydra_proxy_config_t {
            kind: self.nums[5].max(0) as u32,
            port: self.nums[6].clamp(0, 65535) as u16,
            reserved: [0; 2],
            host: opt_ptr(&self.strs[1]),
            username: opt_ptr(&self.strs[2]),
            password: opt_ptr(&self.strs[3]),
        };
        Ok(JobParts {
            digest,
            header_pairs,
            proxy,
        })
    }

    /// A job config pointing into `self`, `out`, `urls` and `parts`, which
    /// must all outlive its use.
    fn config(
        &self,
        out: &CString,
        urls: &[*const c_char],
        parts: &JobParts,
    ) -> BridgeResult<hydra_job_config_t> {
        let nums = &self.nums;
        let mut cfg = MaybeUninit::<hydra_job_config_t>::zeroed();
        // SAFETY: `cfg` has size_of::<hydra_job_config_t>() writable bytes.
        check(unsafe {
            hydra_job_config_init(
                cfg.as_mut_ptr(),
                std::mem::size_of::<hydra_job_config_t>() as u32,
            )
        })?;
        // SAFETY: fully initialised by hydra_job_config_init.
        let mut cfg = unsafe { cfg.assume_init() };
        cfg.urls = urls.as_ptr();
        cfg.url_count = urls.len();
        cfg.output_path = out.as_ptr();
        cfg.max_connections = nums[0].max(0) as u32;
        cfg.max_retries = nums[1].max(0) as u32;
        cfg.priority = nums[2].clamp(0, 2) as u32;
        cfg.max_bytes_per_second = nums[3].max(0) as u64;
        if !parts.digest.is_empty() {
            cfg.checksum = hydra_checksum_t {
                algorithm: nums[4] as u32,
                reserved: 0,
                digest: parts.digest.as_ptr(),
                digest_len: parts.digest.len(),
            };
        }
        if parts.proxy.kind != 0 && !parts.proxy.host.is_null() {
            cfg.proxy = &parts.proxy;
        }
        cfg.username = opt_ptr(&self.strs[4]);
        cfg.password = opt_ptr(&self.strs[5]);
        if !parts.header_pairs.is_empty() {
            cfg.headers = parts.header_pairs.as_ptr();
            cfg.header_count = parts.header_pairs.len();
        }
        cfg.resume = 1;
        cfg.auto_start = u8::from(nums[7] != 0);
        Ok(cfg)
    }
}

/// `HydraNative.setMaxBytesPerSecond(engine: Long, bps: Long)` — 0 = unlimited.
#[no_mangle]
pub extern "system" fn Java_io_github_giddyargusfish_hydrang_HydraNative_setMaxBytesPerSecond<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    engine: jlong,
    bps: jlong,
) {
    guard(&mut env, (), |_| {
        let e = engine_ptr(engine)?;
        // SAFETY: valid engine.
        check(unsafe { hydra_engine_set_max_bytes_per_second(e, bps.max(0) as u64) })
    })
}

/// `HydraNative.jobSetMaxBytesPerSecond(engine: Long, job: Long, bps: Long)`
#[no_mangle]
pub extern "system" fn Java_io_github_giddyargusfish_hydrang_HydraNative_jobSetMaxBytesPerSecond<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    engine: jlong,
    job: jlong,
    bps: jlong,
) {
    guard(&mut env, (), |_| {
        let e = engine_ptr(engine)?;
        // SAFETY: valid engine.
        check(unsafe {
            hydra_job_set_max_bytes_per_second(e, job as hydra_job_id_t, bps.max(0) as u64)
        })
    })
}

/// `HydraNative.jobSetCredentials(engine: Long, job: Long, user: String?, password: String?)`
#[no_mangle]
pub extern "system" fn Java_io_github_giddyargusfish_hydrang_HydraNative_jobSetCredentials<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    engine: jlong,
    job: jlong,
    user: JString<'local>,
    password: JString<'local>,
) {
    guard(&mut env, (), |env| {
        let e = engine_ptr(engine)?;
        let u = opt_cstring(env, &user)?;
        let p = opt_cstring(env, &password)?;
        // SAFETY: valid engine; strings outlive the call.
        check(unsafe {
            hydra_job_set_credentials(e, job as hydra_job_id_t, opt_ptr(&u), opt_ptr(&p))
        })
    })
}

/// `HydraNative.jobSetOutputPath(engine: Long, job: Long, path: String)` — only
/// while the job is not running.
#[no_mangle]
pub extern "system" fn Java_io_github_giddyargusfish_hydrang_HydraNative_jobSetOutputPath<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    engine: jlong,
    job: jlong,
    path: JString<'local>,
) {
    guard(&mut env, (), |env| {
        let e = engine_ptr(engine)?;
        let p = jstring_to_cstring(env, &path)?;
        // SAFETY: valid engine; string outlives the call.
        check(unsafe { hydra_job_set_output_path(e, job as hydra_job_id_t, p.as_ptr()) })
    })
}

/// `HydraNative.jobSetUrl(engine: Long, job: Long, url: String)` — replace a
/// stopped job's address with a fresh link to the same file, keeping what was
/// downloaded. Blocking (probes the new link); call it off the main thread.
/// Throws with the engine's reason (`HYDRA_ERR_VERIFICATION: ...`) when the new
/// link is not provably the same file.
#[no_mangle]
pub extern "system" fn Java_io_github_giddyargusfish_hydrang_HydraNative_jobSetUrl<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    engine: jlong,
    job: jlong,
    url: JString<'local>,
) {
    guard(&mut env, (), |env| {
        let e = engine_ptr(engine)?;
        let u = jstring_to_cstring(env, &url)?;
        // SAFETY: valid engine; string outlives the call.
        check(unsafe { hydra_job_set_url(e, job as hydra_job_id_t, u.as_ptr()) })
    })
}

fn new_string_array(env: &mut JNIEnv, values: &[String]) -> BridgeResult<jobjectArray> {
    let arr = env
        .new_object_array(values.len() as i32, "java/lang/String", JObject::null())
        .map_err(|e| e.to_string())?;
    for (i, v) in values.iter().enumerate() {
        let js = env.new_string(v).map_err(|e| e.to_string())?;
        env.set_object_array_element(&arr, i as i32, js)
            .map_err(|e| e.to_string())?;
    }
    Ok(arr.into_raw())
}

/// `HydraNative.jobSources(engine: Long, job: Long): Array<String>`
///
/// One line per source: `url \t bytes \t bytesPerSecond \t latencyUs \t
/// activeConnections \t errorCount \t active(0/1)`.
#[no_mangle]
pub extern "system" fn Java_io_github_giddyargusfish_hydrang_HydraNative_jobSources<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    engine: jlong,
    job: jlong,
) -> jobjectArray {
    guard(&mut env, std::ptr::null_mut(), |env| {
        let e = engine_ptr(engine)?;
        let mut a = hydra_source_array_t {
            items: std::ptr::null_mut(),
            len: 0,
        };
        // SAFETY: valid engine; `a` is writable.
        check(unsafe { hydra_job_get_sources(e, job as hydra_job_id_t, &mut a) })?;
        let lines: Vec<String> = if a.items.is_null() {
            Vec::new()
        } else {
            // SAFETY: library-owned array of `len` items.
            unsafe { std::slice::from_raw_parts(a.items, a.len) }
                .iter()
                .map(|s| {
                    format!(
                        "{}\t{}\t{}\t{}\t{}\t{}\t{}",
                        hstr(&s.url),
                        s.bytes_downloaded,
                        s.bytes_per_second,
                        s.latency_us,
                        s.active_connections,
                        s.error_count,
                        s.active
                    )
                })
                .collect()
        };
        // SAFETY: produced by hydra_job_get_sources above.
        unsafe { hydra_source_array_free(&mut a) };
        new_string_array(env, &lines)
    })
}

// ---- engine log ring buffer -------------------------------------------------

const LOG_CAPACITY: usize = 2_000;
static LOGS: Mutex<VecDeque<String>> = Mutex::new(VecDeque::new());

unsafe extern "C" fn log_sink(level: u32, message: *const c_char, _user: *mut c_void) {
    let _ = catch_unwind(|| {
        let tag = match level {
            0 => "E",
            1 => "W",
            2 => "I",
            3 => "D",
            _ => "T",
        };
        let msg = cstr_or(message, "");
        let now = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_millis())
            .unwrap_or(0);
        if let Ok(mut q) = LOGS.lock() {
            if q.len() >= LOG_CAPACITY {
                q.pop_front();
            }
            q.push_back(format!("{now}\t{tag}\t{msg}"));
        }
    });
}

/// `HydraNative.setLogLevel(engine: Long, level: Int)` — installs the ring
/// buffer sink (`level` is hydra_log_level_t; -1 removes it).
#[no_mangle]
pub extern "system" fn Java_io_github_giddyargusfish_hydrang_HydraNative_setLogLevel<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    engine: jlong,
    level: jint,
) {
    guard(&mut env, (), |_| {
        let e = engine_ptr(engine)?;
        let cb: hydra::hydra_log_callback = if level < 0 { None } else { Some(log_sink) };
        // SAFETY: valid engine; log_sink is a 'static function that never
        // calls back into the engine; user_data is unused.
        check(unsafe {
            hydra_engine_set_log_callback(e, cb, std::ptr::null_mut(), level.max(0) as u32)
        })
    })
}

/// `HydraNative.drainLogs(): Array<String>` — `epochMs \t level \t message`
/// lines collected since the previous call.
#[no_mangle]
pub extern "system" fn Java_io_github_giddyargusfish_hydrang_HydraNative_drainLogs<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jobjectArray {
    guard(&mut env, std::ptr::null_mut(), |env| {
        let lines: Vec<String> = LOGS
            .lock()
            .map(|mut q| q.drain(..).collect())
            .unwrap_or_default();
        new_string_array(env, &lines)
    })
}

// ---- Metalink ------------------------------------------------------------------

/// Owned Metalink document, freed on drop.
struct Metalink(*mut hydra_metalink_t);

impl Drop for Metalink {
    fn drop(&mut self) {
        // SAFETY: produced by hydra_metalink_open/fetch and freed exactly once.
        unsafe { hydra_metalink_free(self.0) };
    }
}

/// Opens a local `.metalink`/`.meta4` file, or fetches one over HTTP(S).
fn open_metalink(engine: jlong, source: &CString) -> BridgeResult<Metalink> {
    let mut doc: *mut hydra_metalink_t = std::ptr::null_mut();
    let text = source.to_string_lossy();
    let rc = if text.starts_with("http://") || text.starts_with("https://") {
        let e = engine_ptr(engine)?;
        // SAFETY: valid engine; `source` outlives the call; `doc` is writable.
        unsafe { hydra_metalink_fetch(e, source.as_ptr(), &mut doc) }
    } else {
        // SAFETY: `source` is NUL-terminated; `doc` is writable.
        unsafe { hydra_metalink_open(source.as_ptr(), &mut doc) }
    };
    check(rc)?;
    if doc.is_null() {
        return Err("empty Metalink document".into());
    }
    Ok(Metalink(doc))
}

/// `HydraNative.metalinkFiles(engine: Long, source: String): Array<String>`
///
/// One line per file: `name \t size \t mirrorCount \t digest`.
#[no_mangle]
pub extern "system" fn Java_io_github_giddyargusfish_hydrang_HydraNative_metalinkFiles<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    engine: jlong,
    source: JString<'local>,
) -> jobjectArray {
    guard(&mut env, std::ptr::null_mut(), |env| {
        let src = jstring_to_cstring(env, &source)?;
        let doc = open_metalink(engine, &src)?;
        let mut a = hydra_metalink_file_array_t {
            items: std::ptr::null_mut(),
            len: 0,
        };
        // SAFETY: valid document; `a` is writable.
        check(unsafe { hydra_metalink_files(doc.0, &mut a) })?;
        let lines: Vec<String> = if a.items.is_null() {
            Vec::new()
        } else {
            // SAFETY: library-owned array of `len` items.
            unsafe { std::slice::from_raw_parts(a.items, a.len) }
                .iter()
                .map(|f| {
                    format!(
                        "{}\t{}\t{}\t{}",
                        hstr(&f.name),
                        f.size,
                        f.mirror_count,
                        hstr(&f.digest)
                    )
                })
                .collect()
        };
        // SAFETY: produced by hydra_metalink_files above.
        unsafe { hydra_metalink_file_array_free(&mut a) };
        new_string_array(env, &lines)
    })
}

/// `HydraNative.createFromMetalink(engine, source, fileIndex, outputPath,
/// numbers, strings, headers): Long` — the document supplies the mirrors,
/// size, ranking and digest; `numbers`/`strings`/`headers` are as for
/// `createJobEx` (checksum fields are optional overrides).
#[no_mangle]
#[allow(clippy::too_many_arguments)]
pub extern "system" fn Java_io_github_giddyargusfish_hydrang_HydraNative_createFromMetalink<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    engine: jlong,
    source: JString<'local>,
    file_index: jint,
    output_path: JString<'local>,
    numbers: JLongArray<'local>,
    strings: JObjectArray<'local>,
    headers: JObjectArray<'local>,
) -> jlong {
    guard(&mut env, 0, |env| {
        let e = engine_ptr(engine)?;
        let src = jstring_to_cstring(env, &source)?;
        let doc = open_metalink(engine, &src)?;
        let out = jstring_to_cstring(env, &output_path)?;
        let opts = JobOptions::read(env, &numbers, &strings, &headers)?;
        let parts = opts.parts()?;
        let mut cfg = opts.config(&out, &[], &parts)?;
        cfg.urls = std::ptr::null();
        cfg.url_count = 0;
        let mut id: hydra_job_id_t = 0;
        // SAFETY: valid engine and document; cfg initialised; pointers outlive the call.
        check(unsafe {
            hydra_job_create_from_metalink(e, doc.0, file_index.max(0) as usize, &cfg, &mut id)
        })?;
        Ok(id as jlong)
    })
}
