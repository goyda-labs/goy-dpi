#![forbid(unsafe_code)]
mod auto;
mod udp;
mod quic;
use auto::{Mode, Observe, Prefix, Selector};
mod lists;
pub mod packet;
pub mod tls;
mod split;
pub use split::Split;
use std::{
    collections::HashSet,
    io::{self, Read, Write},
    net::{IpAddr, Shutdown, SocketAddr, TcpListener, TcpStream, ToSocketAddrs},
    sync::Arc, thread, time::Duration,
};

fn invalid() -> io::Error {
    io::Error::new(io::ErrorKind::InvalidInput, "invalid address or rule")
}

fn normalize(host: &str) -> io::Result<String> {
    let name = host.strip_suffix('.').unwrap_or(host);
    if let Ok(ip) = name.parse::<IpAddr>() {
        return Ok(ip.to_canonical().to_string());
    }
    if name.len() > 253 || name.split('.').any(|s| {
        s.is_empty() || s.len() > 63 || s.starts_with('-') || s.ends_with('-')
            || !s.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-')
    }) {
        return Err(invalid());
    }
    Ok(name.to_ascii_lowercase())
}

pub type PacketHook = fn(&TcpStream) -> io::Result<Box<dyn Send>>;

pub type VerifiedPacketHook = fn(&TcpStream, std::sync::mpsc::Sender<()>) -> io::Result<Box<dyn Send>>;

#[derive(Clone, Copy)]
enum Hook {
    Legacy(PacketHook),
    Verified(VerifiedPacketHook),
}

#[derive(Default)]
pub struct Policy {
    denied: HashSet<String>,
    denied_ips: HashSet<IpAddr>,
    quic_pair: bool,
    lists: Option<lists::Lists>,
    selector: Option<Selector>,
    packet: Option<Hook>,
    sni_hook: Option<VerifiedPacketHook>,
}

impl Policy {
    /// Enable bounded first-pair reordering for UDP ASSOCIATE.
    pub fn with_quic_pair(mut self) -> Self {
        self.quic_pair = true;
        self
    }

    pub fn adaptive(mut self) -> Self {
        self.selector = Some(Selector::default());
        self
    }

    pub fn with_packet_hook(mut self, hook: PacketHook) -> Self {
        self.packet = Some(Hook::Legacy(hook));
        self
    }

    /// The hook signals only after both segments have been sent in full.
    pub fn with_verified_packet_hook(mut self, hook: VerifiedPacketHook) -> Self {
        self.packet = Some(Hook::Verified(hook));
        self
    }

    pub fn with_sni_packet_hook(mut self, hook: VerifiedPacketHook) -> Self {
        self.sni_hook = Some(hook);
        self
    }

    pub fn parse(text: &str) -> io::Result<Self> {
        let mut policy = Self::default();
        for (i, line) in text.lines().enumerate() {
            let rule = line.split('#').next().unwrap().trim();
            if !rule.is_empty() {
                let name=normalize(rule).map_err(|_| {
                    io::Error::new(io::ErrorKind::InvalidData, format!("invalid rule at line {}", i+1))
                })?;
                if let Ok(ip)=name.parse::<IpAddr>(){policy.denied_ips.insert(ip);}
                policy.denied.insert(name);
            }
        }
        Ok(policy)
    }

    pub fn blocked(&self, host: &str) -> io::Result<bool> {
        let name = normalize(host)?;
        let mut part = name.as_str();
        loop {
            if self.denied.contains(part) { return Ok(true); }
            if name.parse::<IpAddr>().is_ok() { return Ok(false); }
            match part.split_once('.') {
                Some((_, rest)) => part = rest,
                None => return Ok(false),
            }
        }
    }
}

fn read<const N: usize>(s: &mut impl Read) -> io::Result<[u8; N]> {
    let mut buf = [0; N];
    s.read_exact(&mut buf)?;
    Ok(buf)
}

fn reply(s: &mut impl Write, code: u8, addr: Option<SocketAddr>) -> io::Result<()> {
    let mut bytes = vec![5, code, 0];
    let addr = addr.unwrap_or_else(|| SocketAddr::from(([0;4], 0)));
    match addr.ip() {
        IpAddr::V4(ip) => { bytes.push(1); bytes.extend(ip.octets()); }
        IpAddr::V6(ip) => { bytes.push(4); bytes.extend(ip.octets()); }
    }
    bytes.extend(addr.port().to_be_bytes());
    s.write_all(&bytes)
}

