use goydpi_core::profile_store::{apply, rollback};
use std::{fs, path::PathBuf, sync::atomic::{AtomicUsize, Ordering}};

const A: &str = "version=1\nport=10001\nplan=direct";
const B: &str = "version=1\nport=10002\nplan=direct";

struct Temp(PathBuf);
impl Drop for Temp {
    fn drop(&mut self) { let _ = fs::remove_dir_all(&self.0); }
}

fn temp() -> Temp {
    static ID: AtomicUsize = AtomicUsize::new(0);
    let path = std::env::temp_dir().join(format!("goydpi-test-{}-{}",
        std::process::id(), ID.fetch_add(1, Ordering::Relaxed)));
    fs::create_dir(&path).unwrap();
    Temp(path)
}

#[test]
fn swap_and_idempotence() {
    let dir = temp();
    let d = &dir.0;
    let src = d.join("input");
    for text in [A, B, B] {
        fs::write(&src, text).unwrap();
        apply(d, &src).unwrap();
    }
    for (current, previous) in [(B,A),(A,B),(B,A)] {
        assert_eq!(fs::read_to_string(d.join("active.profile")).unwrap(),current);
        assert_eq!(fs::read_to_string(d.join("previous.profile")).unwrap(),previous);
        rollback(d).unwrap();
    }
}

#[test]
fn invalid_update_and_backup() {
    let dir = temp();
    let d = &dir.0;
    fs::write(d.join("active.profile"), A).unwrap();
    for invalid in ["version=9", &"x".repeat(16385)] {
        fs::write(d.join("previous.profile"),invalid).unwrap();
        assert!(apply(d, &d.join("previous.profile")).is_err());
        assert!(rollback(d).is_err());
        assert_eq!(fs::read_to_string(d.join("active.profile")).unwrap(), A);
    }
}

#[test]
fn lock_and_backup_failure() {
    let dir = temp();
    let d = &dir.0;
    fs::write(d.join("active.profile"), A).unwrap();
    fs::write(d.join("input"), B).unwrap();
    fs::write(d.join(".profile.lock"), "busy").unwrap();
    assert!(apply(d, &d.join("input")).is_err());
    fs::remove_file(d.join(".profile.lock")).unwrap();
    fs::create_dir(d.join("previous.profile")).unwrap();
    assert!(apply(d, &d.join("input")).is_err());
    assert_eq!(fs::read_to_string(d.join("active.profile")).unwrap(), A);
    for file in [".profile.lock",".active.tmp",".previous.tmp"] {
        assert!(!d.join(file).exists());
    }
}

#[test]
fn recover_corrupt_active() {
    let dir = temp();
    let d = &dir.0;
    fs::write(d.join("previous.profile"), A).unwrap();
    fs::write(d.join("active.profile"), "bad").unwrap();
    rollback(d).unwrap();
    assert_eq!(fs::read_to_string(d.join("active.profile")).unwrap(), A);
    assert_eq!(fs::read_to_string(d.join("previous.profile")).unwrap(), A);
}
