//! SOCKS5 UDP ASSOCIATE. The TCP connection owns both UDP directions.
use crate::{normalize, reply, Policy};
use std::{
    io,
    net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr, ToSocketAddrs},
    sync::Arc,
    time::{Duration, Instant},
};

use tokio::net::{TcpStream, UdpSocket};
const TTL: Duration = Duration::from_secs(120);
const MAX_PEERS: usize = 64;

fn address(buf: &[u8], policy: &Policy) -> Option<(SocketAddr, usize, bool)> {
    if buf.get(..3)? != [0, 0, 0] {
        return None;
    }
    let allowed = |ip: IpAddr| {
        let ip = ip.to_canonical();
        !ip.is_unspecified()
            && !ip.is_multicast()
            && ip != Ipv4Addr::BROADCAST
            && !policy.denied_ips.contains(&ip)
    };
    let get_port = |end: usize| {
        let port = u16::from_be_bytes(buf.get(end..end + 2)?.try_into().ok()?);
        (port != 0).then_some(port)
    };
    let mut selected = policy.lists.is_none();
    let (ip, end) = match *buf.get(3)? {
        1 => (IpAddr::from(<[u8; 4]>::try_from(buf.get(4..8)?).ok()?), 8),
        4 => (
            IpAddr::from(<[u8; 16]>::try_from(buf.get(4..20)?).ok()?).to_canonical(),
            20,
        ),
        3 => {
            let end = 5 + *buf.get(4)? as usize;
            let host = normalize(std::str::from_utf8(buf.get(5..end)?).ok()?).ok()?;
            if policy.blocked(&host).ok()? {
                return None;
            }
            #[cfg(test)]
            let host = match (&policy.test_udp_ip, host.as_str()) {
                (Some(ip), "rotate.test") => ip().to_string(),
                _ => host,
            };
            let addr = (host.as_str(), get_port(end)?)
                .to_socket_addrs()
                .ok()?
                .take(8)
                .find(|a| allowed(a.ip()))?;
            if let Some(lists) = &policy.lists {
                selected = lists.applies(&host, Some(addr.ip().to_canonical()));
            }
            (addr.ip().to_canonical(), end)
        }
        _ => return None,
    };
    if !allowed(ip) {
        return None;
    }
    Some((SocketAddr::new(ip, get_port(end)?), end + 2, selected))
}

#[derive(Default)]
struct State {
    client: Option<SocketAddr>,
    peers: Vec<(SocketAddr, Instant)>,
}
impl State {
    fn remember(&mut self, peer: SocketAddr) {
        if let Some(slot) = self.peers.iter_mut().find(|p| p.0 == peer) {
            slot.1 = Instant::now();
            return;
        }
        if self.peers.len() == MAX_PEERS {
            let idx = self
                .peers
                .iter()
                .enumerate()
                .min_by_key(|(_, p)| p.1)
                .unwrap()
                .0;
            self.peers.swap_remove(idx);
        }
        self.peers.push((peer, Instant::now()));
    }
    fn recipient(&self, peer: SocketAddr) -> Option<SocketAddr> {
        self.client.filter(|_| {
            self.peers
                .iter()
                .any(|(a, t)| *a == peer && t.elapsed() < TTL)
        })
    }
}

// Opaque UDP replies cannot identify a SOCKS name or resolution generation.
// Require matching resolver results within the original fixed window.
struct Resolution {
    header: Vec<u8>,
    dest: SocketAddr,
    selected: bool,
    until: Instant,
    verified: bool,
}

impl Resolution {
    fn observe(entries: &mut Vec<Self>, header: &[u8], dest: SocketAddr, selected: bool, now: Instant) {
        entries.retain(|entry| now < entry.until);
        if let Some(entry) = entries.iter_mut().find(|e| e.header == header) {
            entry.verified = entry.dest == dest && entry.selected == selected;
            entry.dest = dest;
            entry.selected = selected;
            return;
        }
        if entries.len() == 8 {
            entries.remove(0);
        }
        entries.push(Self {
            header: header.to_vec(), dest, selected,
            until: now + Duration::from_secs(1), verified: false,
        });
    }