fn pump(mut src: &TcpStream, mut dst: &TcpStream, split: Split, observe: bool, probe_client: bool) -> Prefix {
    let socket = src;
    let (result, prefix) = if observe {
        let mut reader = Observe(src, Prefix::default(), !split.enabled());
        let mut applied=false;
        let result=split.forward_tracked(&mut reader, &mut dst, &mut applied,Some(src));
        if split.enabled(){reader.1.sni=applied;}
        (result,reader.1)
    } else {
        (split.forward_tracked(&mut src, &mut dst,&mut false,Some(socket)), Prefix::default())
    };
    // curl closes the diagnostic socket after the response or its timeout.
    // Normal SOCKS clients retain full TCP half-close support.
    if result.is_err() || probe_client {
        let _ = src.shutdown(Shutdown::Both);
        let _ = dst.shutdown(Shutdown::Both);
    } else {
        let _ = dst.shutdown(Shutdown::Write);
    }
    prefix
}

#[derive(Debug,PartialEq)]
enum Request {
    Tcp(String,u16),
    Udp(String,u16),
}

fn reject(client: &mut impl Write, code: u8, addr: Option<SocketAddr>) -> io::Result<Option<Request>> {
    reply(client, code, addr)?;
    Ok(None)
}

fn handshake(mut client: impl Read + Write, policy: &Policy) -> io::Result<Option<Request>> {
    let [version, n] = read(&mut client)?;
    if version != 5 { return Err(invalid()); }
    let mut methods = vec![0; n as usize];
    client.read_exact(&mut methods)?;
    if !methods.contains(&0) { client.write_all(&[5, 255])?; return Ok(None); }
    client.write_all(&[5, 0])?;
    let [version, cmd, reserved, kind] = read(&mut client)?;
    if version != 5 || reserved != 0 { return reject(&mut client, 1, None); }
    // Consume the entire known request before rejecting it. Unread bytes
    // can cause Windows to reset the connection before the reply arrives.
    let host = match kind {
        1 => IpAddr::from(read::<4>(&mut client)?).to_string(),
        4 => IpAddr::from(read::<16>(&mut client)?).to_string(),
        3 => {
            let [len] = read(&mut client)?;
            let mut raw = vec![0; len as usize];
            client.read_exact(&mut raw)?;
            String::from_utf8_lossy(&raw).into_owned()
        }
        _ => return reject(&mut client, 8, None),
    };
    let port = u16::from_be_bytes(read(&mut client)?);
    if cmd != 1 && cmd != 3 { return reject(&mut client, 7, None); }
    let host = match normalize(&host) {
        Ok(name) => name,
        Err(_) => return reject(&mut client, 8, None),
    };
    if cmd == 3 { return Ok(Some(Request::Udp(host,port))); }
    if port == 0 || policy.blocked(&host)? { return reject(&mut client, 2, None); }
    Ok(Some(Request::Tcp(host, port)))
}

/// One diagnostic tunnel, restricted to the specified HTTPS endpoint.
pub struct Probe<'a> {
    pub host: &'a str,
    pub address: std::net::Ipv4Addr,
    pub strategy: &'static str,
    pub packet_sent: bool,
}

impl Probe<'_> {
    pub fn run(&mut self, stream: TcpStream, policy: &Policy) -> io::Result<()> {
        self.strategy = "none";
        self.packet_sent = false;
        relay(stream, policy, Split::default(), 443, Some(self), None)
    }
}

#[cfg(test)]
fn session(client: TcpStream, policy: &Policy, split: Split, tls_port: u16) -> io::Result<()> {
    relay(client, policy, split, tls_port, None, None)
}

