//! C ABI v1. Keep raw pointers confined to this crate.
#![deny(unsafe_op_in_unsafe_fn)]
use goydpi_core::api::{self, ProfileError};
use std::{ffi::{c_char, CString}, panic::catch_unwind, ptr, sync::OnceLock};

#[no_mangle]
pub extern "C" fn goydpi_abi_version() -> u32 { 1 }

fn cached(slot: &'static OnceLock<CString>, make: fn() -> Option<String>) -> *const c_char {
    catch_unwind(|| {
        if let Some(value) = slot.get() { return value.as_ptr(); }
        let Some(value) = make().and_then(|s| CString::new(s).ok()) else {
            return ptr::null();
        };
        let _ = slot.set(value);
        slot.get().map_or(ptr::null(), |s| s.as_ptr())
    }).unwrap_or(ptr::null())
}

#[no_mangle]
pub extern "C" fn goydpi_v1_version() -> *const c_char {
    static VERSION: OnceLock<CString> = OnceLock::new();
    cached(&VERSION, || Some(api::VERSION.to_owned()))
}

#[no_mangle]
pub extern "C" fn goydpi_v1_capabilities() -> *const c_char {
    static REPORT: OnceLock<CString> = OnceLock::new();
    cached(&REPORT, || api::capabilities().ok())
}

/// # Safety
/// Non-null data must refer to a single readable allocation of at least len
/// bytes, unchanged until return. No pointer is retained.
#[no_mangle]
pub unsafe extern "C" fn goydpi_v1_validate_profile(data: *const u8, len: usize) -> i32 {
    unsafe { with_profile(data, len, |_| 0) }
}

unsafe fn with_profile(data: *const u8, len: usize, apply: fn(goydpi_core::ServeConfig) -> i32) -> i32 {
    if data.is_null() { return 1; }
    if len > api::MAX_PROFILE_BYTES { return 2; }
    catch_unwind(|| {
        // SAFETY: caller guarantees the buffer lifetime and size. Length is bounded.
        let bytes = unsafe { std::slice::from_raw_parts(data, len) };
        match api::validate_profile(bytes) {
            Ok(config) => apply(config),
            Err(ProfileError::TooLarge) => 2,
            Err(ProfileError::Encoding) => 3,
            Err(ProfileError::Invalid(_)) => 4,
            Err(ProfileError::Unsupported(_)) => 5,
        }
    }).unwrap_or(255)
}

use std::{io::ErrorKind, sync::Mutex};

static SERVER: Mutex<Option<api::Server>> = Mutex::new(None);

/// # Safety
/// Same buffer contract as goydpi_v1_validate_profile.
#[no_mangle]
pub unsafe extern "C" fn goydpi_v1_start(data: *const u8, len: usize) -> i32 {
    // SAFETY: caller provides the immutable profile for the duration of this call.
    unsafe { with_profile(data, len, start) }
}

fn start(config: goydpi_core::ServeConfig) -> i32 {
    let Ok(mut slot) = SERVER.lock() else { return 255 };
    if slot.is_some() { return 6; }
    match api::Server::start(config, goydpi_core::Policy::default()) {
        Ok(server) => {
            *slot = Some(server);
            0
        }
        Err(e) if e.kind() == ErrorKind::AddrInUse => 7,
        Err(e) if e.kind() == ErrorKind::Unsupported => 8,
        Err(_) => 9,
    }
}

#[no_mangle]
pub extern "C" fn goydpi_v1_stop() -> i32 {
    catch_unwind(|| {
        let Ok(mut slot) = SERVER.lock() else { return 255 };
        match slot.take().map(api::Server::stop) {
            Some(Err(_)) => 9,
            _ => 0,
        }
    }).unwrap_or(255)
}

#[no_mangle]
pub extern "C" fn goydpi_v1_status() -> i32 {
    catch_unwind(|| {
        let Ok(slot) = SERVER.lock() else { return 255 };
        match slot.as_ref() {
            None => 0,
            Some(server) if server.is_running() => 1,
            Some(_) => 2,
        }
    }).unwrap_or(255)
}

#[no_mangle]
pub extern "C" fn goydpi_v1_port() -> u16 {
    catch_unwind(|| {
        let Ok(slot) = SERVER.lock() else { return 0 };
        slot.as_ref().filter(|s| s.is_running()).map_or(0, api::Server::port)
    }).unwrap_or(0)
}

/// # Safety
/// Non-null out must point to a writable, aligned, exclusively owned Stats.
#[no_mangle]
pub unsafe extern "C" fn goydpi_v1_stats(out: *mut api::Stats) -> i32 {
    if out.is_null() { return 1; }
    catch_unwind(|| {
        let Ok(slot) = SERVER.lock() else { return 255 };
        let Some(server) = slot.as_ref() else { return 10 };
        // SAFETY: caller provides exclusive storage for one v1 snapshot.
        unsafe { out.write(server.stats()) };
        0
    }).unwrap_or(255)
}

