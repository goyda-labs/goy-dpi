use std::{
    collections::HashMap,
    sync::Mutex,
    time::{Duration, Instant},
};

#[derive(Clone, Copy, PartialEq, Debug)]
pub(crate) enum Mode {
    Chain(u8),
    ChainRetry(u8),
    Direct,
    DirectRetry,
    Sni,
    MidSld,
    FirstMidSld,
    RecordOne,
    RecordThree,
    RecordMulti,
    RecordTailMulti,
    StartMidSni,
    SniStart,
    SniLength,
    SniType,
    SniList,
    ExtensionLength,
    ExtensionStart,
    Suites,
    Extensions,
    SessionId,
    Compression,
    HelloBody,
    BodySni,
    BodyMidSni,
    BodySniLength,
    BodyExtensionStart,
    BodySniList,
    BodyExtensionLength,
    BodySniType,
    BodyExtensions,
    BodySuites,
    BodyCompression,
    Random,
    FirstDot,
    FirstLabel,
    MidFirstLabel,
    MidLastLabel,
    SldHead,
    SldTail,
    FirstTail,
    LastHead,
    Split1,
    Split2,
    Packet,
    PacketSni,
}

#[derive(Clone, Copy, PartialEq)]
pub(crate) enum Name {
    Missing,
    Present,
    DistinctSld,
    Dotted(usize, usize, bool),
}

impl Mode {
    pub(crate) fn needs_name(self) -> bool {
        matches!(self, Self::Sni | Self::MidSld | Self::FirstMidSld | Self::RecordOne | Self::RecordThree | Self::RecordMulti | Self::RecordTailMulti | Self::StartMidSni | Self::SniStart | Self::SniLength | Self::SniType | Self::SniList | Self::ExtensionLength | Self::ExtensionStart | Self::Suites | Self::Extensions | Self::SessionId | Self::Compression | Self::HelloBody | Self::BodySni | Self::BodyMidSni | Self::BodySniLength | Self::BodyExtensionStart | Self::BodySniList | Self::BodyExtensionLength | Self::BodySniType | Self::BodyExtensions | Self::BodySuites | Self::BodyCompression | Self::Random | Self::FirstDot | Self::FirstLabel | Self::MidFirstLabel | Self::MidLastLabel | Self::SldHead | Self::SldTail | Self::FirstTail | Self::LastHead)
    }
}

struct Entry {
    // Successful reuse protects this plan against overlapping timers without
    // changing the original cache expiration.
    last_hit: Option<Instant>,
    mode: Mode,
    when: Instant,
    confirmed: bool,
}

#[derive(Default)]
pub(crate) struct Selector {
    pub http: crate::http::Cache,
    entries: Mutex<HashMap<String, Entry>>,
    early_sni: bool,
    chain: bool,
    // Per policy, no destination identifiers. Keep the slowest recent sample
    // so one fast local endpoint cannot immediately shrink the next budget.
    latency: Mutex<std::collections::VecDeque<(Instant, Duration)>>,
}

impl Selector {
    pub fn with_chain() -> Self {
        Self { chain: true, ..Self::default() }
    }

    // Only the generation which selected the packet stage may commit a result.
    pub fn finish_chain(&self, host: &str, mode: Mode, expiry: Option<Instant>, stage: u8, success: bool) -> bool {
        let mut table = self.entries.lock().unwrap();
        let Some(entry) = table.get_mut(host) else { return false };
        let end = entry.when + Duration::from_secs(900);
        let concurrent_hit = success && mode == Mode::Chain(stage)
            && entry.mode == Mode::ChainRetry(stage);
        if (!concurrent_hit && entry.mode != mode) || expiry != Some(end) || Instant::now() >= end {
            return false;
        }
        let next = if !success { Mode::Sni } else if stage == 0 { Mode::Packet } else { Mode::Chain(stage) };
        if success && mode == next && matches!(mode, Mode::Chain(_)) {
            entry.last_hit = Some(Instant::now());
            entry.mode = next;
            entry.confirmed = true;
            return true;
        }
        if success && entry.confirmed && entry.mode == next {
            return true;
        }
        entry.last_hit = None;
        entry.mode = next;
        entry.confirmed = success;
        entry.when = Instant::now();
        success
    }

    // A group of simultaneous short deadlines counts as one failure. Only a
    // later connection selected in retry mode can invalidate the saved plan.
    pub fn chain_timeout(&self, host: &str, mode: Mode, expiry: Option<Instant>, started: Instant) {
        let mut table = self.entries.lock().unwrap();
        let now = Instant::now();
        if !self.chain || !expiry.is_some_and(|end| end > now) {
            return;
        }
        let next = match mode {
            Mode::Direct => Mode::DirectRetry,
            Mode::DirectRetry => Mode::Packet,
            Mode::Chain(n) => Mode::ChainRetry(n),
            Mode::ChainRetry(_) => Mode::Sni,
            _ => return,
        };
        if let Some(entry) = table.get_mut(host) {
            if entry.last_hit.is_some_and(|hit| hit >= started) {
                return;
            }
            if entry.mode == mode && expiry == Some(entry.when + Duration::from_secs(900)) {
                entry.mode = next;
                entry.confirmed = false;
            }
        } else if mode == Mode::Direct {
            Self::insert(&mut table, host, Entry { last_hit: None, mode: next, when: now, confirmed: false });
        }
    }

    // A cold direct has no entry until the first result. A warm direct has
    // the same expiry as its pending retry. Never replace a different plan.
    pub fn confirm_direct(&self, host: &str, expiry: Option<Instant>, started: Instant) -> bool {
        let mut table = self.entries.lock().unwrap();
        let now = Instant::now();
        if !self.chain || !expiry.is_some_and(|end| end > now) {
            return false;
        }
        if let Some(entry) = table.get(host) {
            let cold_overlap = entry.mode == Mode::DirectRetry
                && entry.last_hit.is_none() && entry.when >= started;
            if !matches!(entry.mode, Mode::Direct | Mode::DirectRetry)
                || (!cold_overlap && expiry != Some(entry.when + Duration::from_secs(900)))
            {
                return false;
            }
        }
        Self::insert(&mut table, host, Entry {
            last_hit: Some(now), mode: Mode::Direct, confirmed: true, when: now,
        });
        true
    }