    fn lookup(&self, packet: &[u8]) -> Option<(SocketAddr, usize, bool)> {
        (self.verified && Instant::now() < self.until && packet.starts_with(&self.header))
            .then_some((self.dest, self.header.len(), self.selected))
    }
}

pub(super) fn transient(e: &io::Error) -> bool {
    matches!(
        e.kind(),
        io::ErrorKind::WouldBlock
            | io::ErrorKind::TimedOut
            | io::ErrorKind::Interrupted
            | io::ErrorKind::ConnectionReset
            | io::ErrorKind::ConnectionRefused
    )
}

fn diagnostic(op: &str, err: &io::Error) {
    if std::env::var_os("GOYDPI_UDP_DIAGNOSTICS").is_some() {
        eprintln!("UDP {op} failed: {err}");
    }
}

pub(crate) async fn associate(
    mut tcp: TcpStream,
    host: &str,
    port: u16,
    policy: Arc<Policy>,
) -> io::Result<()> {
    let peer = tcp.peer_addr()?.ip();
    if !host
        .parse::<IpAddr>()
        .is_ok_and(|ip| ip.is_unspecified() || ip == peer)
    {
        return reply(&mut tcp, 2, None).await;
    }
    // Register the data path before advertising the relay port.
    let (local, v4) = match async {
        let local = UdpSocket::bind((tcp.local_addr()?.ip(), 0)).await?;
        let v4 = UdpSocket::bind((Ipv4Addr::UNSPECIFIED, 0)).await?;
        Ok::<_, io::Error>((local, v4))
    }
    .await
    {
        Ok(pair) => pair,
        Err(e) => {
            diagnostic("bind", &e);
            return reply(&mut tcp, 1, None).await;
        }
    };
    let bind = local.local_addr()?;
    reply(&mut tcp, 0, Some(bind)).await?;
    run(tcp, policy, port, local, v4)
        .await
        .inspect_err(|e| diagnostic("association", e))
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum Source { Client, V4, V6 }

#[derive(Default)]
struct Burst {
    last: Option<Source>,
    consecutive: u8,
    mixed: u8,
}

impl Burst {
    fn next(&self) -> Option<Source> {
        // Return to the readiness selector sooner while directions alternate.
        self.last.filter(|_| self.mixed == 0 && (2..8).contains(&self.consecutive))
    }

    fn received(&mut self, source: Source, fair: bool) {
        self.mixed = if fair && self.last.is_some_and(|last| last != source) {
            8
        } else {
            self.mixed.saturating_sub(1)
        };
        self.consecutive = if self.last == Some(source) && self.consecutive < 8 {
            self.consecutive + 1
        } else {
            1
        };
        self.last = Some(source);
    }
}

async fn run(
    tcp: TcpStream,
    policy: Arc<Policy>,
    port: u16,
    local: UdpSocket,
    v4: UdpSocket,
) -> io::Result<()> {
    let peer = tcp.peer_addr()?.ip();
    let bind = local.local_addr()?;
    let mut v6: Option<UdpSocket> = None;
    let mut state = State::default();
    let mut resolutions = Vec::<Resolution>::new();
    let mut buf = vec![0; 65536 + 22];
    let mut pair = crate::quic::Pair::default();
    let mut burst = Burst::default();
    #[cfg(feature = "udp-profile")]
    let mut samples = crate::udp_profile::Samples::default();
    loop {
        let source = if pair.has_queued() {
            Source::Client
        } else if let Some(source) = burst.next() {
            source
        } else {
            tokio::select! {
                ready = tcp.readable() => {
                    ready?;
                    match tcp.try_read(&mut [0]) {
                        Err(e) if e.kind()==io::ErrorKind::WouldBlock => continue,
                        _ => return Ok(()),
                    }
                }
                ready = local.readable() => { ready?; Source::Client }
                ready = v4.readable() => {ready?; Source::V4}
                ready = async {v6.as_ref().unwrap().readable().await}, if v6.is_some() => {
                    ready?; Source::V6
                }
            }
        };
        let packet = match source {
            Source::V4 => v4.try_recv_from(&mut buf[22..]),
            Source::V6 => v6.as_ref().unwrap().try_recv_from(&mut buf[22..]),
            Source::Client => pair.receive(&local, &mut buf[..65536]),
        };
        let (n, from) = match packet {
            Ok(p) => p,
            Err(e) if transient(&e) => {
                burst = Burst::default();
                continue;
            }
            Err(e) => return Err(e),
        };
        #[cfg(feature = "udp-profile")]
        let read_at = pair.read_at.take().unwrap_or_else(Instant::now);
        if policy.udp_burst {
            burst.received(source, policy.udp_fair);
        }
        if source != Source::Client {
            let Some(client) = state.recipient(from) else {
                continue;
            };
            let start = match from.ip() {
                IpAddr::V4(ip) => {
                    buf[16..20].copy_from_slice(&ip.octets());
                    12
                }
                IpAddr::V6(ip) => {
                    buf[4..20].copy_from_slice(&ip.octets());
                    0
                }
            };
            buf[start..start + 4].copy_from_slice(&[0, 0, 0, if from.is_ipv4() { 1 } else { 4 }]);
            buf[20..22].copy_from_slice(&from.port().to_be_bytes());
            if let Err(e) = local.send_to(&buf[start..22 + n], client).await {
                diagnostic("response", &e);
            } else {
                #[cfg(feature = "udp-profile")]
                samples.record(read_at, true, false);
                if let Some(c) = &policy.counters {
                    c.udp_down.fetch_add(n as u64, std::sync::atomic::Ordering::Relaxed);
                }
            }
            continue;
        }
        if from.ip() != peer
            || (port != 0 && from.port() != port)
            || state.client.is_some_and(|c| c != from)
        {
            continue;
        }
        let mut fresh = false;
        let parsed = if n >= 4 && buf[3] == 3 {
            if let Some(hit) = resolutions.iter().find_map(|entry| entry.lookup(&buf[..n])) {
                #[cfg(feature="udp-profile")]
                { samples.dns_hits += 1; }
                Some(hit)
            } else {
                // Isolate synchronous system DNS from the two I/O workers.
                #[cfg(feature="udp-profile")]
                { samples.dns_queries += 1; }
                let prefix = buf[..n.min(262)].to_vec();
                let rules = Arc::clone(&policy);
                fresh = policy.udp_dns;
                // A system lookup may outlive the association. Never send its
                // result after the control channel closes during resolution.
                let mut control_byte = [0];
                let lookup = tokio::task::spawn_blocking(move || address(&prefix, &rules));
                tokio::select! {
                    biased;
                    _ = tcp.peek(&mut control_byte) => return Ok(()),
                    result = lookup => result?,
                }
            }
        } else {
            address(&buf[..n], &policy)
        };
        let Some((dest, start, selected)) = parsed else {
            continue;
        };
        if dest == bind || dest == from {
            continue;
        }
        let up = if dest.is_ipv4() {
            &v4
        } else {
            if v6.is_none() {
                match UdpSocket::bind((Ipv6Addr::UNSPECIFIED, 0)).await {
                    Ok(socket) => v6 = Some(socket),
                    Err(e) => {
                        diagnostic("bind", &e);
                        continue;
                    }
                }
            }
            v6.as_ref().unwrap()
        };
        let mut sent = false;
        if (policy.quic_pair || policy.quic_auto) && selected {
            if let Some(second) = pair.schedule(&local, from, dest, &buf[..n], start, policy.quic_pair).await? {
                let result = up.send_to(second, dest).await;
                #[cfg(feature = "udp-profile")]
                if let Some(started) = pair.read_at.take() {
                    if result.is_ok() {
                        samples.record(started, false, true);
                    }
                }
                if let Ok(bytes) = result {
                    sent = true;
                    if let Some(c) = &policy.counters {
                        c.udp_up.fetch_add(bytes as u64, std::sync::atomic::Ordering::Relaxed);
                    }
                }
            }
        }
        match up.send_to(&buf[start..n], dest).await {
            Ok(bytes) => {
                #[cfg(feature = "udp-profile")]
                samples.record(read_at, false, false);
                sent = true;
                if let Some(c) = &policy.counters {
                    c.udp_up.fetch_add(bytes as u64, std::sync::atomic::Ordering::Relaxed);
                }
            }
            Err(e) => diagnostic("send", &e),
        }
        if sent {
            if fresh {
                Resolution::observe(&mut resolutions, &buf[..start], dest, selected, Instant::now());
            }
            state.client = Some(from);
            state.remember(dest);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn hybrid_returns_to_bulk_after_mixed_traffic() {
        let mut b = Burst::default();
        b.received(Source::Client, true);
        for src in [Source::V4, Source::V6, Source::Client] {
            b.received(src, true);
            b.received(src, true);
            assert!(b.next().is_none());
        }
        for _ in 0..8 {
            b.received(Source::Client, true);
        }
        assert!(b.next() == Some(Source::Client));
    }

    #[tokio::test]
    async fn control_close_during_resolution_releases_relay() {
        use tokio::{net::TcpListener, time::timeout};
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let control = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let tcp = listener.accept().await.unwrap().0;
        let bind = || UdpSocket::bind("127.0.0.1:0");
        let local = bind().await.unwrap();
        let relay = local.local_addr().unwrap();
        let client = bind().await.unwrap();
        let server = bind().await.unwrap();
        let ip = server.local_addr().unwrap().ip();
        let mut policy = Policy::default().adaptive_hybrid();
        let (release, wait) = std::sync::mpsc::channel();
        let wait = std::sync::Mutex::new(wait);
        let entered = Arc::new(tokio::sync::Notify::new());
        let signal = entered.clone();
        policy.test_udp_ip = Some(Arc::new(move || {
            signal.notify_one();
            let _ = wait.lock().unwrap().recv_timeout(Duration::from_secs(5));
            ip
        }));
        let task = tokio::spawn(run(tcp, Arc::new(policy), 0, local, bind().await.unwrap()));
        let mut packet = b"\0\0\0\x03\x0brotate.test".to_vec();
        packet.extend(server.local_addr().unwrap().port().to_be_bytes());
        packet.push(1);
        client.send_to(&packet, relay).await.unwrap();
        timeout(Duration::from_secs(2), entered.notified()).await.unwrap();
        drop(control);
        let done = timeout(Duration::from_secs(1), task).await;
        release.send(()).unwrap();
        done.unwrap().unwrap().unwrap();
        let _rebound = UdpSocket::bind(relay).await.unwrap();
        assert!(timeout(Duration::from_millis(50), server.recv(&mut [0])).await.is_err());
    }

    #[tokio::test]
    async fn hybrid_rotates_one_name_and_relays_late_reply() {
        use tokio::{net::TcpListener, time::{sleep, timeout}};
        timeout(Duration::from_secs(8), async {
            let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
            let control = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
            let tcp = listener.accept().await.unwrap().0;
            let bind = || UdpSocket::bind("127.0.0.1:0");
            let local = bind().await.unwrap();
            let relay = local.local_addr().unwrap();
            let client = bind().await.unwrap();
            let a = bind().await.unwrap();
            let addr = a.local_addr().unwrap();
            let b = UdpSocket::bind(("::1", addr.port())).await.unwrap();
            let ip = Arc::new(std::sync::Mutex::new(addr.ip()));
            let mut policy = Policy::default().adaptive_hybrid();
            let current = ip.clone();
            policy.test_udp_ip = Some(Arc::new(move || *current.lock().unwrap()));
            let task = tokio::spawn(run(tcp, Arc::new(policy), 0, local, bind().await.unwrap()));
            let mut packet = b"\0\0\0\x03\x0brotate.test".to_vec();
            packet.extend(addr.port().to_be_bytes());
            let mut buf = [0; 64];
            let mut late = None;
            for (i, peer) in [&a, &a, &a, &b, &b, &b, &a].into_iter().enumerate() {
                if i == 2 || i == 5 {
                    *ip.lock().unwrap() = if i == 2 { b.local_addr().unwrap().ip() } else { addr.ip() };
                }
                if i == 3 || i == 6 {
                    sleep(Duration::from_millis(1100)).await;
                }
                packet.push(i as u8);
                client.send_to(&packet, relay).await.unwrap();
                packet.pop();
                let (n, src) = peer.recv_from(&mut buf).await.unwrap();
                assert_eq!(&buf[..n], &[i as u8]);
                if i == 2 {
                    late = Some(src);
                    continue;
                }
                if i == 3 {
                    a.send_to(&[2], late.unwrap()).await.unwrap();
                    let n = client.recv(&mut buf).await.unwrap();
                    assert_eq!(&buf[3..8], &[1,127,0,0,1]);
                    assert_eq!(buf[n-1], 2);
                }
                peer.send_to(&[i as u8], src).await.unwrap();
                let n = client.recv(&mut buf).await.unwrap();
                assert_eq!(buf[3], if peer.local_addr().unwrap().is_ipv4() { 1 } else { 4 });
                assert_eq!(buf[n-1], i as u8);
            }
            drop(control);
            task.await.unwrap().unwrap();
        }).await.unwrap();
    }

    #[test]
    fn burst_yields_after_eight_and_resets_on_direction_change() {
        let mut b = Burst::default();
        for n in 1..=8 {
            b.received(Source::Client, false);
            assert_eq!(b.next().is_some(), (2..8).contains(&n));
        }
        b.received(Source::V4, false);
        b.received(Source::V4, false);
        assert!(b.next() == Some(Source::V4));
        b.received(Source::V6, false);
        assert!(b.next().is_none());
    }

    #[test]
    fn dns_change_and_expiry_require_new_verification() {
        let now = Instant::now();
        let mut entries = Vec::new();
        let a = "127.0.0.1:80".parse().unwrap();
        let b = "127.0.0.2:80".parse().unwrap();
        for (ms, dest, ready) in [(0,a,false), (400,b,false), (999,b,true), (1000,b,false)] {
            Resolution::observe(&mut entries, b"name", dest, true, now + Duration::from_millis(ms));
            assert_eq!(entries[0].verified, ready);
        }
        for i in 0..9 {
            Resolution::observe(&mut entries, &[i], a, true, now + Duration::from_secs(1));
        }
        assert_eq!(entries.len(), 8);
        assert_eq!(entries[0].header, [1]);
    }

    #[test]
    fn dns_hit_requires_verification_identical_header_and_live_window() {
        let header = [0,0,0,3,1,b'x',0,80];
        let dest = "127.0.0.1:80".parse().unwrap();
        let mut entry = Resolution {
            header: header.to_vec(), dest, selected: false,
            until: Instant::now()+Duration::from_secs(1), verified: false,
        };
        assert!(entry.lookup(&header).is_none());
        entry.verified = true;
        assert_eq!(entry.lookup(&header), Some((dest, 8, false)));
        for i in 0..header.len() {
            let mut other = header;
            other[i] ^= 1;
            assert!(entry.lookup(&other).is_none());
        }
        entry.until = Instant::now();
        assert!(entry.lookup(&header).is_none());
    }

    #[test]
    fn headers_and_blocks() {
        let policy = Policy::parse("192.0.2.1\ndeny.test").unwrap();
        let data = [0, 0, 0, 1, 127, 0, 0, 1, 1, 187];
        for i in 0..data.len() {
            assert!(address(&data[..i], &policy).is_none());
        }
        assert_eq!(address(&data, &policy).unwrap().1, 10);
        assert!(address(&[0, 0, 1, 1, 127, 0, 0, 1, 1, 187], &policy).is_none());
        assert!(address(&[0, 0, 0, 1, 192, 0, 2, 1, 1, 187], &policy).is_none());
        assert!(address(b"\0\0\0\x03\x09deny.test\x01\xbb", &policy).is_none());
    }
    #[test]
    fn ignore_unsolicited_and_expired() {
        let peer = "127.0.0.1:1234".parse().unwrap();
        let mut state = State {
            client: Some(peer),
            ..Default::default()
        };
        assert!(state.recipient(peer).is_none());
        state.remember(peer);
        assert_eq!(state.recipient(peer), Some(peer));
        state.peers[0].1 -= TTL;
        assert!(state.recipient(peer).is_none());
    }
}
