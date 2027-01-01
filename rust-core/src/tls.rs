//! Positions in the available prefix of the first TLS record. No allocation or hostname logging.
use std::ops::Range;

fn take<'a>(input: &mut &'a [u8], n: usize) -> Option<&'a [u8]> {
    let (value, rest) = input.split_at_checked(n)?;
    *input = rest;
    Some(value)
}

fn word(input: &mut &[u8]) -> Option<usize> {
    Some(u16::from_be_bytes(take(input, 2)?.try_into().ok()?) as usize)
}

fn vector<'a>(input: &mut &'a [u8]) -> Option<&'a [u8]> {
    let n = word(input)?;
    take(input, n)
}

/// Byte range of the plaintext host_name, relative to the TLS record header.
/// Fragmented, encrypted, ambiguous or malformed names have no usable position.
pub fn sni(data: &[u8]) -> Option<Range<usize>> {
    parse_fields(data, false).map(|fields| fields.name)
}

pub(crate) fn fresh_name(data: &[u8]) -> Option<Range<usize>> {
    parse_fields(data, true).map(|fields| fields.name)
}

struct Fields {
    name: Range<usize>,
    suites: usize,
    compression: usize,
    extensions: usize,
}

fn parse_fields(data: &[u8], fresh: bool) -> Option<Fields> {
    if !crate::auto::hello(data, 1) {
        return None;
    }
    let record_len = word(&mut &data[3..])?;
    let mut record = &data[5..data.len().min(5 + record_len)];
    let header = take(&mut record, 4)?;
    let len = u32::from_be_bytes([0, header[1], header[2], header[3]]) as usize;
    if len + 4 > record_len {
        return None;
    }
    let mut body = &record[..record.len().min(len)];
    let missing = len - body.len();
    let legacy = word(&mut body)?;
    if !(0x0301..=0x0303).contains(&legacy) {
        return None;
    }
    take(&mut body, 32)?;
    let id = take(&mut body, 1)?[0] as usize;
    if id > 32 {
        return None;
    }
    take(&mut body, id)?;
    let suites_at = 9 + len - missing - body.len();
    let suites = vector(&mut body)?;
    if suites.is_empty() || suites.len() % 2 != 0 {
        return None;
    }
    let compression_at = 9 + len - missing - body.len();
    let methods = take(&mut body, 1)?[0] as usize;
    if methods == 0 {
        return None;
    }
    take(&mut body, methods)?;
    let extensions_at = 9 + len - missing - body.len();
    let ext_len = word(&mut body)?;
    if ext_len != body.len() + missing {
        return None;
    }
    // A large trailing key share or padding may arrive in the next TCP segment.
    // Only return a range for a fully received name, never for a partial SNI.
    let mut extensions = body;
    let mut found = None;
    while !extensions.is_empty() || missing != 0 {
        if extensions.len() + missing < 4 {
            return None;
        }
        if extensions.len() < 4 {
            return found;
        }
        let kind = word(&mut extensions)?;
        let size = word(&mut extensions)?;
        // Exclude nonempty tickets, PSK, early data and ECH.
        if fresh && (matches!(kind, 41 | 42 | 0xfe0d) || (kind == 35 && size != 0)) {
            return None;
        }
        if size > extensions.len() + missing {
            return None;
        }
        if size > extensions.len() {
            return if kind == 0 { None } else { found };
        }
        let mut ext = take(&mut extensions, size)?;
        if kind != 0 {
            continue;
        }
        if found.is_some() {
            return None;
        }
        let mut names = vector(&mut ext)?;
        if !ext.is_empty() || take(&mut names, 1)?[0] != 0 {
            return None;
        }
        let name = vector(&mut names)?;
        if !names.is_empty()
            || name.len() > 253
            || name.split(|b| *b == b'.').any(|label| {
                label.is_empty()
                    || label.len() > 63
                    || label[0] == b'-'
                    || label.last() == Some(&b'-')
                    || !label
                        .iter()
                        .all(|b| b.is_ascii_alphanumeric() || *b == b'-')
            })
        {
            return None;
        }
        let offset = name.as_ptr() as usize - data.as_ptr() as usize;
        found = Some(Fields {
            name: offset..offset + name.len(),
            suites: suites_at,
            compression: compression_at,
            extensions: extensions_at,
        });
    }
    found
}