    pub fn cold_limit(&self, connect: Duration) -> Duration {
        let recent = self.latency.lock().unwrap();
        let peak = recent.iter()
            .filter(|(at, _)| at.elapsed() < Duration::from_secs(300))
            .map(|(_, elapsed)| *elapsed)
            .max();
        let budget = peak.map_or(Duration::from_secs(if self.chain { 4 } else { 6 }), |t| t.saturating_mul(2));
        connect.saturating_mul(6).max(budget)
            .clamp(Duration::from_secs(4), Duration::from_secs(12))
    }

    pub fn learn_latency(&self, sent: &Prefix, received: &Prefix) {
        if let (Some(start), Some(end)) = (sent.first_at, received.first_at) {
            if hello(received.bytes(), 2) && end >= start {
                let mut recent = self.latency.lock().unwrap();
                if recent.len() == 8 {
                    recent.pop_front();
                }
                recent.push_back((end, end - start));
            }
        }
    }

    pub fn early_packet_sni() -> Self {
        Self { early_sni: true, ..Self::default() }
    }

    #[cfg(test)]
    pub fn choose(&self, host: &str) -> Mode {
        self.selection(host).0
    }

    // Decide under the same lock whether this is an uncached fast attempt.
    #[cfg(test)]
    fn selection(&self, host: &str) -> (Mode, bool) {
        let (mode, cold, _) = self.select_until(host);
        (mode, cold)
    }

    pub fn select_until(&self, host: &str) -> (Mode, bool, Option<Instant>) {
        const TTL: Duration = Duration::from_secs(900);
        let mut table = self.entries.lock().unwrap();
        if let Some(entry) = table.get(host) {
            if entry.when.elapsed() < TTL {
                return (entry.mode, entry.mode == Mode::DirectRetry, Some(entry.when + TTL));
            }
            table.remove(host);
        }
        (Mode::Direct, self.early_sni, Some(Instant::now() + TTL))
    }
    // Only the first outstanding cold attempt may request a recheck. Never
    // overwrite a success or promote a second concurrent timeout to a failure.
    pub fn recheck_direct(&self, host: &str) {
        let mut table = self.entries.lock().unwrap();
        if self.early_sni && !table.contains_key(host) {
            Self::insert(&mut table, host, Entry {
                last_hit: None,
                mode: Mode::DirectRetry,
                when: Instant::now(),
                confirmed: false,
            });
        }
    }

    // On overlapping cold connections, prefer a successful direct response
    // over a reserve that completed first. A late reserve never demotes direct.
    pub fn remember_race(&self, host: &str, packet: bool, started: Instant) {
        let mut table = self.entries.lock().unwrap();
        let winner = Entry {
            last_hit: None,
            mode: if packet { Mode::PacketSni } else { Mode::Direct },
            when: Instant::now(),
            confirmed: true,
        };
        match table.get_mut(host) {
            None => Self::insert(&mut table, host, winner),
            Some(entry) if entry.when >= started
                && (entry.mode == Mode::DirectRetry || (!packet && entry.mode == Mode::PacketSni)) =>
            {
                *entry = winner;
            }
            _ => {}
        }
    }

    pub fn reset_packet(&self, host: &str) {
        self.missing_receipt(host, false);
    }

    pub fn missing_receipt(&self, host: &str, successful_passthrough: bool) {
        let mut table = self.entries.lock().unwrap();
        if self.early_sni {
            if let Some(entry) = table.get_mut(host) {
                if entry.mode == Mode::PacketSni {
                    // A successful unmodified stream proves nothing about the
                    // cached packet strategy. Keep its original expiry.
                    if successful_passthrough && entry.confirmed {
                        return;
                    }
                    entry.mode = Mode::Sni;
                    entry.confirmed = false;
                    entry.when = Instant::now();
                    return;
                }
            }
        }
        if table
            .get(host)
            .is_some_and(|entry| matches!(entry.mode, Mode::Packet | Mode::PacketSni))
        {
            table.remove(host);
        }
    }

    #[cfg(test)]
    fn observe(&self, host: &str, mode: Mode, packet: bool, sent: &[u8], received: &[u8]) {
        self.update(host, mode, packet, sent, received, Name::Missing);
    }

