//! First-response handling for the bounded TLS retry policy only.
use crate::{stats::Counters, tls, Split};
use std::{
    io,
    sync::{atomic::Ordering, mpsc::Receiver},
    time::Duration,
};
use tokio::{
    io::{AsyncReadExt, AsyncWriteExt},
    net::TcpStream,
    time::timeout,
};

#[derive(Clone, Copy, PartialEq)]
pub(super) enum Strategy {
    Once,
    Retry,
}

// Per policy, never shared across proxy instances. A learned fallback expires
// even under continuous use so the first stage is eventually retried.
#[derive(Default)]
pub(super) struct Cache(std::sync::Mutex<std::collections::HashMap<String, std::time::Instant>>);

impl Cache {
    pub(super) fn lookup(&self, key: &str) -> Option<std::time::Instant> {
        let mut entries = self.0.lock().unwrap();
        let stamp = *entries.get(key)?;
        if stamp.elapsed() < Duration::from_secs(900) {
            Some(stamp)
        } else {
            entries.remove(key);
            None
        }
    }

    pub(super) fn finish(&self, key: &str, previous: Option<std::time::Instant>, response: &[u8]) {
        let success = crate::auto::hello(response, 2);
        // A successful cache hit must not refresh the fixed TTL.
        if previous.is_some() == success {
            return;
        }
        let mut entries = self.0.lock().unwrap();
        if previous.is_some() {
            if !success && entries.get(key).copied() == previous {
                entries.remove(key);
            }
        } else if success && !entries.contains_key(key) {
            if entries.len() >= 1024 {
                if let Some(old) = entries
                    .iter()
                    .min_by_key(|(_, t)| **t)
                    .map(|(k, _)| k.clone())
                {
                    entries.remove(&old);
                }
            }
            entries.insert(key.to_owned(), std::time::Instant::now());
        }
    }
}

async fn send(stream: &mut TcpStream, data: &[u8], counters: Option<&Counters>) -> io::Result<()> {
    timeout(Duration::from_secs(10), stream.write_all(data)).await??;
    if let Some(stats) = counters {
        stats.tcp_up.fetch_add(data.len() as u64, Ordering::Relaxed);
    }
    Ok(())
}

pub(super) struct Retry<'a> {
    pub wait: Duration,
    pub shared: bool,
    pub stages: &'a [(crate::Trigger, Split)],
}

