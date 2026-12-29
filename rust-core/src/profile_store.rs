//! Offline profile activation. Use a dedicated, trusted directory.
use crate::ServeConfig;
use std::{
    fs::{self, File, OpenOptions},
    io::{self, Read, Write},
    path::{Path, PathBuf},
};

pub(crate) struct Cleanup(pub(crate) PathBuf);
impl Drop for Cleanup {
    fn drop(&mut self) {
        let _ = fs::remove_file(&self.0);
    }
}

pub(crate) fn exclusive(path: &Path) -> io::Result<(Cleanup, File)> {
    let mut options = OpenOptions::new();
    options.write(true).create_new(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        options.mode(0o600);
    }
    let file = options.open(path)?;
    Ok((Cleanup(path.to_owned()), file))
}

fn read_profile(path: &Path) -> io::Result<String> {
    if !fs::symlink_metadata(path)?.is_file() {
        return Err(io::Error::new(io::ErrorKind::InvalidInput, "expected regular profile file"));
    }
    let mut text = String::new();
    File::open(path)?.take(crate::api::MAX_PROFILE_BYTES as u64 + 1).read_to_string(&mut text)?;
    ServeConfig::from_profile(&text)
        .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e))?
        .check_platform()
        .map_err(|e| io::Error::new(io::ErrorKind::Unsupported, e))?;
    Ok(text)
}

pub(crate) fn stage(dir: &Path, name: &str, data: &str) -> io::Result<Cleanup> {
    let (guard, mut file) = exclusive(&dir.join(name))?;
    file.write_all(data.as_bytes())?;
    file.sync_all()?;
    Ok(guard)
}

fn update(dir: &Path, source: Option<&Path>) -> io::Result<()> {
    if source.is_some() {
        fs::create_dir_all(dir)?;
    }
    let (_lock, handle) = exclusive(&dir.join(".profile.lock"))?;
    drop(handle);
    let active = dir.join("active.profile");
    let previous = dir.join("previous.profile");
    let next = read_profile(source.unwrap_or(&previous))?;
    let old = match read_profile(&active) {
        Ok(value) if value == next => return Ok(()),
        Ok(value) => Some(value),
        Err(e) if e.kind() == io::ErrorKind::NotFound => None,
        // A damaged active profile must not prevent recovery or replace the backup.
        Err(e) if source.is_none() && e.kind() == io::ErrorKind::InvalidData => None,
        Err(e) => return Err(e),
    };
    let staged = stage(dir, ".active.tmp", &next)?;
    if let Some(value) = old {
        let backup = stage(dir, ".previous.tmp", &value)?;
        fs::rename(&backup.0, &previous)?;
    }
    // Final operation: leave active untouched if any earlier step failed.
    fs::rename(&staged.0, active)
}

/// Validate and install a startup profile. Does not reload running listeners.
pub fn apply(dir: &Path, source: &Path) -> io::Result<()> {
    update(dir, Some(source))
}

/// Restore the previous validated profile, swapping with a valid active profile.
pub fn rollback(dir: &Path) -> io::Result<()> {
    update(dir, None)
}