    pub fn update(
        &self,
        host: &str,
        mode: Mode,
        packet: bool,
        sent: &[u8],
        received: &[u8],
        name: Name,
    ) {
        let sni = name != Name::Missing;
        // Learn only from TLS handshakes, never from arbitrary application data.
        if !hello(sent, 1) && !(sni && sent.starts_with(&[22, 3])) {
            return;
        }
        let success = hello(received, 2);
        let alert = matches!(received, [21, 3, 0..=3, 0, 2, 2, ..]);
        let missed = mode.needs_name() && !sni;
        if !missed && !success && !received.is_empty() && !alert {
            return;
        }
        let mut table = self.entries.lock().unwrap();
        let mut existing = table.get_mut(host);
        if existing.as_ref().map_or(Mode::Direct, |v| v.mode) != mode {
            return;
        }
        // One silent disconnect can be a transient network failure.
        // A fatal TLS alert, however, advances immediately.
        if !missed && received.is_empty() {
            if let Some(entry) = existing.as_mut() {
                if entry.confirmed {
                    entry.confirmed = false;
                    return;
                }
            }
        }
        let mode = if mode == Mode::DirectRetry { Mode::Direct } else { mode };
        let next = if missed {
            if success {
                Mode::Direct
            } else {
                Mode::Split1
            }
        } else if success {
            mode
        } else {
            // A two-byte label puts the next label at offset 3, already tried.
            // Advance past it only on failure, preserving the actual winning mode.
            let mode = match (mode, name) {
                (Mode::FirstDot, Name::Dotted(2, _, _)) => Mode::FirstLabel,
                _ => mode,
            };
            match mode {
                Mode::Direct if sni && packet && self.chain => Mode::Packet,
                Mode::Direct if sni && packet && self.early_sni => Mode::PacketSni,
                Mode::PacketSni if self.early_sni && sni => Mode::Sni,
                Mode::PacketSni if self.early_sni => Mode::Split1,
                Mode::Direct if sni => Mode::Sni,
                Mode::Sni if name == Name::DistinctSld => Mode::MidSld,
                Mode::MidSld => Mode::FirstMidSld,
                Mode::Sni | Mode::FirstMidSld => Mode::RecordOne,
                Mode::RecordOne => Mode::RecordThree,
                Mode::RecordThree if matches!(name, Name::Dotted(..)) => Mode::RecordMulti,
                Mode::RecordMulti => Mode::RecordTailMulti,
                Mode::RecordTailMulti => Mode::StartMidSni,
                Mode::StartMidSni => Mode::SniStart,
                Mode::SniStart => Mode::SniLength,
                Mode::SniLength => Mode::SniType,
                Mode::SniType => Mode::SniList,
                Mode::SniList => Mode::ExtensionLength,
                Mode::ExtensionLength => Mode::ExtensionStart,
                Mode::ExtensionStart => Mode::Suites,
                Mode::Suites => Mode::Extensions,
                Mode::Extensions => Mode::SessionId,
                Mode::SessionId => Mode::Compression,
                Mode::Compression => Mode::HelloBody,
                Mode::HelloBody => Mode::BodySni,
                Mode::BodySni => Mode::BodyMidSni,
                Mode::BodyMidSni => Mode::BodySniLength,
                Mode::BodySniLength => Mode::BodyExtensionStart,
                Mode::BodyExtensionStart => Mode::BodySniList,
                Mode::BodySniList => Mode::BodyExtensionLength,
                Mode::BodyExtensionLength => Mode::BodySniType,
                Mode::BodySniType => Mode::BodyExtensions,
                Mode::BodyExtensions => Mode::BodySuites,
                Mode::BodySuites => Mode::BodyCompression,
                Mode::BodyCompression => Mode::Random,
                Mode::Random if matches!(name, Name::Dotted(1 | 3, _, _)) => Mode::FirstLabel,
                Mode::Random => Mode::FirstDot,
                Mode::FirstDot => Mode::FirstLabel,
                // Offsets 1 and 3 have already been tried.
                Mode::FirstLabel if matches!(name, Name::Dotted(n, _, _) if !matches!(n / 2, 0 | 1 | 3)) => Mode::MidFirstLabel,
                Mode::FirstLabel | Mode::MidFirstLabel if matches!(name, Name::Dotted(_, 2.., _)) => Mode::MidLastLabel,
                Mode::FirstLabel | Mode::MidFirstLabel | Mode::MidLastLabel
                    if matches!(name, Name::Dotted(_, _, true)) => Mode::SldHead,
                Mode::SldHead => Mode::SldTail,
                // Skip positions equal to offsets 1, 3 or the label midpoint.
                Mode::FirstLabel | Mode::MidFirstLabel | Mode::MidLastLabel | Mode::SldTail
                    if matches!(name, Name::Dotted(3 | 5.., _, _)) => Mode::FirstTail,
                Mode::FirstLabel | Mode::MidFirstLabel | Mode::MidLastLabel | Mode::SldTail | Mode::FirstTail
                    if matches!(name, Name::Dotted(_, 4.., _)) => Mode::LastHead,
                Mode::FirstTail | Mode::LastHead | Mode::SldTail | Mode::Direct | Mode::RecordThree | Mode::FirstLabel | Mode::MidFirstLabel | Mode::MidLastLabel => Mode::Split1,
                Mode::Split1 => Mode::Split2,
                Mode::Split2 if packet => Mode::Packet,
                Mode::Packet if sni && !self.early_sni => Mode::PacketSni,
                _ => Mode::Direct,
            }
        };
        if next == Mode::Direct && !success {
            table.remove(host);
            return;
        }
        let entry = Entry {
            last_hit: None,
            mode: next,
            when: Instant::now(),
            confirmed: success,
        };
        if let Some(slot) = existing {
            *slot = entry;
            return;
        }
        Self::insert(&mut table, host, entry);
    }

    fn insert(table: &mut HashMap<String, Entry>, host: &str, entry: Entry) {
        if table.len() >= 1024 && !table.contains_key(host) {
            if let Some(old) = table
                .iter()
                .min_by_key(|(_, v)| v.when)
                .map(|(k, _)| k.clone())
            {
                table.remove(&old);
            }
        }
        table.insert(host.into(), entry);
    }
}

pub(crate) fn hello(data: &[u8], kind: u8) -> bool {
    data.len() >= 6
        && data[0] == 22
        && data[1] == 3
        && data[2] <= 3
        && (4..=16384).contains(&u16::from_be_bytes([data[3], data[4]]))
        && data[5] == kind
}

// A cached connection sends ClientHello through the normal TCP pump.
// Count handshake bytes across TLS records, independently of TCP reads.
// Retain only the headers and at most CCS + the next record prefix.
#[derive(Default)]
struct AfterHello {
    record: [u8; 5],
    record_used: usize,
    remaining: usize,
    records: u8,
    handshake: [u8; 4],
    payload: usize,
    invalid: bool,
    head: [u8; 12],
    len: usize,
}

impl AfterHello {
    fn record(&mut self, mut data: &[u8]) {
        if self.invalid || self.len == self.head.len() {
            return;
        }
        while !data.is_empty() {
            if self.remaining == 0 {
                if self.payload >= 4 {
                    let [kind, a, b, c] = self.handshake;
                    let total = 4 + u32::from_be_bytes([0, a, b, c]) as usize;
                    if kind != 1 || total > 16384 || self.payload > total {
                        self.invalid = true;
                        return;
                    }
                    if self.payload == total {
                        let n = data.len().min(self.head.len() - self.len);
                        self.head[self.len..self.len + n].copy_from_slice(&data[..n]);
                        self.len += n;
                        return;
                    }
                }
                let n = (5 - self.record_used).min(data.len());
                self.record[self.record_used..self.record_used + n].copy_from_slice(&data[..n]);
                self.record_used += n;
                if self.record_used < 5 {
                    return;
                }
                data = &data[n..];
                self.record_used = 0;
                self.records += 1;
                let [kind, major, minor, hi, lo] = self.record;
                self.remaining = usize::from(u16::from_be_bytes([hi, lo]));
                if self.records > 16 || kind != 22 || major != 3 || minor > 3
                    || self.remaining == 0 || self.payload + self.remaining > 16384
                {
                    self.invalid = true;
                    return;
                }
            }
            let n = data.len().min(self.remaining);
            if self.payload < 4 {
                let take = n.min(4 - self.payload);
                self.handshake[self.payload..self.payload + take].copy_from_slice(&data[..take]);
            }
            self.payload += n;
            self.remaining -= n;
            data = &data[n..];
        }
    }
}

#[derive(Default)]
pub(crate) struct Prefix {
    bytes: [u8; 12],
    after_hello: Option<AfterHello>,
    len: usize,
    pub sni: bool,
    pub labels: Option<(usize, usize, bool)>,
    pub distinct_sld: bool,
    pub cold_timeout: bool,
    pub input_ended: bool,
    pub http_request: bool,
    pub http_effective: bool,
    pub reset: bool,
    pub first_at: Option<Instant>,
    pending: Vec<u8>,
    reads: u8,
}

