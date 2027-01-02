//! Shared serve configuration. Parsing does not open sockets or access drivers.
use crate::Split;
use std::str::FromStr;

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum Trigger {
    #[default]
    Torst,
    Reset,
    Timeout,
}

impl Trigger {
    pub(crate) fn accepts(self, error: std::io::ErrorKind) -> bool {
        use std::io::ErrorKind::{ConnectionReset, TimedOut};
        matches!((self, error), (Self::Torst | Self::Reset, ConnectionReset)
            | (Self::Torst | Self::Timeout, TimedOut))
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Plan {
    Stream(Split),
    Auto,
    AutoQuic,
    AutoUdp,
    AutoConnect,
    AutoDual,
    AutoHybrid,
    AutoDns,
    Packet,
    PacketSni,
    AutoPacket,
    AutoPacketFast,
    AutoPacketRace,
    Disorder,
    DisorderTorst,
    DisorderChain(Trigger, u8),
    AutoChain(Vec<(Trigger, u8)>),
    AutoRecords(Vec<(Trigger, Split)>),
}

impl Plan {
    pub fn requires_driver(&self) -> bool {
        matches!(self, Self::Packet | Self::PacketSni | Self::AutoPacket | Self::AutoPacketFast | Self::AutoPacketRace | Self::Disorder | Self::DisorderTorst | Self::DisorderChain(..) | Self::AutoChain(_) | Self::AutoRecords(_))
    }
}

impl FromStr for Plan {
    type Err = &'static str;

    fn from_str(raw: &str) -> Result<Self, Self::Err> {
        Ok(match raw {
            "disorder:1" => Self::Disorder,
            "disorder:1/torst/tlsrec:1+s" => Self::DisorderTorst,
            s if s.starts_with("disorder:1/") => {
                let (event, position) = s["disorder:1/".len()..].split_once("/tlsrec:")
                    .ok_or("expected trigger and TLS record plan")?;
                let trigger = match event {
                    "torst" => Trigger::Torst,
                    "reset" => Trigger::Reset,
                    "timeout" => Trigger::Timeout,
                    _ => return Err("unsupported retry condition"),
                };
                let n = crate::split::record_offset(position).ok_or("invalid fallback offset")?;
                Self::DisorderChain(trigger, n as u8)
            }
            s if s.starts_with("auto-chain:") => {
                let mut stages = Vec::new();
                let mut singles = Vec::new();
                for step in s["auto-chain:".len()..].split(',') {
                    let (event, pos) = step.split_once('=').ok_or("expected trigger=N+s")?;
                    let trigger = match event {
                        "torst" => Trigger::Torst,
                        "reset" => Trigger::Reset,
                        "timeout" => Trigger::Timeout,
                        _ => return Err("unsupported retry condition"),
                    };
                    if pos.len() > 119 {
                        return Err("invalid stage length");
                    }
                    let plan: Split = format!("tlsrec:{}", pos.replace('/', ",")).parse()?;
                    if !plan.retry_positions() || stages.len() >= 4 || stages.iter().any(|(_, old)| old == &plan) {
                        return Err("expected up to four distinct SNI plans");
                    }
                    if let Some(n) = crate::split::record_offset(pos) {
                        singles.push((trigger, n as u8));
                    }
                    stages.push((trigger, plan));
                }
                if singles.len() == stages.len() { Self::AutoChain(singles) } else { Self::AutoRecords(stages) }
            }
            "auto" => Self::Auto,
            "auto-quic" => Self::AutoQuic,
            "auto-udp" => Self::AutoUdp,
            "auto-connect" => Self::AutoConnect,
            "auto-dual" => Self::AutoDual,
            "auto-hybrid" => Self::AutoHybrid,
            "auto-dns" => Self::AutoDns,
            "packet" => Self::Packet,
            "packet-sni" => Self::PacketSni,
            "auto-packet-race" => Self::AutoPacketRace,
            "auto-packet-fast" => Self::AutoPacketFast,
            "auto-packet" => Self::AutoPacket,
            other => Self::Stream(other.parse()?),
        })
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ServeConfig {
    pub port: u16,
    pub plan: Plan,
    pub quic_pair: bool,
    pub max_sessions: usize,
}

impl ServeConfig {
    pub const MAX_SESSIONS: usize = 128;

    /// Port zero requests an ephemeral port. Options may follow the plan in either order.
    pub fn parse(port: &str, args: &[&str]) -> Result<Self, &'static str> {
        let mut rest = args.iter().copied().peekable();
        let plan = match rest.peek() {
            Some(s) if !s.starts_with("--") => rest.next().unwrap().parse()?,
            _ => Plan::Stream(Split::default()),
        };
        let mut limit = None;
        let mut quic_pair = false;
        while let Some(flag) = rest.next() {
            match flag {
                "--quic-pair" if !quic_pair => quic_pair = true,
                "--max-sessions" if limit.is_none() => {
                    let n = rest.next().and_then(|v| v.parse::<usize>().ok())
                        .filter(|n| (1..=Self::MAX_SESSIONS).contains(n))
                        .ok_or("expected 1..=128 sessions")?;
                    limit = Some(n);
                }
                "--quic-pair" | "--max-sessions" => return Err("duplicate serve option"),
                _ => return Err("unknown serve option"),
            }
        }
        Ok(Self {
            port: port.parse().map_err(|_| "invalid port")?,
            plan,
            quic_pair,
            max_sessions: limit.unwrap_or(64),
        })
    }
}

impl ServeConfig {
    pub fn from_profile(text: &str) -> Result<Self, String> {
        if text.len() > crate::api::MAX_PROFILE_BYTES {
            return Err("profile exceeds 16 KiB".into());
        }
        let mut fields = std::collections::BTreeMap::new();
        for (i, line) in text.trim_start_matches('\u{feff}').lines().enumerate() {
            let line = line.trim();
            if line.is_empty() || line.starts_with('#') { continue; }
            let err = |why: &str| format!("profile line {}: {why}", i+1);
            let (key, value) = line.split_once('=').ok_or_else(|| err("expected key=value"))?;
            let (key, value) = (key.trim(), value.trim());
            if !matches!(key, "version" | "plan" | "port" | "max_sessions" | "quic_pair") {
                return Err(err("unknown key"));
            }
            if value.is_empty() { return Err(err("missing value")); }
            if fields.insert(key, value).is_some() { return Err(err("duplicate key")); }
        }
        let field = |key: &str| fields.get(key).copied().ok_or_else(|| format!("missing {key}"));
        if field("version")? != "1" { return Err("unsupported profile version".into()); }
        let plan = field("plan")?;
        if plan.starts_with("--") { return Err("invalid plan".into()); }
        let mut args = vec![plan];
        if let Some(&limit) = fields.get("max_sessions") {
            args.extend(["--max-sessions", limit]);
        }
        match fields.get("quic_pair").copied() {
            Some("true") => args.push("--quic-pair"),
            Some("false") | None => (),
            _ => return Err("quic_pair must be true or false".into()),
        }
        Self::parse(field("port")?, &args).map_err(String::from)
    }

    /// Check OS support without opening sockets or loading the Windows driver.
    pub fn check_platform(&self) -> Result<(), &'static str> {
        if self.plan.requires_driver()
            && !cfg!(all(target_os = "windows", target_arch = "x86_64"))
        {
            return Err("packet modes require Windows x64");
        }
        Ok(())
    }
}
