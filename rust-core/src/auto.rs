use std::{
    collections::HashMap,
    io::{self, Read},
    sync::Mutex,
    time::{Duration, Instant},
};

#[derive(Clone, Copy, PartialEq, Debug)]
pub(crate) enum Mode {
    Direct,
    Split1,
    Split2,
    Packet,
}

#[derive(Default)]
pub(crate) struct Selector(Mutex<HashMap<String, (Mode, Instant)>>);

impl Selector {
    pub fn choose(&self, host: &str) -> Mode {
        let mut table = self.0.lock().unwrap();
        if let Some((mode, when)) = table.get(host) {
            if when.elapsed() < Duration::from_secs(900) {
                return *mode;
            }
            table.remove(host);
        }
        Mode::Direct
    }
    pub fn observe(&self, host: &str, mode: Mode, packet: bool, sent: &[u8], received: &[u8]) {
        // Learn only from TLS handshakes, never from arbitrary application data.
        if !hello(sent, 1) {
            return;
        }
        let success = hello(received, 2);
        if !success && !received.is_empty() && !received.starts_with(&[21, 3]) {
            return;
        }
        let mut table = self.0.lock().unwrap();
        if table.get(host).map_or(Mode::Direct, |v| v.0) != mode {
            return;
        }
        let next = if success {
            mode
        } else {
            match mode {
                Mode::Direct => Mode::Split1,
                Mode::Split1 => Mode::Split2,
                Mode::Split2 if packet => Mode::Packet,
                _ => Mode::Direct,
            }
        };
        if next == Mode::Direct {
            table.remove(host);
            return;
        }
        if table.len() >= 1024 && !table.contains_key(host) {
            if let Some(old) = table
                .iter()
                .min_by_key(|(_, v)| v.1)
                .map(|(k, _)| k.clone())
            {
                table.remove(&old);
            }
        }
        table.insert(host.into(), (next, Instant::now()));
    }
}

fn hello(data: &[u8], kind: u8) -> bool {
    data.len() >= 6
        && data[0] == 22
        && data[1] == 3
        && data[2] <= 3
        && u16::from_be_bytes([data[3], data[4]]) >= 4
        && data[5] == kind
}

pub(crate) struct Prefix<R>(pub R, pub Vec<u8>);
impl<R: Read> Read for Prefix<R> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        let n = self.0.read(buf)?;
        let take = n.min(6 - self.1.len());
        self.1.extend_from_slice(&buf[..take]);
        Ok(n)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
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
    fn rejected_hellos_reach_packet_hook_only_on_next_connection() {
        static CALLS: AtomicUsize = AtomicUsize::new(0);
        fn count(_: &TcpStream) -> io::Result<Box<dyn Send>> {
            CALLS.fetch_add(1, Ordering::Relaxed);
            Ok(Box::new(()))
        }
        let policy = Policy::default().with_packet_hook(count).adaptive();
        let proxy = TcpListener::bind("127.0.0.1:0").unwrap();
        let server = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = server.local_addr().unwrap().port();
        for attempt in 0..5 {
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
                if attempt >= 3 {
                    peer.write_all(&[22, 3, 3, 0, 4, 2, 0, 0, 0]).unwrap();
                }
                peer.shutdown(Shutdown::Write).unwrap();
                client.read_to_end(&mut Vec::new()).unwrap();
            });
            assert_eq!(
                CALLS.load(Ordering::Relaxed),
                (attempt + 1usize).saturating_sub(3)
            );
        }
    }
}