impl Prefix {
    pub fn bytes(&self) -> &[u8] {
        &self.bytes[..self.len.min(6)]
    }

    pub fn http_success(&self) -> bool {
        matches!(&self.bytes[..self.len],
            [b'H', b'T', b'T', b'P', b'/', b'1', b'.', b'0' | b'1', b' ', b'2' | b'3', b'0'..=b'9', b'0'..=b'9'])
    }

    pub fn fatal_alert(&self) -> bool {
        matches!(&self.bytes[..self.len], [21, 3, 0..=3, 0, 2, 2, _, ..])
    }

    pub fn upload(watch_hello: bool) -> Self {
        Self {
            after_hello: watch_hello.then(AfterHello::default),
            ..Self::default()
        }
    }

    pub fn continuation(&self) -> &[u8] {
        if let Some(after) = &self.after_hello {
            return &after.head[..after.len];
        }
        &self.bytes[..self.len]
    }
}

impl Prefix {
    pub(super) fn record(&mut self, buf: &[u8], scan_name: &mut bool) {
        let prefix = self;
        let n = buf.len();
        if *scan_name && n != 0 {
            use crate::tls::{scan, Scan, MAX_WIRE};
            let limit = n.min(MAX_WIRE - prefix.pending.len());
            let state = if prefix.pending.is_empty() {
                scan(&buf[..limit])
            } else {
                prefix.pending.extend_from_slice(&buf[..limit]);
                scan(&prefix.pending)
            };
            prefix.reads += 1;
            if state == Scan::More
                && prefix.reads < 64
                && prefix.pending.len() < MAX_WIRE
                && n < MAX_WIRE
            {
                if prefix.pending.is_empty() {
                    prefix.pending.extend_from_slice(&buf[..limit]);
                }
            } else {
                prefix.sni = matches!(state, Scan::Name { .. });
                prefix.pending = Vec::new();
                *scan_name = false;
            }
        }
        // Retain a complete alert or a second header after compatibility CCS.
        let kind = if prefix.len == 0 { buf.first().copied().unwrap_or(0) } else { prefix.bytes[0] };
        let limit = match kind {
            20 | b'H' => prefix.bytes.len(),
            21 => 7,
            _ => 6,
        };
        if prefix.len < limit {
            let take = n.min(limit - prefix.len);
            prefix.bytes[prefix.len..prefix.len + take].copy_from_slice(&buf[..take]);
            prefix.len += take;
        }
        if let Some(after) = &mut prefix.after_hello {
            after.record(buf);
        }
    }
}

