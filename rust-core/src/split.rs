//! Absolute byte boundaries in the outgoing stream, independent of read chunk sizes.
use std::io::{self, Read, Write};
use std::str::FromStr;
use crate::tls::Boundary;

#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Split(Vec<usize>, Option<Marker>);

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Marker {
    Tls,
    Sni,
    MidSni,
    StartMidSni,
    Http(crate::http::Plan),
    MidSld,
    Record(Boundary),
}

impl Marker {
    fn offset(self, bytes: &[u8]) -> Result<(Option<usize>, bool), ()> {
        use crate::tls::{scan, Scan};
        if let Self::Http(plan) = self {
            return plan.position(bytes).map(|pos| (pos, false));
        }
        if let Self::Record(delta) = self {
            return crate::tls::record_boundary(bytes, delta).map(|at| (at, false));
        }
        if self == Self::Tls {
            return if bytes.len() < 6 && bytes.first() == Some(&22) {
                Err(())
            } else {
                Ok((crate::auto::hello(bytes, 1).then_some(5), false))
            };
        }
        match scan(bytes) {
            Scan::Name { start, mid, mid_sld } => Ok(match self {
                Self::Sni => (Some(start), false),
                Self::StartMidSni => (Some(mid).filter(|&m| m > start), false),
                Self::MidSni => (Some(mid), mid_sld.is_some_and(|at| at != mid)),
                Self::MidSld => (mid_sld, false),
                Self::Tls | Self::Http(_) | Self::Record(_) => unreachable!(),
            }),
            Scan::More => Err(()),
            Scan::Skip => Ok((None, false)),
        }
    }
}

// A DNS name is at most 253 bytes. Both sides must be nonempty.
pub(crate) fn record_offset(position: &str) -> Option<usize> {
    distance(position.strip_suffix("+s")?)
}

fn distance(n: &str) -> Option<usize> {
    if n.starts_with('0') || n.len() > 3 || !n.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    n.parse().ok().filter(|value| (1..=252).contains(value))
}

impl FromStr for Split {
    type Err = &'static str;

