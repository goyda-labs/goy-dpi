//! Transform only an unfragmented IPv4 TCP segment starting a TLS ClientHello.
//! The caller recalculates both checksums before injection.

#[derive(Debug, PartialEq)]
pub enum Outcome {
    Unchanged,
    Reordered,
    Recovered,
    Failed,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Position {
    FirstByte,
    MidSni,
}

pub fn deliver<A: Copy>(
    raw: &[u8],
    address: A,
    prepare: impl Fn(&mut [u8], &mut A) -> bool,
    send: impl Fn(&[u8], &A) -> bool,
) -> Outcome {
    deliver_at(raw, address, Position::FirstByte, prepare, send)
}

/// Prepare both segments before sending either. If only the tail was sent,
/// retry the missing head once. Never send an overlapping full packet after
/// a successful tail injection. TCP can retransmit a missing head itself.
pub fn deliver_at<A: Copy>(
    raw: &[u8],
    address: A,
    position: Position,
    prepare: impl Fn(&mut [u8], &mut A) -> bool,
    send: impl Fn(&[u8], &A) -> bool,
) -> Outcome {
    let Some([mut first, mut rest]) = segment_at(raw, position) else {
        return if send(raw, &address) {
            Outcome::Unchanged
        } else {
            Outcome::Failed
        };
    };
    let (mut a, mut b) = (address, address);
    if !prepare(&mut first, &mut a) || !prepare(&mut rest, &mut b) || !send(&rest, &b) {
        return if send(raw, &address) {
            Outcome::Recovered
        } else {
            Outcome::Failed
        };
    }
    if send(&first, &a) || send(&first, &a) {
        Outcome::Reordered
    } else {
        Outcome::Failed
    }
}

pub fn segment(raw: &[u8]) -> Option<[Vec<u8>; 2]> {
    segment_at(raw, Position::FirstByte)
}

pub fn segment_at(raw: &[u8], position: Position) -> Option<[Vec<u8>; 2]> {
    if raw.len() < 46
        || raw[0] != 0x45
        || raw[9] != 6
        || u16::from_be_bytes([raw[2], raw[3]]) as usize != raw.len()
        || u16::from_be_bytes([raw[6], raw[7]]) & 0xbfff != 0
        || raw[33] & !0x18 != 0
        || raw[33] & 0x10 == 0
    {
        return None;
    }
    let start = 20 + usize::from(raw[32] >> 4) * 4;
    if start < 40 {
        return None;
    }
    let data = raw.get(start..)?;
    let cut = match position {
        Position::FirstByte if crate::auto::hello(data, 1) => 1,
        Position::FirstByte => return None,
        Position::MidSni => match crate::tls::scan(data) {
            crate::tls::Scan::Name { mid, .. } => mid,
            _ => return None,
        },
    };
    let mut first = raw[..start + cut].to_vec();
    let mut rest = raw[..start].to_vec();
    rest.extend_from_slice(&data[cut..]);
    first[33] &= !8;
    let seq = u32::from_be_bytes(raw[24..28].try_into().ok()?);
    rest[24..28].copy_from_slice(&seq.wrapping_add(cut as u32).to_be_bytes());
    let id = u16::from_be_bytes([raw[4], raw[5]]);
    rest[4..6].copy_from_slice(&id.wrapping_add(1).to_be_bytes());
    for part in [&mut first, &mut rest] {
        let size = part.len() as u16;
        part[2..4].copy_from_slice(&size.to_be_bytes());
        part[10..12].fill(0);
        part[36..38].fill(0);
    }
    Some([first, rest])
}

#[cfg(test)]
mod tests {
    use super::*;
    fn hello() -> Vec<u8> {
        let mut p = vec![0; 52];
        p[0] = 0x45;
        p[9] = 6;
        p[24..28].fill(255);
        p[32] = 0x80;
        p[33] = 0x18;
        p.extend([22, 3, 1, 0, 9, 1, 0, 0, 5, 1, 2, 3, 4, 5]);
        p[3] = p.len() as u8;
        p
    }
    #[test]
    fn packet_sni_preserves_options_bytes_and_sequence() {
        let mut p = hello();
        assert!(segment_at(&p, Position::MidSni).is_none());
        p.truncate(52);
        let tls = crate::tls::fixture();
        p.extend(&tls);
        p[3] = p.len() as u8;
        let [head, tail] = segment_at(&p, Position::MidSni).unwrap();
        assert!(head.ends_with(b"examp"));
        assert!(tail[52..].starts_with(b"le.org"));
        assert_eq!(&tail[24..28], &71u32.to_be_bytes());
        assert_eq!([&head[52..], &tail[52..]].concat(), tls);
        assert_eq!(&tail[40..52], &p[40..52]);
    }