#[cfg(test)]
use std::io::{self, Read};
#[cfg(test)]
pub(crate) struct Observe<R>(pub R, pub Prefix, pub bool);
#[cfg(test)]
impl<R: Read> Read for Observe<R> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        let n = self.0.read(buf)?;
        self.1.record(&buf[..n], &mut self.2);
        Ok(n)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn chain_remembers_final_cut_without_refresh_or_stale_overwrite() {
        let s = Selector::with_chain();
        s.update("h", Mode::Direct, true, &[22, 3, 3, 0, 9, 1], &[], Name::Present);
        let (mode, _, expiry) = s.select_until("h");
        assert_eq!(mode, Mode::Packet);
        s.finish_chain("h", mode, expiry, 0, true);
        let packet = s.select_until("h");
        s.finish_chain("h", packet.0, packet.2, 8, true);
        let cached = s.select_until("h");
        assert_eq!(cached.0, Mode::Chain(8));
        s.finish_chain("h", mode, expiry, 3, true);
        s.finish_chain("h", cached.0, cached.2, 8, true);
        assert_eq!(s.select_until("h"), cached);
        s.entries.lock().unwrap().get_mut("h").unwrap().when -= Duration::from_secs(901);
        s.finish_chain("h", cached.0, cached.2, 8, false);
        assert_eq!(s.choose("h"), Mode::Direct);
    }

    #[test]
    fn chain_timeouts_require_an_independent_retry() {
        let s = Selector::with_chain();
        let expire = |mode, end| s.chain_timeout("h", mode, end, Instant::now());
        let cold = s.select_until("h");
        expire(cold.0, cold.2);
        expire(cold.0, cold.2);
        let retry = s.select_until("h");
        assert_eq!(retry.0, Mode::DirectRetry);
        expire(retry.0, retry.2);
        assert_eq!(s.choose("h"), Mode::Packet);
        s.finish_chain("h", Mode::Packet, retry.2, 8, true);
        let cached = s.select_until("h");
        expire(cached.0, cached.2);
        expire(cached.0, cached.2);
        assert_eq!(s.choose("h"), Mode::ChainRetry(8));
        s.finish_chain("h", Mode::ChainRetry(8), cached.2, 8, true);
        assert_eq!(s.choose("h"), Mode::Chain(8));
        expire(cached.0, cached.2);
        assert_eq!(s.choose("h"), Mode::Chain(8));
        let current = s.select_until("h");
        expire(current.0, current.2);
        expire(Mode::ChainRetry(8), current.2);
        assert_eq!(s.choose("h"), Mode::Sni);
    }

    #[test]
    fn mixed_chain_success_wins_without_extending_cached_ttl() {
        for late in [false, true] {
            for mode in [Mode::Direct, Mode::Chain(8)] {
                let s = Selector::with_chain();
                let when = Instant::now() - Duration::from_secs(30);
                s.entries.lock().unwrap().insert("h".into(), Entry {
                    mode, when, confirmed: true, last_hit: None,
                });
                let end = s.select_until("h").2;
                let start = Instant::now() - Duration::from_secs(1);
                let hit = || match mode {
                    Mode::Direct => s.confirm_direct("h", end, start),
                    _ => s.finish_chain("h", mode, end, 8, true),
                };
                if !late { hit(); }
                s.chain_timeout("h", mode, end, start);
                if late { hit(); }
                s.chain_timeout("h", mode, end, start);
                assert_eq!(s.choose("h"), mode);
                if mode == Mode::Chain(8) {
                    assert_eq!(s.select_until("h").2, end);
                }
                s.chain_timeout("h", mode, s.select_until("h").2, Instant::now() + Duration::from_millis(1));
                assert_ne!(s.choose("h"), mode);
            }
        }
    }

    #[test]
    fn old_direct_cannot_confirm_a_new_retry_generation() {
        let s = Selector::with_chain();
        let original = s.select_until("h").2;
        let old = Instant::now();
        s.chain_timeout("h", Mode::Direct, original, old);
        let first = s.select_until("h").2;
        s.confirm_direct("h", first, Instant::now());
        let next = s.select_until("h").2;
        s.chain_timeout("h", Mode::Direct, next, Instant::now() + Duration::from_millis(1));
        assert!(!s.confirm_direct("h", original, old));
        assert_eq!(s.choose("h"), Mode::DirectRetry);
        s.confirm_direct("h", next, Instant::now());
        assert_eq!(s.choose("h"), Mode::Direct);
    }

    #[test]
    fn expired_packet_selection_returns_to_cold_direct() {
        let selector = Selector::early_packet_sni();
        selector.remember_race("host", true, Instant::now());
        assert_eq!(selector.selection("host"), (Mode::PacketSni, false));
        selector.entries.lock().unwrap().get_mut("host").unwrap().when -= Duration::from_secs(900);
        assert_eq!(selector.selection("host"), (Mode::Direct, true));
        assert!(selector.entries.lock().unwrap().is_empty());
    }

    #[test]
    fn simultaneous_race_success_prefers_direct_in_both_orders() {
        for first in [true, false] {
            let selector = Selector::early_packet_sni();
            let start = Instant::now();
            selector.remember_race("host", first, start);
            selector.remember_race("host", !first, start);
            assert_eq!(selector.choose("host"), Mode::Direct);
            selector.remember_race("other", true, start);
            assert_eq!(selector.choose("other"), Mode::PacketSni);
        }
    }

    #[test]
    fn observe_fragmented_hello_and_tolerate_direct_disconnect() {
        let hello = crate::tls::fixture();
        let mut reader = Observe(hello.as_slice(), Prefix::default(), true);
        let mut dst = [0; 3];
        while reader.read(&mut dst).unwrap() > 0 {}
        assert!(reader.1.sni);
        let s = Selector::default();
        let host = "test.example";
        s.update(
            host,
            Mode::Direct,
            false,
            &hello,
            &[22, 3, 3, 0, 9, 2],
            Name::Present,
        );
        s.update(host, Mode::Direct, false, &hello, &[], Name::Present);
        assert_eq!(s.choose(host), Mode::Direct);
        s.update(host, Mode::Direct, false, &hello, &[], Name::Present);
        assert_eq!(s.choose(host), Mode::Sni);
    }
    #[test]
    fn cold_limit_tracks_successful_samples_only_and_forgets_old_ones() {
        let s = Selector::early_packet_sni();
        let secs = Duration::from_secs;
        assert_eq!(s.cold_limit(secs(0)), secs(6));
        assert_eq!(s.cold_limit(Duration::from_millis(1500)), secs(9));
        assert_eq!(s.cold_limit(secs(4)), secs(12));
        let now = Instant::now();
        let mut sent = Prefix { first_at: Some(now - secs(3)), ..Prefix::default() };
        let mut reply = Prefix { first_at: Some(now), ..Prefix::default() };
        s.learn_latency(&sent, &reply);
        assert_eq!(s.cold_limit(secs(0)), secs(6));
        reply.record(&[22, 3, 3, 0, 4, 2], &mut false);
        s.learn_latency(&sent, &reply);
        assert_eq!(s.cold_limit(secs(0)), secs(6));
        assert_eq!(Selector::default().cold_limit(secs(0)), secs(6));
        sent.first_at = Some(now);
        for _ in 0..8 {
            s.learn_latency(&sent, &reply);
        }
        assert_eq!(s.cold_limit(secs(0)), secs(4));
        if let Some(old) = now.checked_sub(secs(301)) {
            let fresh = Selector::early_packet_sni();
            fresh.latency.lock().unwrap().push_back((old, secs(5)));
            assert_eq!(fresh.cold_limit(secs(0)), secs(6));
        }
    }

    #[test]
    fn single_timeout_needs_an_independent_direct_retry() {
        let s = Selector::early_packet_sni();
        let data = crate::tls::fixture();
        for host in ["slow", "silent"] {
            s.recheck_direct(host);
            s.recheck_direct(host);
            assert_eq!(s.selection(host), (Mode::DirectRetry, true));
        }
        s.update("slow", Mode::DirectRetry, true, &data, &[22, 3, 3, 0, 4, 2], Name::Present);
        s.recheck_direct("slow");
        assert_eq!(s.selection("slow"), (Mode::Direct, false));
        s.update("silent", Mode::DirectRetry, true, &data, &[], Name::Present);
        assert_eq!(s.choose("silent"), Mode::PacketSni);
    }

    #[test]
    fn cold_timer_is_not_rearmed_on_confirmed_direct_or_transient_loss() {
        let s = Selector::early_packet_sni();
        assert_eq!(s.selection("h"), (Mode::Direct, true));
        let data = crate::tls::fixture();
        for response in [&[22, 3, 3, 0, 4, 2][..], &[]] {
            s.update("h", Mode::Direct, true, &data, response, Name::Present);
            assert_eq!(s.selection("h"), (Mode::Direct, false));
        }
        assert_eq!(Selector::default().selection("h"), (Mode::Direct, false));
    }

    #[test]
    fn early_packet_is_tried_once_and_only_with_name_and_driver() {
        let data = crate::tls::fixture();
        for (packet, name, next) in [
            (true, Name::Missing, Mode::Split1),
            (false, Name::Present, Mode::Sni),
        ] {
            let s = Selector::early_packet_sni();
            s.update("h", Mode::Direct, packet, &data, &[], name);
            assert_eq!(s.choose("h"), next);
        }
        let s = Selector::early_packet_sni();
        s.update("other", Mode::Direct, true, &data, &[], Name::Present);
        s.reset_packet("other");
        assert_eq!(s.choose("other"), Mode::Sni);
        for mode in [Mode::Direct, Mode::PacketSni, Mode::Sni, Mode::MidSld,
                     Mode::FirstMidSld, Mode::RecordOne, Mode::RecordThree, Mode::RecordMulti, Mode::RecordTailMulti, Mode::StartMidSni, Mode::SniStart, Mode::SniLength, Mode::SniType, Mode::SniList, Mode::ExtensionLength, Mode::ExtensionStart, Mode::Suites, Mode::Extensions, Mode::SessionId, Mode::Compression, Mode::HelloBody, Mode::BodySni, Mode::BodyMidSni, Mode::BodySniLength, Mode::BodyExtensionStart, Mode::BodySniList, Mode::BodyExtensionLength, Mode::BodySniType, Mode::BodyExtensions, Mode::BodySuites, Mode::BodyCompression, Mode::Random, Mode::FirstDot, Mode::FirstLabel,
                     Mode::MidFirstLabel, Mode::MidLastLabel, Mode::SldHead, Mode::SldTail, Mode::FirstTail, Mode::LastHead, Mode::Split1, Mode::Split2, Mode::Packet] {
            assert_eq!(s.choose("h"), mode);
            s.update("h", mode, true, &data, &[], if matches!(mode, Mode::RecordThree | Mode::FirstLabel | Mode::MidFirstLabel | Mode::MidLastLabel | Mode::SldTail | Mode::FirstTail) { Name::Dotted(5, 4, true) } else { Name::DistinctSld });
        }
        assert_eq!(s.choose("h"), Mode::Direct);
    }

    #[test]
    fn passthrough_neither_confirms_nor_renews_packet_sni() {
        let s = Selector::early_packet_sni();
        s.remember_race("cached", true, Instant::now());
        let expiry = s.select_until("cached").2;
        s.missing_receipt("cached", true);
        assert_eq!(s.select_until("cached"), (Mode::PacketSni, false, expiry));
        s.missing_receipt("cached", false);
        assert_eq!(s.choose("cached"), Mode::Sni);
        s.update("probe", Mode::Direct, true, &crate::tls::fixture(), &[], Name::Present);
        assert_eq!(s.choose("probe"), Mode::PacketSni);
        s.missing_receipt("probe", true);
        assert_eq!(s.choose("probe"), Mode::Sni);
    }

    #[test]
    fn short_labels_skip_previously_tried_record_offsets() {
        let data = crate::tls::fixture();
        for (len, expected) in [(1, Mode::FirstLabel), (2, Mode::FirstDot),
                                (3, Mode::FirstLabel), (4, Mode::FirstDot)] {
            let selector = Selector::default();
            let name = Name::Dotted(len, 3, false);
            loop {
                let mode = selector.choose("host");
                selector.update("host", mode, false, &data, &[], name);
                if mode == Mode::Random { break; }
                assert_ne!(selector.choose("host"), Mode::Direct);
            }
            assert_eq!(selector.choose("host"), expected);
            selector.update("host", expected, false, &data, &[], name);
            assert_eq!(selector.choose("host"), if len == 4 { Mode::FirstLabel } else { Mode::MidLastLabel });
        }
    }

    #[test]
    fn adaptive_packet_sni_requires_observed_name() {
        let s = Selector::default();
        let data = crate::tls::fixture();
        let h = "example.org";
        for mode in [
            Mode::Direct,
            Mode::Sni,
            Mode::RecordOne,
            Mode::RecordThree,
            Mode::Split1,
            Mode::Split2,
            Mode::Packet,
        ] {
            assert_eq!(s.choose(h), mode);
            s.update(h, mode, true, &data, &[], Name::Present);
        }
        assert_eq!(s.choose(h), Mode::PacketSni);
        let reply = [22, 3, 3, 0, 4, 2];
        for _ in 0..128 {
            s.update(h, Mode::PacketSni, true, &data, &reply, Name::Present);
            assert_eq!(s.choose(h), Mode::PacketSni);
            assert_eq!(s.choose("other.example"), Mode::Direct);
        }
        s.reset_packet(h);
        assert_eq!(s.choose(h), Mode::Direct);
    }
    #[test]
    fn distinct_sld_is_tried_once_and_only_confirmed_when_applied() {
        let data = crate::tls::fixture();
        let host = "example.org";
        let ok = [22, 3, 3, 0, 9, 2];
        for applied in [true, false] {
            let selector = Selector::default();
            selector.update(host, Mode::Direct, false, &data, &[], Name::Present);
            selector.update(host, Mode::Sni, false, &data, &[], Name::DistinctSld);
            assert_eq!(selector.choose(host), Mode::MidSld);
            let name = if applied { Name::Present } else { Name::Missing };
            selector.update(host, Mode::MidSld, false, &data, &ok, name);
            if !applied {
                assert_eq!(selector.choose(host), Mode::Direct);
                continue;
            }
            assert_eq!(selector.choose(host), Mode::MidSld);
            selector.update(host, Mode::MidSld, false, &data, &[], name);
            assert_eq!(selector.choose(host), Mode::MidSld);
            selector.update(host, Mode::MidSld, false, &data, &[], name);
            assert_eq!(selector.choose(host), Mode::FirstMidSld);
            selector.update(host, Mode::FirstMidSld, false, &data, &[], name);
            assert_eq!(selector.choose(host), Mode::RecordOne);
            selector.update(host, Mode::RecordOne, false, &data, &[], name);
            assert_eq!(selector.choose(host), Mode::RecordThree);
            selector.update(host, Mode::RecordThree, false, &data, &[], name);
            assert_eq!(selector.choose(host), Mode::Split1);
        }
    }

    #[test]
    fn prefer_sni_only_when_observed_and_applied() {
        let s = Selector::default();
        let data = crate::tls::fixture();
        let h = "example.org";
        let ok = [22, 3, 3, 0, 9, 2];
        s.update(h, Mode::Direct, true, &data, &[], Name::Present);
        assert_eq!(s.choose(h), Mode::Sni);
        s.update(h, Mode::Sni, true, &data, &ok, Name::Present);
        assert_eq!(s.choose(h), Mode::Sni);
        s.update(h, Mode::Sni, true, &data, &ok, Name::Missing);
        assert_eq!(s.choose(h), Mode::Direct);
        s.update(h, Mode::Direct, true, &data, &[], Name::Present);
        assert_eq!(s.choose(h), Mode::Direct);
        s.update(h, Mode::Direct, true, &data, &[], Name::Present);
        assert_eq!(s.choose(h), Mode::Sni);
        s.update(h, Mode::Sni, true, &data, &[], Name::Missing);
        assert_eq!(s.choose(h), Mode::Split1);
    }
    #[test]
    fn fragmented_prefix_does_not_change_stream() {
        let bytes = b"abcdefghijkl";
        let mut reader = Observe(&bytes[..], Prefix::default(), true);
        let mut output = [0; 12];
        for chunk in output.chunks_mut(2) {
            reader.read_exact(chunk).unwrap();
        }
        assert_eq!(&output, bytes);
        assert_eq!(reader.1.bytes(), b"abcdef");
    }

    #[test]
    fn fatal_alert_requires_complete_record() {
        let mut p = super::Prefix::default();
        p.record(&[21, 3, 3, 0, 2, 2], &mut false);
        assert!(!p.fatal_alert());
        p.record(&[40], &mut false);
        assert!(p.fatal_alert());
    }

    #[test]
    fn tolerate_one_disconnect_and_ignore_partial_alerts() {
        let s = Selector::default();
        let c = [22, 3, 1, 0, 9, 1];
        let h = "example.org";
        s.observe(h, Mode::Direct, true, &c, &[21, 3]);
        s.observe(h, Mode::Direct, true, &c, &[21, 3, 3, 0, 2, 1]);
        assert_eq!(s.choose(h), Mode::Direct);
        s.observe(h, Mode::Direct, true, &c, &[]);
        s.observe(h, Mode::Split1, true, &c, &[22, 3, 3, 0, 9, 2]);
        s.observe(h, Mode::Split1, true, &c, &[]);
        assert_eq!(s.choose(h), Mode::Split1);
        s.observe(h, Mode::Split1, true, &c, &[]);
        assert_eq!(s.choose(h), Mode::Split2);
        s.reset_packet(h);
        assert_eq!(s.choose(h), Mode::Split2);
    }

    #[test]
    fn fallback_success_isolation_and_stale_results() {
        let s = Selector::default();
        let c = [22, 3, 1, 0, 9, 1];
        let h = "a.example";
        s.observe(h, Mode::Direct, true, b"GET / ", &[]);
        assert_eq!(s.choose(h), Mode::Direct);
        s.observe(h, Mode::Direct, true, &c, &[]);
        assert_eq!(s.choose(h), Mode::Split1);
        assert_eq!(s.choose("b.example"), Mode::Direct);
        s.observe(h, Mode::Split1, true, &c, &[22, 3, 3, 0, 9, 2]);
        s.observe(h, Mode::Direct, true, &c, &[]);
        assert_eq!(s.choose(h), Mode::Split1);
        s.observe(h, Mode::Split1, true, &c, &[21, 3, 3, 0, 2, 2]);
        s.observe(h, Mode::Split2, true, &c, &[]);
        assert_eq!(s.choose(h), Mode::Packet);
        s.observe(h, Mode::Packet, true, &c, &[]);
        assert_eq!(s.choose(h), Mode::Direct);
        s.observe(h, Mode::Direct, false, &c, &[]);
        s.observe(h, Mode::Split1, false, &c, &[]);
        s.observe(h, Mode::Split2, false, &c, &[]);
        assert_eq!(s.choose(h), Mode::Direct);
    }
}

