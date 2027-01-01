//! What one transfer put on the wire and how long each source took to set up.
//!
//! Two questions a total time cannot answer. How many payload bytes did the
//! connections take off their sockets compared with the object's size, and where
//! did the time before the first byte go, per source: name lookup, TCP connect,
//! proxy hop, TLS handshake, the probe's wait for its first response byte, and
//! the delay until the first range request was issued.
//!
//! A [`Telemetry`] is owned by the caller and handed to the transport through
//! [`crate::Connector::telemetry`]; a connector that returns `None` costs the
//! fetch loops one `Option` test per request. The byte counters are a relaxed
//! atomic add per socket read, next to a read syscall.

use crate::Target;
use serde::Serialize;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Mutex;
use std::time::{Duration, Instant};

/// A stage of bringing up a source, in the order a fresh connection pays them.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Phase {
    /// A name lookup that reached the resolver; a cache hit is counted apart.
    Dns,
    /// TCP connect to the first address that answered.
    Connect,
    /// SOCKS or `CONNECT` negotiation with a proxy, before TLS.
    Proxy,
    /// TLS handshake.
    Tls,
    /// From the probe request being written to the first byte of its response.
    ProbeFirstByte,
}

/// Count and durations of one phase on one source.
#[derive(Clone, Copy, Debug, Default, PartialEq, Serialize)]
pub struct PhaseStat {
    pub count: u32,
    /// The first occurrence, which is the cold cost.
    pub first_s: f64,
    pub mean_s: f64,
    pub max_s: f64,
}

/// Setup of one source, keyed by the host and port the transport dialled.
#[derive(Clone, Debug, Default, PartialEq, Serialize)]
pub struct SourceSetup {
    pub host: String,
    pub port: u16,
    pub dns: PhaseStat,
    /// Lookups answered from the process-wide cache.
    pub dns_cache_hits: u32,
    pub connect: PhaseStat,
    pub proxy: PhaseStat,
    pub tls: PhaseStat,
    pub probe_first_byte: PhaseStat,
    /// Seconds from the telemetry epoch to the first range request on this source.
    pub first_get_issued_s: Option<f64>,
}

/// What a transfer cost, as read at its end.
#[derive(Clone, Debug, Default, PartialEq, Serialize)]
pub struct Report {
    /// Response-body bytes taken off the sockets by range fetches, before any
    /// clamp to a shrunk range. Headers, TLS records and chunk framing excluded.
    pub payload_bytes_read: u64,
    /// The subset of `payload_bytes_read` written to the sink.
    pub payload_bytes_written: u64,
    pub sources: Vec<SourceSetup>,
}

#[derive(Default)]
struct Acc {
    count: u32,
    first: f64,
    sum: f64,
    max: f64,
}

impl Acc {
    fn add(&mut self, took: f64) {
        if self.count == 0 {
            self.first = took;
        }
        self.count += 1;
        self.sum += took;
        self.max = self.max.max(took);
    }

    fn stat(&self) -> PhaseStat {
        PhaseStat {
            count: self.count,
            first_s: self.first,
            mean_s: if self.count == 0 {
                0.0
            } else {
                self.sum / f64::from(self.count)
            },
            max_s: self.max,
        }
    }
}

#[derive(Default)]
struct SourceAcc {
    host: String,
    port: u16,
    dns: Acc,
    dns_cache_hits: u32,
    connect: Acc,
    proxy: Acc,
    tls: Acc,
    probe: Acc,
    first_get: Option<f64>,
}

/// Byte counters and per-source setup timings for one transfer.
pub struct Telemetry {
    epoch: Instant,
    read: AtomicU64,
    written: AtomicU64,
    sources: Mutex<Vec<SourceAcc>>,
}

impl Telemetry {
    /// Times are measured from `epoch`, normally when the job started.
    pub fn new(epoch: Instant) -> Self {
        Self {
            epoch,
            read: AtomicU64::new(0),
            written: AtomicU64::new(0),
            sources: Mutex::new(Vec::new()),
        }
    }

    /// Count payload bytes taken off a socket.
    #[inline]
    pub fn add_read(&self, n: u64) {
        self.read.fetch_add(n, Ordering::Relaxed);
    }

    /// Count payload bytes written to the sink.
    #[inline]
    pub fn add_written(&self, n: u64) {
        self.written.fetch_add(n, Ordering::Relaxed);
    }

    fn with_source(&self, t: &Target, f: impl FnOnce(&mut SourceAcc)) {
        let Ok(mut all) = self.sources.lock() else {
            return;
        };
        let at = match all
            .iter()
            .position(|s| s.host == t.host && s.port == t.port)
        {
            Some(i) => i,
            None => {
                all.push(SourceAcc {
                    host: t.host.clone(),
                    port: t.port,
                    ..SourceAcc::default()
                });
                all.len() - 1
            }
        };
        f(&mut all[at]);
    }

