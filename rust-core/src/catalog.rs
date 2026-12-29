//! Offline audit of numeric split fragments. Never run or install input.
use crate::Split;
use std::{collections::BTreeMap, fs::File, io::Read, path::Path};

const LIMIT: usize = 2_000_000;

#[derive(Debug, Default)]
pub struct Audit {
    pub plans: BTreeMap<String, Vec<(usize, &'static str)>>,
    pub rejected: Vec<(usize, &'static str)>,
}

fn number(s: &str) -> bool {
    (1..=5).contains(&s.len()) && s.bytes().all(|b| b.is_ascii_digit())
}

fn compile(words: &[&str]) -> Result<(&'static str, String), &'static str> {
    let mut args = words;
    if let Some(first) = args.first() {
        if matches!(first.to_ascii_lowercase().as_str(),
            "winws.exe" | "winws2.exe" | "nfqws" | "nfqws2" | "tpws" | "ciadpi" | "ciadpi.exe") {
            args = &args[1..];
        }
    }
    let (kind, positions) = match args {
        [] => return Err("empty"),
        [one] if one.starts_with("--lua-desync=multisplit:pos=") =>
            ("zapret2", one.strip_prefix("--lua-desync=multisplit:pos=").ok_or("missing positions")?.to_owned()),
        [one] if one.starts_with("--split-pos=") =>
            ("tpws", one.strip_prefix("--split-pos=").ok_or("missing positions")?.to_owned()),
        ["--dpi-desync=multisplit", other] | [other, "--dpi-desync=multisplit"] =>
            ("zapret", other.strip_prefix("--dpi-desync-split-pos=").ok_or("missing positions")?.to_owned()),
        _ => {
            let mut offsets = Vec::new();
            let mut it = args.iter().copied();
            while let Some(flag) = it.next() {
                let value = match flag {
                    "-s" | "--split" => it.next().ok_or("missing position")?,
                    _ => flag.strip_prefix("--split=").or_else(|| flag.strip_prefix("-s"))
                        .ok_or("unsupported flags or filters")?,
                };
                if !number(value) || offsets.len() == 16 {
                    return Err("invalid offset list");
                }
                offsets.push(value);
            }
            ("byedpi", offsets.join(","))
        }
    };
    if !positions.split(',').all(number) {
        return Err("invalid numeric positions");
    }
    let plan = format!("split:{positions}").parse::<Split>()?;
    Ok((kind, plan.to_string()))
}

pub fn audit(data: &[u8]) -> Result<Audit, &'static str> {
    if data.len() > LIMIT { return Err("source too large"); }
    let text = std::str::from_utf8(data).map_err(|_| "invalid UTF-8")?;
    let mut result = Audit::default();
    let mut line = String::new();
    let mut start = 1;
    let mut count = 0;
    for (i, part) in text.trim_start_matches('\u{feff}').lines().enumerate() {
        let trimmed = part.trim_end_matches([' ', '\t']);
        if let Some(prefix) = trimmed.strip_suffix(['\\','^']) {
            line.push_str(prefix);
            line.push(' ');
            continue;
        }
        line.push_str(part);
        let raw = line.trim();
        if !raw.starts_with('#') && !raw.starts_with("::") && !raw.starts_with("rem ") {
            let tokens: Vec<_> = raw.split_whitespace().collect();
            for block in tokens.split(|t| *t == "--new").filter(|b| !b.is_empty()) {
                count += 1;
                if count > 20000 { return Err("too many fragments"); }
                match compile(block) {
                    Ok((kind, plan)) => result.plans.entry(plan).or_default().push((start, kind)),
                    Err(reason) => result.rejected.push((start, reason)),
                }
            }
        }
        line.clear();
        start = i + 2;
    }
    if !line.is_empty() { return Err("unfinished continuation"); }
    Ok(result)
}

pub fn print_audit(path: &Path) -> Result<(), Box<dyn std::error::Error>> {
    let mut data = Vec::new();
    File::open(path)?.take(LIMIT as u64 + 1).read_to_end(&mut data)?;
    let report = audit(&data)?;
    let mut accepted = 0;
    for (plan, refs) in &report.plans {
        accepted += refs.len();
        println!("{plan} refs={}", refs.len());
    }
    for (line, reason) in &report.rejected {
        println!("rejected line={line} reason={reason}");
    }
    println!("accepted={accepted} unique={} rejected={}", report.plans.len(), report.rejected.len());
    Ok(())
}
