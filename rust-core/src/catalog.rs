//! Offline audit of numeric split fragments. Never run or install input.
mod preview;
mod stages;
pub use preview::{preview, Preview};
use crate::Split;
use std::{collections::{BTreeMap, BTreeSet}, fs::File, io::Read, path::Path};

const LIMIT: usize = 2_000_000;

#[derive(Debug, Default)]
pub struct Audit {
    pub plans: BTreeMap<String, Vec<(usize, &'static str)>>,
    pub rejected: Vec<(usize, &'static str)>,
}

fn number(s: &str) -> bool {
    (1..=5).contains(&s.len()) && s.bytes().all(|b| b.is_ascii_digit())
}

fn compile(words: &[&str], allow_marker: bool) -> Result<(&'static str, String), &'static str> {
    let mut args = words;
    if let Some(first) = args.first() {
        if matches!(first.to_ascii_lowercase().as_str(),
            "winws.exe" | "winws2.exe" | "nfqws" | "nfqws2" | "tpws" | "ciadpi" | "ciadpi.exe") {
            args = &args[1..];
        }
    }
    if allow_marker {
        if matches!(args, ["--disorder", "1"]) {
            return Ok(("byedpi", "disorder:1".to_owned()));
        }
        let marker = match args {
            ["--tlsrec" | "-r", position] => Some(*position),
            [flag] => flag.strip_prefix("--tlsrec="),
            _ => None,
        };
        if let Some(pos) = marker.filter(|p| crate::split::record_offset(p).is_some()) {
            return Ok(("byedpi", format!("tlsrec:{pos}")));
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
    if allow_marker && matches!(kind, "zapret" | "zapret2") {
        if positions == "midsld" {
            return Ok((kind, "split:mid-sld".to_owned()));
        }
        if let Some(head) = positions.strip_suffix(",midsld") {
            let plan = format!("split:{head},mid-sld").parse::<Split>()?;
            return Ok((kind, plan.to_string()));
        }
    }
    if !positions.split(',').all(number) {
        return Err("invalid numeric positions");
    }
    let plan = format!("split:{positions}").parse::<Split>()?;
    Ok((kind, plan.to_string()))
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Origin {
    pub source: usize,
    pub line: usize,
    pub fragment: usize,
}

#[derive(Default, Debug)]
pub struct Inventory {
    pub plans: BTreeMap<String, Vec<(Origin, &'static str)>>,
    pub rejected: Vec<(Origin, &'static str)>,
    pub sizes: Vec<usize>,
    count: usize,
    groups: Vec<Group>,
}

#[derive(Debug)]
struct Group {
    source: usize,
    line: usize,
    status: &'static str,
    blocks: usize,
    matched: usize,
    reasons: BTreeSet<&'static str>,
    stages: Option<stages::Stages>,
}

// Normalize only literal executable paths. Never evaluate shell syntax.
fn launcher_path(word: &str) -> &str {
    let path = word.strip_prefix('"').and_then(|w| w.strip_suffix('"')).unwrap_or(word);
    if path.starts_with('-') || !path.bytes().all(|b| b.is_ascii_alphanumeric()
        || matches!(b, b'/' | b'\\' | b':' | b'.' | b'_' | b'-')) {
        return word;
    }
    let base = path.rsplit(['/', '\\']).next().unwrap_or(word);
    if base.starts_with('-') || base.is_empty() { word } else { base }
}

fn explain(block: &[&str], error: &str, reasons: &mut BTreeSet<&'static str>) {
    reasons.insert(reason_code(error));
    for arg in block {
        let key = arg.split('=').next().unwrap_or_default();
        let tag = match key {
            "--qnum" | "--debug" | "--port" | "--bind-addr" => "runtime_options",
            "--lua-init" => "lua_setup",
            "--lua-desync" if !arg.starts_with("--lua-desync=multisplit:pos=") => "lua_action",
            "--dpi-desync" if *arg != "--dpi-desync=multisplit" => "desync_action",
            "--fake" | "--disorder" | "--tlsrec" | "--auto" => "additional_actions",
            k if k.starts_with("--filter-") || k.starts_with("--hostlist")
                || k.starts_with("--ipset") => "traffic_selection",
            _ => continue,
        };
        reasons.insert(tag);
    }
    if block[0].eq_ignore_ascii_case("start") { reasons.insert("shell_wrapper"); }
}

// A launcher from a different dialect must not silently change semantics.
fn compatible_launcher(words: &[&str], format: &str) -> bool {
    let Some(name) = words.first() else { return false };
    if name.starts_with('-') { return true; }
    match name.to_ascii_lowercase().as_str() {
        "ciadpi" | "ciadpi.exe" => format == "byedpi",
        "tpws" => format == "tpws",
        "nfqws" | "winws.exe" => format == "zapret",
        "nfqws2" | "winws2.exe" => format == "zapret2",
        _ => false,
    }
}

fn candidate(s: &str) -> bool {
    s.split_whitespace().any(|word| {
        word.starts_with("--split") || word.starts_with("--dpi-desync")
            || word.starts_with("--lua-desync") || word.starts_with("-s")
    })
}

fn scan(data: &[u8], markdown: bool, source: usize, result: &mut Inventory, strict: bool)
    -> Result<(), &'static str>
{
    if data.len() > LIMIT { return Err("source too large"); }
    let text = std::str::from_utf8(data).map_err(|_| "invalid UTF-8")?;
    let mut line = String::new();
    let mut start = 1;
    let mut fence = None;
    for (i, part) in text.trim_start_matches('\u{feff}').lines().enumerate() {
        let raw = part.trim();
        if markdown && (raw.starts_with("```") || raw.starts_with("~~~")) {
            if !line.is_empty() { return Err("unfinished continuation"); }
            let marker = &raw[..3];
            if fence == Some(marker) { fence = None; }
            else if fence.is_none() { fence = Some(marker); }
            start = i + 2;
            continue;
        }
        let prose = markdown && fence.is_none();
        let trimmed = part.trim_end_matches([' ', '\t']);
        if !prose {
            if let Some(prefix) = trimmed.strip_suffix(['\\','^']) {
                line.push_str(prefix);
                line.push(' ');
                continue;
            }
        }
        line.push_str(part);
        let raw = line.trim();
        let mut fragment = 0;
        let mut record = |chunk: &str| -> Result<(), &'static str> {
            if chunk.starts_with('#') || chunk.starts_with("::") || chunk.starts_with("rem ") {
                return Ok(());
            }
            if chunk.is_empty() { return Ok(()); }
            if strict {
                let mut tokens: Vec<_> = chunk.split_whitespace().collect();
                let mut reasons = BTreeSet::new();
                let mut blocks = 0;
                let mut matched = 0;
                let mut single = None;
                let mut malformed = false;
                let mut mismatch = false;
                let mut stages = None;
                for block in tokens.split_mut(|t| *t == "--new") {
                    result.count += 1;
                    if result.count > 20000 { return Err("too many fragments"); }
                    if block.is_empty() {
                        malformed = true;
                        reasons.insert("empty_block");
                        continue;
                    }
                    blocks += 1;
                    block[0] = launcher_path(block[0]);
                    let staged = stages::Stages::parse(block);
                    let compiled = match staged.as_ref().and_then(stages::Stages::plan) {
                        Some(plan) => Ok(("byedpi", plan)),
                        None => compile(block, strict),
                    };
                    if blocks == 1 { stages = staged; }
                    match compiled {
                        Ok((kind, plan)) if compatible_launcher(block, kind) => {
                            matched += 1;
                            single = Some((kind, plan));
                        }
                        Ok(_) => {
                            mismatch = true;
                            reasons.insert("dialect_mismatch");
                        }
                        Err(error) => explain(block, error, &mut reasons),
                    }
                }
                if blocks > 1 { reasons.insert("multiple_blocks"); }
                let origin = Origin { source, line: start, fragment: 1 };
                let status = if malformed { "malformed" }
                    else if mismatch { "dialect_mismatch" }
                    else if matched == 0 { "unsupported" }
                    else if matched < blocks { "partial" }
                    else if blocks > 1 { "multiple" }
                    else { "single" };
                if status == "single" {
                    let (kind, plan) = single.ok_or("missing plan")?;
                    result.plans.entry(plan).or_default().push((origin, kind));
                } else {
                    result.rejected.push((origin, status));
                }
                if blocks != 1 || malformed { stages = None; }
                result.groups.push(Group { source, line: start, status, blocks, matched, reasons, stages });
                return Ok(());
            }
            if markdown && !candidate(chunk) { return Ok(()); }
            let tokens: Vec<_> = chunk.split_whitespace().collect();
            for block in tokens.split(|t| *t == "--new").filter(|b| !b.is_empty()) {
                result.count += 1;
                if result.count > 20000 { return Err("too many fragments"); }
                fragment += 1;
                let origin = Origin { source, line: start, fragment };
                match compile(block, strict) {
                    Ok((kind, plan)) => result.plans.entry(plan).or_default().push((origin, kind)),
                    Err(reason) => result.rejected.push((origin, reason)),
                }
            }
            Ok(())
        };
        if prose && raw.contains('`') {
            let mut pieces = raw.split('`').skip(1);
            while let (Some(chunk), Some(_)) = (pieces.next(), pieces.next()) {
                record(chunk.trim())?;
            }
        } else {
            record(raw)?;
        }
        line.clear();
        start = i + 2;
    }
    if !line.is_empty() { return Err("unfinished continuation"); }
    result.sizes.push(data.len());
    Ok(())
}

pub fn audit(data: &[u8]) -> Result<Audit, &'static str> {
    let mut inv = Inventory::default();
    scan(data, false, 1, &mut inv, false)?;
    let mut report = Audit::default();
    for (plan, refs) in inv.plans {
        report.plans.insert(plan, refs.into_iter().map(|(o,k)| (o.line,k)).collect());
    }
    report.rejected = inv.rejected.into_iter().map(|(o,r)| (o.line,r)).collect();
    Ok(report)
}

pub fn inventory(paths: &[&str]) -> Result<Inventory, Box<dyn std::error::Error>> {
    read_inventory(paths, false)
}

pub(crate) fn read_inventory(paths: &[&str], strict: bool) -> Result<Inventory, Box<dyn std::error::Error>> {
    if !(1..=64).contains(&paths.len()) { return Err("expected 1..64 files".into()); }
    let mut inv = Inventory::default();
    for (index, name) in paths.iter().enumerate() {
        let path = Path::new(name);
        let mut data = Vec::new();
        File::open(path)?.take(LIMIT as u64 + 1).read_to_end(&mut data)?;
        let md = path.extension().is_some_and(|ext| ext.eq_ignore_ascii_case("md"));
        if strict && md { return Err("strict mode requires plain command files, not Markdown".into()); }
        scan(&data, md, index+1, &mut inv, strict).map_err(|e| format!("source {}: {e}", index+1))?;
    }
    Ok(inv)
}

pub fn print_sources(paths: &[&str]) -> Result<(), Box<dyn std::error::Error>> {
    let report = inventory(paths)?;
    for (i, size) in report.sizes.iter().enumerate() {
        println!("source={} bytes={size}", i+1);
    }
    for (plan, refs) in &report.plans {
        println!("{plan} refs={}", refs.len());
        for (o, kind) in refs {
            println!("  source={} line={} fragment={} format={kind}",o.source,o.line,o.fragment);
        }
    }
    for (o, reason) in &report.rejected {
        println!("rejected source={} line={} fragment={} reason={reason}", o.source,o.line,o.fragment);
    }
    println!("accepted={} unique={} rejected={}", report.count-report.rejected.len(), report.plans.len(), report.rejected.len());
    Ok(())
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

// Machine-readable keys are fixed identifiers, never user-supplied strings.
fn reason_code(reason: &str) -> &'static str {
    match reason {
        "empty" => "empty",
        "missing position" | "missing positions" => "missing_position",
        "unsupported flags or filters" => "unsupported_options",
        "invalid numeric positions" | "invalid offset list" | "invalid integer" => "invalid_positions",
        "offset outside 1..16384" => "out_of_range",
        _ => "other",
    }
}

fn object(entries: impl Iterator<Item = (&'static str, usize)>) -> String {
    entries.map(|(key,n)| format!(r#""{key}":{n}"#)).collect::<Vec<_>>().join(",")
}

#[derive(Default)]
struct Counts {
    formats: BTreeMap<&'static str, usize>,
    reasons: BTreeMap<&'static str, usize>,
    unique: usize,
}

impl Counts {
    fn json(&self) -> String {
        let accepted: usize = self.formats.values().sum();
        let rejected: usize = self.reasons.values().sum();
        format!(r#"{{"accepted":{accepted},"rejected":{rejected},"unique":{},"duplicates":{},"formats":{{{}}},"reasons":{{{}}}}}"#,
            self.unique, accepted - self.unique,
            object(self.formats.iter().map(|(&k,&n)| (k,n))),
            object(self.reasons.iter().map(|(&k,&n)| (k,n))))
    }
}

/// Summarize fragment parsing only. A matching plan is not a network test.
pub fn compatibility(paths: &[&str]) -> Result<String, Box<dyn std::error::Error>> {
    let report = inventory(paths)?;
    let mut total = Counts::default();
    let mut sources: Vec<_> = report.sizes.iter().map(|_| Counts::default()).collect();
    for refs in report.plans.values() {
        total.unique += 1;
        let mut seen = 0u64;
        for (origin, format) in refs {
            let idx = origin.source - 1;
            let source = &mut sources[idx];
            if seen & (1u64 << idx) == 0 {
                source.unique += 1;
                seen |= 1u64 << idx;
            }
            *source.formats.entry(format).or_default() += 1;
            *total.formats.entry(format).or_default() += 1;
        }
    }
    for (origin, reason) in report.rejected {
        let code = reason_code(reason);
        *sources[origin.source-1].reasons.entry(code).or_default() += 1;
        *total.reasons.entry(code).or_default() += 1;
    }
    let entries = sources.iter().enumerate().map(|(i, counts)| {
        format!(r#"{{"source":{},"bytes":{},"counts":{}}}"#,i+1,report.sizes[i],counts.json())
    }).collect::<Vec<_>>().join(",");
    Ok(format!(r#"{{"schema":1,"scope":"fragments","total":{},"sources":[{}]}}"#,total.json(),entries))
}

/// Logical commands only. Do not equate independent --new blocks with one plan.
pub fn strategy_audit(paths: &[&str]) -> Result<String, Box<dyn std::error::Error>> {
    let inv = read_inventory(paths, true)?;
    let mut counts = BTreeMap::new();
    let mut totals = BTreeMap::new();
    let mut rows = Vec::new();
    for g in &inv.groups {
        *counts.entry(g.status).or_insert(0usize) += 1;
        for &code in &g.reasons { *totals.entry(code).or_insert(0usize) += 1; }
        let codes = g.reasons.iter().map(|code| format!(r#""{code}""#)).collect::<Vec<_>>().join(",");
        rows.push(format!(
            r#"{{"source":{},"line":{},"status":"{}","blocks":{},"matched":{},"reasons":[{}]{}}}"#,
            g.source, g.line, g.status, g.blocks, g.matched, codes,
            g.stages.as_ref().map(stages::Stages::field).unwrap_or_default()
        ));
    }
    Ok(format!(
        r#"{{"schema":1,"scope":"commands","commands":{},"unique_plans":{},"counts":{{{}}},"reasons":{{{}}},"rows":[{}]}}"#,
        rows.len(), inv.plans.len(), object(counts.into_iter()), object(totals.into_iter()), rows.join(",")
    ))
}

/// Compile one complete non-conditional command without executing its launcher.
pub fn single_chain(command: &str) -> Option<crate::Plan> {
    if command.len() > 16384 || command.contains(['\n', '\r']) {
        return None;
    }
    let words: Vec<_> = command.split_whitespace().collect();
    if let Some(stages) = stages::Stages::parse(&words) {
        return stages.plan()?.parse().ok();
    }
    let (kind, plan) = compile(&words, true).ok()?;
    if !matches!(kind, "byedpi" | "tpws") || !compatible_launcher(&words, kind) {
        return None;
    }
    plan.parse().ok()
}
