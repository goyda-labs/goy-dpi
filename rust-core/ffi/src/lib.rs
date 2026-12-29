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
    if data.is_null() { return 1; }
    if len > api::MAX_PROFILE_BYTES { return 2; }
    catch_unwind(|| {
        // SAFETY: caller guarantees the buffer lifetime and size. Length is bounded.
        let bytes = unsafe { std::slice::from_raw_parts(data, len) };
        match api::validate_profile(bytes) {
            Ok(_) => 0,
            Err(ProfileError::TooLarge) => 2,
            Err(ProfileError::Encoding) => 3,
            Err(ProfileError::Invalid(_)) => 4,
            Err(ProfileError::Unsupported(_)) => 5,
        }
    }).unwrap_or(255)
}
