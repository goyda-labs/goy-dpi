//! First HTTP/1 request only. Never replay requests or retain header values.
use std::{
    collections::HashMap,
    sync::Mutex,
    time::{Duration, Instant},
};

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum Plan {
    Direct,
    LowerHost,
    SplitHost,
    SplitMethod,
    HostOrder,
    HostSpace,
    TargetEscapeCase,
    PaceHead,
    ExplicitAccept,
    EscapePath,
    AbsoluteTarget,
}

impl Plan {
    pub fn name(self) -> &'static str {
        match self {
            Self::Direct => "direct",
            Self::LowerHost => "http:lower-host",
            Self::SplitHost => "http:split-host",
            Self::SplitMethod => "http:split-method",
            Self::HostOrder => "http:host-order",
            Self::HostSpace => "http:host-space",
            Self::TargetEscapeCase => "http:target-escape-case",
            Self::PaceHead => "http:pace-head",
            Self::ExplicitAccept => "http:explicit-accept",
            Self::EscapePath => "http:escape-path",
            Self::AbsoluteTarget => "http:absolute-target",
        }
    }

    // Err means incomplete. Only accept one plain Host field and origin-form GET/HEAD.
    pub fn position(self, data: &[u8]) -> Result<Option<usize>, ()> {
        let data = &data[..data.len().min(8192)];
        if ![b"GET /".as_slice(), b"HEAD /"]
            .iter()
            .any(|m| m.starts_with(data) || data.starts_with(m))
        {
            return Ok(None);
        }
        let Some(end) = data.windows(4).position(|w| w == b"\r\n\r\n") else {
            return if data.len() < 8192 { Err(()) } else { Ok(None) };
        };
        let Ok(head) = std::str::from_utf8(&data[..end]) else {
            return Ok(None);
        };
        let mut lines = head.split("\r\n");
        let request = lines.next().unwrap_or_default();
        if !request.ends_with(" HTTP/1.1")
            || request.bytes().filter(|&b| b == b' ').count() != 2
            || !request.bytes().all(|b| b == b' ' || b.is_ascii_graphic())
        {
            return Ok(None);
        }
        let mut offset = request.len() + 2;
        let mut host = None;
        for line in lines {
            let Some((key, raw)) = line.split_once(':') else {
                return Ok(None);
            };
            if key.is_empty()
                || !key.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-')
                || raw.bytes().any(|b| b.is_ascii_control() && b != b'\t')
            {
                return Ok(None);
            }
            if key.eq_ignore_ascii_case("host") {
                let value = raw.trim_matches([' ', '\t']);
                if host.is_some()
                    || value.is_empty()
                    || !value
                        .bytes()
                        .all(|b| b.is_ascii_alphanumeric() || b".-:[]".contains(&b))
                {
                    return Ok(None);
                }
                let leading = raw.len() - raw.trim_start_matches([' ', '\t']).len();
                host = Some(match self {
                    Self::Direct | Self::LowerHost | Self::HostOrder | Self::HostSpace | Self::TargetEscapeCase | Self::ExplicitAccept | Self::EscapePath | Self::AbsoluteTarget => offset,
                    Self::SplitMethod => 1,
                    Self::PaceHead => request.len() + 2,
                    Self::SplitHost => offset + 5 + leading + value.len() / 2,
                });
            }
            offset += line.len() + 2;
        }
        Ok(host)
    }
}

pub(crate) const HEAD_PAUSE: Duration = Duration::from_millis(5);

const TTL: Duration = Duration::from_secs(900);

#[derive(Clone, Copy)]
pub(crate) struct Choice {
    pub plan: Plan,
    until: Instant,
    generation: u64,
}

struct Entry {
    choice: Choice,
    // A concurrent success may undo just one unconfirmed reset.
    predecessor: Option<u64>,
}

#[derive(Default)]
struct Table {
    entries: HashMap<String, Entry>,
    generation: u64,
}

impl Table {
    fn choice(&mut self, plan: Plan, until: Instant) -> Choice {
        self.generation = self.generation.wrapping_add(1);
        Choice {
            plan,
            until,
            generation: self.generation,
        }
    }
}

#[derive(Default)]
pub(crate) struct Cache(Mutex<Table>);

impl Cache {
    pub fn select(&self, key: &str) -> Choice {
        let mut table = self.0.lock().unwrap();
        let now = Instant::now();
        if let Some(entry) = table.entries.get(key) {
            if entry.choice.until > now {
                return entry.choice;
            }
        }
        let choice = table.choice(Plan::Direct, now + TTL);
        if table.entries.len() >= 512 {
            table.entries.retain(|_, entry| entry.choice.until > now);
            if table.entries.len() >= 512 {
                // Prefer dropping a direct entry to losing a learned fallback.
                let oldest = table
                    .entries
                    .iter()
                    .min_by_key(|(_, entry)| {
                        (entry.choice.plan != Plan::Direct, entry.choice.until)
                    })
                    .map(|(key, _)| key.clone());
                if let Some(oldest) = oldest {
                    table.entries.remove(&oldest);
                }
            }
        }
        table.entries.insert(
            key.to_owned(),
            Entry {
                choice,
                predecessor: None,
            },
        );
        choice
    }

