//! Prefer a recently reachable fallback only while DNS still returns it.
use std::{
    collections::HashMap,
    net::SocketAddr,
    sync::Mutex,
    time::{Duration, Instant},
};

const TTL: Duration = Duration::from_secs(60);
const CAPACITY: usize = 256;

struct Entry {
    preferred: Option<SocketAddr>,
    until: Instant,
    last_success: u64,
}

#[derive(Default)]
struct Table {
    entries: HashMap<String, Entry>,
    sequence: u64,
}

#[derive(Default)]
pub(crate) struct Routes(Mutex<Table>);

impl Routes {
    pub fn order(&self, key: &str, candidates: &mut [SocketAddr]) -> u64 {
        let mut table = self.0.lock().unwrap();
        table.sequence += 1;
        let ticket = table.sequence;
        let now = Instant::now();
        if let Some(entry) = table.entries.get(key) {
            if entry.until > now {
                let Some(address) = entry.preferred else {
                    return ticket;
                };
                if let Some(pos) = candidates.iter().position(|a| *a == address) {
                    candidates[..=pos].rotate_right(1);
                    return ticket;
                }
            }
            table.entries.remove(key);
        }
        if table.entries.len() >= CAPACITY {
            if let Some(old) = table
                .entries
                .iter()
                .min_by_key(|(_, entry)| (entry.preferred.is_some(), entry.until))
                .map(|(k, _)| k.clone())
            {
                table.entries.remove(&old);
            }
        }
        // Tickets older than this generation cannot revive an expired address.
        table.entries.insert(
            key.to_owned(),
            Entry {
                preferred: None,
                until: now + TTL,
                last_success: ticket - 1,
            },
        );
        ticket
    }

    pub fn remember(&self, key: &str, address: SocketAddr, ticket: u64, fallback: bool) {
        let mut table = self.0.lock().unwrap();
        let Some(entry) = table.entries.get_mut(key) else {
            return;
        };
        let now = Instant::now();
        if now >= entry.until || ticket <= entry.last_success {
            return;
        }
        entry.last_success = ticket;
        if fallback && entry.preferred != Some(address) {
            entry.preferred = Some(address);
            entry.until = now + TTL;
        } else if !fallback && entry.preferred != Some(address) {
            entry.preferred = None;
        }
    }
}

// SOCKS clients may pipeline payload. Peek once and never consume those bytes.
pub(crate) async fn while_open<T>(
    client: &tokio::net::TcpStream,
    attempt: impl std::future::Future<Output = T>,
) -> Option<T> {
    tokio::pin!(attempt);
    let mut byte = [0];
    tokio::select! {
        biased;
        result = client.peek(&mut byte) => match result {
            Ok(0) | Err(_) => None,
            Ok(_) => Some(attempt.await),
        },
        result = &mut attempt => Some(result),
    }
}

