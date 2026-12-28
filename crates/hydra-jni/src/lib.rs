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
//! M1 scope: an engine with durable state (snapshot/restore), the job
//! lifecycle (create, start, pause, resume, cancel, remove), job snapshots for
//! the list UI, the event queue (hydra_event_wait) and the concurrency limit.

use std::ffi::{CStr, CString};
use std::mem::MaybeUninit;
use std::os::raw::c_char;
use std::panic::{catch_unwind, AssertUnwindSafe};

use hydra::{
    hydra_cancel_mode_t, hydra_engine_config_init, hydra_engine_config_t, hydra_engine_create,
    hydra_engine_destroy, hydra_engine_list_jobs, hydra_engine_restore, hydra_engine_set_max_jobs,
    hydra_engine_shutdown, hydra_engine_snapshot, hydra_engine_t, hydra_error_code_t,
    hydra_error_free, hydra_error_name, hydra_error_t, hydra_event_t, hydra_event_wait,
    hydra_event_wake, hydra_ffi_version_string, hydra_job_cancel, hydra_job_config_init,
    hydra_job_config_t, hydra_job_create, hydra_job_get_snapshot, hydra_job_id_array_free,
    hydra_job_id_array_t, hydra_job_id_t, hydra_job_pause, hydra_job_remove, hydra_job_resume,
    hydra_job_snapshot_free, hydra_job_snapshot_t, hydra_job_start, hydra_last_error,
    hydra_progress_t, hydra_string_t,
};
use jni::objects::{JClass, JObject, JString};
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

/// `HydraNative.engineCreate(userAgent: String, statePath: String): Long`
///
/// `statePath` is where hydra keeps every job's range map, so a download can
/// continue after the process dies.
#[no_mangle]
pub extern "system" fn Java_io_github_giddyargusfish_hydrang_HydraNative_engineCreate<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    user_agent: JString<'local>,
    state_path: JString<'local>,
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
/// etaSeconds, activeConnections, createdAtMs, finishedAtMs]`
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