#[cfg(test)]
mod loopback {
    use crate::{session, Policy, Split};
    use std::{
        io::{self, Read, Write},
        net::{Shutdown, TcpListener, TcpStream},
        sync::atomic::{AtomicUsize, Ordering},
        thread,
    };

    #[test]
    fn auto_sld_loopback_preserves_bytes_and_learns_after_server_hello() {
        exercise_sld(false, None);
        exercise_sld(true, None);
    }

    #[test]
    fn auto_remembers_sni_field_boundaries() {
        exercise_sld(false, Some(super::Mode::SniStart));
        exercise_sld(false, Some(super::Mode::SniLength));
        exercise_sld(false, Some(super::Mode::SniType));
        exercise_sld(false, Some(super::Mode::SniList));
        exercise_sld(false, Some(super::Mode::ExtensionLength));
        exercise_sld(false, Some(super::Mode::ExtensionStart));
        exercise_sld(false, Some(super::Mode::Suites));
        exercise_sld(false, Some(super::Mode::Extensions));
        exercise_sld(false, Some(super::Mode::SessionId));
        exercise_sld(false, Some(super::Mode::Compression));
        exercise_sld(false, Some(super::Mode::HelloBody));
        exercise_sld(false, Some(super::Mode::RecordMulti));
        exercise_sld(false, Some(super::Mode::RecordTailMulti));
        exercise_sld(false, Some(super::Mode::StartMidSni));
        exercise_sld(false, Some(super::Mode::BodySni));
        exercise_sld(false, Some(super::Mode::BodyMidSni));
        exercise_sld(false, Some(super::Mode::BodySniLength));
        exercise_sld(false, Some(super::Mode::BodyExtensionStart));
        exercise_sld(false, Some(super::Mode::BodySniList));
        exercise_sld(false, Some(super::Mode::BodyExtensionLength));
        exercise_sld(false, Some(super::Mode::BodySniType));
        exercise_sld(false, Some(super::Mode::BodyExtensions));
        exercise_sld(false, Some(super::Mode::BodySuites));
        exercise_sld(false, Some(super::Mode::BodyCompression));
        exercise_sld(false, Some(super::Mode::Random));
    }

