//! Absolute byte boundaries in the outgoing stream, independent of read chunk sizes.
use std::io::{self, Read, Write};
use std::str::FromStr;

#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Split(Vec<usize>, Option<Marker>);

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Marker {
    Tls,
    Sni,
    MidSni,
}

impl Marker {
    fn offset(self, bytes: &[u8]) -> Option<usize> {
        match self {
            Self::Tls => crate::auto::hello(bytes, 1).then_some(5),
            Self::Sni => Some(crate::tls::sni(bytes)?.start),
            Self::MidSni => {
                let name = crate::tls::sni(bytes)?;
                (name.len() > 1).then_some(name.start + name.len() / 2)
            }
        }
    }
}

impl FromStr for Split {
    type Err = &'static str;

    fn from_str(raw: &str) -> Result<Self, Self::Err> {
        if raw == "direct" {
            return Ok(Self::default());
        }
        let marker = match raw {
            "split:tls" => Some(Marker::Tls),
            "split:sni" => Some(Marker::Sni),
            "split:mid-sni" => Some(Marker::MidSni),
            _ => None,
        };
        if marker.is_some() {
            return Ok(Self(Vec::new(), marker));
        }
        let mut points = Vec::new();
        for token in raw
            .strip_prefix("split:")
            .ok_or("expected split:N[,N] or direct")?
            .split(',')
        {
            if points.len() == 16 || !token.bytes().all(|c| c.is_ascii_digit()) {
                return Err("invalid offset list");
            }
            let n = token.parse().map_err(|_| "invalid integer")?;
            if !(1..=16384).contains(&n) {
                return Err("offset outside 1..16384");
            }
            points.push(n);
        }
        points.sort_unstable();
        points.dedup();
        Ok(Self(points, None))
    }
}

impl Split {
    pub fn enabled(&self) -> bool {
        !self.0.is_empty() || self.1.is_some()
    }

    pub fn forward(&self, src: &mut impl Read, dst: &mut impl Write) -> io::Result<u64> {
        self.forward_tracked(src, dst, &mut false)
    }