// Only reframe a complete, unencrypted, single-message first record.
// A following record in the same TCP read is opaque and must remain intact.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum Boundary {
    Offset(usize),
    FromEnd(usize),
    SniStart,
    SniLength,
    SniType,
    SniList,
    ExtensionLength,
    ExtensionStart,
    Suites,
    Extensions,
    SessionId,
    Compression,
    HelloBody,
    BodySni,
    BodyMidSni,
    BodySniLength,
    BodyExtensionStart,
    BodySniList,
    BodyExtensionLength,
    BodySniType,
    BodyExtensions,
    BodySuites,
    BodyCompression,
    Random,
    FirstDot,
    FirstLabel,
    MidFirstLabel,
    MidLastLabel,
    SldHead,
    SldTail,
    FirstTail,
    LastHead,
    LastDot,
    LastLabel,
    MidSni,
    MidSld,
}

pub(crate) fn record_boundary(data: &[u8], position: Boundary) -> Result<Option<usize>, ()> {
    if data.first() != Some(&22) {
        return Ok(None);
    }
    if data.len() < 6 {
        return Err(());
    }
    if !crate::auto::hello(data, 1) || data[2] == 0 {
        return Ok(None);
    }
    let end = 5 + usize::from(u16::from_be_bytes([data[3], data[4]]));
    if data.len() < end {
        return Err(());
    }
    let size = u32::from_be_bytes([0, data[6], data[7], data[8]]) as usize;
    if size + 9 != end {
        return Ok(None);
    }
    Ok(parse_fields(&data[..end], false).and_then(|fields| {
        let name = fields.name;
        let delta = match position {
            // parse_fields validated the extension header and the single HostName entry.
            Boundary::SniStart | Boundary::BodySni => return Some(name.start),
            Boundary::SniLength | Boundary::BodySniLength => return name.start.checked_sub(2).filter(|&at| at > 5),
            Boundary::SniType | Boundary::BodySniType => return name.start.checked_sub(3).filter(|&at| at > 5),
            Boundary::SniList | Boundary::BodySniList => return name.start.checked_sub(5).filter(|&at| at > 5),
            Boundary::ExtensionLength | Boundary::BodyExtensionLength => return name.start.checked_sub(7).filter(|&at| at > 5),
            Boundary::ExtensionStart | Boundary::BodyExtensionStart => return name.start.checked_sub(9).filter(|&at| at > 5),
            Boundary::Suites | Boundary::BodySuites => return Some(fields.suites),
            Boundary::Extensions | Boundary::BodyExtensions => return Some(fields.extensions),
            Boundary::SessionId => return Some(5 + 4 + 2 + 32),
            Boundary::Compression | Boundary::BodyCompression => return Some(fields.compression),
            Boundary::HelloBody => return Some(5 + 4),
            Boundary::Random => return Some(5 + 4 + 2),
            Boundary::Offset(n) => n,
            Boundary::FromEnd(n) => name.len().checked_sub(n)?,
            Boundary::MidFirstLabel | Boundary::FirstTail => {
                let len = data[name.clone()].iter().position(|b| *b == b'.')?;
                if len < 2 { return None; }
                if position == Boundary::FirstTail { len - 1 } else { len / 2 }
            }
            Boundary::SldHead | Boundary::SldTail => {
                let label = penultimate(&data[name.clone()])?;
                if label.len() < 2 { return None; }
                if position == Boundary::SldHead { label.start + 1 } else { label.end - 1 }
            }
            Boundary::MidLastLabel | Boundary::LastHead => {
                let start = data[name.clone()].iter().rposition(|b| *b == b'.')? + 1;
                let len = name.len() - start;
                if len < 2 { return None; }
                start + if position == Boundary::LastHead { 1 } else { len / 2 }
            }
            Boundary::FirstDot | Boundary::FirstLabel => {
                let dot = data[name.clone()].iter().position(|b| *b == b'.')?;
                dot + usize::from(position == Boundary::FirstLabel)
            }
            Boundary::LastDot | Boundary::LastLabel => {
                let dot = data[name.clone()].iter().rposition(|b| *b == b'.')?;
                dot + usize::from(position == Boundary::LastLabel)
            }
            Boundary::MidSni | Boundary::BodyMidSni => name.len() / 2,
            Boundary::MidSld => mid_sld(&data[name.clone()])?,
        };
        (delta > 0 && delta < name.len()).then(|| name.start + delta)
    }))
}