    fn from_str(raw: &str) -> Result<Self, Self::Err> {
        if raw == "direct" {
            return Ok(Self::default());
        }
        let marker = match raw {
            pos if pos.starts_with("tlsrec:end-") || (pos.starts_with("tlsrec:") && pos.ends_with("+s")) => {
                let tail = pos.starts_with("tlsrec:end-");
                let mut offsets = Vec::new();
                for token in pos[7..].split(',') {
                    let n = if tail { token.strip_prefix("end-").and_then(distance) }
                        else { record_offset(token) }.ok_or("invalid TLS record offset")?;
                    if offsets.len() == 15 || offsets.last().is_some_and(|&last| {
                        if tail { last <= n } else { last >= n }
                    }) {
                        return Err("expected up to 15 ordered SNI cuts");
                    }
                    offsets.push(n);
                }
                let last = offsets.pop().ok_or("missing TLS record offset")?;
                let boundary = if tail { Boundary::FromEnd(last) } else { Boundary::Offset(last) };
                return Ok(Self(offsets, Some(Marker::Record(boundary))));
            }
            "tlsrec:sni-start" => Some(Marker::Record(Boundary::SniStart)),
            "tlsrec:sni-length" => Some(Marker::Record(Boundary::SniLength)),
            "tlsrec:sni-type" => Some(Marker::Record(Boundary::SniType)),
            "tlsrec:sni-list" => Some(Marker::Record(Boundary::SniList)),
            "tlsrec:extension-length" => Some(Marker::Record(Boundary::ExtensionLength)),
            "tlsrec:extension-start" => Some(Marker::Record(Boundary::ExtensionStart)),
            "tlsrec:suites" => Some(Marker::Record(Boundary::Suites)),
            "tlsrec:extensions" => Some(Marker::Record(Boundary::Extensions)),
            "tlsrec:session-id" => Some(Marker::Record(Boundary::SessionId)),
            "tlsrec:compression" => Some(Marker::Record(Boundary::Compression)),
            "tlsrec:hello-body" => Some(Marker::Record(Boundary::HelloBody)),
            "tlsrec:body-sni" => Some(Marker::Record(Boundary::BodySni)),
            "tlsrec:body-mid-sni" => Some(Marker::Record(Boundary::BodyMidSni)),
            "tlsrec:body-sni-length" => Some(Marker::Record(Boundary::BodySniLength)),
            "tlsrec:body-extension-start" => Some(Marker::Record(Boundary::BodyExtensionStart)),
            "tlsrec:body-sni-list" => Some(Marker::Record(Boundary::BodySniList)),
            "tlsrec:body-extension-length" => Some(Marker::Record(Boundary::BodyExtensionLength)),
            "tlsrec:body-sni-type" => Some(Marker::Record(Boundary::BodySniType)),
            "tlsrec:body-extensions" => Some(Marker::Record(Boundary::BodyExtensions)),
            "tlsrec:body-suites" => Some(Marker::Record(Boundary::BodySuites)),
            "tlsrec:body-compression" => Some(Marker::Record(Boundary::BodyCompression)),
            "tlsrec:random" => Some(Marker::Record(Boundary::Random)),
            "tlsrec:first-dot" => Some(Marker::Record(Boundary::FirstDot)),
            "tlsrec:last-dot" => Some(Marker::Record(Boundary::LastDot)),
            "tlsrec:mid-first-label" => Some(Marker::Record(Boundary::MidFirstLabel)),
            "tlsrec:sld-head" => Some(Marker::Record(Boundary::SldHead)),
            "tlsrec:first-tail" => Some(Marker::Record(Boundary::FirstTail)),
            "tlsrec:last-head" => Some(Marker::Record(Boundary::LastHead)),
            "tlsrec:sld-tail" => Some(Marker::Record(Boundary::SldTail)),
            "tlsrec:mid-last-label" => Some(Marker::Record(Boundary::MidLastLabel)),
            "tlsrec:first-label" => Some(Marker::Record(Boundary::FirstLabel)),
            "tlsrec:last-label" => Some(Marker::Record(Boundary::LastLabel)),
            "tlsrec:mid-sni" => Some(Marker::Record(Boundary::MidSni)),
            "tlsrec:mid-sld" => Some(Marker::Record(Boundary::MidSld)),
            "http:lower-host" => return Ok(Self::http(crate::http::Plan::LowerHost)),
            "http:split-host" => return Ok(Self::http(crate::http::Plan::SplitHost)),
            "http:host-order" => return Ok(Self::http(crate::http::Plan::HostOrder)),
            "http:pace-head" => return Ok(Self::http(crate::http::Plan::PaceHead)),
            "http:explicit-accept" => return Ok(Self::http(crate::http::Plan::ExplicitAccept)),
            "http:escape-path" => return Ok(Self::http(crate::http::Plan::EscapePath)),
            "http:absolute-target" => return Ok(Self::http(crate::http::Plan::AbsoluteTarget)),
            "http:target-escape-case" => return Ok(Self::http(crate::http::Plan::TargetEscapeCase)),
            "http:host-space" => return Ok(Self::http(crate::http::Plan::HostSpace)),
            "http:split-method" => return Ok(Self::http(crate::http::Plan::SplitMethod)),
            "split:tls" => Some(Marker::Tls),
            "split:sni,mid-sni" => Some(Marker::StartMidSni),
            "split:sni" => Some(Marker::Sni),
            "split:mid-sld" => Some(Marker::MidSld),
            "split:mid-sni" => Some(Marker::MidSni),
            _ => None,
        };
        if marker.is_some() {
            return Ok(Self(Vec::new(), marker));
        }
        let list = raw.strip_prefix("split:").ok_or("expected split:N[,N] or direct")?;
        let (numbers, dynamic) = match list.rsplit_once(',') {
            Some((head, "sni")) => (head, Some(Marker::Sni)),
            Some((head, "mid-sni")) => (head, Some(Marker::MidSni)),
            Some((head, "mid-sld")) => (head, Some(Marker::MidSld)),
            _ => (list, None),
        };
        let mut points = Vec::new();
        for token in numbers.split(',') {
            if points.len() == 16 || !token.bytes().all(|c| c.is_ascii_digit()) {
                return Err("invalid offset list");
            }
            let n = token.parse().map_err(|_| "invalid integer")?;
            if !(1..=16384).contains(&n) {
                return Err("offset outside 1..16384");
            }
            if dynamic.is_some() && (points.len() == 15 || token.starts_with('0')
                || points.last().is_some_and(|&last| last >= n)) {
                return Err("dynamic cuts require up to 15 increasing offsets");
            }
            points.push(n);
        }
        points.sort_unstable();
        points.dedup();
        Ok(Self(points, dynamic))
    }
}

fn copy_stream(src: &mut impl Read, dst: &mut impl Write) -> io::Result<u64> {
    let mut buffer = [0; 65536];
    let mut count = 0;
    loop {
        let n = match src.read(&mut buffer) {
            Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
            other => other?,
        };
        if n == 0 {
            return Ok(count);
        }
        dst.write_all(&buffer[..n])?;
        count += n as u64;
    }
}

impl Split {
    pub(crate) fn http(plan: crate::http::Plan) -> Self {
        Self(Vec::new(), Some(Marker::Http(plan)))
    }