    pub fn finish(&self, key: &str, previous: Choice, success: bool) {
        let mut table = self.0.lock().unwrap();
        let now = Instant::now();
        let Some(entry) = table.entries.get(key) else {
            return;
        };
        if previous.until <= now || entry.choice.until <= now {
            return;
        }
        if entry.choice.generation != previous.generation
            && !(success && entry.predecessor == Some(previous.generation))
        {
            return;
        }
        let next = if success {
            // Invalidate outstanding resets without renewing the winning TTL.
            table.choice(previous.plan, previous.until)
        } else {
            let plan = match previous.plan {
                Plan::Direct => Plan::LowerHost,
                Plan::LowerHost => Plan::SplitHost,
                Plan::SplitHost => Plan::SplitMethod,
                Plan::SplitMethod => Plan::HostOrder,
                Plan::HostOrder => Plan::HostSpace,
                Plan::HostSpace => Plan::TargetEscapeCase,
                Plan::TargetEscapeCase => Plan::PaceHead,
                Plan::PaceHead => Plan::ExplicitAccept,
                Plan::ExplicitAccept => Plan::EscapePath,
                Plan::EscapePath => Plan::AbsoluteTarget,
                Plan::AbsoluteTarget => Plan::Direct,
            };
            table.choice(plan, now + TTL)
        };
        if let Some(entry) = table.entries.get_mut(key) {
            *entry = Entry {
                choice: next,
                predecessor: (!success).then_some(previous.generation),
            };
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn only_complete_unambiguous_requests() {
        let data = b"GET / HTTP/1.1\r\nX: Host: bad\r\nhOsT: example.org\r\n\r\n";
        for n in 1..data.len() {
            assert_eq!(Plan::LowerHost.position(&data[..n]), Err(()));
        }
        let pos = Plan::LowerHost.position(data).unwrap().unwrap();
        assert_eq!(&data[pos..pos + 4], b"hOsT");
        assert_eq!(Plan::SplitHost.position(data), Ok(Some(pos + 11)));
        for bad in [
            "Host: a\r\nHost: b",
            " Host: x",
            "Host : x",
            "Host:",
            "Host: a b",
            "Other: Host: x",
        ] {
            let raw = format!("GET / HTTP/1.1\r\n{bad}\r\n\r\n");
            assert_eq!(Plan::LowerHost.position(raw.as_bytes()), Ok(None));
        }
    }
    #[test]
    fn success_beats_overlapping_resets_without_extending_ttl() {
        for first in [true, false] {
            let cache = Cache::default();
            let old = cache.select("h");
            cache.finish("h", old, first);
            cache.finish("h", old, !first);
            let kept = cache.select("h");
            assert_eq!(kept.plan, Plan::Direct);
            assert_eq!(kept.until, old.until);
            cache.finish("h", kept, false);
            cache.finish("h", old, true);
            assert_eq!(cache.select("h").plan, Plan::LowerHost);
        }
    }

    #[test]
    fn bounded_cache_preserves_fallbacks_and_ignores_evicted_results() {
        let cache = Cache::default();
        let initial = cache.select("saved");
        cache.finish("saved", initial, false);
        let old = cache.select("oldest");
        for i in 0..511 {
            cache.select(&i.to_string());
        }
        assert_eq!(cache.0.lock().unwrap().entries.len(), 512);
        assert_eq!(cache.select("saved").plan, Plan::LowerHost);
        cache.finish("oldest", old, false);
        assert_eq!(cache.select("oldest").plan, Plan::Direct);
    }

    #[test]
    fn parallel_resets_advance_once() {
        let cache = Cache::default();
        for plan in [
            Plan::LowerHost,
            Plan::SplitHost,
            Plan::SplitMethod,
            Plan::HostOrder,
            Plan::HostSpace,
            Plan::TargetEscapeCase,
            Plan::PaceHead,
            Plan::ExplicitAccept,
            Plan::EscapePath,
            Plan::AbsoluteTarget,
            Plan::Direct,
        ] {
            let old = cache.select("h");
            cache.finish("h", old, false);
            cache.finish("h", old, false);
            assert_eq!(cache.select("h").plan, plan);
            assert_eq!(cache.select("other").plan, Plan::Direct);
        }
    }
}
