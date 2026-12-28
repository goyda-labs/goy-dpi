//! Absolute byte boundaries in the outgoing stream, independent of read chunk sizes.
use std::io::{self, Read, Write};
use std::str::FromStr;

#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Split(Vec<usize>);

impl FromStr for Split {
    type Err = &'static str;

    fn from_str(raw: &str) -> Result<Self, Self::Err> {
        if raw == "direct" { return Ok(Self::default()); }
        let mut points = Vec::new();
        for token in raw.strip_prefix("split:").ok_or("expected split:N[,N] or direct")?.split(',') {
            if points.len() == 16 || !token.bytes().all(|c| c.is_ascii_digit()) {
                return Err("invalid offset list");
            }
            let n = token.parse().map_err(|_| "invalid integer")?;
            if !(1..=16384).contains(&n) { return Err("offset outside 1..16384"); }
            points.push(n);
        }
        points.sort_unstable();
        points.dedup();
        Ok(Self(points))
    }
}

impl Split {
    pub fn enabled(&self) -> bool { !self.0.is_empty() }

    pub fn forward(&self, src: &mut impl Read, dst: &mut impl Write) -> io::Result<u64> {
        let mut offset = 0;
        let mut buf = [0; 8192];
        for &end in &self.0 {
            while offset < end {
                let size = (end - offset).min(buf.len());
                let n = match src.read(&mut buf[..size]) {
                    Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
                    other => other?,
                };
                if n == 0 { return Ok(offset as u64); }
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
        fn flush(&mut self) -> io::Result<()> { Ok(()) }
    }
    #[test]
    fn boundaries() {
        let mut sink = Sink::default();
        let split: Split = "split:7,3,3".parse().unwrap();
        split.forward(&mut &b"0123456789"[..], &mut sink).unwrap();
        assert_eq!(sink.1, [3,7,10]);
        assert_eq!(sink.0, b"0123456789");
    }
    #[test]
    fn all_lengths() {
        for n in [0,1,2,7,8191,8192,16384,16385,262144] {
            let input: Vec<u8> = (0..n).map(|i| i as u8).collect();
            let mut out = Vec::new();
            let s: Split = "split:1,7,16384".parse().unwrap();
            assert_eq!(s.forward(&mut input.as_slice(), &mut out).unwrap(), n as u64);
            assert_eq!(out,input);
        }
    }
    #[test]
    fn reject() {
        for v in ["split:", "split:0","split:1,","split:16385","split:host","fake","split:1;exit"] {
            assert!(v.parse::<Split>().is_err());
        }
    }
}

impl std::fmt::Display for Split {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        if self.0.is_empty() { return f.write_str("direct"); }
        f.write_str("split:")?;
        for (index, point) in self.0.iter().enumerate() {
            if index != 0 { f.write_str(",")?; }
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
        fn flush(&mut self) -> io::Result<()> { Ok(()) }
    }
    #[test]
    fn short_writes() {
        let data = [42; 4097];
        let mut out = Short(vec![]);
        let split: Split = "split:7,99,1024".parse().unwrap();
        assert_eq!(split.forward(&mut &data[..], &mut out).unwrap(),4097);
        assert_eq!(out.0, data);
    }
    #[test]
    fn zero_write_is_error() {
        let mut dest = [0; 1];
        let split: Split = "split:3".parse().unwrap();
        assert_eq!(split.forward(&mut &b"test"[..], &mut &mut dest[..]).unwrap_err().kind(),
                   io::ErrorKind::WriteZero);
    }
    #[test]
    fn canonical() {
        assert_eq!("split:07,1,7".parse::<Split>().unwrap().to_string(), "split:1,7");
        assert!("split:1,2,3,4,5,6,7,8,9,10,11,12,13,14,15,16,17".parse::<Split>().is_err());
    }
}