    pub(crate) fn expanded_http(&self, data: &[u8], at: usize) -> Option<Vec<u8>> {
        use crate::http::Plan;
        match self.1 {
            Some(Marker::Http(Plan::AbsoluteTarget)) => Self::absolute_http(data, at),
            Some(Marker::Http(Plan::EscapePath)) => {
                let first = data.iter().position(|&b| b == b' ')? + 2;
                let octet = data[first];
                let end = data.windows(4).position(|w| w == b"\r\n\r\n")? + 4;
                if !octet.is_ascii_alphanumeric() || end + 2 > 8192 {
                    return None;
                }
                const HEX: &[u8; 16] = b"0123456789ABCDEF";
                let escape = [b'%', HEX[(octet >> 4) as usize], HEX[(octet & 15) as usize]];
                let mut wire = Vec::with_capacity(data.len() + 2);
                wire.extend_from_slice(&data[..first]);
                wire.extend_from_slice(&escape);
                wire.extend_from_slice(&data[first + 1..]);
                Some(wire)
            }
            Some(Marker::Http(Plan::ExplicitAccept)) => {
                const HEADER: &[u8] = b"Accept: */*\r\n";
                let end = data.windows(4).position(|w| w == b"\r\n\r\n")? + 2;
                if end + 2 + HEADER.len() > 8192
                    || data[..end].split(|&b| b == b'\n').skip(1)
                        .any(|line| line.get(..7).is_some_and(|key| key.eq_ignore_ascii_case(b"accept:")))
                {
                    return None;
                }
                let mut wire = Vec::with_capacity(data.len() + HEADER.len());
                wire.extend_from_slice(&data[..end]);
                wire.extend_from_slice(HEADER);
                wire.extend_from_slice(&data[end..]);
                Some(wire)
            }
            _ => None,
        }
    }

    fn absolute_http(data: &[u8], at: usize) -> Option<Vec<u8>> {
        // offset() validated the request line and the single Host header.
        let raw = &data[at + 5..];
        let end = raw.iter().position(|&b| b == b'\r')?;
        let authority = std::str::from_utf8(&raw[..end]).ok()?.trim_matches([' ', '\t']);
        let (host, port) = if let Some(ip) = authority.strip_prefix('[') {
            let (ip, suffix) = ip.split_once(']')?;
            ip.parse::<std::net::Ipv6Addr>().ok()?;
            (None, if suffix.is_empty() { None } else { Some(suffix.strip_prefix(':')?) })
        } else {
            let (host, port) = match authority.split_once(':') {
                Some((host, port)) => (host, Some(port)),
                None => (authority, None),
            };
            (Some(host), port)
        };
        if host.is_some_and(|host| crate::normalize(host).is_err())
            || port.is_some_and(|port| !port.bytes().all(|b| b.is_ascii_digit())
                || !port.parse::<u16>().is_ok_and(|port| port != 0))
        {
            return None;
        }
        let start = data.iter().position(|&b| b == b' ')? + 1;
        let end = start + data[start..].iter().position(|&b| b == b' ')?;
        let target = &data[start..end];
        if target.starts_with(b"//") || target.iter().any(|b| matches!(b, b'#' | b'\\')) {
            return None;
        }
        let mut wire = Vec::with_capacity(data.len() + 7 + authority.len());
        wire.extend_from_slice(&data[..start]);
        wire.extend_from_slice(b"http://");
        wire.extend_from_slice(authority.as_bytes());
        wire.extend_from_slice(&data[start..]);
        Some(wire)
    }

    pub(crate) fn prepare_http(&self, data: &mut [u8], at: usize) -> Option<bool> {
        use crate::http::Plan;
        match self.1 {
            Some(Marker::Http(Plan::LowerHost)) => {
                let field = &mut data[at..at + 4];
                let changed = field.iter().any(u8::is_ascii_uppercase);
                field.make_ascii_lowercase();
                Some(changed)
            }
            // position() already validated a complete head and one Host.
            Some(Marker::Http(Plan::HostOrder)) => {
                let first = data.iter().position(|&b| b == b'\n').unwrap() + 1;
                let end = at + data[at..].iter().position(|&b| b == b'\n').unwrap() + 1;
                if at == first {
                    let last = data.windows(4).position(|w| w == b"\r\n\r\n").unwrap() + 2;
                    data[first..last].rotate_left(end - at);
                    Some(end != last)
                } else {
                    data[first..end].rotate_right(end - at);
                    Some(true)
                }
            }
            Some(Marker::Http(Plan::HostSpace)) => {
                let value = &mut data[at + 5..];
                let end = value.iter().position(|&b| b == b'\r').unwrap();
                let raw = &mut value[..end];
                let leading = raw.iter().take_while(|&&b| matches!(b, b' ' | b'\t')).count();
                raw.rotate_left(leading);
                Some(leading != 0)
            }
            Some(Marker::Http(Plan::TargetEscapeCase)) => {
                let start = data.iter().position(|&b| b == b' ').unwrap() + 1;
                let end = start + data[start..].iter().position(|&b| b == b' ').unwrap();
                let mut changed = false;
                for i in start..end.saturating_sub(2) {
                    if data[i] == b'%' && data[i + 1..i + 3].iter().all(u8::is_ascii_hexdigit) {
                        let hex = &mut data[i + 1..i + 3];
                        changed |= hex.iter().any(u8::is_ascii_lowercase);
                        hex.make_ascii_uppercase();
                    }
                }
                Some(changed)
            }
            Some(Marker::Http(Plan::AbsoluteTarget | Plan::EscapePath | Plan::ExplicitAccept)) => Some(false),
            Some(Marker::Http(Plan::Direct)) => Some(true),
            _ => None,
        }
    }

