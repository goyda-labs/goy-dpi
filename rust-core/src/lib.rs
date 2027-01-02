#![forbid(unsafe_code)]
pub mod api;
mod check_sites;
mod auto;
mod http;
pub mod capabilities;
pub mod catalog;
pub mod catalog_store;
mod config;
mod connect;
pub mod profile_store;
pub use config::{Plan, ServeConfig, Trigger};
#[cfg(feature = "tcp-profile")]
mod profile;
mod events;
use events::EventKind;
mod stats;
mod tcp;
mod torst;
mod race;
mod udp;
#[cfg(feature = "udp-profile")]
mod udp_profile;
mod quic;
use auto::{Mode, Selector};
mod lists;
pub mod packet;
pub mod tls;
mod split;
pub use split::Split;
use std::{
    collections::HashSet,
    io,
    net::{IpAddr, SocketAddr, TcpListener, TcpStream},
    sync::Arc, time::Duration,
};

use tokio::{
    io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt},
    net::TcpStream as AsyncTcp,
    time::timeout,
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

#[derive(Clone, Default)]
pub struct Policy {
    counters: Option<Arc<stats::Counters>>,
    denied: Arc<HashSet<String>>,
    denied_ips: Arc<HashSet<IpAddr>>,
    quic_pair: bool,
    quic_auto: bool,
    udp_burst: bool,
    routes: Option<Arc<connect::Routes>>,
    dual: bool,
    udp_dns: bool,
    udp_fair: bool,
    #[cfg(test)]
    test_udp_ip: Option<Arc<dyn Fn() -> IpAddr + Send + Sync>>,
    race: bool,
    lists: Option<Arc<lists::Lists>>,
    selector: Option<Arc<Selector>>,
    disorder: Option<torst::Strategy>,
    fallback: Option<Arc<torst::Cache>>,
    stages: Vec<(Trigger, Split)>,
    retry_offset: usize,
    trigger: Trigger,
    port_chain: Option<Arc<catalog::Preview>>,
    packet: Option<Hook>,
    sni_hook: Option<VerifiedPacketHook>,
}

impl Policy {
    /// Enable bounded first-pair reordering for UDP ASSOCIATE.
    pub fn with_quic_pair(mut self) -> Self {
        self.quic_pair = true;
        self
    }

    pub fn with_port_chain(mut self, chain: catalog::Preview) -> Self {
        self.port_chain = Some(Arc::new(chain));
        self
    }

    /// Use a matching pair already queued at the relay, without waiting for one.
    pub fn adaptive_quic(mut self) -> Self {
        self.quic_auto = true;
        self.adaptive()
    }

    /// Learn TCP fallback addresses independently of TLS and HTTP results.
    pub fn adaptive_connect(mut self) -> Self {
        self.routes = Some(Arc::new(connect::Routes::default()));
        self.adaptive()
    }

    /// Drain short bursts without waiting to assemble a batch.
    pub fn adaptive_udp(mut self) -> Self {
        self.udp_burst = true;
        self.adaptive_quic()
    }

    /// Stagger one IPv4/IPv6 pair before sending any application data.
    pub fn adaptive_dual(mut self) -> Self {
        self.dual = true;
        self.adaptive_connect()
    }

    /// Select TCP routes and UDP scheduling independently by protocol.
    pub fn adaptive_hybrid(mut self) -> Self {
        self.udp_fair = true;
        self.udp_dns = true;
        self.udp_burst = true;
        self.quic_auto = true;
        self.adaptive_dual()
    }

    /// Briefly reuse consistent UDP resolutions for identical SOCKS headers.
    pub fn adaptive_dns(mut self) -> Self {
        self.udp_dns = true;
        self.adaptive_quic()
    }

    pub fn adaptive(mut self) -> Self {
        self.race = false;
        self.selector = Some(Arc::new(Selector::default()));
        self
    }

    /// Opt in only when the verified SNI hook is available.
    pub fn adaptive_early_packet(mut self) -> Self {
        self.race = false;
        self.selector = Some(Arc::new(if self.sni_hook.is_some() && matches!(self.packet, Some(Hook::Verified(_))) {
            Selector::early_packet_sni()
        } else {
            Selector::default()
        }));
        self
    }

