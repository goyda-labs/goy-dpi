//! Bounded, per-run telemetry. Never store addresses or user-controlled text.
use std::{collections::VecDeque, sync::Mutex};

pub const EVENT_CAPACITY: usize = 256;

#[repr(u32)]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum EventKind {
    Started = 1,
    Admitted = 2,
    Closed = 3,
    Limit = 4,
    HandshakeRejected = 5,
    ConnectFailed = 6,
    SessionError = 7,
    ServerError = 8,
    Reloaded = 9,
}

#[repr(C)]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Event {
    pub sequence: u64,
    pub session_id: u64,
    pub kind: EventKind,
    pub code: u32,
}

struct Buffer {
    sequence: u64,
    records: VecDeque<Event>,
}

pub(crate) struct Events(Mutex<Buffer>);

impl Default for Events {
    fn default() -> Self {
        Self(Mutex::new(Buffer {
            sequence: 0,
            records: VecDeque::with_capacity(EVENT_CAPACITY),
        }))
    }
}

impl Events {
    pub fn push(&self, session_id: u64, kind: EventKind, code: u32) {
        let mut buf = self.0.lock().unwrap_or_else(|e| e.into_inner());
        if buf.records.len() == EVENT_CAPACITY {
            buf.records.pop_front();
        }
        buf.sequence = buf.sequence.wrapping_add(1);
        let sequence = buf.sequence;
        buf.records.push_back(Event { sequence, session_id, kind, code });
    }

    pub fn pop(&self) -> Option<Event> {
        self.0.lock().unwrap_or_else(|e| e.into_inner()).records.pop_front()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn overflow_preserves_newest_in_order() {
        let events = Events::default();
        for id in 1..=EVENT_CAPACITY as u64 + 9 {
            events.push(id, EventKind::Admitted, 0);
        }
        for id in 10..=EVENT_CAPACITY as u64 + 9 {
            let event = events.pop().unwrap();
            assert_eq!((event.sequence, event.session_id), (id, id));
        }
        assert!(events.pop().is_none());
    }

    #[test]
    fn concurrent_producers_share_one_sequence() {
        let events = Events::default();
        std::thread::scope(|scope| {
            for _ in 0..8 {
                scope.spawn(|| {
                    for _ in 0..32 {
                        events.push(0, EventKind::Limit, 0);
                    }
                });
            }
        });
        for i in 1..=256 {
            assert_eq!(events.pop().unwrap().sequence, i);
        }
        assert!(events.pop().is_none());
    }
}