    pub(crate) fn http_head_pause(&self) -> Option<std::time::Duration> {
        matches!(self.1, Some(Marker::Http(crate::http::Plan::PaceHead)))
            .then_some(crate::http::HEAD_PAUSE)
    }

    pub(crate) fn is_http(&self) -> bool {
        matches!(self.1, Some(Marker::Http(_)))
    }

    pub(crate) fn retry_positions(&self) -> bool {
        matches!(self.1, Some(Marker::Record(Boundary::Offset(1..=252) | Boundary::FromEnd(1..=252))))
    }

    pub(crate) fn retry_record(offset: usize) -> Self {
        Self(Vec::new(), Some(Marker::Record(Boundary::Offset(offset))))
    }

    // The final boundary is validated in the original single record.
    // Allocate on the first rewritten record only, never on a plain TCP split.
    pub(super) fn records(&self, data: &[u8], at: usize) -> Option<Vec<u8>> {
        if !matches!(self.1, Some(Marker::Record(_))) {
            return None;
        }
        let three = matches!(self.1, Some(Marker::Record(Boundary::BodySni | Boundary::BodyMidSni | Boundary::BodySniLength | Boundary::BodyExtensionStart | Boundary::BodySniList | Boundary::BodyExtensionLength | Boundary::BodySniType | Boundary::BodyExtensions | Boundary::BodySuites | Boundary::BodyCompression)));
        let end = 5 + usize::from(u16::from_be_bytes([data[3], data[4]]));
        // The largest offset was validated against this SNI. Smaller offsets
        // are relative to the same name, never to the growing output.
        let (base, tail) = match self.1 {
            Some(Marker::Record(Boundary::Offset(n))) => (at - n, false),
            Some(Marker::Record(Boundary::FromEnd(n))) => (at + n, true),
            _ => (0, false),
        };
        let mut out = Vec::with_capacity(data.len() + 5 * (1 + self.0.len() + usize::from(three)));
        let mut start = 5;
        let stops = three.then_some(9).into_iter()
            .chain(self.0.iter().map(|n| if tail { base - n } else { base + n }))
            .chain([at, end]);
        for stop in stops {
            out.extend_from_slice(&data[..3]);
            out.extend_from_slice(&((stop - start) as u16).to_be_bytes());
            out.extend_from_slice(&data[start..stop]);
            start = stop;
        }
        out.extend_from_slice(&data[end..]);
        Some(out)
    }