    /// Allow a second connection to the same endpoint for a fresh TLS handshake.
    pub fn adaptive_race(mut self) -> Self {
        self = self.adaptive_early_packet();
        self.race = true;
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

    /// Use the verified first-byte hook independently of the general auto ladder.
    pub fn disorder(mut self, torst: bool) -> io::Result<Self> {
        if !matches!(self.packet, Some(Hook::Verified(_))) || self.selector.is_some() {
            return Err(io::ErrorKind::InvalidInput.into());
        }
        self.retry_offset = 1;
        self.trigger = Trigger::Torst;
        self.fallback = torst.then(|| Arc::new(torst::Cache::default()));
        self.disorder = Some(if torst { torst::Strategy::Retry } else { torst::Strategy::Once });
        Ok(self)
    }

    pub fn adaptive_chain(self, stages: Vec<(Trigger, u8)>) -> io::Result<Self> {
        self.adaptive_records(stages.into_iter().map(|(event, n)| (event, Split::retry_record(n.into()))).collect())
    }

    pub fn adaptive_records(mut self, stages: Vec<(Trigger, Split)>) -> io::Result<Self> {
        if !matches!(self.packet, Some(Hook::Verified(_))) || self.disorder.is_some()
            || !(1..=4).contains(&stages.len())
            || stages.iter().enumerate().any(|(i, (_, n))| !n.retry_positions()
                || stages[..i].iter().any(|(_, prev)| prev == n))
        {
            return Err(io::ErrorKind::InvalidInput.into());
        }
        self.race = false;
        self.stages = stages;
        self.selector = Some(Arc::new(Selector::with_chain()));
        Ok(self)
    }

    pub fn disorder_chain(self, trigger: Trigger, offset: u8) -> io::Result<Self> {
        if !(1..=252).contains(&offset) {
            return Err(io::ErrorKind::InvalidInput.into());
        }
        let mut policy = self.disorder(true)?;
        policy.trigger = trigger;
        policy.retry_offset = usize::from(offset);
        Ok(policy)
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
                if let Ok(ip)=name.parse::<IpAddr>(){Arc::make_mut(&mut policy.denied_ips).insert(ip);}
                Arc::make_mut(&mut policy.denied).insert(name);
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

async fn read<const N: usize>(s: &mut (impl AsyncRead + Unpin)) -> io::Result<[u8; N]> {
    let mut buf = [0; N];
    s.read_exact(&mut buf).await?;
    Ok(buf)
}

async fn reply(
    s: &mut (impl AsyncWrite + Unpin),
    code: u8,
    addr: Option<SocketAddr>,
) -> io::Result<()> {
    let mut bytes = vec![5, code, 0];
    let addr = addr.unwrap_or_else(|| SocketAddr::from(([0; 4], 0)));
    match addr.ip() {
        IpAddr::V4(ip) => {
            bytes.push(1);
            bytes.extend(ip.octets());
        }
        IpAddr::V6(ip) => {
            bytes.push(4);
            bytes.extend(ip.octets());
        }
    }
    bytes.extend(addr.port().to_be_bytes());
    s.write_all(&bytes).await
}

#[derive(Debug, PartialEq)]
enum Request {
    Tcp(String, u16),
    Udp(String, u16),
}

async fn reject(
    client: &mut (impl AsyncWrite + Unpin),
    code: u8,
    addr: Option<SocketAddr>,
) -> io::Result<Option<Request>> {
    reply(client, code, addr).await?;
    Ok(None)
}

async fn handshake(
    mut client: impl AsyncRead + AsyncWrite + Unpin,
    policy: &Policy,
) -> io::Result<Option<Request>> {
    let [version, n] = read(&mut client).await?;
    if version != 5 {
        return Err(invalid());
    }
    let mut methods = vec![0; n as usize];
    client.read_exact(&mut methods).await?;
    if !methods.contains(&0) {
        client.write_all(&[5, 255]).await?;
        return Ok(None);
    }
    client.write_all(&[5, 0]).await?;
    let [version, cmd, reserved, kind] = read(&mut client).await?;
    if version != 5 || reserved != 0 {
        return reject(&mut client, 1, None).await;
    }
    // Consume the entire known request before rejecting it. Unread bytes
    // can cause Windows to reset the connection before the reply arrives.
    let host = match kind {
        1 => IpAddr::from(read::<4>(&mut client).await?).to_string(),
        4 => IpAddr::from(read::<16>(&mut client).await?).to_string(),
        3 => {
            let [len] = read(&mut client).await?;
            let mut raw = vec![0; len as usize];
            client.read_exact(&mut raw).await?;
            String::from_utf8_lossy(&raw).into_owned()
        }
        _ => return reject(&mut client, 8, None).await,
    };
    let port = u16::from_be_bytes(read(&mut client).await?);
    if cmd != 1 && cmd != 3 {
        return reject(&mut client, 7, None).await;
    }
    let host = match normalize(&host) {
        Ok(name) => name,
        Err(_) => return reject(&mut client, 8, None).await,
    };
    if cmd == 3 {
        return Ok(Some(Request::Udp(host, port)));
    }
    if port == 0 || policy.blocked(&host)? {
        return reject(&mut client, 2, None).await;
    }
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
        blocking_relay(stream, policy, Split::default(), 443, Some(self))
    }
}

fn blocking_relay(
    client: TcpStream,
    policy: &Policy,
    split: Split,
    tls_port: u16,
    probe: Option<&mut Probe<'_>>,
) -> io::Result<()> {
    client.set_nonblocking(true)?;
    tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()?
        .block_on(async {
            relay(
                AsyncTcp::from_std(client)?,
                policy,
                split,
                tls_port,
                probe,
                None,
                None,
            )
            .await
        })
}

#[cfg(test)]
fn session(client: TcpStream, policy: &Policy, split: Split, tls_port: u16) -> io::Result<()> {
    blocking_relay(client, policy, split, tls_port, None)
}

async fn relay(
    mut client: AsyncTcp,
    policy: &Policy,
    split: Split,
    tls_port: u16,
    mut probe: Option<&mut Probe<'_>>,
    udp: Option<&Arc<Policy>>,
    event: Option<&stats::Session>,
) -> io::Result<()> {
    let (host, port) =
        match timeout(Duration::from_secs(10), handshake(&mut client, policy)).await?? {
            None => {
                if let Some(s) = event { s.emit(EventKind::HandshakeRejected, 0); }
                return Ok(());
            }
            Some(Request::Tcp(host, port)) => (host, port),
            Some(Request::Udp(host, port)) => {
                let Some(session) = udp else {
                    return reply(&mut client, 7, None).await;
                };
                return udp::associate(client, &host, port, Arc::clone(session)).await;
            }
        };
    let mut addrs = if let Some(test) = &probe {
        if host != test.host || port != 443 {
            return reply(&mut client, 2, None).await;
        }
        vec![SocketAddr::from((test.address, port))].into_iter()
    } else {
        match tokio::net::lookup_host((host.as_str(), port)).await {
            Ok(addrs) => addrs.take(8).collect::<Vec<_>>().into_iter(),
            Err(_) => {
                if let Some(s) = event { s.emit(EventKind::ConnectFailed, 4); }
                return reply(&mut client, 4, None).await;
            }
        }
    };
    let route = policy.routes.as_ref().filter(|_| probe.is_none() && addrs.len() > 1)
        .map(|routes| {
            let key = format!("{host}:{port}");
            let ticket = routes.order(&key, addrs.as_mut_slice());
            (routes, key, ticket)
        });
    let mut failed_connect = false;
    let mut status = 4;
    let allowed = |addr: SocketAddr| -> io::Result<bool> {
        let ip = addr.ip().to_canonical();
        Ok(!policy.blocked(&ip.to_string())? && !ip.is_unspecified()
            && !(ip.is_loopback() && port == client.local_addr()?.port()))
    };
    let mut dual = policy.dual && route.is_some() && policy.disorder.is_none();
    while let Some(addr) = addrs.next() {
        let ip = addr.ip().to_canonical();
        if !allowed(addr)? {
            status = 2;
            continue;
        }
        if policy.disorder.is_some() && ip.is_ipv6()
            && policy.lists.as_ref().map_or(true, |l| l.applies(&host, Some(ip)))
        {
            status = 8;
            continue;
        }
        let mut alternate = None;
        if dual {
            dual = false;
            let remaining = addrs.as_mut_slice();
            for i in 0..remaining.len() {
                let other = remaining[i];
                if other.ip().to_canonical().is_ipv4() != ip.is_ipv4() && allowed(other)? {
                    remaining[..=i].rotate_right(1);
                    alternate = addrs.next();
                    break;
                }
            }
        }
        let connect_started = policy.selector.as_ref().map(|_| std::time::Instant::now());
        let attempt = async {
            match alternate {
                Some(other) => connect::stagger(AsyncTcp::connect(addr), AsyncTcp::connect(other),
                    Duration::from_millis(250)).await.map(|(s, second)| (s, if second { other } else { addr })),
                None => AsyncTcp::connect(addr).await.map(|s| (s, addr)),
            }
        };
        let bounded = timeout(Duration::from_secs(4), attempt);
        let outcome = if policy.dual {
            let Some(result) = connect::while_open(&client, bounded).await else { return Ok(()) };
            result
        } else {
            bounded.await
        };
        let (mut upstream, winner) = match outcome {
            Ok(Ok(result)) => result,
            Ok(Err(e)) if e.kind() == io::ErrorKind::ConnectionRefused => {
                failed_connect = true;
                status = 5;
                continue;
            }
            _ => {
                failed_connect = true;
                status = 4;
                continue;
            }
        };
        failed_connect |= winner != addr;
        let addr = winner;
        let ip = addr.ip().to_canonical();
        let connect_time = connect_started.map(|t| t.elapsed()).unwrap_or_default();
        let selected = policy
            .lists
            .as_ref()
            .map_or(true, |l| l.applies(&host, Some(ip)));
        let disorder = policy.disorder.filter(|_| selected);
        let http = policy.selector.as_ref()
            .filter(|_| selected && disorder.is_none() && port == 80 && port != tls_port)
            .map(|selector| {
                let key = format!("{host}:{addr}");
                let choice = selector.http.select(&key);
                (&selector.http, key, choice)
            });
        let adaptive = policy
            .selector
            .as_ref()
            .filter(|_| selected && disorder.is_none() && port == tls_port);
        let packet = policy
            .packet
            .filter(|_| selected && (port == tls_port || disorder.is_some()) && ip.is_ipv4());
        let fallback = policy.fallback.as_ref().filter(|_| disorder == Some(torst::Strategy::Retry));
        let key = if fallback.is_some() || !policy.stages.is_empty() {
            format!("{host}:{addr}")
        } else if adaptive.is_some() {
            format!("{}:{host}", if ip.is_ipv4() { 4 } else { 6 })
        } else {
            String::new()
        };
        let cached = fallback.and_then(|cache| cache.lookup(&key));
        let (mode, cold, expires) = match adaptive {
            None if cached.is_some() => (Mode::RecordOne, false, None),
            Some(selector) => selector.select_until(&key),
            None if packet.is_some() => (Mode::Packet, false, None),
            None => (Mode::Direct, false, None),
        };
        let chain = !policy.stages.is_empty() && matches!(mode, Mode::Packet | Mode::Chain(_) | Mode::ChainRetry(_));
        let split = match mode {
            Mode::Chain(n) | Mode::ChainRetry(n) => policy.stages[usize::from(n) - 1].1.clone(),
            Mode::RecordOne if cached.is_some() => Split::retry_record(policy.retry_offset),
            Mode::RecordOne => "tlsrec:1+s".parse().unwrap(),
            Mode::RecordMulti => "tlsrec:1+s,3+s".parse().unwrap(),
            Mode::RecordTailMulti => "tlsrec:end-3,end-1".parse().unwrap(),
            Mode::StartMidSni => "split:sni,mid-sni".parse().unwrap(),
            Mode::RecordThree => "tlsrec:3+s".parse().unwrap(),
            Mode::SniStart => "tlsrec:sni-start".parse().unwrap(),
            Mode::SniLength => "tlsrec:sni-length".parse().unwrap(),
            Mode::SniType => "tlsrec:sni-type".parse().unwrap(),
            Mode::SniList => "tlsrec:sni-list".parse().unwrap(),
            Mode::ExtensionLength => "tlsrec:extension-length".parse().unwrap(),
            Mode::ExtensionStart => "tlsrec:extension-start".parse().unwrap(),
            Mode::Suites => "tlsrec:suites".parse().unwrap(),
            Mode::Extensions => "tlsrec:extensions".parse().unwrap(),
            Mode::SessionId => "tlsrec:session-id".parse().unwrap(),
            Mode::Compression => "tlsrec:compression".parse().unwrap(),
            Mode::HelloBody => "tlsrec:hello-body".parse().unwrap(),
            Mode::BodySni => "tlsrec:body-sni".parse().unwrap(),
            Mode::BodyMidSni => "tlsrec:body-mid-sni".parse().unwrap(),
            Mode::BodySniLength => "tlsrec:body-sni-length".parse().unwrap(),
            Mode::BodyExtensionStart => "tlsrec:body-extension-start".parse().unwrap(),
            Mode::BodySniList => "tlsrec:body-sni-list".parse().unwrap(),
            Mode::BodyExtensionLength => "tlsrec:body-extension-length".parse().unwrap(),
            Mode::BodySniType => "tlsrec:body-sni-type".parse().unwrap(),
            Mode::BodyExtensions => "tlsrec:body-extensions".parse().unwrap(),
            Mode::BodySuites => "tlsrec:body-suites".parse().unwrap(),
            Mode::BodyCompression => "tlsrec:body-compression".parse().unwrap(),
            Mode::Random => "tlsrec:random".parse().unwrap(),
            Mode::FirstDot => "tlsrec:first-dot".parse().unwrap(),
            Mode::MidFirstLabel => "tlsrec:mid-first-label".parse().unwrap(),
            Mode::SldHead => "tlsrec:sld-head".parse().unwrap(),
            Mode::FirstTail => "tlsrec:first-tail".parse().unwrap(),
            Mode::LastHead => "tlsrec:last-head".parse().unwrap(),
            Mode::SldTail => "tlsrec:sld-tail".parse().unwrap(),
            Mode::MidLastLabel => "tlsrec:mid-last-label".parse().unwrap(),
            Mode::FirstLabel => "tlsrec:first-label".parse().unwrap(),
            Mode::FirstMidSld => "split:1,mid-sld".parse().unwrap(),
            Mode::MidSld => "split:mid-sld".parse().unwrap(),
            Mode::Sni => "split:mid-sni".parse().unwrap(),
            Mode::Split1 => "split:1".parse().unwrap(),
            Mode::Split2 => "split:2".parse().unwrap(),
            _ if selected => match &http {
                Some((_, _, choice)) => Split::http(choice.plan),
                None => policy.port_chain.as_ref().map_or(split, |chain| chain.select(port)),
            },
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
            // Driver setup and teardown may block. Do not stall the reactor.
            let socket = upstream.into_std()?;
            let (socket, attached, rx) = tokio::task::spawn_blocking(move || {
                let (attached, rx) = match hook {
                    Hook::Legacy(attach) => (attach(&socket), None),
                    Hook::Verified(attach) => {
                        let (tx, rx) = std::sync::mpsc::channel();
                        (attach(&socket, tx), Some(rx))
                    }
                };
                (socket, attached, rx)
            })
            .await?;
            upstream = AsyncTcp::from_std(socket)?;
            receipt = rx;
            match attached {
                Ok(active) => guard = Some(active),
                Err(error) => {
                    eprintln!("packet hook: {error}");
                    if let Some(selector) = adaptive {
                        selector.reset_packet(&key);
                    } else {
                        return reply(&mut client, 1, None).await;
                    }
                }
            }
        }
        if let Some(test) = &mut probe {
            test.strategy = match mode {
                Mode::Chain(_) | Mode::ChainRetry(_) => "cached/chain",
                Mode::Direct => http.as_ref().map_or("direct", |(_, _, choice)| choice.plan.name()),
                Mode::DirectRetry => "direct-retry",
                Mode::RecordOne if cached.is_some() && policy.retry_offset != 1 => "cached/tlsrec",
                Mode::RecordOne if cached.is_some() => "cached/tlsrec:1+s",
                Mode::RecordOne => "tlsrec:1+s",
                Mode::RecordThree => "tlsrec:3+s",
                Mode::RecordMulti => "tlsrec:1+s,3+s",
                Mode::RecordTailMulti => "tlsrec:end-3,end-1",
                Mode::StartMidSni => "split:sni,mid-sni",
                Mode::SniStart => "tlsrec:sni-start",
                Mode::SniLength => "tlsrec:sni-length",
                Mode::SniType => "tlsrec:sni-type",
                Mode::SniList => "tlsrec:sni-list",
                Mode::ExtensionLength => "tlsrec:extension-length",
                Mode::ExtensionStart => "tlsrec:extension-start",
                Mode::Suites => "tlsrec:suites",
                Mode::Extensions => "tlsrec:extensions",
                Mode::SessionId => "tlsrec:session-id",
                Mode::Compression => "tlsrec:compression",
                Mode::HelloBody => "tlsrec:hello-body",
                Mode::BodySni => "tlsrec:body-sni",
                Mode::BodyMidSni => "tlsrec:body-mid-sni",
                Mode::BodySniLength => "tlsrec:body-sni-length",
                Mode::BodyExtensionStart => "tlsrec:body-extension-start",
                Mode::BodySniList => "tlsrec:body-sni-list",
                Mode::BodyExtensionLength => "tlsrec:body-extension-length",
                Mode::BodySniType => "tlsrec:body-sni-type",
                Mode::BodyExtensions => "tlsrec:body-extensions",
                Mode::BodySuites => "tlsrec:body-suites",
                Mode::BodyCompression => "tlsrec:body-compression",
                Mode::Random => "tlsrec:random",
                Mode::FirstDot => "tlsrec:first-dot",
                Mode::MidFirstLabel => "tlsrec:mid-first-label",
                Mode::SldHead => "tlsrec:sld-head",
                Mode::FirstTail => "tlsrec:first-tail",
                Mode::LastHead => "tlsrec:last-head",
                Mode::SldTail => "tlsrec:sld-tail",
                Mode::MidLastLabel => "tlsrec:mid-last-label",
                Mode::FirstLabel => "tlsrec:first-label",
                Mode::FirstMidSld => "split:1,mid-sld",
                Mode::MidSld => "split:mid-sld",
                Mode::Sni => "split:mid-sni",
                Mode::Split1 => "split:1",
                Mode::Split2 => "split:2",
                Mode::Packet if guard.is_some() && disorder.is_some() => "disorder:1",
                Mode::Packet if guard.is_some() => "packet",
                Mode::PacketSni if guard.is_some() => "packet-sni",
                Mode::Packet | Mode::PacketSni => "fallback-direct",
            };
        }
        if split.enabled() {
            upstream.set_nodelay(true)?;
        }
        let mut retried = 0u8;
        let mut packet_won = false;
        let mut unconfirmed_reply = false;
        let result = async {
            reply(&mut client, 0, Some(upstream.local_addr()?)).await?;
            if let Some((routes, key, ticket)) = &route {
                routes.remember(key, addr, *ticket, failed_connect);
            }
            let explicit = [(policy.trigger, Split::retry_record(policy.retry_offset))];
            if (fallback.is_some() && cached.is_none()) || (chain && mode == Mode::Packet && guard.is_some()) {
                let attempt = torst::first_exchange(
                    &mut client, &mut upstream, &mut guard, receipt.as_mut().ok_or_else(invalid)?,
                    policy.counters.as_deref(), torst::Retry { wait: Duration::from_secs(10), shared: chain, stages: if chain { &policy.stages } else { &explicit } }, probe.as_deref_mut(),
                ).await;
                if chain && attempt.as_ref().is_err_and(|e| e.kind() == io::ErrorKind::TimedOut) {
                    if let Some(selector) = adaptive {
                        selector.finish_chain(&key, mode, expires, 0, false);
                    }
                }
                retried = attempt?;
            }
            let timed_chain = !policy.stages.is_empty() && packet.is_some()
                && matches!(mode, Mode::Direct | Mode::DirectRetry | Mode::Chain(_) | Mode::ChainRetry(_));
            let limit = adaptive.filter(|_| timed_chain || (cold && packet.is_some() && !split.enabled()))
                .map(|selector| if timed_chain && matches!(mode, Mode::DirectRetry | Mode::ChainRetry(_)) {
                    selector.cold_limit(connect_time).max(Duration::from_secs(9))
                } else if mode == Mode::DirectRetry {
                    Duration::from_secs(12)
                } else {
                    selector.cold_limit(connect_time)
                });
            let start = match (policy.race, mode, limit, policy.sni_hook) {
                (true, Mode::Direct, Some(wait), Some(hook)) => {
                    let delay = (wait / 4).max(connect_time.saturating_mul(4)).min(wait);
                    race::start(&mut client, &mut upstream, hook, policy.counters.as_deref(), delay).await?
                }
                _ => None,
            };
            let start = match start {
                Some(first) if first.failed || first.expired => {
                    let mut received = auto::Prefix::default();
                    received.cold_timeout = first.expired;
                    return Ok((first.sent, received));
                }
                other => other,
            };
            packet_won = start.as_ref().is_some_and(|first| first.packet);
            if packet_won {
                if let Some(test) = &mut probe {
                    test.packet_sent = true;
                    test.strategy = "packet-sni";
                }
            }
            let observe = http.is_some() || adaptive.is_some() || retried != 0 || cached.is_some();
            let watch_hello = cached.is_some() || matches!(mode, Mode::Chain(_) | Mode::ChainRetry(_)) || ((policy.race || !policy.stages.is_empty()) && start.is_none()
                && matches!(mode, Mode::Direct | Mode::PacketSni | Mode::DirectRetry));
            let (sent, mut received) = tcp::transfer(
                    &mut client,
                    &mut upstream,
                    &split,
                    observe.then(|| auto::Prefix::upload(watch_hello)),
                    probe.is_some(),
                    if start.is_some() { None } else { limit },
                    policy.counters.as_deref(),
                ).await;
            // The cold path already consumed ClientHello. Cached paths skip it
            // in the upload observer so cancellation cannot refresh their TTL.
            unconfirmed_reply = (start.is_some() || watch_hello)
                && auto::hello(received.bytes(), 2)
                && !race::client_continued(sent.continuation());
            if let Some(mut first) = start {
                received.first_at = first.response;
                first.sent.input_ended |= sent.input_ended;
                Ok::<_, io::Error>((first.sent, received))
            } else {
                Ok((sent, received))
            }
        }
        .await;
        if let Some(active) = guard {
            tokio::task::spawn_blocking(move || drop(active)).await?;
        }
        let confirmed = receipt.map(|rx| rx.try_recv().is_ok());
        if let Some(test) = &mut probe {
            test.packet_sent |= confirmed == Some(true);
        }
        let (sent, received) = result?;
        if let Some((cache, key, choice)) = http {
            if sent.http_request {
                let success = received.http_success();
                if (success && sent.http_effective)
                    || (!sent.input_ended && received.reset && received.bytes().is_empty())
                {
                    cache.finish(&key, choice, success);
                }
            }
            return Ok(());
        }
        if let Some(cache) = fallback {
            if (retried != 0 || (cached.is_some() && sent.sni))
                && (!auto::hello(received.bytes(), 2) || race::client_continued(sent.continuation()))
                && !(sent.input_ended && received.bytes().is_empty())
            {
                cache.finish(&key, cached, received.bytes());
            }
        }
        if let Some(test) = probe {
            if received.cold_timeout {
                test.strategy = if mode == Mode::DirectRetry {
                    "direct-retry-timeout"
                } else {
                    "direct-timeout"
                };
            } else if mode.needs_name() && !sent.sni {
                test.strategy = "fallback-direct";
            }
        }
        if let Some(selector) = adaptive {
            if !policy.stages.is_empty() {
                if received.cold_timeout {
                    if !sent.input_ended {
                        if let Some(started) = sent.first_at {
                            selector.chain_timeout(&key, mode, expires, started);
                        }
                    }
                    return Ok(());
                }
                if !unconfirmed_reply && matches!(mode, Mode::Direct | Mode::DirectRetry)
                    && auto::hello(received.bytes(), 2) && race::client_continued(sent.continuation())
                {
                    if let Some(started) = sent.first_at {
                        if selector.confirm_direct(&key, expires, started) {
                            selector.learn_latency(&sent, &received);
                        }
                        return Ok(());
                    }
                }
            }
            if chain {
                let success = auto::hello(received.bytes(), 2);
                let stage = match mode {
                    Mode::Chain(n) | Mode::ChainRetry(n) if sent.sni => n,
                    Mode::Packet if retried != 0 || confirmed == Some(true) => retried,
                    _ => return Ok(()),
                };
                if success && race::client_continued(sent.continuation()) {
                    if selector.finish_chain(&key, mode, expires, stage, true) && !unconfirmed_reply {
                        selector.learn_latency(&sent, &received);
                    }
                } else if !success && ((!sent.input_ended && received.bytes().first() != Some(&21)) || received.fatal_alert()) {
                    // A complete fatal TLS alert remains evidence after a clean FIN.
                    selector.finish_chain(&key, mode, expires, stage, false);
                }
                return Ok(());
            }
            if unconfirmed_reply {
                return Ok(());
            }
            // Long-lived streams must not renew an expired race decision.
            if policy.race && expires.is_some_and(|end| std::time::Instant::now() >= end) {
                return Ok(());
            }
            // The client may half-close and still receive a valid response.
            // Silence after a client-side cancellation is not a server fault.
            if (policy.race || !policy.stages.is_empty()) && sent.input_ended && received.bytes().is_empty() {
                return Ok(());
            }
            if cold && !packet_won && policy.stages.is_empty() {
                selector.learn_latency(&sent, &received);
            }
            if policy.race && cold && auto::hello(received.bytes(), 2) {
                if let Some(started) = sent.first_at {
                    selector.remember_race(&key, packet_won, started);
                    return Ok(());
                }
            }
            if packet_won {
                return Ok(());
            }
            if received.cold_timeout && mode == Mode::Direct {
                selector.recheck_direct(&key);
            } else if matches!(mode, Mode::Packet | Mode::PacketSni) && confirmed == Some(false) {
                let passthrough = policy.race && mode == Mode::PacketSni
                    && sent.sni && auto::hello(received.bytes(), 2);
                selector.missing_receipt(&key, passthrough);
            } else {
                let sni = sent.sni && (mode != Mode::Packet || policy.sni_hook.is_some());
                selector.update(
                    &key,
                    mode,
                    packet.is_some(),
                    sent.bytes(),
                    received.bytes(),
                    if !sni {
                        auto::Name::Missing
                    } else if let Some((first, last, edges)) = sent.labels {
                        auto::Name::Dotted(first, last, edges)
                    } else if sent.distinct_sld {
                        auto::Name::DistinctSld
                    } else {
                        auto::Name::Present
                    },
                );
            }
        }

        return Ok(());
    }
    if let Some(s) = event { s.emit(EventKind::ConnectFailed, status.into()); }
    reply(&mut client, status, None).await
}

/// Serve only local clients. One shared policy per listener.
pub fn serve(listener: TcpListener, policy: Policy) -> io::Result<()> {
    serve_with(listener, policy, Split::default())
}

pub fn serve_with(listener: TcpListener, policy: Policy, split: Split) -> io::Result<()> {
    serve_limited(listener, policy, split, 64)
}

/// Limit concurrent TCP sessions and UDP associations together.
pub fn serve_limited(
    listener: TcpListener,
    policy: Policy,
    split: Split,
    limit: usize,
) -> io::Result<()> {
    run_server(listener, Settings { policy: Arc::new(policy), split, limit }, None)
}

#[derive(Clone)]
struct Settings {
    policy: Arc<Policy>,
    split: Split,
    limit: usize,
}

struct Control {
    settings: Arc<std::sync::RwLock<Settings>>,
    ready: std::sync::mpsc::Sender<()>,
    stop: tokio::sync::oneshot::Receiver<()>,
}

fn run_server(
    listener: TcpListener, initial: Settings,
    control: Option<Control>,
) -> io::Result<()> {
    if !(1..=ServeConfig::MAX_SESSIONS).contains(&initial.limit) || !listener.local_addr()?.ip().is_loopback() {
        return Err(invalid());
    }
    // On Windows and macOS give each worker its own I/O driver. Keep fixed
    // bounds for workers, blocking jobs and admitted connections.
    let drivers = if cfg!(windows) {
        4
    } else if cfg!(target_os = "macos") {
        2
    } else {
        1
    };
    #[cfg(feature="tcp-profile")]
    let drivers = std::env::var("PROFILE_DRIVERS").ok().and_then(|s|s.parse::<usize>().ok()).filter(|n|(1..=8).contains(n)).unwrap_or(drivers);
    let runtimes = (0..drivers)
        .map(|_| {
            tokio::runtime::Builder::new_multi_thread()
                .worker_threads((2 / drivers).max(1))
                .max_blocking_threads((4 / drivers).max(1))
                .enable_all()
                .build()
        })
        .collect::<io::Result<Vec<_>>>()?;
    let mut next = 0;
    let mut batch = 0usize;
    let settings = control.as_ref().map(|c| c.settings.clone());
    let slots = Arc::new(());
    let mut accept = match control {
        Some(Control { ready, mut stop, .. }) => {
            listener.set_nonblocking(true)?;
            let runtime = &runtimes[0];
            let _guard = runtime.enter();
            let socket = tokio::net::TcpListener::from_std(listener)?;
            if let Some(c) = &initial.policy.counters { c.events.push(0, EventKind::Started, 0); }
            ready.send(()).map_err(|_| invalid())?;
            Box::new(move || runtime.block_on(async {
                tokio::select! {
                    biased;
                    _ = &mut stop => Ok(None),
                    result = socket.accept() => Ok(Some(result?.0.into_std()?)),
                }
            })) as Box<dyn FnMut() -> io::Result<Option<TcpStream>> + '_>
        }
        None => Box::new(move || Ok(Some(listener.accept()?.0))),
    };
    while let Some(stream) = accept()? {
        // Keep the read lock through admission so the reload event separates generations.
        let guard = settings.as_ref().map(|s| s.read().unwrap_or_else(|e| e.into_inner()));
        let current = guard.as_deref().unwrap_or(&initial);
        let Settings { policy, split, limit } = current;
        let active = Arc::strong_count(&slots) - 1;
        if active >= *limit {
            if let Some(stats) = &policy.counters {
                stats.events.push(0, EventKind::Limit, 0);
                stats.rejected_limit.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
            }
            continue;
        }
        let rules = Arc::clone(policy);
        let plan = split.clone();
        stream.set_nonblocking(true)?;
        let slot = Arc::clone(&slots);
        let runtime = &runtimes[next];
        // Spread the first busy transfers. Cluster later accepts so that a
        // burst of small requests does not wake all four reactors per group.
        if active < 8 {
            next = (next + 1) % drivers;
            batch = 0;
        } else {
            batch += 1;
            if batch == 16 {
                next = (next + 1) % drivers;
                batch = 0;
            }
        }
        let session = policy.counters.as_ref().map(stats::Counters::admit);
        drop(guard);
        runtime.spawn(async move {
            let result = match AsyncTcp::from_std(stream) {
                Ok(client) => relay(client, &rules, plan, 443, None, Some(&rules), session.as_ref()).await,
                Err(error) => Err(error),
            };
            if let (Some(s), Err(error)) = (&session, result) {
                let code = match error.kind() {
                    io::ErrorKind::InvalidInput | io::ErrorKind::InvalidData => 1,
                    io::ErrorKind::TimedOut => 2,
                    io::ErrorKind::UnexpectedEof => 3,
                    _ => 4,
                };
                s.emit(EventKind::SessionError, code);
            }
            drop(slot);
            drop(session);
        });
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
    fn run(data: &[u8]) -> (Option<Request>, Vec<u8>) {
        let mut s = tokio::io::join(data, Vec::new());
        let target = tokio::runtime::Builder::new_current_thread().build().unwrap()
            .block_on(handshake(&mut s, &Policy::parse("deny.test").unwrap())).unwrap();
        let (remaining, output) = s.into_inner();
        assert!(remaining.is_empty());
        (target, output)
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