/// # Safety
/// Non-null out must point to writable, aligned, exclusive storage for one event.
#[no_mangle]
pub unsafe extern "C" fn goydpi_v1_poll_event(out: *mut api::Event) -> i32 {
    if out.is_null() { return 1; }
    catch_unwind(|| {
        let slot = match SERVER.try_lock() {
            Ok(slot) => slot,
            Err(std::sync::TryLockError::WouldBlock) => return 12,
            Err(_) => return 255,
        };
        let Some(server) = slot.as_ref() else { return 10 };
        let Some(event) = server.poll_event() else { return 11 };
        // SAFETY: caller provides exclusive storage for one v1 event.
        unsafe { out.write(event) };
        0
    }).unwrap_or(255)
}

/// # Safety
/// Same buffer contract as goydpi_v1_validate_profile.
#[no_mangle]
pub unsafe extern "C" fn goydpi_v1_reload(data: *const u8, len: usize) -> i32 {
    // SAFETY: caller provides an immutable buffer for this call.
    unsafe { with_profile(data, len, reload) }
}

fn reload(config: goydpi_core::ServeConfig) -> i32 {
    let Ok(slot) = SERVER.lock() else { return 255 };
    let Some(server) = slot.as_ref() else { return 10 };
    match server.reload(config) {
        Ok(()) => 0,
        Err(e) if e.kind() == ErrorKind::AddrNotAvailable => 13,
        Err(e) if e.kind() == ErrorKind::Unsupported => 8,
        Err(e) if e.kind() == ErrorKind::InvalidInput => 4,
        Err(_) => 9,
    }
}

fn check_sites() -> &'static Mutex<api::CheckSites> {
    static SITES: OnceLock<Mutex<api::CheckSites>> = OnceLock::new();
    SITES.get_or_init(|| Mutex::new(api::CheckSites::default()))
}

/// Returns the UTF-8 length. No output when capacity is insufficient.
/// # Safety
/// Non-null out must point to capacity writable, exclusively owned bytes.
#[no_mangle]
pub unsafe extern "C" fn goydpi_v1_check_sites_get(out: *mut u8, capacity: usize) -> usize {
    catch_unwind(|| {
        let Ok(list) = check_sites().lock() else { return 0 };
        let bytes = list.get().as_bytes();
        if !out.is_null() && capacity >= bytes.len() {
            // SAFETY: the caller provides exclusive storage of sufficient size.
            unsafe { ptr::copy_nonoverlapping(bytes.as_ptr(), out, bytes.len()) };
        }
        bytes.len()
    }).unwrap_or(0)
}

/// # Safety
/// Non-null data must refer to len readable immutable bytes for the call.
#[no_mangle]
pub unsafe extern "C" fn goydpi_v1_check_sites_set(data: *const u8, len: usize) -> i32 {
    if data.is_null() { return 1; }
    if len > api::MAX_CHECK_BYTES { return 2; }
    catch_unwind(|| {
        // SAFETY: buffer is bounded and readable by the caller contract.
        let bytes = unsafe { std::slice::from_raw_parts(data, len) };
        let Ok(text) = std::str::from_utf8(bytes) else { return 3 };
        let Ok(mut list) = check_sites().lock() else { return 255 };
        if list.replace(text).is_ok() { 0 } else { 14 }
    }).unwrap_or(255)
}

#[no_mangle]
pub extern "C" fn goydpi_v1_check_sites_reset() -> i32 {
    catch_unwind(|| {
        let Ok(mut list) = check_sites().lock() else { return 255 };
        list.reset();
        0
    }).unwrap_or(255)
}

/// Returns required UTF-8 bytes without NUL, or zero on error.
/// # Safety
/// Non-null data must be readable for len bytes and unchanged during this call.
/// Non-null out must be writable for capacity bytes and disjoint from data.
#[no_mangle]
pub unsafe extern "C" fn goydpi_v1_preview_coverage(
    data: *const u8, len: usize, out: *mut u8, capacity: usize,
) -> usize {
    if data.is_null() || len > api::MAX_PROFILE_BYTES { return 0; }
    catch_unwind(|| {
        // SAFETY: caller provides readable bytes for the duration of this call.
        let input = unsafe { std::slice::from_raw_parts(data, len) };
        let Ok(report) = api::preview_coverage(input) else { return 0 };
        if !out.is_null() && capacity >= report.len() {
            // SAFETY: the owned report is separate from the caller's output.
            unsafe { ptr::copy_nonoverlapping(report.as_ptr(), out, report.len()) };
        }
        report.len()
    }).unwrap_or(0)
}