// Both futures belong to the caller. Dropping this function cancels both sockets.
pub(crate) async fn stagger<T>(
    first: impl std::future::Future<Output = std::io::Result<T>>,
    second: impl std::future::Future<Output = std::io::Result<T>>,
    delay: Duration,
) -> std::io::Result<(T, bool)> {
    tokio::pin!(first, second);
    tokio::select! {
        biased;
        result = &mut first => return match result {
            Ok(value) => Ok((value, false)),
            Err(_) => second.await.map(|v| (v, true)),
        },
        _ = tokio::time::sleep(delay) => {}
    }
    tokio::select! {
        biased;
        result = &mut first => match result {
            Ok(value) => Ok((value, false)),
            Err(_) => second.await.map(|v| (v, true)),
        },
        result = &mut second => match result {
            Ok(value) => Ok((value, true)),
            Err(_) => first.await.map(|v| (v, false)),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn stagger_handles_slow_refused_and_fast_first() {
        let delay = Duration::from_millis(5);
        let fast = stagger(
            async { Ok(1) },
            async { panic!("unneeded connection") },
            delay,
        )
        .await;
        assert_eq!(fast.unwrap(), (1, false));
        let start = Instant::now();
        let slow = stagger(std::future::pending(), async { Ok(2) }, delay).await;
        assert_eq!(slow.unwrap(), (2, true));
        assert!(start.elapsed() >= delay);
        let refused = async { Err(std::io::ErrorKind::ConnectionRefused.into()) };
        let later = async {
            tokio::time::sleep(delay * 3).await;
            Ok(1)
        };
        assert_eq!(stagger(later, refused, delay).await.unwrap(), (1, false));
    }
    #[test]
    fn concurrent_successes_respect_request_order_and_expiry() {
        let routes = Routes::default();
        let a = "[::1]:80".parse().unwrap();
        let b = "127.0.0.1:80".parse().unwrap();
        let barrier = std::sync::Barrier::new(16);
        std::thread::scope(|scope| {
            for i in 0..16 {
                let ticket = routes.order("h", &mut [a, b]);
                let (routes, barrier) = (&routes, &barrier);
                scope.spawn(move || {
                    barrier.wait();
                    routes.remember("h", if i % 2 == 0 { a } else { b }, ticket, true);
                });
            }
        });
        let mut list = [a, b];
        let stale = routes.order("h", &mut list);
        assert_eq!(list, [b, a]);
        let latest = routes.order("h", &mut list);
        let expiry = routes.0.lock().unwrap().entries["h"].until;
        routes.remember("h", b, latest, false);
        routes.remember("h", a, stale, true);
        assert_eq!(routes.0.lock().unwrap().entries["h"].until, expiry);
        let late = routes.order("h", &mut [a, b]);
        routes.order("h", &mut [a]);
        routes.remember("h", b, late, true);
        let mut list = [a, b];
        let old = routes.order("h", &mut list);
        assert_eq!(list, [a, b]);
        routes.0.lock().unwrap().entries.get_mut("h").unwrap().until = Instant::now();
        routes.order("h", &mut list);
        routes.remember("h", b, old, true);
        routes.order("h", &mut list);
        assert_eq!(list, [a, b]);
    }

    async fn pair(host: &str) -> (tokio::net::TcpStream, tokio::net::TcpStream) {
        let listener = tokio::net::TcpListener::bind(host).await.unwrap();
        let (client, accepted) = tokio::join!(
            tokio::net::TcpStream::connect(listener.local_addr().unwrap()),
            listener.accept()
        );
        (client.unwrap(), accepted.unwrap().0)
    }

    #[tokio::test]
    async fn cancellation_releases_pending_dual_sockets() {
        use tokio::{io::AsyncReadExt, time::timeout};
        for both in [false, true] {
            let (client, proxy) = pair("127.0.0.1:0").await;
            let (v4, mut remote4) = pair("127.0.0.1:0").await;
            let (v6, mut remote6) = pair("[::1]:0").await;
            let (tx, mut rx) = tokio::sync::mpsc::channel(2);
            let held = |s: tokio::net::TcpStream, tx: tokio::sync::mpsc::Sender<()>| async move {
                tx.send(()).await.unwrap();
                s.readable().await?;
                Ok(s)
            };
            let delay = if both {
                Duration::from_millis(5)
            } else {
                Duration::from_secs(10)
            };
            let task = tokio::spawn(async move {
                while_open(&proxy, stagger(held(v6, tx.clone()), held(v4, tx), delay)).await
            });
            timeout(Duration::from_secs(2), async {
                assert!(rx.recv().await.is_some());
                if both {
                    assert!(rx.recv().await.is_some());
                }
                drop(client);
                assert!(task.await.unwrap().is_none());
                assert_eq!(remote4.read(&mut [0]).await.unwrap(), 0);
                assert_eq!(remote6.read(&mut [0]).await.unwrap(), 0);
            })
            .await
            .unwrap();
        }
    }

    #[tokio::test]
    async fn early_data_is_preserved() {
        use tokio::io::{AsyncReadExt, AsyncWriteExt};
        let (mut client, mut proxy) = pair("127.0.0.1:0").await;
        client.write_all(b"early").await.unwrap();
        proxy.readable().await.unwrap();
        assert_eq!(while_open(&proxy, async { 42 }).await, Some(42));
        let mut data = [0; 5];
        proxy.read_exact(&mut data).await.unwrap();
        assert_eq!(&data, b"early");
    }
}
