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
    let suites = vector(&mut body)?;
    if suites.is_empty() || suites.len() % 2 != 0 {
        return None;
    }
    let methods = take(&mut body, 1)?[0] as usize;
    if methods == 0 {
        return None;
    }
    take(&mut body, methods)?;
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
        found = Some(offset..offset + name.len());
    }
    found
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