pub(crate) const MAX_WIRE: usize = 16384 + 16 * 5;

#[derive(Debug, PartialEq)]
pub(crate) enum Scan {
    More,
    Skip,
    Name { start: usize, mid: usize, mid_sld: Option<usize> },
}

// Literal penultimate DNS label, independent of public suffix databases.
pub(crate) fn penultimate(host: &[u8]) -> Option<Range<usize>> {
    let last = host.iter().rposition(|&b| b == b'.')?;
    let start = host[..last].iter().rposition(|&b| b == b'.').map_or(0, |i| i + 1);
    Some(start..last)
}

fn mid_sld(host: &[u8]) -> Option<usize> {
    let label = penultimate(host)?;
    (label.len() >= 2).then_some(label.start + label.len() / 2)
}

// Translate positions in the concatenated handshake to original TCP offsets.
// Do not merge records on the common path. Record headers are never rewritten.
pub(crate) fn scan(data: &[u8]) -> Scan {
    if data.first() != Some(&22) {
        return Scan::Skip;
    }
    let mut offset = 0;
    let mut merged = Vec::new();
    let mut segments = [(0usize, 0usize); 16];
    let mut payload = 0;
    for i in 0..segments.len() {
        let rest = &data[offset..];
        if rest.len() < 5 {
            return Scan::More;
        }
        if rest[0] != 22 || rest[1] != 3 || rest[2] > 3 {
            return Scan::Skip;
        }
        let size = u16::from_be_bytes([rest[3], rest[4]]) as usize;
        if size == 0 || size > 16384 {
            return Scan::Skip;
        }
        let end = rest.len().min(5 + size);
        let chunk = &rest[5..end];
        if i == 0 && chunk.first().is_some_and(|b| *b != 1) {
            return Scan::Skip;
        }
        segments[i] = (payload, offset + 5);
        payload += chunk.len();
        if payload > 16384 {
            return Scan::Skip;
        }
        let candidate = if i == 0 {
            rest
        } else {
            if merged.is_empty() {
                merged.extend_from_slice(&data[..offset]);
            }
            merged.extend_from_slice(chunk);
            let declared = (payload + size - chunk.len()).min(16384) as u16;
            merged[3..5].copy_from_slice(&declared.to_be_bytes());
            merged.as_slice()
        };
        if let Some(name) = sni(candidate) {
            if name.len() < 2 {
                return Scan::Skip;
            }
            let wire = |pos: usize| {
                let logical = pos - 5;
                let (base, raw) = segments[..=i]
                    .iter()
                    .rev()
                    .find(|(b, _)| *b <= logical)
                    .unwrap();
                raw + (logical - base)
            };
            return Scan::Name {
                start: wire(name.start),
                mid: wire(name.start + name.len() / 2),
                mid_sld: mid_sld(&candidate[name.clone()]).map(|n| wire(name.start + n)),
            };
        }
        if payload >= 4 {
            let required =
                4 + u32::from_be_bytes([0, candidate[6], candidate[7], candidate[8]]) as usize;
            if required > 16384 || payload >= required {
                return Scan::Skip;
            }
        }
        if chunk.len() < size {
            return Scan::More;
        }
        offset += end;
    }
    Scan::Skip
}

