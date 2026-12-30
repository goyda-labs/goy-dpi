//! Per-server counters. No addresses, payloads or profile data are retained.
use crate::events::{Events, EventKind};
use std::sync::{Arc, atomic::{AtomicU64, Ordering::Relaxed}};

#[repr(C)]
#[derive(Default, Debug, Clone, Copy, PartialEq, Eq)]
pub struct Stats {
    pub admitted: u64,
    pub active: u64,
    pub rejected_limit: u64,
    pub tcp_up: u64,
    pub tcp_down: u64,
    pub udp_up: u64,
    pub udp_down: u64,
}

#[derive(Default)]
pub(crate) struct Counters {
    pub events: Events,
    admitted: AtomicU64,
    closed: AtomicU64,
    pub rejected_limit: AtomicU64,
    pub tcp_up: AtomicU64,
    pub tcp_down: AtomicU64,
    pub udp_up: AtomicU64,
    pub udp_down: AtomicU64,
}

impl Counters {
    pub fn admit(self: &Arc<Self>) -> Session {
        let id = self.admitted.fetch_add(1, Relaxed) + 1;
        self.events.push(id, EventKind::Admitted, 0);
        Session(self.clone(), id)
    }

    pub fn snapshot(&self) -> Stats {
        let closed = self.closed.load(std::sync::atomic::Ordering::Acquire);
        let admitted = self.admitted.load(Relaxed);
        Stats {
            admitted,
            active: admitted.saturating_sub(closed),
            rejected_limit: self.rejected_limit.load(Relaxed),
            tcp_up: self.tcp_up.load(Relaxed),
            tcp_down: self.tcp_down.load(Relaxed),
            udp_up: self.udp_up.load(Relaxed),
            udp_down: self.udp_down.load(Relaxed),
        }
    }
}

pub(crate) struct Session(Arc<Counters>, u64);
impl Session {
    pub fn emit(&self, kind: EventKind, code: u32) {
        self.0.events.push(self.1, kind, code);
    }
}
impl Drop for Session {
    fn drop(&mut self) {
        self.emit(EventKind::Closed, 0);
        self.0.closed.fetch_add(1, std::sync::atomic::Ordering::Release);
    }
}