    /// Record one phase of bringing up a connection to `t`.
    pub fn record(&self, t: &Target, phase: Phase, took: Duration) {
        let took = took.as_secs_f64();
        self.with_source(t, |s| match phase {
            Phase::Dns => s.dns.add(took),
            Phase::Connect => s.connect.add(took),
            Phase::Proxy => s.proxy.add(took),
            Phase::Tls => s.tls.add(took),
            Phase::ProbeFirstByte => s.probe.add(took),
        });
    }

    /// Record a name lookup answered without reaching the resolver.
    pub fn record_dns_cache_hit(&self, t: &Target) {
        self.with_source(t, |s| s.dns_cache_hits += 1);
    }

    /// Record that a range request to `t` is being issued now; only the first counts.
    pub fn record_get_issued(&self, t: &Target) {
        let at = self.epoch.elapsed().as_secs_f64();
        self.with_source(t, |s| {
            s.first_get.get_or_insert(at);
        });
    }

    /// Seconds since the epoch.
    pub fn elapsed(&self) -> f64 {
        self.epoch.elapsed().as_secs_f64()
    }

    /// Read the counters and the per-source setup as they stand.
    pub fn report(&self) -> Report {
        let sources = self
            .sources
            .lock()
            .map(|all| {
                all.iter()
                    .map(|s| SourceSetup {
                        host: s.host.clone(),
                        port: s.port,
                        dns: s.dns.stat(),
                        dns_cache_hits: s.dns_cache_hits,
                        connect: s.connect.stat(),
                        proxy: s.proxy.stat(),
                        tls: s.tls.stat(),
                        probe_first_byte: s.probe.stat(),
                        first_get_issued_s: s.first_get,
                    })
                    .collect()
            })
            .unwrap_or_default();
        Report {
            payload_bytes_read: self.read.load(Ordering::Relaxed),
            payload_bytes_written: self.written.load(Ordering::Relaxed),
            sources,
        }
    }
}

impl std::fmt::Debug for Telemetry {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("Telemetry").finish_non_exhaustive()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn target(host: &str, port: u16) -> Target {
        Target::direct(host, port, "/")
    }

    #[test]
    fn phases_accumulate_per_source_with_the_first_as_the_cold_cost() {
        let tel = Telemetry::new(Instant::now());
        let a = target("a.example", 443);
        let b = target("b.example", 80);
        tel.record(&a, Phase::Connect, Duration::from_millis(40));
        tel.record(&a, Phase::Connect, Duration::from_millis(10));
        tel.record(&a, Phase::Tls, Duration::from_millis(90));
        tel.record(&b, Phase::Dns, Duration::from_millis(7));
        tel.record_dns_cache_hit(&b);
        tel.record_dns_cache_hit(&b);
        let r = tel.report();
        assert_eq!(r.sources.len(), 2);
        let (sa, sb) = (&r.sources[0], &r.sources[1]);
        assert_eq!((sa.host.as_str(), sa.port), ("a.example", 443));
        assert_eq!(sa.connect.count, 2);
        assert!((sa.connect.first_s - 0.040).abs() < 1e-9);
        assert!((sa.connect.mean_s - 0.025).abs() < 1e-9);
        assert!((sa.connect.max_s - 0.040).abs() < 1e-9);
        assert_eq!(sa.tls.count, 1);
        assert_eq!(sa.dns, PhaseStat::default());
        assert_eq!((sb.dns.count, sb.dns_cache_hits), (1, 2));
        assert_eq!(sb.connect, PhaseStat::default());
    }

    #[test]
    fn only_the_first_range_request_per_source_is_kept() {
        let tel = Telemetry::new(Instant::now());
        let t = target("a.example", 80);
        assert_eq!(tel.report().sources.len(), 0);
        tel.record_get_issued(&t);
        let first = tel.report().sources[0].first_get_issued_s.unwrap();
        std::thread::sleep(Duration::from_millis(5));
        tel.record_get_issued(&t);
        assert_eq!(tel.report().sources[0].first_get_issued_s, Some(first));
    }

    #[test]
    fn byte_counters_start_at_zero_and_add_up() {
        let tel = Telemetry::new(Instant::now());
        tel.add_read(100);
        tel.add_read(28);
        tel.add_written(120);
        let r = tel.report();
        assert_eq!((r.payload_bytes_read, r.payload_bytes_written), (128, 120));
    }
}
