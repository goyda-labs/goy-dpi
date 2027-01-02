//! In-process inspection and managed server API.
pub use crate::check_sites::{CheckSites, DEFAULT_CHECK_SITES, MAX_CHECK_BYTES};
use crate::ServeConfig;
pub use crate::events::{Event, EventKind, EVENT_CAPACITY};
pub use crate::stats::Stats;

pub const VERSION: &str = env!("CARGO_PKG_VERSION");
pub const MAX_PROFILE_BYTES: usize = 16384;

#[derive(Debug, PartialEq, Eq)]
pub enum ProfileError {
    TooLarge,
    Encoding,
    Invalid(String),
    Unsupported(&'static str),
}

pub fn validate_profile(bytes: &[u8]) -> Result<ServeConfig, ProfileError> {
    if bytes.len() > MAX_PROFILE_BYTES {
        return Err(ProfileError::TooLarge);
    }
    let text = std::str::from_utf8(bytes).map_err(|_| ProfileError::Encoding)?;
    let config = ServeConfig::from_profile(text).map_err(ProfileError::Invalid)?;
    config.check_platform().map_err(ProfileError::Unsupported)?;
    Ok(config)
}

pub use crate::capabilities::report as capabilities;

use crate::{Plan, Policy, Settings, Split};
use std::sync::{Arc, RwLock};
use std::{io, net::TcpListener, thread};

impl Settings {
    fn prepare(base: &Policy, config: ServeConfig) -> io::Result<Self> {
        if !(1..=ServeConfig::MAX_SESSIONS).contains(&config.max_sessions) {
            return Err(io::ErrorKind::InvalidInput.into());
        }
        let mut policy = base.clone();
        policy.quic_pair |= config.quic_pair;
        let split = match config.plan {
            Plan::AutoRecords(stages) => {
                policy = policy.adaptive_records(stages)?;
                Split::default()
            }
            Plan::AutoChain(stages) => {
                policy = policy.adaptive_chain(stages)?;
                Split::default()
            }
            Plan::AutoHybrid => {
                policy = policy.adaptive_hybrid();
                Split::default()
            }
            Plan::AutoDns => {
                policy = policy.adaptive_dns();
                Split::default()
            }
            Plan::AutoDual => {
                policy = policy.adaptive_dual();
                Split::default()
            }
            Plan::AutoConnect => {
                policy = policy.adaptive_connect();
                Split::default()
            }
            Plan::AutoUdp => {
                policy = policy.adaptive_udp();
                Split::default()
            }
            Plan::AutoQuic => {
                policy = policy.adaptive_quic();
                Split::default()
            }
            Plan::Auto => {
                policy = policy.adaptive();
                Split::default()
            }
            Plan::DisorderChain(trigger, n) => {
                policy = policy.disorder_chain(trigger, n)?;
                Split::default()
            }
            Plan::Disorder | Plan::DisorderTorst => {
                policy = policy.disorder(config.plan == Plan::DisorderTorst)?;
                Split::default()
            }
            Plan::Stream(split) => split,
            _ => return Err(io::ErrorKind::Unsupported.into()),
        };
        Ok(Self { policy: Arc::new(policy), split, limit: config.max_sessions })
    }
}

/// Owns the loopback listener and workers. Dropping it stops all sessions.
pub struct Server {
    base: Policy,
    settings: Arc<RwLock<Settings>>,
    counters: std::sync::Arc<crate::stats::Counters>,
    port: u16,
    stop: Option<tokio::sync::oneshot::Sender<()>>,
    worker: Option<thread::JoinHandle<io::Result<()>>>,
}

impl Server {
    pub fn start(config: ServeConfig, mut policy: Policy) -> io::Result<Self> {
        let counters = Arc::new(crate::stats::Counters::default());
        policy.counters = Some(counters.clone());
        let initial = Settings::prepare(&policy, config.clone())?;
        let settings = Arc::new(RwLock::new(initial.clone()));
        let shared = settings.clone();
        let listener = TcpListener::bind(("127.0.0.1", config.port))?;
        let port = listener.local_addr()?.port();
        let (ready, started) = std::sync::mpsc::channel();
        let (signal, stop) = tokio::sync::oneshot::channel();
        let monitor = counters.clone();
        let worker = thread::Builder::new().name("goydpi".into()).spawn(move || {
            let result = crate::run_server(listener, initial,
                              Some(crate::Control { ready, stop, settings: shared }));
            if result.is_err() {
                monitor.events.push(0, EventKind::ServerError, 0);
            }
            result
        })?;
        let mut server = Self { base: policy, settings, counters, port, stop: Some(signal), worker: Some(worker) };
        if started.recv().is_err() {
            server.shutdown()?;
            return Err(io::Error::other("server exited during startup"));
        }
        Ok(server)
    }

