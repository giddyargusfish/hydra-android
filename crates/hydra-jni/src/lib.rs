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
//! M0 spike scope: create an engine, start one download, poll its state and
//! progress, cancel, destroy. The event queue (hydra_event_wait -> Flow),
//! snapshot/restore and runtime policy come in M1.

use std::ffi::{CStr, CString};
use std::mem::MaybeUninit;
use std::panic::{catch_unwind, AssertUnwindSafe};

use hydra::{
    hydra_cancel_mode_t, hydra_engine_config_init, hydra_engine_config_t, hydra_engine_create,
    hydra_engine_destroy, hydra_engine_shutdown, hydra_engine_t, hydra_error_code_t,
    hydra_error_free, hydra_error_name, hydra_error_t, hydra_ffi_version_string, hydra_job_cancel,
    hydra_job_config_init, hydra_job_config_t, hydra_job_create, hydra_job_get_progress,
    hydra_job_get_state, hydra_job_id_t, hydra_job_start, hydra_job_state_t, hydra_last_error,
    hydra_progress_t,
};
use jni::objects::{JClass, JString};
use jni::sys::{jint, jlong, jlongArray, jstring};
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

/// `HydraNative.version(): String` — the libhydra (hya-ffi) version.
#[no_mangle]
pub extern "system" fn Java_io_github_giddyargusfish_hydrang_HydraNative_version<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jstring {
    guard(&mut env, std::ptr::null_mut(), |env| {
        let p = hydra_ffi_version_string();
        let v = if p.is_null() {
            "unknown".to_string()
        } else {
            // SAFETY: static NUL-terminated string owned by the library.
            unsafe { CStr::from_ptr(p) }.to_string_lossy().into_owned()
        };
        env.new_string(v)
            .map(|s| s.into_raw())
            .map_err(|e| e.to_string())
    })
}

/// `HydraNative.engineCreate(userAgent: String): Long`
#[no_mangle]
pub extern "system" fn Java_io_github_giddyargusfish_hydrang_HydraNative_engineCreate<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    user_agent: JString<'local>,
) -> jlong {
    guard(&mut env, 0, |env| {
        let ua = jstring_to_cstring(env, &user_agent)?;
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
        // SAFETY: cfg was initialised by the library; `ua` outlives the call.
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
        // SAFETY: `e` is a handle returned by hydra_engine_create and not yet
        // destroyed (the Kotlin side drops it after this call).
        unsafe {
            let _ = hydra_engine_shutdown(e, 2_000);
            hydra_engine_destroy(e);
        }
        Ok(())
    })
}

/// `HydraNative.download(engine: Long, url: String, outputPath: String): Long`
///
/// Creates a job for one URL writing to a filesystem path, starts it, and
/// returns its job id.
#[no_mangle]
pub extern "system" fn Java_io_github_giddyargusfish_hydrang_HydraNative_download<'local>(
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

        let mut id: hydra_job_id_t = 0;
        // SAFETY: valid engine; cfg initialised; strings outlive the call.
        check(unsafe { hydra_job_create(e, &cfg, &mut id) })?;
        // SAFETY: valid engine and a job id it just issued.
        check(unsafe { hydra_job_start(e, id) })?;
        Ok(id as jlong)
    })
}

/// `HydraNative.jobState(engine: Long, job: Long): Int` — a hydra_job_state_t.
#[no_mangle]
pub extern "system" fn Java_io_github_giddyargusfish_hydrang_HydraNative_jobState<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    engine: jlong,
    job: jlong,
) -> jint {
    guard(&mut env, -1, |_| {
        let e = engine_ptr(engine)?;
        let mut state = hydra_job_state_t::HYDRA_JOB_CREATED;
        // SAFETY: valid engine; `state` is writable.
        check(unsafe { hydra_job_get_state(e, job as hydra_job_id_t, &mut state) })?;
        Ok(state as jint)
    })
}

/// `HydraNative.jobProgress(engine: Long, job: Long): LongArray`
///
/// Returns `[bytesDownloaded, totalBytes, bytesPerSecond, etaSeconds,
/// activeConnections]`.
#[no_mangle]
pub extern "system" fn Java_io_github_giddyargusfish_hydrang_HydraNative_jobProgress<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    engine: jlong,
    job: jlong,
) -> jlongArray {
    guard(&mut env, std::ptr::null_mut(), |env| {
        let e = engine_ptr(engine)?;
        let mut p = MaybeUninit::<hydra_progress_t>::zeroed();
        // SAFETY: valid engine; `p` is writable.
        check(unsafe { hydra_job_get_progress(e, job as hydra_job_id_t, p.as_mut_ptr()) })?;
        // SAFETY: zero is a valid bit pattern for every field, and the call
        // above filled it in.
        let p = unsafe { p.assume_init() };
        let values: [jlong; 5] = [
            p.bytes_downloaded as jlong,
            p.total_bytes as jlong,
            p.bytes_per_second as jlong,
            p.eta_seconds as jlong,
            p.active_connections as jlong,
        ];
        let arr = env.new_long_array(5).map_err(|e| e.to_string())?;
        env.set_long_array_region(&arr, 0, &values)
            .map_err(|e| e.to_string())?;
        Ok(arr.into_raw())
    })
}

/// `HydraNative.jobCancel(engine: Long, job: Long)` — keeps the partial file.
#[no_mangle]
pub extern "system" fn Java_io_github_giddyargusfish_hydrang_HydraNative_jobCancel<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    engine: jlong,
    job: jlong,
) {
    guard(&mut env, (), |_| {
        let e = engine_ptr(engine)?;
        // SAFETY: valid engine.
        check(unsafe {
            hydra_job_cancel(
                e,
                job as hydra_job_id_t,
                hydra_cancel_mode_t::HYDRA_CANCEL_KEEP_PARTIAL as u32,
            )
        })
    })
}
