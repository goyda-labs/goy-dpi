//! Shared serve configuration. Parsing does not open sockets or access drivers.
use crate::Split;
use std::str::FromStr;

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Plan {
    Stream(Split),
    Auto,
    Packet,
    PacketSni,
    AutoPacket,
}

impl FromStr for Plan {
    type Err = &'static str;

    fn from_str(raw: &str) -> Result<Self, Self::Err> {
        Ok(match raw {
            "auto" => Self::Auto,
            "packet" => Self::Packet,
            "packet-sni" => Self::PacketSni,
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
                        .filter(|n| (1..=128).contains(n))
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
