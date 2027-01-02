//! Prefer a recently reachable fallback only while DNS still returns it.
use std::{
    collections::HashMap,
    net::SocketAddr,
    sync::Mutex,
    time::{Duration, Instant},
};

const TTL: Duration = Duration::from_secs(60);
const CAPACITY: usize = 256;

#[derive(Default)]
pub(crate) struct Routes(Mutex<HashMap<String, (SocketAddr, Instant)>>);

impl Routes {
    pub fn order(&self, key: &str, candidates: &mut [SocketAddr]) {
        let mut routes = self.0.lock().unwrap();
        if let Some(&(address, start)) = routes.get(key) {
            if start.elapsed() < TTL {
                if let Some(pos) = candidates.iter().position(|a| *a == address) {
                    candidates[..=pos].rotate_right(1);
                    return;
                }
            }
            routes.remove(key);
        }
    }

    pub fn remember(&self, key: String, address: SocketAddr, started: Instant) {
        let mut routes = self.0.lock().unwrap();
        if started.elapsed() >= TTL || routes.get(&key).is_some_and(|(_, when)| *when >= started) {
            return;
        }
        if routes.len() >= CAPACITY && !routes.contains_key(&key) {
            if let Some(old) = routes
                .iter()
                .min_by_key(|(_, (_, t))| *t)
                .map(|(k, _)| k.clone())
            {
                routes.remove(&old);
            }
        }
        routes.insert(key, (address, started));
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
    fn fallback_must_remain_in_dns_and_expire() {
        let routes = Routes::default();
        let a = "[::1]:80".parse().unwrap();
        let b = "127.0.0.1:80".parse().unwrap();
        let now = Instant::now();
        routes.remember("h".into(), b, now);
        routes.remember("h".into(), a, now - Duration::from_millis(1));
        let mut list = [a, b];
        routes.order("h", &mut list);
        assert_eq!(list, [b, a]);
        routes.order("h", &mut [a]);
        list = [a, b];
        routes.order("h", &mut list);
        assert_eq!(list, [a, b]);
        routes.0.lock().unwrap().insert("h".into(), (b, now - TTL));
        routes.order("h", &mut list);
        assert_eq!(list, [a, b]);
    }
}