    pub(crate) fn forward_tracked(
        &self,
        src: &mut impl Read,
        dst: &mut impl Write,
        applied: &mut bool,
    ) -> io::Result<u64> {
        if let Some(marker) = self.1 {
            // Do not wait for missing bytes from an incomplete or non-TLS peer.
            let mut first = [0u8; 16389];
            let n = loop {
                match src.read(&mut first) {
                    Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
                    other => break other?,
                }
            };
            if n == 0 {
                return Ok(0);
            }
            let data = &first[..n];
            if let Some(at) = marker.offset(data) {
                dst.write_all(&data[..at])?;
                dst.flush()?;
                dst.write_all(&data[at..])?;
                *applied = true;
            } else {
                dst.write_all(data)?;
            }
            return Ok(n as u64 + io::copy(src, dst)?);
        }
        let mut offset = 0;
        let mut buf = [0; 8192];
        for &end in &self.0 {
            while offset < end {
                let size = (end - offset).min(buf.len());
                let n = match src.read(&mut buf[..size]) {
                    Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
                    other => other?,
                };
                if n == 0 {
                    return Ok(offset as u64);
                }
                dst.write_all(&buf[..n])?;
                offset += n;
            }
            dst.flush()?;
        }
        Ok(offset as u64 + io::copy(src, dst)?)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[derive(Default)]
    struct Sink(Vec<u8>, Vec<usize>);
    impl Write for Sink {
        fn write(&mut self, data: &[u8]) -> io::Result<usize> {
            self.0.extend(data);
            self.1.push(self.0.len());
            Ok(data.len())
        }
        fn flush(&mut self) -> io::Result<()> {
            Ok(())
        }
    }
    #[test]
    fn dynamic_writes_and_passthrough() {
        let hello = crate::tls::fixture();
        for (plan, pos) in [("split:tls", 5), ("split:sni", 67), ("split:mid-sni", 72)] {
            let s: Split = plan.parse().unwrap();
            assert_eq!(s.to_string(), plan);
            let mut dst = Sink::default();
            s.forward(&mut hello.as_slice(), &mut dst).unwrap();
            assert_eq!(dst.1, [pos, hello.len()]);
            assert_eq!(dst.0, hello);
            let mut plain = Sink::default();
            s.forward(&mut &b"not TLS"[..], &mut plain).unwrap();
            assert_eq!(plain.1, [7]);
        }
    }
    #[test]
    fn incomplete_first_read_is_lossless() {
        let hello = crate::tls::fixture();
        let mut src = hello[..15].chain(&hello[15..]);
        let mut sink = Sink::default();
        let mut applied = false;
        "split:sni"
            .parse::<Split>()
            .unwrap()
            .forward_tracked(&mut src, &mut sink, &mut applied)
            .unwrap();
        assert!(!applied);
        assert_eq!(sink.0, hello);
    }
    #[test]
    fn boundaries() {
        let mut sink = Sink::default();
        let split: Split = "split:7,3,3".parse().unwrap();
        split.forward(&mut &b"0123456789"[..], &mut sink).unwrap();
        assert_eq!(sink.1, [3, 7, 10]);
        assert_eq!(sink.0, b"0123456789");
    }
    #[test]
    fn all_lengths() {
        for n in [0, 1, 2, 7, 8191, 8192, 16384, 16385, 262144] {
            let input: Vec<u8> = (0..n).map(|i| i as u8).collect();
            let mut out = Vec::new();
            let s: Split = "split:1,7,16384".parse().unwrap();
            assert_eq!(
                s.forward(&mut input.as_slice(), &mut out).unwrap(),
                n as u64
            );
            assert_eq!(out, input);
        }
    }
    #[test]
    fn reject() {
        for v in [
            "split:",
            "split:0",
            "split:1,",
            "split:16385",
            "split:host",
            "fake",
            "split:1;exit",
        ] {
            assert!(v.parse::<Split>().is_err());
        }
    }
}

impl std::fmt::Display for Split {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        if let Some(marker) = self.1 {
            return f.write_str(match marker {
                Marker::Tls => "split:tls",
                Marker::Sni => "split:sni",
                Marker::MidSni => "split:mid-sni",
            });
        }
        if self.0.is_empty() {
            return f.write_str("direct");
        }
        f.write_str("split:")?;
        for (index, point) in self.0.iter().enumerate() {
            if index != 0 {
                f.write_str(",")?;
            }
            write!(f, "{point}")?;
        }
        Ok(())
    }
}

#[cfg(test)]
mod resilience {
    use super::*;
    struct Short(Vec<u8>);
    impl Write for Short {
        fn write(&mut self, data: &[u8]) -> io::Result<usize> {
            let count = data.len().min(3);
            self.0.extend_from_slice(&data[..count]);
            Ok(count)
        }
        fn flush(&mut self) -> io::Result<()> {
            Ok(())
        }
    }
    #[test]
    fn short_writes() {
        let data = [42; 4097];
        let mut out = Short(vec![]);
        let split: Split = "split:7,99,1024".parse().unwrap();
        assert_eq!(split.forward(&mut &data[..], &mut out).unwrap(), 4097);
        assert_eq!(out.0, data);
    }
    #[test]
    fn zero_write_is_error() {
        let mut dest = [0; 1];
        let split: Split = "split:3".parse().unwrap();
        assert_eq!(
            split
                .forward(&mut &b"test"[..], &mut &mut dest[..])
                .unwrap_err()
                .kind(),
            io::ErrorKind::WriteZero
        );
    }
    #[test]
    fn canonical() {
        assert_eq!(
            "split:07,1,7".parse::<Split>().unwrap().to_string(),
            "split:1,7"
        );
        assert!("split:1,2,3,4,5,6,7,8,9,10,11,12,13,14,15,16,17"
            .parse::<Split>()
            .is_err());
    }
}
