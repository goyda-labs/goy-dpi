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

#[cfg(test)]
mod tests {
    use super::*;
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
