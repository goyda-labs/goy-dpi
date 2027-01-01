//! Versioned local snapshots of accepted plans, never executable input.
use crate::{catalog, profile_store::{exclusive, stage}, Split};
use std::{collections::BTreeMap, fs::{self, File}, io::{self, Read}, path::Path};

type Result<T> = std::result::Result<T, Box<dyn std::error::Error>>;
const MAX: usize = 8 * 1024 * 1024;
const ACTIVE: &str = "catalog.v1";
const BACKUP: &str = "previous.v1";

fn bounded(input: impl Read) -> Result<String> {
    let mut text = String::new();
    input.take(MAX as u64 + 1).read_to_string(&mut text)?;
    if text.len() > MAX { return Err("snapshot too large".into()); }
    Ok(text)
}

fn crc(data: &[u8]) -> u32 {
    let mut n = !0u32;
    for &byte in data {
        n ^= u32::from(byte);
        for _ in 0..8 {
            n = (n >> 1) ^ (0xedb88320 & 0u32.wrapping_sub(n & 1));
        }
    }
    !n
}

fn validate(rows: &str) -> Result<BTreeMap<&str, usize>> {
    let mut counts = BTreeMap::new();
    if rows.len() + 32 > MAX || !rows.ends_with('\n') { return Err("invalid snapshot size".into()); }
    for (i, row) in rows.lines().enumerate() {
        if i >= 20000 { return Err("too many references".into()); }
        let fields: Vec<_> = row.splitn(6, '\t').collect();
        let [plan, kind, line, part, source] = fields.as_slice() else {
            return Err("invalid record".into());
        };
        let packet = *kind == "byedpi" && matches!(plan.parse::<crate::Plan>(), Ok(crate::Plan::Disorder | crate::Plan::DisorderTorst | crate::Plan::DisorderChain(crate::Trigger::Torst, _)));
        if !matches!(*kind, "zapret" | "zapret2" | "tpws" | "byedpi")
            || line.parse::<u32>()? == 0 || part.parse::<u32>()? == 0
            || source.is_empty() || source.len() > 4096 || source.chars().any(char::is_control)
            || !(packet || plan.strip_prefix("split:").is_some_and(|p| p.bytes().all(|b| b.is_ascii_digit() || b == b','))
                || (plan.strip_prefix("tlsrec:").and_then(crate::split::record_offset).is_some() && *kind == "byedpi")
                || ((*plan == "split:mid-sld" || plan.ends_with(",mid-sld")) && matches!(*kind, "zapret" | "zapret2")))
            || (!packet && plan.parse::<Split>()?.to_string() != *plan) {
            return Err("invalid plan or provenance".into());
        }
        *counts.entry(*plan).or_default() += 1;
    }
    if counts.is_empty() { return Err("empty catalog".into()); }
    Ok(counts)
}

fn snapshot(path: &Path) -> Result<(String, BTreeMap<String, usize>)> {
    if !fs::symlink_metadata(path)?.is_file() { return Err("expected regular file".into()); }
    let text = bounded(File::open(path)?)?;
    let (header, rows) = text.split_once('\n').ok_or("missing header")?;
    if header != format!("GOYDPI-1 {:08x}", crc(rows.as_bytes())) {
        return Err("unsupported snapshot version or checksum mismatch".into());
    }
    let index = validate(rows)?.into_iter().map(|(k,v)| (k.to_owned(), v)).collect();
    Ok((text, index))
}

fn read(path: &Path) -> Result<String> {
    Ok(snapshot(path)?.0)
}

/// Resolve the exact canonical key once, before the listener is opened.
pub fn select(dir: &Path, key: &str) -> Result<Split> {
    match select_plan(dir, key)? {
        crate::Plan::Stream(split) => Ok(split),
        _ => Err("expected stream plan".into()),
    }
}

pub fn select_plan(dir: &Path, key: &str) -> Result<crate::Plan> {
    let (_, plans) = snapshot(&dir.join(ACTIVE))?;
    if !plans.contains_key(key) {
        return Err("plan not in active catalog".into());
    }
    Ok(key.parse()?)
}

fn save(dir: &Path, rows: Option<String>) -> Result<()> {
    let next = rows.map(|data| -> Result<String> {
        validate(&data)?;
        Ok(format!("GOYDPI-1 {:08x}\n{data}", crc(data.as_bytes())))
    }).transpose()?;
    replace(dir, ACTIVE, BACKUP, next, read)
}

