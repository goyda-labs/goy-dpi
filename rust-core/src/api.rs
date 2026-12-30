//! In-process inspection and managed server API.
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

use crate::{Plan, Policy, Split};
use std::{io, net::TcpListener, thread};

/// Owns the loopback listener and workers. Dropping it stops all sessions.
pub struct Server {
    counters: std::sync::Arc<crate::stats::Counters>,
    port: u16,
    stop: Option<tokio::sync::oneshot::Sender<()>>,
    worker: Option<thread::JoinHandle<io::Result<()>>>,
}

impl Server {
    pub fn start(config: ServeConfig, mut policy: Policy) -> io::Result<Self> {
        if config.quic_pair {
            policy = policy.with_quic_pair();
        }
        let split = match config.plan {
            Plan::Auto => {
                policy = policy.adaptive();
                Split::default()
            }
            Plan::Stream(split) => split,
            _ => return Err(io::Error::from(io::ErrorKind::Unsupported)),
        };
        let listener = TcpListener::bind(("127.0.0.1", config.port))?;
        let port = listener.local_addr()?.port();
        let (ready, started) = std::sync::mpsc::channel();
        let (signal, stop) = tokio::sync::oneshot::channel();
        let counters = std::sync::Arc::new(crate::stats::Counters::default());
        policy.counters = Some(counters.clone());
        let monitor = counters.clone();
        let worker = thread::Builder::new().name("goydpi".into()).spawn(move || {
            let result = crate::run_server(listener, policy, split, config.max_sessions,
                              Some(crate::Control { ready, stop }));
            if result.is_err() {
                monitor.events.push(0, EventKind::ServerError, 0);
            }
            result
        })?;
        let mut server = Self { counters, port, stop: Some(signal), worker: Some(worker) };
        if started.recv().is_err() {
            server.shutdown()?;
            return Err(io::Error::other("server exited during startup"));
        }
        Ok(server)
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
