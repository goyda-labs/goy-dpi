//! In-process, side-effect-free inspection API. No driver or socket access.
use crate::ServeConfig;

pub const VERSION: &str = env!("CARGO_PKG_VERSION");
pub const MAX_PROFILE_BYTES: usize = 16384;

#[derive(Debug, PartialEq, Eq)]
pub enum ProfileError {
    TooLarge,
    Encoding,
    Invalid(String),
    Unsupported(&'static str),
}

pub fn validate_profile(bytes: &[u8]) -> Result<ServeConfig, ProfileError> {
    if bytes.len() > MAX_PROFILE_BYTES {
        return Err(ProfileError::TooLarge);
    }
    let text = std::str::from_utf8(bytes).map_err(|_| ProfileError::Encoding)?;
    let config = ServeConfig::from_profile(text).map_err(ProfileError::Invalid)?;
    config.check_platform().map_err(ProfileError::Unsupported)?;
    Ok(config)
}

pub use crate::capabilities::report as capabilities;