// Both snapshot types share the same lock and staging files.
fn replace(dir: &Path, active_name: &str, backup_name: &str, next: Option<String>,
           read: fn(&Path) -> Result<String>) -> Result<()> {
    fs::create_dir_all(dir)?;
    let (_guard, file) = exclusive(&dir.join(".catalog.lock"))?;
    drop(file);
    let active = dir.join(active_name);
    let backup = dir.join(backup_name);
    let restoring = next.is_none();
    let next = match next {
        Some(text) => text,
        None => read(&backup)?,
    };
    let old = match read(&active) {
        Ok(value) if value == next => return Ok(()),
        Ok(value) => Some(value),
        Err(e) if e.downcast_ref::<io::Error>().is_some_and(|e| e.kind()==io::ErrorKind::NotFound) => None,
        Err(_) if restoring && fs::symlink_metadata(&active)?.is_file() => None,
        Err(e) => return Err(e),
    };
    let pending = stage(dir, ".catalog.tmp", &next)?;
    if let Some(old) = old {
        let copy = stage(dir, ".backup.tmp", &old)?;
        fs::rename(&copy.0, backup)?;
    }
    fs::rename(&pending.0, active)?;
    Ok(())
}

pub fn run(action: &str, dir: &Path, args: &[&str]) -> Result<()> {
    match (action, args) {
        ("catalog-build" | "catalog-build-strict", files) => {
            let report = catalog::read_inventory(files, action == "catalog-build-strict")?;
            let mut rows = String::new();
            for (plan, refs) in report.plans {
                for (o, kind) in refs {
                    let source = files[o.source-1];
                    if source.chars().any(char::is_control) { return Err("invalid source".into()); }
                    rows.push_str(&format!("{plan}\t{kind}\t{}\t{}\t{source}\n",o.line,o.fragment));
                    if rows.len() > MAX { return Err("snapshot too large".into()); }
                }
            }
            eprintln!("rejected={}", report.rejected.len());
            save(dir, Some(rows))
        }
        ("catalog-import", []) => save(dir, Some(bounded(io::stdin().lock())?)),
        ("catalog-rollback", []) => save(dir, None),
        ("catalog-status", []) => {
            let (text, plans) = snapshot(&dir.join(ACTIVE))?;
            let refs: usize = plans.values().sum();
            println!(r#"{{"schema":1,"plans":{},"references":{},"bytes":{}}}"#, plans.len(), refs, text.len());
            Ok(())
        }
        ("catalog-list", []) => {
            for (plan, count) in snapshot(&dir.join(ACTIVE))?.1 {
                println!("{plan} refs={count}");
            }
            Ok(())
        }
        _ => Err("invalid catalog command".into()),
    }
}


const PREVIEW: &str = "preview.v1";
const PREVIOUS_PREVIEW: &str = "preview.previous.v1";

fn encode_preview(command: &str) -> Result<String> {
    catalog::Preview::parse(command)?;
    // The launcher has already been checked. Keep only the validated arguments.
    let mut args = command.split_whitespace().peekable();
    if args.peek().is_some_and(|s| !s.starts_with('-')) {
        args.next();
    }
    let body = args.collect::<Vec<_>>().join(" ");
    Ok(format!("GOYDPI-PREVIEW-1 {:08x}\n{body}\n", crc(body.as_bytes())))
}

fn preview_body(text: &str) -> Result<&str> {
    text.split_once('\n').and_then(|(_, body)| body.strip_suffix('\n'))
        .ok_or_else(|| "invalid preview snapshot".into())
}

fn read_preview(path: &Path) -> Result<String> {
    if !fs::symlink_metadata(path)?.is_file() {
        return Err("expected regular preview file".into());
    }
    let mut text = String::new();
    File::open(path)?.take(16384 + 64).read_to_string(&mut text)?;
    if text != encode_preview(preview_body(&text)?)? {
        return Err("invalid preview version, format or checksum".into());
    }
    Ok(text)
}

/// Persist a validated offline preview independently of the executable catalog.
pub fn save_preview(dir: &Path, command: &str) -> Result<()> {
    replace(dir, PREVIEW, PREVIOUS_PREVIEW, Some(encode_preview(command)?), read_preview)
}

pub fn rollback_preview(dir: &Path) -> Result<()> {
    replace(dir, PREVIEW, PREVIOUS_PREVIEW, None, read_preview)
}

pub fn load_preview(dir: &Path) -> Result<catalog::Preview> {
    let text = read_preview(&dir.join(PREVIEW))?;
    Ok(catalog::Preview::parse(preview_body(&text)?)?)
}
