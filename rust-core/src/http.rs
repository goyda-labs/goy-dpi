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
}

impl Plan {
    pub fn name(self) -> &'static str {
        match self {
            Self::Direct => "direct",
            Self::LowerHost => "http:lower-host",
            Self::SplitHost => "http:split-host",
            Self::SplitMethod => "http:split-method",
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
                    Self::Direct | Self::LowerHost => offset,
                    Self::SplitMethod => 1,
                    Self::SplitHost => offset + 5 + leading + value.len() / 2,
                });
            }
            offset += line.len() + 2;
        }
        Ok(host)
    }
}

#[derive(Default)]
pub(crate) struct Cache(Mutex<HashMap<String, (Plan, Instant)>>);

impl Cache {
    pub fn select(&self, key: &str) -> (Plan, Option<Instant>) {
        let mut table = self.0.lock().unwrap();
        if let Some(&(plan, until)) = table.get(key) {
            if until > Instant::now() {
                return (plan, Some(until));
            }
            table.remove(key);
        }
        (Plan::Direct, None)
    }

    // Only an upstream TCP reset before any response changes the next connection.
    pub fn reset(&self, key: String, previous: (Plan, Option<Instant>)) {
        let mut table = self.0.lock().unwrap();
        if table
            .get(&key)
            .map(|&(p, t)| (p, Some(t)))
            .unwrap_or((Plan::Direct, None))
            != previous
        {
            return;
        }
        let next = match previous.0 {
            Plan::Direct => Plan::LowerHost,
            Plan::LowerHost => Plan::SplitHost,
            Plan::SplitHost => Plan::SplitMethod,
            Plan::SplitMethod => Plan::Direct,
        };
        if table.len() >= 512 && !table.contains_key(&key) {
            table.retain(|_, (_, end)| *end > Instant::now());
            if table.len() >= 512 {
                return;
            }
        }
        table.insert(key, (next, Instant::now() + Duration::from_secs(900)));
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
    fn parallel_resets_advance_once() {
        let cache = Cache::default();
        for plan in [
            Plan::LowerHost,
            Plan::SplitHost,
            Plan::SplitMethod,
            Plan::Direct,
        ] {
            let old = cache.select("h");
            cache.reset("h".into(), old);
            cache.reset("h".into(), old);
            assert_eq!(cache.select("h").0, plan);
            assert_eq!(cache.select("other").0, Plan::Direct);
        }
    }
}