fn relay(mut client: TcpStream, policy: &Policy, split: Split, tls_port: u16, mut probe: Option<&mut Probe<'_>>, udp: Option<udp::Session>) -> io::Result<()> {
    let limit = Some(Duration::from_secs(10));
    client.set_read_timeout(limit)?;
    client.set_write_timeout(limit)?;
    let (host,port)=match handshake(&mut client,policy)? {
        None=>return Ok(()),
        Some(Request::Tcp(host,port))=>(host,port),
        Some(Request::Udp(host,port))=>{
            let Some(session) = udp else { return reply(&mut client,7,None); };
            return udp::associate(client, &host, port, session);
        }
    };
    let addrs = if let Some(test) = &probe {
        if host != test.host || port != 443 { return reply(&mut client, 2, None); }
        vec![SocketAddr::from((test.address, port))].into_iter()
    } else {
        match (host.as_str(), port).to_socket_addrs() {
            Ok(addrs) => addrs,
            Err(_) => return reply(&mut client, 4, None),
        }
    };
    let mut status = 4;
    for addr in addrs.take(8) {
        let ip = addr.ip().to_canonical();
        if policy.blocked(&ip.to_string())? || ip.is_unspecified()
            || (ip.is_loopback() && port == client.local_addr()?.port()) {
            status = 2;
            continue;
        }
        let upstream = match TcpStream::connect_timeout(&addr, Duration::from_secs(4)) {
            Ok(s) => s,
            Err(e) => {
                status = if e.kind() == io::ErrorKind::ConnectionRefused { 5 } else { 4 };
                continue;
            }
        };
        let idle = Some(Duration::from_secs(if probe.is_some() { 12 } else { 300 }));
        for s in [&client, &upstream] {
            s.set_read_timeout(idle)?;
            s.set_write_timeout(idle)?;
        }
        let selected = policy.lists.as_ref().map_or(true, |l| l.applies(&host, Some(ip)));
        let adaptive = policy.selector.as_ref().filter(|_| selected && port == tls_port);
        let packet = policy.packet.filter(|_| selected && port == tls_port && ip.is_ipv4());
        let key = if adaptive.is_some() {
            format!("{}:{host}", if ip.is_ipv4() { 4 } else { 6 })
        } else { String::new() };
        let mode = match adaptive {
            Some(selector) => selector.choose(&key),
            None if packet.is_some() => Mode::Packet,
            None => Mode::Direct,
        };
        let split = match mode {
            Mode::Sni => "split:mid-sni".parse().unwrap(),
            Mode::Split1 => "split:1".parse().unwrap(),
            Mode::Split2 => "split:2".parse().unwrap(),
            _ if selected => split,
            _ => Split::default(),
        };
        let mut receipt = None;
        let mut guard = None;
        let hook = match mode {
            Mode::Packet => packet,
            Mode::PacketSni => policy.sni_hook.map(Hook::Verified),
            _ => None,
        };
        if let Some(hook) = hook {
            let attached = match hook {
                Hook::Legacy(attach) => attach(&upstream),
                Hook::Verified(attach) => {
                    let (tx, rx) = std::sync::mpsc::channel();
                    receipt = Some(rx);
                    attach(&upstream, tx)
                }
            };
            match attached {
                Ok(active) => guard = Some(active),
                Err(error) => {
                    eprintln!("packet hook: {error}");
                    if let Some(selector) = adaptive {
                        selector.reset_packet(&key);
                    } else {
                        return reply(&mut client, 1, None);
                    }
                }
            }
        }
        if let Some(test) = &mut probe {
            test.strategy = match mode {
                Mode::Direct => "direct",
                Mode::Sni => "split:mid-sni",
                Mode::Split1 => "split:1",
                Mode::Split2 => "split:2",
                Mode::Packet if guard.is_some() => "packet",
                Mode::PacketSni if guard.is_some() => "packet-sni",
                Mode::Packet | Mode::PacketSni => "fallback-direct",
            };
        }
        if split.enabled() { upstream.set_nodelay(true)?; }
        reply(&mut client, 0, Some(upstream.local_addr()?))?;
        // Share the same socket handles across both directions, including
        // half-close, without duplicating Winsock handles for each transfer.
        let testing = probe.is_some();
        thread::scope(|scope| -> io::Result<()> {
            let worker = thread::Builder::new()
                .spawn_scoped(scope, || pump(&client, &upstream, split, adaptive.is_some(), testing))?;
            let received = pump(&upstream, &client, Split::default(), adaptive.is_some(), false);
            let sent = worker.join().map_err(|_| io::Error::other("relay worker failed"))?;
            // Join the packet worker before reading its non-blocking receipt.
            drop(guard);
            let confirmed = receipt.map(|rx| rx.try_recv().is_ok());
            if let Some(test) = probe {
                test.packet_sent = confirmed == Some(true);
                if mode==Mode::Sni && !sent.sni {test.strategy="fallback-direct";}
            }
            if let Some(selector) = adaptive {
                if matches!(mode, Mode::Packet | Mode::PacketSni) && confirmed == Some(false) {
                    selector.reset_packet(&key);
                } else {
                    let sni = sent.sni && (mode != Mode::Packet || policy.sni_hook.is_some());
                    selector.update(&key, mode, packet.is_some(), sent.bytes(), received.bytes(), sni);
                }
            }
            Ok(())
        })?;
        return Ok(());
    }
    reply(&mut client, status, None)
}

/// Serve only local clients. One shared policy per listener.
pub fn serve(listener: TcpListener, policy: Policy) -> io::Result<()> {
    serve_with(listener, policy, Split::default())
}