    fn exercise_sld(edges: bool, stop: Option<super::Mode>) {
        use super::Mode;
        let policy = Policy::default().adaptive();
        let proxy = TcpListener::bind("127.0.0.1:0").unwrap();
        let server = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = server.local_addr().unwrap().port();
        let selector = policy.selector.as_ref().unwrap();
        let mut modes = vec![
            Mode::Direct, Mode::Sni, Mode::MidSld, Mode::FirstMidSld,
            Mode::RecordOne, Mode::RecordThree, Mode::RecordMulti, Mode::RecordTailMulti, Mode::StartMidSni, Mode::SniStart, Mode::SniLength, Mode::SniType, Mode::SniList, Mode::ExtensionLength, Mode::ExtensionStart, Mode::Suites, Mode::Extensions, Mode::SessionId, Mode::Compression, Mode::HelloBody, Mode::BodySni, Mode::BodyMidSni, Mode::BodySniLength, Mode::BodyExtensionStart, Mode::BodySniList, Mode::BodyExtensionLength, Mode::BodySniType, Mode::BodyExtensions, Mode::BodySuites, Mode::BodyCompression, Mode::Random, Mode::FirstDot, Mode::FirstLabel, Mode::MidLastLabel,
        ];
        if edges {
            modes.retain(|&mode| mode != Mode::FirstLabel);
            modes.extend([Mode::SldHead, Mode::SldTail, Mode::LastHead]);
        } else {
            modes.push(Mode::FirstTail);
        }
        if let Some(mode) = stop {
            let at = modes.iter().position(|&candidate| candidate == mode).unwrap();
            modes.truncate(at + 1);
        }
        let success = modes.len() - 1;
        modes.push(modes[success]);
        for (attempt, expected) in modes.into_iter().enumerate() {
            assert_eq!(selector.choose("4:127.0.0.1"), expected);
            thread::scope(|scope| {
                scope.spawn(|| {
                    session(proxy.accept().unwrap().0, &policy, Split::default(), port).unwrap()
                });
                let mut client = TcpStream::connect(proxy.local_addr().unwrap()).unwrap();
                client
                    .write_all(&[5, 1, 0, 5, 1, 0, 1, 127, 0, 0, 1])
                    .unwrap();
                client.write_all(&port.to_be_bytes()).unwrap();
                let mut reply = [0; 12];
                client.read_exact(&mut reply).unwrap();
                assert_eq!(&reply[..4], &[5, 0, 5, 0]);
                let mut peer = server.accept().unwrap().0;
                let mut data = crate::tls::fixture();
                if edges {
                    data[67..].copy_from_slice(b"ab.cde.test");
                }
                client.write_all(&data).unwrap();
                client.shutdown(Shutdown::Write).unwrap();
                let mut actual = Vec::new();
                peer.read_to_end(&mut actual).unwrap();
                if let Some(at) = match expected {
                    Mode::RecordOne => Some(68),
                    Mode::RecordThree | Mode::RecordMulti => Some(70),
                    Mode::RecordTailMulti => Some(77),
                    Mode::SniStart => Some(67),
                    Mode::SniLength => Some(65),
                    Mode::SniType => Some(64),
                    Mode::SniList => Some(62),
                    Mode::ExtensionLength => Some(60),
                    Mode::ExtensionStart => Some(58),
                    Mode::Suites => Some(44),
                    Mode::Extensions => Some(50),
                    Mode::SessionId => Some(43),
                    Mode::Compression => Some(48),
                    Mode::HelloBody => Some(9),
                    Mode::BodySni => Some(67),
                    Mode::BodyMidSni => Some(72),
                    Mode::BodySniLength => Some(65),
                    Mode::BodyExtensionStart => Some(58),
                    Mode::BodySniList => Some(62),
                    Mode::BodyExtensionLength => Some(60),
                    Mode::BodySniType => Some(64),
                    Mode::BodyExtensions => Some(50),
                    Mode::BodySuites => Some(44),
                    Mode::BodyCompression => Some(48),
                    Mode::Random => Some(11),
                    Mode::FirstDot => Some(if edges { 69 } else { 74 }),
                    Mode::FirstLabel => Some(if edges { 70 } else { 75 }),
                    Mode::SldHead => Some(71),
                    Mode::SldTail => Some(72),
                    Mode::FirstTail => Some(73),
                    Mode::LastHead => Some(75),
                    Mode::MidLastLabel => Some(76),
                    _ => None,
                } {
                    let extra = if matches!(expected, Mode::RecordMulti | Mode::RecordTailMulti) {
                        assert_eq!(&actual[5..at-2], &data[5..at-2]);
                        assert_eq!(&actual[at+3..at+5], &data[at-2..at]);
                        10
                    } else if matches!(expected, Mode::BodySni | Mode::BodyMidSni | Mode::BodySniLength | Mode::BodyExtensionStart | Mode::BodySniList | Mode::BodyExtensionLength | Mode::BodySniType | Mode::BodyExtensions | Mode::BodySuites | Mode::BodyCompression) {
                        assert_eq!(&actual[3..5], &[0, 4]);
                        assert_eq!(&actual[5..9], &data[5..9]);
                        assert_eq!(&actual[14..at + 5], &data[9..at]);
                        10
                    } else {
                        assert_eq!(&actual[5..at], &data[5..at]);
                        5
                    };
                    assert_eq!(actual.len(), data.len() + extra);
                    assert_eq!(&actual[at + extra..], &data[at..]);
                } else {
                    assert_eq!(actual, data);
                }
                if attempt >= success {
                    peer.write_all(&[22, 3, 3, 0, 4, 2, 0, 0, 0]).unwrap();
                }
                peer.shutdown(Shutdown::Write).unwrap();
                client.read_to_end(&mut Vec::new()).unwrap();
            });
        }
    }