#[cfg(test)]
pub(crate) fn fixture() -> Vec<u8> {
    let mut data = vec![22, 3, 1, 0, 0, 1, 0, 0, 0, 3, 3];
    data.extend([0; 32]);
    data.extend([
        0, 0, 2, 0x13, 1, 1, 0, 0, 26, 0, 10, 0, 2, 0, 0, 0, 0, 0, 16, 0, 14, 0, 0, 11,
    ]);
    data.extend(b"example.org");
    data[4] = (data.len() - 5) as u8;
    data[8] = (data.len() - 9) as u8;
    data
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn all_record_boundaries_map_to_original_bytes() {
        let raw = fixture();
        for boundary in 6..raw.len() {
            let mut wire = raw[..boundary].to_vec();
            wire[4] = (boundary - 5) as u8;
            wire.extend([22, 3, 3, 0, (raw.len() - boundary) as u8]);
            wire.extend(&raw[boundary..]);
            let mapped = |n| if n >= boundary { n + 5 } else { n };
            assert_eq!(
                scan(&wire),
                Scan::Name {
                    start: mapped(67),
                    mid: mapped(72),
                    mid_sld: Some(mapped(70)),
                },
                "boundary {boundary}"
            );
        }
    }

    #[test]
    fn penultimate_label_boundaries() {
        assert_eq!(mid_sld(b"www.example.org"), Some(7));
        assert_eq!(mid_sld(b"example.co.uk"), Some(9));
        assert_eq!(mid_sld(b"x.org"), None);
        assert_eq!(mid_sld(b"localhost"), None);
    }

    #[test]
    fn bounded_record_count() {
        let mut bytes = Vec::new();
        for b in &fixture()[5..21] {
            bytes.extend([22, 3, 3, 0, 1, *b]);
        }
        assert_eq!(scan(&bytes), Scan::Skip);
    }
    #[test]
    fn large_trailing_extension_can_span_tcp_segments() {
        let mut data = fixture();
        let name = sni(&data).unwrap();
        data.extend([0, 21, 5, 120]);
        data.resize(data.len() + 1400, 0);
        let len = data.len();
        for (i, n) in [(3, len - 5), (7, len - 9), (50, len - 52)] {
            data[i..i + 2].copy_from_slice(&(n as u16).to_be_bytes());
        }
        assert_eq!(sni(&data[..name.end - 1]), None);
        for n in name.end..=len {
            assert_eq!(sni(&data[..n]), Some(name.clone()));
        }
        data[80] = 255;
        assert_eq!(sni(&data[..1400]), None);
    }
    #[test]
    fn bounded_and_truncated() {
        let mut data = fixture();
        assert_eq!(&data[sni(&data).unwrap()], b"example.org");
        for n in 0..data.len() {
            assert_eq!(sni(&data[..n]), None);
        }
        for i in [3, 6, 43, 44, 48, 50, 54, 60, 62, 64, 65] {
            let mut bad = data.clone();
            bad[i] = 255;
            assert_eq!(sni(&bad), None, "byte {i}");
        }
        data.extend(b"next record");
        assert_eq!(&data[sni(&data).unwrap()], b"example.org");
    }
    #[test]
    fn absent_duplicate_and_invalid() {
        let mut data = fixture();
        data[59] = 35;
        assert!(sni(&data).is_none());
        let mut data = fixture();
        data[67] = b'-';
        assert!(sni(&data).is_none());
        let mut data = fixture();
        data.extend_from_within(58..);
        for i in [4, 8, 51] {
            data[i] += 20;
        }
        assert!(sni(&data).is_none());
    }
    #[test]
    #[ignore = "release-only local microbenchmark"]
    fn bench_sni() {
        let data = fixture();
        let start = std::time::Instant::now();
        for _ in 0..1_000_000 {
            std::hint::black_box(sni(std::hint::black_box(&data)).unwrap());
        }
        eprintln!(
            "{} ns per lookup (1M synthetic ClientHellos)",
            start.elapsed().as_nanos() / 1_000_000
        );
    }
}
