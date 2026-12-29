//! SOCKS5 UDP ASSOCIATE. The TCP connection owns both UDP directions.
use crate::{normalize, reply, Policy};
use std::{
    io,
    net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr, TcpStream, ToSocketAddrs, UdpSocket},
    sync::{
        atomic::{AtomicBool, Ordering},
        Mutex, OnceLock,
    },
    thread,
    time::{Duration, Instant},
};

const POLL: Duration = Duration::from_millis(100);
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

fn responses(up: &UdpSocket, local: &UdpSocket, state: &Mutex<State>, done: &AtomicBool) {
    let mut buf = vec![0; 65536 + 22];
    while !done.load(Ordering::Relaxed) {
        let (size, from) = match up.recv_from(&mut buf[22..]) {
            Ok(pair) => pair,
            Err(e) if transient(&e) => continue,
            Err(_) => return,
        };
        let Some(client) = state.lock().unwrap().recipient(from) else {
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
        let _ = local.send_to(&buf[start..22 + size], client);
    }
}

pub(crate) fn associate(
    mut tcp: TcpStream,
    policy: &Policy,
    host: &str,
    port: u16,
) -> io::Result<()> {
    let peer = tcp.peer_addr()?.ip();
    if !host
        .parse::<IpAddr>()
        .is_ok_and(|ip| ip.is_unspecified() || ip == peer)
    {
        return reply(&mut tcp, 2, None);
    }
    let local = UdpSocket::bind((tcp.local_addr()?.ip(), 0))?;
    let bind = local.local_addr()?;
    let v4 = OnceLock::new();
    let v6 = OnceLock::new();
    local.set_read_timeout(Some(POLL))?;
    local.set_write_timeout(Some(POLL))?;
    reply(&mut tcp, 0, Some(bind))?;
    tcp.set_nonblocking(true)?;
    let done = AtomicBool::new(false);
    let state = Mutex::new(State::default());
    thread::scope(|scope| {
        let run = || -> io::Result<()> {
            let mut buf = vec![0; 65536];
            let mut client = None;
            let mut pair = crate::quic::Pair::default();
            loop {
                match tcp.peek(&mut [0]) {
                    Err(e) if e.kind() == io::ErrorKind::WouldBlock => {}
                    _ => return Ok(()),
                }
                let (n, from) = match pair.receive(&local, &mut buf) {
                    Ok(pair) => pair,
                    Err(e) if transient(&e) => continue,
                    Err(e) => return Err(e),
                };
                if from.ip() != peer
                    || (port != 0 && from.port() != port)
                    || client.is_some_and(|c| c != from)
                {
                    continue;
                }
                let Some((dest, start, selected)) = address(&buf[..n], policy) else {
                    continue;
                };
                if dest == bind || dest == from {
                    continue;
                }
                // Only this request loop initializes the sockets. Each response
                // worker borrows its socket until the control connection closes.
                let (slot, ip) = if dest.is_ipv4() {
                    (&v4, IpAddr::V4(Ipv4Addr::UNSPECIFIED))
                } else {
                    (&v6, IpAddr::V6(Ipv6Addr::UNSPECIFIED))
                };
                if slot.get().is_none() {
                    let socket = match UdpSocket::bind((ip, 0)) {
                        Ok(socket) => socket,
                        Err(err) => {
                            if std::env::var_os("GOYDPI_UDP_DIAGNOSTICS").is_some() {
                                eprintln!("UDP bind failed: {err}");
                            }
                            continue;
                        }
                    };
                    socket.set_read_timeout(Some(POLL))?;
                    socket.set_write_timeout(Some(POLL))?;
                    slot.set(socket).unwrap();
                    let socket = slot.get().unwrap();
                    let (local, state, done) = (&local, &state, &done);
                    thread::Builder::new()
                        .spawn_scoped(scope, move || responses(socket, local, state, done))?;
                }
                let up = slot.get().unwrap();
                let second = if policy.quic_pair && selected {
                    pair.schedule(&local, from, dest, &buf[..n], start)?
                } else {
                    None
                };
                let mut s = state.lock().unwrap();
                let sent = second.is_some_and(|d| up.send_to(d, dest).is_ok());
                let result = up.send_to(&buf[start..n], dest);
                if let Err(err) = &result {
                    if std::env::var_os("GOYDPI_UDP_DIAGNOSTICS").is_some() {
                        eprintln!("UDP send failed: {err}");
                    }
                }
                if result.is_ok() || sent {
                    client = Some(from);
                    s.client = client;
                    s.remember(dest);
                }
            }
        };
        let result = run();
        done.store(true, Ordering::Relaxed);
        result
    })
}

#[cfg(test)]
mod tests {
    use super::*;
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
