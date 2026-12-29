//! Optional loopback profiling. No addresses or payloads are recorded.
use std::time::Instant;

pub fn kib(name: &str, fallback: usize) -> usize {
    std::env::var(name)
        .ok()
        .and_then(|v| v.parse().ok())
        .filter(|n| (4..=1024).contains(n))
        .unwrap_or(fallback)
        * 1024
}

#[derive(Default)]
pub struct Profile {
    pub bytes: usize,
    pub reads: usize,
    pub read_ns: u64,
    pub write_ns: u64,
    pub slow_reads: usize,
    pub slow_writes: usize,
}

impl Profile {
    pub fn read(&mut self, start: Instant, n: usize) {
        let t = start.elapsed().as_nanos() as u64;
        self.bytes += n;
        self.reads += 1;
        self.read_ns += t;
        self.slow_reads += usize::from(t >= 50000);
    }
    pub fn write(&mut self, start: Instant) {
        let t = start.elapsed().as_nanos() as u64;
        self.write_ns += t;
        self.slow_writes += usize::from(t >= 50000);
    }
}
impl Drop for Profile {
    fn drop(&mut self) {
        if self.bytes >= 1024 * 1024 {
            eprintln!(
                "PROFILE {} {} {} {} {} {}",
                self.bytes,
                self.reads,
                self.read_ns,
                self.write_ns,
                self.slow_reads,
                self.slow_writes
            );
        }
    }
}