    #[test]
    fn sni_across_records_uses_wire_offsets() {
        let tls = crate::tls::fixture();
        for split in 6..tls.len() {
            let mut p = hello();
            p.truncate(52);
            for part in [&tls[5..split], &tls[split..]] {
                p.extend([22, 3, 1, 0, part.len() as u8]);
                p.extend(part);
            }
            p[3] = p.len() as u8;
            let [head, tail] = segment_at(&p, Position::MidSni).unwrap();
            let cut = 72 + if split <= 72 { 5 } else { 0 };
            assert_eq!(head.len(), 52 + cut);
            assert_eq!([&head[52..], &tail[52..]].concat(), p[52..]);
            assert_eq!(&tail[24..28], &((cut - 1) as u32).to_be_bytes());
        }
    }

    #[test]
    fn varied_tcp_headers_and_payload_lengths() {
        for words in 5u8..=15 {
            let start = 20 + usize::from(words) * 4;
            for len in [6, 7, 128, 1460, 16389] {
                let mut p = hello();
                p.truncate(40);
                p.resize(start, 1);
                p[32] = words << 4;
                p.extend([22, 3, 3, 0x40, 0, 1]);
                p.resize(start + len, 0x5a);
                let size = p.len() as u16;
                p[2..4].copy_from_slice(&size.to_be_bytes());
                let [head, tail] = segment(&p).unwrap();
                for part in [&head, &tail] {
                    assert_eq!(&part[40..start], &p[40..start]);
                    assert_eq!(u16::from_be_bytes([part[2], part[3]]) as usize, part.len());
                }
                assert_eq!([&head[start..], &tail[start..]].concat(), p[start..]);
            }
        }
    }

    #[test]
    fn oversized_tls_record_passes_through_once() {
        let mut p = hello();
        p[55..57].copy_from_slice(&16385u16.to_be_bytes());
        let count = std::cell::Cell::new(0);
        let outcome = deliver(
            &p,
            (),
            |_, _| panic!("unexpected rewrite"),
            |bytes, _| {
                count.set(count.get() + 1);
                bytes == p
            },
        );
        assert_eq!(outcome, Outcome::Unchanged);
        assert_eq!(count.get(), 1);
    }

    #[test]
    fn send_failures_do_not_duplicate_the_tail() {
        use std::cell::RefCell;
        let p = hello();
        for (fail, expected, sizes) in [
            (vec![], Outcome::Reordered, vec![65, 53]),
            (vec![0], Outcome::Recovered, vec![65, 66]),
            (vec![1], Outcome::Reordered, vec![65, 53, 53]),
            (vec![1, 2], Outcome::Failed, vec![65, 53, 53]),
            (vec![0, 1], Outcome::Failed, vec![65, 66]),
        ] {
            let sent = RefCell::new(Vec::new());
            let actual = deliver(
                &p,
                0,
                |_, _| true,
                |bytes, _| {
                    let mut log = sent.borrow_mut();
                    let ok = !fail.contains(&log.len());
                    log.push(bytes.len());
                    ok
                },
            );
            assert_eq!(actual, expected);
            assert_eq!(sent.into_inner(), sizes);
        }
    }

    #[test]
    fn checksum_failure_preserves_original_address_and_payload() {
        let p = hello();
        let outcome = deliver(
            &p,
            0,
            |bytes, addr| {
                *addr = 1;
                bytes.len() == 53
            },
            |bytes, addr| {
                assert_eq!(*addr, 0);
                assert_eq!(bytes, p);
                true
            },
        );
        assert_eq!(outcome, Outcome::Recovered);
    }

    #[test]
    fn reassembly_with_options_and_sequence_wrap() {
        let p = hello();
        let [a, b] = segment(&p).unwrap();
        assert_eq!([&a[52..], &b[52..]].concat(), p[52..]);
        assert_eq!(&b[24..28], &[0; 4]);
        assert_eq!((a[33], b[33]), (0x10, 0x18));
        for part in [a, b] {
            assert_eq!(part.len(), part[3] as usize);
        }
    }
    #[test]
    fn pass_through_non_hello() {
        let p = hello();
        for n in 0..p.len() {
            assert!(segment(&p[..n]).is_none());
        }
        for (i, v) in [
            (0, 0x60),
            (6, 32),
            (7, 1),
            (9, 17),
            (32, 0xf0),
            (33, 0x12),
            (52, 23),
            (57, 2),
        ] {
            let mut other = p.clone();
            other[i] = v;
            assert!(segment(&other).is_none());
        }
    }
}