    #[test]
    fn rejected_hellos_reach_packet_hook_only_on_next_connection() {
        static CALLS: AtomicUsize = AtomicUsize::new(0);
        fn count(_: &TcpStream, tx: std::sync::mpsc::Sender<()>) -> io::Result<Box<dyn Send>> {
            match CALLS.fetch_add(1, Ordering::Relaxed) {
                0 => tx.send(()).unwrap(),
                1 => {}
                _ => return Err(io::Error::other("simulated attach failure")),
            }
            Ok(Box::new(()))
        }
        let policy = Policy::default()
            .with_verified_packet_hook(count)
            .adaptive();
        let proxy = TcpListener::bind("127.0.0.1:0").unwrap();
        let server = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = server.local_addr().unwrap().port();
        for attempt in 0..10 {
            thread::scope(|scope| {
                scope.spawn(|| {
                    session(proxy.accept().unwrap().0, &policy, Split::default(), port).unwrap()
                });
                let mut client = TcpStream::connect(proxy.local_addr().unwrap()).unwrap();
                client
                    .write_all(&[5, 1, 0, 5, 1, 0, 1, 127, 0, 0, 1])
                    .unwrap();
                client.write_all(&port.to_be_bytes()).unwrap();
                let mut reply = [0; 12];
                client.read_exact(&mut reply).unwrap();
                assert_eq!(&reply[..4], &[5, 0, 5, 0]);
                let mut peer = server.accept().unwrap().0;
                let data = [22, 3, 1, 0, 4, 1, 0, 0, 0];
                client.write_all(&data).unwrap();
                client.shutdown(Shutdown::Write).unwrap();
                let mut actual = Vec::new();
                peer.read_to_end(&mut actual).unwrap();
                assert_eq!(actual, data);
                if matches!(attempt, 3 | 4 | 8 | 9) {
                    peer.write_all(&[22, 3, 3, 0, 4, 2, 0, 0, 0]).unwrap();
                }
                peer.shutdown(Shutdown::Write).unwrap();
                client.read_to_end(&mut Vec::new()).unwrap();
            });
            assert_eq!(
                CALLS.load(Ordering::Relaxed),
                [0, 0, 0, 1, 2, 2, 2, 2, 3, 3][attempt]
            );
        }
    }
}