    /// Replace the full profile for future sessions. Zero retains the bound port.
    pub fn reload(&self, config: ServeConfig) -> io::Result<()> {
        if !self.is_running() {
            return Err(io::ErrorKind::NotConnected.into());
        }
        if config.port != 0 && config.port != self.port {
            return Err(io::ErrorKind::AddrNotAvailable.into());
        }
        let next = Settings::prepare(&self.base, config)?;
        let mut current = self.settings.write().unwrap_or_else(|e| e.into_inner());
        *current = next;
        self.counters.events.push(0, EventKind::Reloaded, 0);
        Ok(())
    }

    /// Removes the oldest event without waiting for a new one.
    pub fn poll_event(&self) -> Option<Event> { self.counters.events.pop() }

    pub fn stats(&self) -> Stats { self.counters.snapshot() }

    pub fn port(&self) -> u16 { self.port }

    pub fn is_running(&self) -> bool {
        self.worker.as_ref().is_some_and(|job| !job.is_finished())
    }

    pub fn stop(mut self) -> io::Result<()> {
        self.shutdown()
    }

    fn shutdown(&mut self) -> io::Result<()> {
        if let Some(signal) = self.stop.take() {
            let _ = signal.send(());
        }
        if let Some(job) = self.worker.take() {
            return job.join().map_err(|_| io::Error::other("server panicked"))?;
        }
        Ok(())
    }
}

impl Drop for Server {
    fn drop(&mut self) {
        let _ = self.shutdown();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn profile() -> ServeConfig {
        ServeConfig::parse("0", &["direct"]).unwrap()
    }

    #[test]
    fn reload_preserves_base_policy_and_prior_snapshot() {
        let server = Server::start(profile(), Policy::parse("blocked.test").unwrap()).unwrap();
        let mut next = profile();
        next.plan = Plan::Auto;
        next.quic_pair = true;
        server.reload(next.clone()).unwrap();
        let previous = server.settings.read().unwrap().clone();
        assert!(previous.policy.selector.is_some() && previous.policy.quic_pair);
        next.max_sessions = 0;
        assert_eq!(server.reload(next).unwrap_err().kind(), io::ErrorKind::InvalidInput);
        assert!(Arc::ptr_eq(&previous.policy, &server.settings.read().unwrap().policy));
        server.reload(profile()).unwrap();
        let current = server.settings.read().unwrap();
        assert!(current.policy.selector.is_none() && !current.policy.quic_pair);
        assert!(previous.policy.selector.is_some() && previous.policy.quic_pair);
        for snapshot in [&previous, &*current] {
            assert!(snapshot.policy.blocked("sub.blocked.test").unwrap());
        }
    }

    #[test]
    fn concurrent_reloads_publish_complete_profiles() {
        let server = Server::start(profile(), Policy::default()).unwrap();
        let split = "split:1".parse::<Split>().unwrap();
        thread::scope(|scope| {
            for i in 0..4 {
                let server = &server;
                let split = &split;
                scope.spawn(move || {
                    for _ in 0..32 {
                        let mut config = profile();
                        if i % 2 == 0 {
                            config.plan = Plan::Stream(split.clone());
                            config.max_sessions = 2;
                            config.quic_pair = true;
                        }
                        server.reload(config).unwrap();
                        let snapshot = server.settings.read().unwrap();
                        if snapshot.policy.quic_pair {
                            assert_eq!(snapshot.limit, 2);
                            assert_eq!(&snapshot.split, split);
                        } else {
                            assert_eq!(snapshot.limit, 64);
                            assert_eq!(snapshot.split, Split::default());
                        }
                    }
                });
            }
        });
        assert_eq!(server.poll_event().unwrap().kind, EventKind::Started);
        for _ in 0..128 {
            assert_eq!(server.poll_event().unwrap().kind, EventKind::Reloaded);
        }
        assert!(server.poll_event().is_none());
    }
}

/// Offline coverage JSON for one UTF-8 preview command. No server state is accessed.
pub fn preview_coverage(data: &[u8]) -> Result<String, ProfileError> {
    if data.len() > MAX_PROFILE_BYTES {
        return Err(ProfileError::TooLarge);
    }
    let text = std::str::from_utf8(data).map_err(|_| ProfileError::Encoding)?;
    let preview = crate::catalog::Preview::parse(text).map_err(ProfileError::Invalid)?;
    Ok(preview.coverage_report())
}

#[test]
fn preview_api_contract() {
    assert_eq!(preview_coverage(&[255]), Err(ProfileError::Encoding));
    assert_eq!(preview_coverage(&[0; MAX_PROFILE_BYTES + 1]), Err(ProfileError::TooLarge));
    assert!(matches!(preview_coverage(b""), Err(ProfileError::Invalid(_))));
    let command = b"--filter-tcp=~1-65535 --lua-desync=multisplit:pos=1";
    assert_eq!(preview_coverage(command).unwrap(),
        r#"{"schema":1,"scope":"tcp_coverage","unmatched":65535,"blocks":[{"block":1,"status":"empty","selected":0,"same_plan":0,"different_plan":0,"blocked_by":[]}]}"#);
}
