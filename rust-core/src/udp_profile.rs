//! Diagnostic builds only. Bound per-association memory and sort after close.
use std::time::Instant;

#[derive(Default)]
pub(crate) struct Samples {
    up: Vec<u64>,
    down: Vec<u64>,
    paired: usize,
    pub dns_queries: usize,
    pub dns_hits: usize,
}

impl Samples {
    pub fn record(&mut self, start: Instant, down: bool, paired: bool) {
        let ns = start.elapsed().as_nanos() as u64;
        let values = if down { &mut self.down } else { &mut self.up };
        if values.len() < 16384 {
            values.push(ns);
        }
        self.paired += usize::from(paired);
    }
}

impl Drop for Samples {
    fn drop(&mut self) {
        for (dir, values) in [("up", &mut self.up), ("down", &mut self.down)] {
            if values.is_empty() {
                continue;
            }
            values.sort_unstable();
            let n = values.len();
            let percentile = |p: usize| values[(n * p).div_ceil(100) - 1];
            eprintln!(
                "udp-profile dir={dir} n={n} p50_ns={} p95_ns={} p99_ns={} pairs={} dns_queries={} dns_hits={}",
                percentile(50),
                percentile(95),
                percentile(99),
                self.paired, self.dns_queries, self.dns_hits
            );
        }
    }
}