pub fn serve_with(listener: TcpListener, policy: Policy, split: Split) -> io::Result<()> {
    serve_limited(listener, policy, split, 64)
}

/// Limit concurrent TCP sessions and UDP associations together.
pub fn serve_limited(listener: TcpListener, policy: Policy, split: Split, limit: usize) -> io::Result<()> {
    if !(1..=128).contains(&limit) || !listener.local_addr()?.ip().is_loopback() { return Err(invalid()); }
    let runtime = tokio::runtime::Builder::new_multi_thread()
        .worker_threads(2).max_blocking_threads(4).enable_all().build()?;
    let policy = Arc::new(policy);
    let slots = Arc::new(());
    for incoming in listener.incoming() {
        let stream = incoming?;
        if Arc::strong_count(&slots) > limit { continue; }
        let rules = Arc::clone(&policy);
        let plan = split.clone();
        let session = udp::Session {
            policy: Arc::clone(&rules),
            handle: runtime.handle().clone(),
            slot: Arc::clone(&slots),
        };
        thread::Builder::new().spawn(move || {
            let _ = relay(stream, &rules, plan, 443, None, Some(session));
        })?;
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rejects_invalid_session_limits() {
        for limit in [0, 129] {
            let socket = TcpListener::bind("127.0.0.1:0").unwrap();
            socket.set_nonblocking(true).unwrap();
            let error = serve_limited(socket, Policy::parse("").unwrap(), Split::default(), limit).unwrap_err();
            assert_eq!(error.kind(), invalid().kind());
        }
    }
    #[test]
    fn suffixes() {
        let p = Policy::parse("Example.org # test").unwrap();
        assert!(p.blocked("a.example.ORG.").unwrap());
        assert!(!p.blocked("myexample.org").unwrap());
    }
    #[test]
    fn mapped() {
        assert!(Policy::parse("127.0.0.1").unwrap().blocked("::ffff:127.0.0.1").unwrap());
    }
    #[test]
    fn malformed() {
        for s in ["a..b", "host:80", "*.org", "a/b", "-x"] {
            assert!(Policy::parse(s).is_err());
        }
    }
}

#[cfg(test)]
mod wire {
    use super::*;
    #[derive(Default)]
    struct Stream {
        input: io::Cursor<Vec<u8>>,
        output: Vec<u8>,
    }
    impl Read for Stream {
        fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> { self.input.read(buf) }
    }
    impl Write for Stream {
        fn write(&mut self, buf: &[u8]) -> io::Result<usize> { self.output.write(buf) }
        fn flush(&mut self) -> io::Result<()> { Ok(()) }
    }
    fn run(data: &[u8]) -> (Option<Request>, Vec<u8>) {
        let mut s = Stream { input: io::Cursor::new(data.to_vec()), ..Stream::default() };
        let target = handshake(&mut s, &Policy::parse("deny.test").unwrap()).unwrap();
        assert_eq!(s.input.position(), data.len() as u64);
        (target, s.output)
    }
    #[test]
    fn auth() { assert_eq!(run(&[5,1,2]), (None,vec![5,255])); }
    #[test]
    fn ipv4() {
        assert_eq!(run(&[5,1,0,5,1,0,1,127,0,0,1,1,187]), (Some(Request::Tcp("127.0.0.1".into(),443)),vec![5,0]));
    }
    #[test]
    fn ipv6() {
        let mut data = vec![5,1,0,5,1,0,4];
        data.extend([0;15]);
        data.extend([1,0,80]);
        assert_eq!(run(&data).0, Some(Request::Tcp("::1".into(),80)));
    }
    #[test]
    fn domain_denied() {
        let mut data = vec![5,1,0,5,1,0,3,11];
        data.extend(b"x.Deny.test");
        data.extend([0,80]);
        let (target, bytes) = run(&data);
        assert!(target.is_none());
        assert_eq!(bytes, [5,0,5,2,0,1,0,0,0,0,0,0]);
    }
    #[test]
    fn malformed_domain_consumes_port() {
        assert_eq!(run(&[5,1,0,5,1,0,3,2,b'.',b'.',0,80]).1[3],8);
    }
    #[test]
    fn udp_unspecified_client() {
        assert_eq!(run(&[5,1,0,5,3,0,1,0,0,0,0,0,0]).0,Some(Request::Udp("0.0.0.0".into(),0)));
    }
    #[test]
    fn unsupported() {
        assert_eq!(run(&[5,1,0,5,2,0,1,127,0,0,1,0,80]).1[3],7);
        assert_eq!(run(&[5,1,0,5,1,0,2]).1[3],8);
    }
}