    // A dynamic plan applies atomically. Never emit a lone fixed cut
    // when the second boundary could not be resolved.
    pub(super) fn cuts(&self, at: usize, data: &[u8]) -> impl Iterator<Item = usize> + '_ {
        let start = if self.1 == Some(Marker::StartMidSni) {
            match crate::tls::scan(data) {
                crate::tls::Scan::Name { start, .. } => Some(start),
                _ => None,
            }
        } else { None };
        self.0.iter().copied().chain(start).chain([at])
    }
    pub(super) fn dynamic(&self) -> bool { self.1.is_some() }
    // Dynamic cuts have already been handled before the steady-state pump.
    pub(super) fn points(&self) -> &[usize] {
        if self.dynamic() { &[] } else { &self.0 }
    }
    pub(super) fn offset(&self, bytes: &[u8]) -> Result<(Option<usize>, bool), ()> {
        let (at, distinct) = self.1.map_or(Ok((None, false)), |m| m.offset(bytes))?;
        if let (Some(Marker::Record(Boundary::FromEnd(_))), Some(&first)) = (self.1, self.0.first()) {
            if Marker::Record(Boundary::FromEnd(first)).offset(bytes)?.0.is_none() {
                return Ok((None, false));
            }
        } else if matches!((self.0.last(), at), (Some(&last), Some(end)) if last >= end) {
            return Ok((None, false));
        }
        Ok((at, distinct))
    }

    pub fn enabled(&self) -> bool {
        !self.0.is_empty() || self.1.is_some()
    }

    pub fn forward(&self, src: &mut impl Read, dst: &mut impl Write) -> io::Result<u64> {
        self.forward_tracked(src, dst, &mut false, None)
    }

    pub(crate) fn forward_tracked(
        &self,
        src: &mut impl Read,
        dst: &mut impl Write,
        applied: &mut bool,
        socket: Option<&std::net::TcpStream>,
    ) -> io::Result<u64> {
        if self.dynamic() {
            use std::time::{Duration, Instant};
            let mut first = [0u8; crate::tls::MAX_WIRE];
            let mut n = 0;
            let mut previous = None;
            let mut until = None;
            let mut at = None;
            for _ in 0..64 {
                if n == first.len() {
                    break;
                }
                if let Some(deadline) = until {
                    let now = Instant::now();
                    if now >= deadline {
                        break;
                    }
                    if let Some(sock) = socket {
                        if previous.is_none() {
                            previous = Some(sock.read_timeout()?);
                        }
                        sock.set_read_timeout(Some(deadline - now))?;
                    }
                }
                match src.read(&mut first[n..]) {
                    Ok(0) => break,
                    Ok(count) => n += count,
                    Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
                    Err(e)
                        if n != 0
                            && matches!(
                                e.kind(),
                                io::ErrorKind::WouldBlock | io::ErrorKind::TimedOut
                            ) =>
                    {
                        break
                    }
                    Err(e) => return Err(e),
                }
                match self.offset(&first[..n]) {
                    Ok((pos, _)) => {
                        at = pos;
                        break;
                    }
                    Err(()) => {
                        until.get_or_insert_with(|| Instant::now() + Duration::from_millis(50));
                    }
                }
            }
            if let (Some(sock), Some(old)) = (socket, previous) {
                sock.set_read_timeout(old)?;
            }
            if n == 0 {
                return Ok(0);
            }
            let data = &mut first[..n];
            if let Some(at) = at {
                if let Some(wire) = self.expanded_http(data, at) {
                    dst.write_all(&wire)?;
                } else if self.prepare_http(data, at).is_some() {
                    dst.write_all(data)?;
                } else if let Some(pause) = self.http_head_pause() {
                    dst.write_all(&data[..at])?;
                    dst.flush()?;
                    std::thread::sleep(pause);
                    dst.write_all(&data[at..])?;
                } else if let Some(records) = self.records(data, at) {
                    dst.write_all(&records)?;
                } else {
                    let mut start = 0;
                    for end in self.cuts(at, data) {
                        dst.write_all(&data[start..end])?;
                        dst.flush()?;
                        start = end;
                    }
                    dst.write_all(&data[at..])?;
                }
                *applied = true;
            } else {
                dst.write_all(data)?;
            }
            return Ok(n as u64 + copy_stream(src, dst)?);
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
        Ok(offset as u64 + copy_stream(src, dst)?)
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
    fn slow_incomplete_record_is_released_without_waiting_for_eof() {
        use std::{
            net::{Shutdown, TcpListener, TcpStream},
            time::Duration,
        };
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let mut client = TcpStream::connect(listener.local_addr().unwrap()).unwrap();
        let (socket, _) = listener.accept().unwrap();
        socket
            .set_read_timeout(Some(Duration::from_secs(3)))
            .unwrap();
        client
            .set_read_timeout(Some(Duration::from_secs(2)))
            .unwrap();
        let old = socket.read_timeout().unwrap();
        std::thread::scope(|scope| {
            scope.spawn(|| {
                "split:sni"
                    .parse::<Split>()
                    .unwrap()
                    .forward_tracked(&mut &socket, &mut &socket, &mut false, Some(&socket))
                    .unwrap();
            });
            client.write_all(&[22, 3, 1]).unwrap();
            let mut out = [0; 3];
            client.read_exact(&mut out).unwrap();
            assert_eq!(out, [22, 3, 1]);
            client.shutdown(Shutdown::Write).unwrap();
        });
        assert_eq!(socket.read_timeout().unwrap(), old);
    }
    #[test]
    fn split_inside_name_across_records() {
        let hello = crate::tls::fixture();
        let mut bytes = hello[..70].to_vec();
        bytes[4] = 65;
        bytes.extend([22, 3, 3, 0, 8]);
        bytes.extend(&hello[70..]);
        let mut src = bytes[..3].chain(&bytes[3..68]).chain(&bytes[68..]);
        let mut dst = Sink::default();
        "split:mid-sni"
            .parse::<Split>()
            .unwrap()
            .forward(&mut src, &mut dst)
            .unwrap();
        assert_eq!(dst.0, bytes);
        assert_eq!(dst.1, [77, 83]);
    }
    #[test]
    fn dynamic_writes_and_passthrough() {
        let hello = crate::tls::fixture();
        for (plan, pos) in [("split:tls", 5), ("split:sni", 67), ("split:mid-sni", 72), ("split:mid-sld", 70)] {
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
    fn split_start_and_middle() {
        let data = crate::tls::fixture();
        let plan: Split = "split:sni,mid-sni".parse().unwrap();
        assert_eq!(plan.to_string(), "split:sni,mid-sni");
        let mut out = Sink::default();
        plan.forward(&mut &data[..], &mut out).unwrap();
        assert_eq!(out.0, data);
        assert_eq!(out.1, [67, 72, data.len()]);
    }
    #[test]
    fn multi_record_cuts_are_atomic_and_bounded() {
        for bad in ["end-1,end-2", "end-2,end-2", "end-2,1+s", "1+s,1+s", "3+s,2+s", "0+s,3+s", "1+s,253+s", "1+s,,3+s", "1+s,03+s"] {
            assert!(format!("tlsrec:{bad}").parse::<Split>().is_err());
        }
        let list = (1..=15).map(|i| format!("{i}+s")).collect::<Vec<_>>().join(",");
        let raw = format!("tlsrec:{list}");
        assert_eq!(raw.parse::<Split>().unwrap().to_string(), raw);
        assert!(format!("{raw},16+s").parse::<Split>().is_err());
        let hello = crate::tls::fixture();
        let tail = "tlsrec:end-10,end-8,end-3".parse::<Split>().unwrap();
        assert_eq!(tail.to_string(), "tlsrec:end-10,end-8,end-3");
        assert_eq!("tlsrec:end-11,end-1".parse::<Split>().unwrap().offset(&hello), Ok((None, false)));
        let rule = "tlsrec:1+s,3+s,8+s".parse::<Split>().unwrap();
        assert_eq!(tail.records(&hello, 75), rule.records(&hello, 75));
        let mut expected = Vec::new();
        let mut start = 5;
        for stop in [68, 70, 75, hello.len()] {
            expected.extend_from_slice(&hello[..3]);
            expected.extend_from_slice(&((stop - start) as u16).to_be_bytes());
            expected.extend_from_slice(&hello[start..stop]);
            start = stop;
        }
        for pos in 1..hello.len() {
            let mut out = Vec::new();
            rule.forward(&mut (&hello[..pos]).chain(&hello[pos..]), &mut out).unwrap();
            assert_eq!(out, expected);
        }
        let mut out = Vec::new();
        raw.parse::<Split>().unwrap().forward(&mut hello.as_slice(), &mut out).unwrap();
        assert_eq!(out, hello);
    }

    #[test]
    fn three_records_preserve_every_byte_across_reads() {
        let hello = crate::tls::fixture();
        let tail = [23, 3, 3, 0, 2, 42, 43];
        let input = [hello.as_slice(), &tail].concat();
        for (plan, cut) in [("tlsrec:body-sni", 67), ("tlsrec:body-mid-sni", 72), ("tlsrec:body-sni-length", 65), ("tlsrec:body-extension-start", 58), ("tlsrec:body-sni-list", 62), ("tlsrec:body-extension-length", 60), ("tlsrec:body-sni-type", 64), ("tlsrec:body-extensions", 50), ("tlsrec:body-suites", 44), ("tlsrec:body-compression", 48)] {
            let rule = plan.parse::<Split>().unwrap();
            assert_eq!(rule.to_string(), plan);
            let mut expected = Vec::new();
            for bytes in [&hello[5..9], &hello[9..cut], &hello[cut..]] {
                expected.extend_from_slice(&hello[..3]);
                expected.extend_from_slice(&(bytes.len() as u16).to_be_bytes());
                expected.extend_from_slice(bytes);
            }
            expected.extend_from_slice(&tail);
            for pos in 1..=input.len() {
                let mut src = (&input[..pos]).chain(&input[pos..]);
                let mut out = Vec::new();
                assert_eq!(rule.forward(&mut src, &mut out).unwrap(), input.len() as u64);
                assert_eq!(out, expected);
            }
            for len in 0..hello.len() {
                let mut out = Vec::new();
                rule.forward(&mut &hello[..len], &mut out).unwrap();
                assert_eq!(out, hello[..len]);
            }
        }
    }

    #[test]
    fn tls_records_preserve_handshake_and_opaque_tail() {
        let hello = crate::tls::fixture();
        let tail = [23, 3, 3, 0, 2, 42, 43];
        for (plan, at) in [("tlsrec:1+s", 68), ("tlsrec:2+s", 69), ("tlsrec:3+s", 70), ("tlsrec:10+s", 77), ("tlsrec:mid-sni", 72), ("tlsrec:mid-sld", 70),
            ("tlsrec:sni-start", 67), ("tlsrec:sni-length", 65),
            ("tlsrec:sni-type", 64), ("tlsrec:sni-list", 62),
            ("tlsrec:extension-length", 60), ("tlsrec:extension-start", 58),
            ("tlsrec:suites", 44), ("tlsrec:extensions", 50),
            ("tlsrec:session-id", 43), ("tlsrec:compression", 48),
            ("tlsrec:hello-body", 9), ("tlsrec:random", 11),
            ("tlsrec:mid-first-label", 70), ("tlsrec:mid-last-label", 76), ("tlsrec:sld-head", 68), ("tlsrec:sld-tail", 73), ("tlsrec:first-tail", 73), ("tlsrec:last-head", 76), ("tlsrec:end-2", 76), ("tlsrec:first-dot", 74), ("tlsrec:first-label", 75), ("tlsrec:last-dot", 74), ("tlsrec:last-label", 75)] {
            let rule = plan.parse::<Split>().unwrap();
            assert_eq!(rule.to_string(), plan);
            let input = [hello.as_slice(), &tail].concat();
            for boundary in 1..=input.len() {
                let mut src = (&input[..boundary]).chain(&input[boundary..]);
                let mut out = Vec::new();
                assert_eq!(rule.forward(&mut src, &mut out).unwrap(), input.len() as u64);
                assert_eq!(out.len(), input.len() + 5);
                assert_eq!(&out[..3], &hello[..3]);
                assert_eq!(&out[at..at + 3], &hello[..3]);
                assert_eq!(&out[3..5], &((at - 5) as u16).to_be_bytes());
                assert_eq!(&out[at + 3..at + 5], &((hello.len() - at) as u16).to_be_bytes());
                assert_eq!(&out[5..at], &input[5..at]);
                assert_eq!(&out[at + 5..], &input[at..]);
            }
            for n in 0..hello.len() {
                let mut out = Vec::new();
                rule.forward(&mut &hello[..n], &mut out).unwrap();
                assert_eq!(out, hello[..n]);
            }
            for index in [0, 5, 8, 67] {
                let mut bad = hello.clone();
                bad[index] = 0;
                let mut out = Vec::new();
                rule.forward(&mut bad.as_slice(), &mut out).unwrap();
                assert_eq!(out, bad);
            }
        }
    }

    #[test]
    fn numeric_record_positions_are_bounded_and_lossless() {
        let hello = crate::tls::fixture();
        for n in 1..=252 {
            let plan = format!("tlsrec:{n}+s");
            let rule = plan.parse::<Split>().unwrap();
            assert_eq!(rule.to_string(), plan);
            let mut out = Vec::new();
            rule.forward(&mut hello.as_slice(), &mut out).unwrap();
            if n >= 11 {
                assert_eq!(out, hello);
            } else {
                assert_eq!(out.len(), hello.len() + 5);
            }
        }
        for bad in ["0", "00", "01", "253", "999", "+1", "-1", "", "2.0"] {
            assert!(format!("tlsrec:{bad}+s").parse::<Split>().is_err());
        }
    }

    #[test]
    fn tail_positions_fail_closed_on_short_or_single_label_names() {
        let mut data = crate::tls::fixture();
        data[67..].copy_from_slice(b"singlelabel");
        for raw in ["tlsrec:first-tail", "tlsrec:last-head", "tlsrec:sld-head", "tlsrec:sld-tail", "tlsrec:mid-first-label", "tlsrec:mid-last-label", "tlsrec:first-dot", "tlsrec:first-label", "tlsrec:last-dot", "tlsrec:last-label", "tlsrec:end-11", "tlsrec:end-252"] {
            let rule = raw.parse::<Split>().unwrap();
            let mut out = Vec::new();
            rule.forward(&mut data.as_slice(), &mut out).unwrap();
            assert_eq!(out, data);
        }
        for bad in ["0", "01", "253", "1+s", "-2", ""] {
            assert!(format!("tlsrec:end-{bad}").parse::<Split>().is_err());
        }
    }

    #[test]
    fn variable_cuts_are_atomic_and_bounded() {
        let data = crate::tls::fixture();
        for (marker, at) in [("sni",67), ("mid-sni",72), ("mid-sld",70)] {
            let raw = format!("split:2,7,11,24,{marker}");
            let plan = raw.parse::<Split>().unwrap();
            assert_eq!(plan.to_string(), raw);
            let mut out = Sink::default();
            plan.forward(&mut data.as_slice(), &mut out).unwrap();
            assert_eq!(out.0, data);
            assert_eq!(out.1, [2,7,11,24,at,data.len()]);
            let overlap = format!("split:1,{at},{marker}").parse::<Split>().unwrap();
            let mut out = Sink::default();
            overlap.forward(&mut data.as_slice(), &mut out).unwrap();
            assert_eq!(out.1, [data.len()]);
        }
        for bad in ["2,1", "3,3", "0", "01", "1,2,3,4,5,6,7,8,9,10,11,12,13,14,15,16"] {
            assert!(format!("split:{bad},sni").parse::<Split>().is_err());
        }
    }

    #[test]
    fn three_cuts_preserve_bytes_and_require_a_name() {
        let data = crate::tls::fixture();
        for (name, at) in [("sni", 67), ("mid-sni", 72), ("mid-sld", 70)] {
            let raw = format!("split:1,5,{name}");
            let plan = raw.parse::<Split>().unwrap();
            assert_eq!(plan.to_string(), raw);
            for n in 1..data.len() {
                let mut sink = Sink::default();
                plan.forward(&mut data[..n].chain(&data[n..]), &mut sink).unwrap();
                assert_eq!(sink.0, data);
                assert!(sink.1.starts_with(&[1, 5, at]));
            }
            let mut plain = Sink::default();
            plan.forward(&mut &b"plain text"[..], &mut plain).unwrap();
            assert_eq!(plain.1, [10]);
        }
    }

    #[test]
    fn combined_name_cuts_are_atomic() {
        let hello = crate::tls::fixture();
        for (plan, first, at) in [
            ("split:1,sni", 1, 67), ("split:1,mid-sni", 1, 72),
            ("split:5,sni", 5, 67), ("split:5,mid-sni", 5, 72), ("split:5,mid-sld", 5, 70),
        ] {
            let rule = plan.parse::<Split>().unwrap();
            assert_eq!(rule.to_string(), plan);
            for n in 1..hello.len() {
                let mut dst = Sink::default();
                rule.forward(&mut hello[..n].chain(&hello[n..]), &mut dst).unwrap();
                assert_eq!(dst.0, hello);
                assert!(dst.1.starts_with(&[first, at]));
            }
            let mut plain = Sink::default();
            rule.forward(&mut &b"plain"[..], &mut plain).unwrap();
            assert_eq!(plain.1, [5]);
        }
    }

    #[test]
    fn combined_sld_cuts_are_atomic() {
        let plan: Split = "split:1,mid-sld".parse().unwrap();
        let mut hello = crate::tls::fixture();
        let mut dst = Sink::default();
        plan.forward(&mut hello.as_slice(), &mut dst).unwrap();
        assert_eq!(dst.1, [1, 70, hello.len()]);
        assert_eq!(dst.0, hello);
        hello[67..].copy_from_slice(b"x.localhost");
        let mut dst = Sink::default();
        plan.forward(&mut hello.as_slice(), &mut dst).unwrap();
        assert_eq!(dst.1, [hello.len()]);
        assert_eq!(dst.0, hello);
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
            .forward_tracked(&mut src, &mut sink, &mut applied, None)
            .unwrap();
        assert!(applied);
        assert_eq!(sink.1, [67, hello.len()]);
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
            if !self.0.is_empty() {
                if let Marker::Record(Boundary::FromEnd(last)) = marker {
                    f.write_str("tlsrec:")?;
                    for n in &self.0 { write!(f, "end-{n},")?; }
                    return write!(f, "end-{last}");
                }
                if let Marker::Record(Boundary::Offset(last)) = marker {
                    f.write_str("tlsrec:")?;
                    for n in &self.0 { write!(f, "{n}+s,")?; }
                    return write!(f, "{last}+s");
                }
                f.write_str("split:")?;
                for n in &self.0 { write!(f, "{n},")?; }
                return f.write_str(match marker {
                    Marker::Sni => "sni",
                    Marker::MidSni => "mid-sni",
                    Marker::MidSld => "mid-sld",
                    _ => return Err(std::fmt::Error),
                });
            }
            return f.write_str(match marker {
                Marker::Record(Boundary::Offset(n)) => return write!(f, "tlsrec:{n}+s"),
                Marker::Record(Boundary::FromEnd(n)) => return write!(f, "tlsrec:end-{n}"),
                Marker::Record(Boundary::SniStart) => "tlsrec:sni-start",
                Marker::Record(Boundary::SniLength) => "tlsrec:sni-length",
                Marker::Record(Boundary::SniType) => "tlsrec:sni-type",
                Marker::Record(Boundary::SniList) => "tlsrec:sni-list",
                Marker::Record(Boundary::ExtensionLength) => "tlsrec:extension-length",
                Marker::Record(Boundary::ExtensionStart) => "tlsrec:extension-start",
                Marker::Record(Boundary::Suites) => "tlsrec:suites",
                Marker::Record(Boundary::Extensions) => "tlsrec:extensions",
                Marker::Record(Boundary::SessionId) => "tlsrec:session-id",
                Marker::Record(Boundary::Compression) => "tlsrec:compression",
                Marker::Record(Boundary::HelloBody) => "tlsrec:hello-body",
                Marker::Record(Boundary::BodySni) => "tlsrec:body-sni",
                Marker::Record(Boundary::BodyMidSni) => "tlsrec:body-mid-sni",
                Marker::Record(Boundary::BodySniLength) => "tlsrec:body-sni-length",
                Marker::Record(Boundary::BodyExtensionStart) => "tlsrec:body-extension-start",
                Marker::Record(Boundary::BodySniList) => "tlsrec:body-sni-list",
                Marker::Record(Boundary::BodyExtensionLength) => "tlsrec:body-extension-length",
                Marker::Record(Boundary::BodySniType) => "tlsrec:body-sni-type",
                Marker::Record(Boundary::BodyExtensions) => "tlsrec:body-extensions",
                Marker::Record(Boundary::BodySuites) => "tlsrec:body-suites",
                Marker::Record(Boundary::BodyCompression) => "tlsrec:body-compression",
                Marker::Record(Boundary::Random) => "tlsrec:random",
                Marker::Record(Boundary::FirstDot) => "tlsrec:first-dot",
                Marker::Record(Boundary::LastDot) => "tlsrec:last-dot",
                Marker::Record(Boundary::MidFirstLabel) => "tlsrec:mid-first-label",
                Marker::Record(Boundary::SldHead) => "tlsrec:sld-head",
                Marker::Record(Boundary::FirstTail) => "tlsrec:first-tail",
                Marker::Record(Boundary::LastHead) => "tlsrec:last-head",
                Marker::Record(Boundary::SldTail) => "tlsrec:sld-tail",
                Marker::Record(Boundary::MidLastLabel) => "tlsrec:mid-last-label",
                Marker::Record(Boundary::FirstLabel) => "tlsrec:first-label",
                Marker::Record(Boundary::LastLabel) => "tlsrec:last-label",
                Marker::Record(Boundary::MidSni) => "tlsrec:mid-sni",
                Marker::Record(Boundary::MidSld) => "tlsrec:mid-sld",
                Marker::Tls => "split:tls",
                Marker::StartMidSni => "split:sni,mid-sni",
                Marker::Http(plan) => plan.name(),
                Marker::Sni => "split:sni",
                Marker::MidSld => "split:mid-sld",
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