// Keep the original ClientHello only until the first server byte, client
// activity, or timeout. Never replay application data, early data or a partial
// handshake. An ordinary EOF is not a reset.
pub(super) async fn first_exchange(
    client: &mut TcpStream,
    upstream: &mut TcpStream,
    guard: &mut Option<Box<dyn Send>>,
    receipt: &mut Receiver<()>,
    counters: Option<&Counters>,
    Retry { wait, shared, stages }: Retry<'_>,
    mut probe: Option<&mut crate::Probe<'_>>,
) -> io::Result<u8> {
    let mut first = vec![0; 16389];
    let mut byte = [0];
    let mut n = tokio::select! {
        result = upstream.peek(&mut byte) => { result?; return Ok(0); }
        result = client.read(&mut first) => result?,
        _ = tokio::time::sleep(Duration::from_secs(300)) => return Err(io::ErrorKind::TimedOut.into()),
    };
    if n == 0 {
        return Ok(0);
    }
    let deadline = tokio::time::Instant::now() + Duration::from_millis(50);
    for _ in 1..64 {
        if tls::record_boundary(&first[..n], tls::Boundary::Offset(1)).is_ok() || n == first.len() {
            break;
        }
        match tokio::time::timeout_at(deadline, client.read(&mut first[n..])).await {
            Err(_) | Ok(Ok(0)) => break,
            Ok(result) => n += result?,
        }
    }
    first.truncate(n);
    let addr = upstream.peer_addr()?;
    let end = tokio::time::Instant::now() + wait;
    let attempts = async move {
        send(upstream, &first, counters).await?;
        if n < 5 || n != 5 + usize::from(u16::from_be_bytes([first[3], first[4]])) {
            return Ok(0);
        }
        let mut used = 0;
        for (i, (trigger, plan)) in stages.iter().enumerate() {
            let Ok((Some(at), _)) = plan.offset(&first) else {
                break;
            };
            let mut other = [0];
            // Keep one share for the last server. Fast resets leave more for later stages.
            let slice = if shared {
                end.saturating_duration_since(tokio::time::Instant::now()) / (stages.len() - i + 1) as u32
            } else {
                wait
            };
            let response = tokio::select! {
                biased;
                result = client.peek(&mut other) => { result?; return Ok(used); }
                result = upstream.peek(&mut byte) => result,
                _ = tokio::time::sleep(slice) => Err(io::ErrorKind::TimedOut.into()),
            };
            let error = match response {
                Ok(_) => return Ok(used),
                Err(e) if trigger.accepts(e.kind()) => e,
                Err(e) => return Err(e),
            };
            if used == 0 {
                if let Some(active) = guard.take() {
                    tokio::task::spawn_blocking(move || drop(active)).await?;
                }
                if receipt.try_recv().is_err() {
                    return Err(error);
                }
            }
            let records = plan
                .records(&first, at).ok_or(io::ErrorKind::InvalidData)?;
            let mut next = tokio::select! {
                biased;
                _ = client.peek(&mut other) => return Err(io::ErrorKind::ConnectionAborted.into()),
                result = timeout(Duration::from_secs(4), TcpStream::connect(addr)) => result??,
            };
            next.set_nodelay(true)?;
            tokio::select! {
                biased;
                _ = client.peek(&mut other) => return Err(io::ErrorKind::ConnectionAborted.into()),
                result = send(&mut next, &records, counters) => result?,
            }
            if let Some(test) = &mut probe {
                test.packet_sent = true;
                test.strategy = match (error.kind(), *plan == Split::retry_record(1)) {
                    (io::ErrorKind::ConnectionReset, true) => "reset/tlsrec:1+s",
                    (io::ErrorKind::ConnectionReset, _) => "reset/tlsrec",
                    (_, true) => "timeout/tlsrec:1+s",
                    _ => "timeout/tlsrec",
                };
            }
            *upstream = next;
            // Zero denotes the packet attempt. Cache the whole winning stage.
            used = (i + 1) as u8;
        }
        if shared && used != 0 {
            // The last attempt has no further trigger but still shares the deadline.
            let mut other = [0];
            tokio::select! {
                biased;
                result = client.peek(&mut other) => { result?; }
                result = upstream.peek(&mut byte) => { result?; }
            }
        }
        Ok(used)
    };
    if shared {
        tokio::time::timeout_at(end, attempts).await?
    } else {
        attempts.await
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use tokio::{net::TcpListener, time::sleep};

    #[test]
    fn fallback_requires_server_hello_and_expires() {
        let cache = Cache::default();
        let key = "test.example:127.0.0.1:443";
        let ok = [22, 3, 3, 0, 9, 2];
        cache.finish(key, None, &[21, 3, 3, 0, 2, 2]);
        assert!(cache.lookup(key).is_none());
        cache.finish(key, None, &ok);
        let first = cache.lookup(key);
        assert!(first.is_some());
        assert!(cache.lookup("test.example:127.0.0.1:8443").is_none());
        cache.finish(key, first, &ok);
        assert_eq!(cache.lookup(key), first);
        cache.finish(key, first, &[]);
        assert!(cache.lookup(key).is_none());
        cache.0.lock().unwrap().insert(
            key.into(),
            std::time::Instant::now() - Duration::from_secs(901),
        );
        assert!(cache.lookup(key).is_none());
    }

    #[derive(Debug, Clone, Copy)]
    enum Event {
        Reset,
        Timeout,
        Reply,
        Eof,
        NewData,
        MissingReceipt,
        Partial,
        Coalesced,
        Cancel,
    }

    async fn pair(listener: &TcpListener) -> (TcpStream, TcpStream) {
        let client = TcpStream::connect(listener.local_addr().unwrap())
            .await
            .unwrap();
        (client, listener.accept().await.unwrap().0)
    }

    #[tokio::test]
    async fn shared_deadline_includes_last_silent_reserve() {
        let server = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let (mut client, mut proxy) = pair(&server).await;
        let (mut upstream, _silent) = pair(&server).await;
        let (tx, mut rx) = std::sync::mpsc::channel();
        tx.send(()).unwrap();
        let data = crate::tls::fixture();
        client.write_all(&data).await.unwrap();
        let mut guard = None;
        let budget = Duration::from_millis(600);
        let start = tokio::time::Instant::now();
        let stages = [(crate::Trigger::Timeout, Split::retry_record(1)), (crate::Trigger::Timeout, Split::retry_record(3))];
        let attempts = first_exchange(
            &mut proxy, &mut upstream, &mut guard, &mut rx, None,
            Retry {
                shared: true,
                wait: budget,
                stages: &stages,
            },
            None,
        );
        let silent = async {
            let mut peers = Vec::new();
            for offset in [1, 3] {
                let mut peer = server.accept().await.unwrap().0;
                let mut wire = vec![0; data.len() + 5];
                peer.read_exact(&mut wire).await.unwrap();
                assert_eq!(wire[4], 62 + offset);
                peers.push(peer);
            }
            peers
        };
        let (result, _peers) = timeout(Duration::from_secs(2), async {
            tokio::join!(attempts, silent)
        }).await.unwrap();
        assert_eq!(result.unwrap_err().kind(), io::ErrorKind::TimedOut);
        assert!(start.elapsed() >= budget);
    }

    async fn scenario(event: Event) {
        let server = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let (mut client, mut proxy) = pair(&server).await;
        let (mut upstream, mut peer) = pair(&server).await;
        let (tx, mut rx) = std::sync::mpsc::channel();
        if !matches!(event, Event::MissingReceipt) {
            tx.send(()).unwrap();
        }
        let mut data = crate::tls::fixture();
        match event {
            Event::Partial => {
                data.pop();
            }
            Event::Coalesced => data.extend_from_slice(b"never resend"),
            _ => {}
        }
        client.write_all(&data).await.unwrap();
        let mut guard: Option<Box<dyn Send>> = Some(Box::new(()));
        let counters = Counters::default();
        let mut probe = crate::Probe {
            host: "example.org",
            address: std::net::Ipv4Addr::LOCALHOST,
            strategy: "disorder:1",
            packet_sent: false,
        };
        let stages = [(crate::Trigger::Torst, Split::retry_record(1))];
        let exchange = first_exchange(
            &mut proxy,
            &mut upstream,
            &mut guard,
            &mut rx,
            Some(&counters),
            Retry { shared: false, wait: Duration::from_millis(100), stages: &stages },
            Some(&mut probe),
        );
        let remote = async {
            let mut observed = vec![0; data.len()];
            peer.read_exact(&mut observed).await.unwrap();
            assert_eq!(observed, data);
            match event {
                Event::Reset | Event::MissingReceipt => {
                    socket2::SockRef::from(&peer)
                        .set_linger(Some(Duration::ZERO))
                        .unwrap();
                    drop(peer);
                }
                Event::Reply => peer.write_all(&[21]).await.unwrap(),
                Event::Eof => peer.shutdown().await.unwrap(),
                Event::NewData => client.write_all(b"next").await.unwrap(),
                Event::Cancel => client.shutdown().await.unwrap(),
                Event::Timeout => sleep(Duration::from_millis(160)).await,
                _ => {}
            }
        };
        let (result, _) = tokio::join!(exchange, remote);
        assert_eq!(
            probe.strategy,
            match event {
                Event::Reset => "reset/tlsrec:1+s",
                Event::Timeout => "timeout/tlsrec:1+s",
                _ => "disorder:1",
            }
        );
        assert_eq!(
            probe.packet_sent,
            matches!(event, Event::Reset | Event::Timeout)
        );
        if matches!(event, Event::MissingReceipt) {
            assert_eq!(result.unwrap_err().kind(), io::ErrorKind::ConnectionReset);
        } else {
            assert_eq!(
                result.unwrap() != 0,
                matches!(event, Event::Reset | Event::Timeout)
            );
        }
        if matches!(event, Event::Reset | Event::Timeout) {
            let mut retry = server.accept().await.unwrap().0;
            let mut wire = vec![0; data.len() + 5];
            retry.read_exact(&mut wire).await.unwrap();
            assert_eq!(wire[3..5], [0, 63]);
            assert_eq!(wire[5..68], data[5..68]);
            assert_eq!(wire[68..71], data[..3]);
            assert_eq!(wire[73..], data[68..]);
            assert_eq!(counters.snapshot().tcp_up, (2 * data.len() + 5) as u64);
            retry.write_all(b"ok").await.unwrap();
            let mut echo = [0; 2];
            upstream.read_exact(&mut echo).await.unwrap();
            assert_eq!(&echo, b"ok");
        } else {
            assert_eq!(counters.snapshot().tcp_up, data.len() as u64);
            if matches!(event, Event::Reply) {
                assert_eq!(upstream.read_u8().await.unwrap(), 21);
            }
            if matches!(event, Event::NewData) {
                assert_eq!(proxy.read_u8().await.unwrap(), b'n');
            }
        }
        assert!(
            timeout(Duration::from_millis(15), server.accept())
                .await
                .is_err(),
            "{event:?}"
        );
    }

    #[tokio::test]
    async fn first_response_only_and_no_application_replay() {
        use Event::*;
        for event in [
            Reset,
            Timeout,
            Reply,
            Eof,
            NewData,
            MissingReceipt,
            Partial,
            Coalesced,
            Cancel,
        ] {
            timeout(Duration::from_secs(4), scenario(event))
                .await
                .expect("scenario hung");
        }
    }
}

#[test]
fn retry_conditions_are_exclusive_and_bounded() {
    use crate::{Plan, Trigger};
    use io::ErrorKind::{ConnectionReset, TimedOut, UnexpectedEof};
    for (name, trigger) in [("reset", Trigger::Reset), ("timeout", Trigger::Timeout), ("torst", Trigger::Torst)] {
        assert_eq!(trigger.accepts(ConnectionReset), trigger != Trigger::Timeout);
        assert_eq!(trigger.accepts(TimedOut), trigger != Trigger::Reset);
        assert!(!trigger.accepts(UnexpectedEof));
        assert_eq!(format!("disorder:1/{name}/tlsrec:252+s").parse(), Ok(Plan::DisorderChain(trigger, 252)));
    }
    for bad in ["reset/tlsrec:0+s", "timeout/tlsrec:253+s", "none/tlsrec:3+s", "torst/tlsrec:1+s/extra"] {
        assert!(format!("disorder:1/{bad}").parse::<Plan>().is_err());
    }
}
