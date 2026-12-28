//! Transform only an unfragmented IPv4 TCP segment starting a TLS ClientHello.
//! The caller recalculates both checksums before injection.
pub fn segment(raw: &[u8]) -> Option<[Vec<u8>; 2]> {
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
    if data.len() < 6
        || data[..2] != [22, 3]
        || data[2] > 3
        || data[5] != 1
        || u16::from_be_bytes([data[3], data[4]]) < 4
    {
        return None;
    }
    let mut first = raw[..start + 1].to_vec();
    let mut rest = raw[..start].to_vec();
    rest.extend_from_slice(&data[1..]);
    first[33] &= !8;
    let seq = u32::from_be_bytes(raw[24..28].try_into().ok()?);
    rest[24..28].copy_from_slice(&seq.wrapping_add(1).to_be_bytes());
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
