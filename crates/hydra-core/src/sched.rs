//! The scheduler kernel: pure state machine, no I/O, no clock, no allocation
//! in the steady state.
//!
//! The caller drives it: feed observations (`on_bytes`, `on_complete`), call
//! `tick(now)`, and act on the returned `Action`s. This is what lets the same
//! code run under the discrete-event simulator and under real HTTP.
//!
//! Implements dynamic range partitioning, divergence-triggered steal-to-equalize,
//! work-conserving assignment, queue dispatch, stall reclamation, and greedy concurrency.
//! The idle-steal rule, the divergence repair and the profitability test are
//! selectable through [`StealConfig`].

// `!(rate > 0.0)` is how an unmeasured rate, NaN included, is turned away.
#![allow(clippy::neg_cmp_op_on_partial_ord)]

use crate::intervals::{IntervalSet, Range};

/// Minimum steal quantum. A range rebalance smaller than this is not worth request overhead.
pub const STEAL_QUANTUM: u64 = 64 * 1024;

/// Bounded repairs per tick, so a tick is O(R * n).
const MAX_REPAIRS_PER_TICK: usize = 4;

/// EWMA weight on the newest goodput sample.
const RATE_ALPHA: f64 = 0.3;

/// sched6, wall-clocked estimator: the time constant that gives a sample of one
/// `RATE_WINDOW` the weight `RATE_ALPHA`, `-RATE_WINDOW / ln(1 - RATE_ALPHA)`.
/// A sample that spans more time weighs more, `1 - exp(-span / RATE_TAU)`, so
/// the estimate follows a rate change in the same time however sparsely the
/// bytes arrive.
const RATE_TAU: f64 = 0.560_734;

/// sched6: how long an idle connection declines before it probes, and the
/// longest a probe may take at the rate the connection last had.
const PROBE_AFTER: f64 = 1.0;
const PROBE_HOLD: f64 = 2.0;
/// sched7: how many closed rate samples the "recent" victim rate spans. Four
/// samples are at least `4 * RATE_WINDOW` = 0.8 s: longer than the persistence a
/// divergence steal waits for, so by the time a steal is sized the window lies
/// after the rate change that caused it; and long enough that a connection whose
/// bytes arrive in writes of `b` bytes is measured to within `b / 0.8 s`.
const RECENT_SAMPLES: usize = 4;
/// sched25: the record behind the gate of `end2p`, the rates of the newest
/// `RECORD` closed samples (`RECORD - 1` adjacent pairs).
const RECORD: usize = 17;
/// sched25: two adjacent samples of the record differ if the larger exceeds
/// this multiple of the smaller.
const RECORD_STEP: f64 = 1.25;
/// sched25: the gate asks whether the levels last until both connections end,
/// and looks at most this many samples ahead.
const GATE_SAMPLES: f64 = 6.0;

/// sched11: how many of a connection's typical gaps between arrivals a rate
/// sample must span. A sample of span `s` over arrivals `g` apart can miss one
/// batch, a relative error of `g / s`.
const GAP_FACTOR: f64 = 4.0;

/// sched11: the longest a gap-scaled sample is allowed to wait.
const GAP_WINDOW_MAX: f64 = 2.0;
/// sched7: how much faster than the latest finisher an idle connection must be
/// to relieve it when the connection with most bytes has turned it away.
const IDLE_LATEST_SPEEDUP: f64 = 2.0;
/// A probe is issued only while the transfer is projected to last at least this
/// many probe holds: what it learns must still be usable, and its piece must be
/// back before the end game. Waits between probes double up to `PROBE_WAIT_MAX`.
const PROBE_MIN_REMAINING_HOLDS: f64 = 4.0;
/// sched12: how many rate windows of the victim's rate a blind probe asks for. A
/// path that has come back at the victim's rate closes that many samples on it.
const BLIND_PROBE_WINDOWS: f64 = 2.0;
/// sched12: a blind probe is made while the transfer is projected to outlast this
/// many times what a path that is back needs for it (the windows and a setup).
/// With less left, the share that would follow the probe could not pay for both.
const BLIND_MIN_REMAINING_HOLDS: f64 = 2.0;
const PROBE_WAIT_MAX: f64 = 30.0;
/// Rate samples a connection must have produced before repair may move work
/// on to it or off it.
///
/// Each sample is one `RATE_WINDOW` of arrivals, so this is the first
/// `REPAIR_WARM_SAMPLES * RATE_WINDOW` seconds of delivery on a request — long
/// enough that the estimate has left slow start behind, short enough that a
/// connection genuinely slower than its peers is noticed within the first
/// second. See `pick_victim_taker`.
const REPAIR_WARM_SAMPLES: u32 = 3;
/// How long a divergence between two BUSY connections must persist before it is
/// acted on.
///
/// The rate estimate is a smoothed window, and smoothing lags: two connections
/// on one fair path show apparent divergences of 15-20% for a window or two
/// while their estimates catch up with each other, and the repair test cannot
/// tell that from a connection that is genuinely slower. Traced on a uniform
/// four-connection transfer with perfectly fair TCP (four plain single-connection ranges
/// finish within 10 ms of each other): the good runs stole 9 and 17 MB slivers
/// at t=0.8 s and t=1.8 s on exactly such a blip, and each sliver became an
/// orphan that cost a fresh round trip in the tail; the bad runs cascaded into
/// twenty shrinks, each one changing the ETAs that justified the next. Lag
/// clears within a few windows. Slowness does not. Waiting this long separates
/// them, and a repair that is worth making in second three is still worth
/// making in second four.
///
/// Not applied to a victim the detector has graded as collapsing, nor to an
/// idle taker: the first is measured evidence, the second is free capacity.
const REPAIR_PERSIST: f64 = 3.0 * RATE_WINDOW;
/// The same wait expressed in setup costs, whichever is longer. Six is a few
/// round trips past the point where two flows that started together have
/// left slow start; see the repair loop in `tick`.
const REPAIR_PERSIST_DELTAS: f64 = 6.0;

/// Minimum wall clock a rate sample must span, in seconds.
///
/// Below this the quotient is dominated by socket buffering rather than by the
/// link: consecutive `read()` calls draining one already-arrived TCP window return
/// in microseconds and imply a rate the network never achieved. 200 ms is long
/// enough to average over several windows and short enough that a genuine collapse
/// is still graded within the stall timeout.
const RATE_WINDOW: f64 = 0.2;

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Action {
    /// Issue `GET` with `Range: bytes=lo-(hi-1)` on this connection.
    Request { conn: usize, range: Range },
    /// Stop reading this connection's current response; its range was reclaimed.
    Cancel { conn: usize },
    /// The far end of this connection's in-flight range moved DOWN to `hi`: a
    /// repair handed the tail `[hi, old_hi)` to another connection. Stop reading
    /// at `hi`.
    ///
    /// # Why this action has to exist
    ///
    /// The whole claim of this scheduler is that shrinking a laggard's range is
    /// free, because an HTTP range request names both ends and the far end is
    /// enforced by the client. That is true of the protocol. It was NOT true of
    /// this implementation: the repair below moved `conns[vi].range` and emitted
    /// nothing, while the transport's fetch loop runs `while off < hi` against
    /// the `hi` it captured when the request was spawned. The victim therefore
    /// kept pulling the bytes it had just been relieved of, at the same time as
    /// the taker pulled them, over the same bottleneck.
    ///
    /// So each repair cost roughly one stolen span of duplicated traffic instead
    /// of nothing, and since the duplicate traffic slowed the honest
    /// connections, it manufactured the very divergence that triggers a repair.
    /// That positive feedback loop is the measured "repair storm": at n=8 on a
    /// stationary 5.3 MB transfer, 32-49 repairs where the correct count is 0,
    /// with in-run throughput decaying 439 -> 306 KiB/s.
    ///
    /// A caller that ignores this action is not merely leaving an optimisation
    /// on the table; it reintroduces the storm.
    Shrink { conn: usize, hi: u64 },
}

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Capability {
    /// Ranges honoured, length known, strong validator: full scheduling.
    Full,
    /// Ranges honoured but no validator: partition, but pin to one source.
    NoValidator,
    /// Ranges ignored or unsupported: race whole-object fetches.
    Race,
    /// Length unknown: single stream per source, no range arithmetic.
    Stream,
}

/// Preference value meaning "the publisher stated no preference".
///
/// The scale is RFC 5854's: 1 is best, larger is worse. See [`Source::priority`].
pub const NO_PRIORITY: u32 = 999_999;

#[derive(Clone, Debug)]
pub struct Source {
    pub caps: Capability,
    /// Per-connection goodput ceiling estimate, bytes/s.
    pub gamma_est: f64,
    /// Per-source shaping cap estimate, bytes/s.
    pub rho_est: f64,
    /// Measured request setup cost, seconds.
    pub delta_est: f64,
    /// Suspended until this time (429/503 Retry-After, or stall backoff).
    pub suspended_until: f64,
    /// Consecutive stalls observed on this source; drives exponential backoff.
    pub consecutive_stalls: u32,
    /// Publisher-stated preference: 1 is best, [`NO_PRIORITY`] means unranked.
    ///
    /// # Why this is a PRIOR and nothing more
    ///
    /// Everything else in this struct is measured. This is not: it is what a
    /// mirror list (Metalink `priority`/`preference`, an RFC 6249 `Link ... pri=`)
    /// says about a source before a single byte has moved. It is worth having
    /// because the first split has to be made from *something*, and a
    /// publisher's ranking is a better guess than an arbitrary order — it
    /// usually encodes geography, bandwidth, and whether the host is a CDN or a
    /// volunteer.
    ///
    /// It is worth having ONLY as a prior. A ranking cannot know that the
    /// preferred mirror is currently overloaded, and this scheduler exists
    /// precisely because that is discoverable at runtime and correctable for
    /// free. So `priority` biases [`Scheduler::initial_split`] and nothing else:
    /// once `gamma_est` and the per-connection rate estimates have real samples
    /// in them, repair decisions are made on measurement, and a highly-ranked
    /// mirror that is slow loses its work exactly as fast as an unranked one
    /// would. Letting the prior persist would be strictly worse than having no
    /// ranking at all, because it would defend the wrong source against
    /// evidence.
    pub priority: u32,
    /// False once a source has been retired: it is out of the transfer for good.
    ///
    /// Distinct from `suspended_until`, which is a pause with an end. A retired
    /// source is one a caller has replaced or abandoned — an unreachable host, a
    /// mirror serving the wrong object — and it must never be handed work again,
    /// however long the transfer runs. Conflating the two is how a dead mirror
    /// gets retried every backoff for the life of the download.
    pub live: bool,
}

impl Default for Source {
    fn default() -> Self {
        Source {
            caps: Capability::Full,
            gamma_est: 0.0,
            rho_est: f64::INFINITY,
            delta_est: 0.05,
            suspended_until: 0.0,
            consecutive_stalls: 0,
            priority: NO_PRIORITY,
            live: true,
        }
    }
}

impl Source {
    /// Relative share of the first split this source's ranking argues for.
    ///
    /// `1 / priority`, so rank 1 gets twice rank 2 and eight times rank 8, and
    /// every unranked source gets the same small share as every other. The exact
    /// curve is a judgement call and is deliberately gentle: it is a prior over a
    /// quantity nobody has measured yet, and the correction costs one repair.
    /// A steeper curve would concentrate the object on one mirror and turn the
    /// publisher's guess into a single point of failure — the opposite of what a
    /// mirror list is for.
    pub fn priority_weight(&self) -> f64 {
        1.0 / (self.priority.max(1) as f64)
    }

    /// May this source be given work right now?
    ///
    /// Retirement and suspension are separate conditions with one answer, and
    /// every assignment path must ask the combined question. A path that checks
    /// only `suspended_until` hands work to a retired mirror the moment its last
    /// backoff expires — which is exactly the host a caller retired it for.
    #[inline]
    pub fn usable_at(&self, now: f64) -> bool {
        self.live && now >= self.suspended_until
    }
}

#[derive(Clone, Debug)]
struct Conn {
    source: usize,
    /// Active range and how far into it we are.
    range: Option<Range>,
    pos: u64,
    /// One-slot pipeline: a range handed over by a repair.
    queued: Option<Range>,
    rate_est: f64,
    /// Changepoint detector. `rate_est` remains the smoothed rate used for ETA
    /// projection; this grades the connection so repair can pre-empt a collapse
    /// instead of waiting for the stall timeout (see `detect.rs`).
    detector: crate::detect::CollapseDetector,
    last_progress: f64,
    setup_end: f64,
    /// When the request this connection is running now was issued.
    ///
    /// Arrivals older than this belong to a request that has been superseded —
    /// reclaimed after a stall, cancelled, or failed — and must not be credited,
    /// even when they land exactly at the cursor. See `on_bytes_at`.
    started_at: f64,
    stalled: bool,
    /// Bytes and wall clock accumulated since the last RATE sample.
    ///
    /// Rate is measured over a fixed WINDOW, not per arrival. An arrival is one
    /// `read()` return, and a read served from the socket's already-buffered data
    /// completes in microseconds, so `bytes/dt` for that arrival measures memcpy
    /// speed rather than network speed — observed as 128 MiB/s on a connection
    /// whose link was doing well under 1 MiB/s.
    ///
    /// That is not merely a cosmetic display bug. Those inflated samples raise the
    /// detector's reference level, after which every honest sample looks like a
    /// collapse against it, and the CUSUM grades a perfectly healthy connection
    /// `Degraded` — which is why all eight connections of a working transfer
    /// showed as `bad`. Byte accounting stays exactly per-arrival (coverage must
    /// be exact); only the rate estimate is windowed.
    rate_acc_bytes: u64,
    rate_acc_dt: f64,
    /// sched6: seconds of the current silence already folded into `rate_est`.
    quiet_credited: f64,
    /// sched6: the most recent rate sample (one window, or a silence). An
    /// average that is falling lags above it.
    rate_last: f64,
    /// sched7: the last `RECENT_SAMPLES` closed samples as (bytes, seconds),
    /// oldest overwritten first; `recent_n` counts how many are valid.
    recent: [(f64, f64); RECENT_SAMPLES],
    recent_n: usize,
    recent_at: usize,
    /// sched9: the longest gap between two arrivals inside each of those samples
    /// (`gap_ring`, aligned with `recent`) and inside the open one (`gap_cur`).
    gap_ring: [f64; RECENT_SAMPLES],
    gap_cur: f64,
    /// sched25: the rates of the last `RECORD` closed samples, oldest
    /// overwritten first; `record_n` counts how many are valid.
    record: [f64; RECORD],
    record_n: usize,
    record_at: usize,
    /// sched6: how long this connection must have been idle before its next
    /// probe; doubles with every probe, back to `PROBE_AFTER` on an ordinary steal.
    probe_wait: f64,
    /// sched12: until when the range this connection holds is a blind probe that
    /// the divergence repair leaves alone, and when its last blind probe began.
    probe_until: f64,
    probe_at: f64,
    /// sched12: 1 from a blind probe to its first byte, 2 from there to the first
    /// closed sample, which replaces the estimate instead of being averaged in.
    restart: u8,
    /// sched12: bytes have arrived after a silence that the clock had counted, and
    /// no sample has closed since: the path delivers again, its estimate does not
    /// say so yet.
    woke: bool,
    /// Steals this connection took part in, as victim or taker, since its current
    /// request started. Read only by [`StealGate::Floor`].
    steal_ties: u32,
    /// sched17: the range this connection holds was shortened after it was
    /// requested. Its response is then cut off before its end, and the
    /// transport closes the connection instead of keeping it (`hya_net::pool`).
    cut: bool,
}

impl Conn {
    /// sched7: record a closed rate sample for the recent-rate window.
    fn push_recent(&mut self, bytes: f64, span: f64) {
        self.recent[self.recent_at] = (bytes, span);
        self.gap_ring[self.recent_at] = self.gap_cur;
        if span > 0.0 {
            self.push_record(bytes / span);
        }
        self.gap_cur = 0.0;
        self.recent_at = (self.recent_at + 1) % RECENT_SAMPLES;
        self.recent_n = (self.recent_n + 1).min(RECENT_SAMPLES);
    }

    /// sched25: add the rate of a closed sample to the record.
    fn push_record(&mut self, rate: f64) {
        self.record[self.record_at] = rate;
        self.record_at = (self.record_at + 1) % RECORD;
        self.record_n = (self.record_n + 1).min(RECORD);
    }

    /// sched25: (c, n): n, the adjacent pairs of the record, and c, those of
    /// them that differ, without the newest change. One step of the rate makes
    /// at most two adjacent pairs differ, because one sample straddles it, so
    /// the newest one or two adjacent pairs that differ are not counted: the
    /// corner of the newest samples follows that change, and the gate asks how
    /// long a level lasts once it is reached.
    fn record_changes(&self) -> (usize, usize) {
        let n = self.record_n.saturating_sub(1);
        let differ = |i: usize| {
            let x = self.record[(self.record_at + 2 * RECORD - 1 - i) % RECORD];
            let y = self.record[(self.record_at + 2 * RECORD - 2 - i) % RECORD];
            x.max(y) > RECORD_STEP * x.min(y)
        };
        let from = (0..n).find(|&i| differ(i)).unwrap_or(n);
        let newest = (from..n.min(from + 2)).take_while(|&i| differ(i)).count();
        ((0..n).filter(|&i| differ(i)).count() - newest, n)
    }

    /// sched25: the estimated probability that the level of this connection
    /// lasts `k` further samples. A pair of adjacent samples differs with the
    /// probability (c + 1/2)/(n + 1) (the estimate of Krichevsky and
    /// Trofimov), and the pairs are taken as independent.
    fn persistence(&self, k: f64) -> f64 {
        let (c, n) = self.record_changes();
        (1.0 - (c as f64 + 0.5) / (n as f64 + 1.0)).powf(k)
    }

    fn clear_recent(&mut self) {
        self.recent_n = 0;
        self.recent_at = 0;
        self.record_n = 0;
        self.record_at = 0;
        self.gap_cur = 0.0;
    }

    /// sched9: the longest silence between arrivals over the recent window,
    /// counting the silence still running at `now`. Bytes that arrive in reads
    /// of `b` at rate `r` have gaps of `b / r`: a range of `a` bytes is certain
    /// to be delivered only after `a / r` plus one such gap.
    fn longest_gap(&self, now: f64) -> f64 {
        let ring = self.gap_ring[..self.recent_n]
            .iter()
            .fold(self.gap_cur, |a, &g| a.max(g));
        if self.busy() {
            ring.max(now - self.last_progress.max(self.setup_end))
        } else {
            ring
        }
    }

    /// sched11: the gap that scales a sample: the smallest of the longest gaps
    /// of the recent samples, a gap that every recent sample has seen. One long
    /// silence, as after a rate cut, therefore does not stretch the samples that
    /// follow it; a stream that has become sparse does, after `RECENT_SAMPLES`.
    fn typical_gap(&self) -> f64 {
        if self.recent_n > 0 {
            self.gap_ring[..self.recent_n]
                .iter()
                .fold(f64::INFINITY, |a, &g| a.min(g))
        } else {
            self.gap_cur
        }
    }

    /// sched7: bytes over seconds across the last `RECENT_SAMPLES` closed
    /// samples; `None` until that many have closed since the estimate was reset.
    fn rate_recent(&self) -> Option<f64> {
        if self.recent_n < RECENT_SAMPLES {
            return None;
        }
        let (b, t) = self
            .recent
            .iter()
            .fold((0.0, 0.0), |a, s| (a.0 + s.0, a.1 + s.1));
        (t > 0.0).then_some(b / t)
    }

    /// sched16: the range in which the arrivals since the last closed sample
    /// put the rate, the silence that is running at `now` included. A stream
    /// whose arrivals are at most `g` apart delivers between `r * (s - g)` and
    /// `r * (s + g)` bytes in `s` seconds at the rate `r`, so that `b` bytes in
    /// `s` seconds put the rate between `b / (s + g)` and `b / (s - g)`; `g` is
    /// the longest recent gap of the connection. While the span is no longer
    /// than that gap the arrivals exclude no rate from above. After a fall of
    /// the rate the upper end is above the new rate and comes down to it as
    /// the span grows; it is the first evidence of a change, up to one sample
    /// before a closed sample that lies wholly after it.
    fn open_range(&self, now: f64) -> (f64, f64) {
        let quiet = if self.busy() {
            (now - self.last_progress.max(self.setup_end) - self.quiet_credited).max(0.0)
        } else {
            0.0
        };
        let (bytes, span) = (self.rate_acc_bytes as f64, self.rate_acc_dt + quiet);
        let gap = self.longest_gap(now);
        let lo = if span + gap > 0.0 {
            bytes / (span + gap)
        } else {
            0.0
        };
        let hi = if span > gap {
            bytes / (span - gap)
        } else {
            f64::INFINITY
        };
        (lo, hi)
    }

    /// sched20: the smallest and the largest of the newest `k` closed
    /// samples (at most `RECENT_SAMPLES`); `None` until that many have closed,
    /// and `None` if one of them spans less than `GAP_FACTOR` of the longest
    /// gap inside it: such a sample holds too few arrivals to measure a rate.
    fn rate_range(&self, k: usize) -> Option<(f64, f64)> {
        let k = k.clamp(1, RECENT_SAMPLES);
        if self.recent_n < k {
            return None;
        }
        let (mut lo, mut hi) = (f64::INFINITY, f64::NEG_INFINITY);
        for i in 0..k {
            let at = (self.recent_at + RECENT_SAMPLES - 1 - i) % RECENT_SAMPLES;
            let (b, t) = self.recent[at];
            if !(t > 0.0) || GAP_FACTOR * self.gap_ring[at] > t {
                return None;
            }
            lo = lo.min(b / t);
            hi = hi.max(b / t);
        }
        Some((lo, hi))
    }

    /// sched22: the rate of the newest closed sample, sparse or not.
    fn newest_rate(&self) -> Option<f64> {
        if self.recent_n < 1 {
            return None;
        }
        let (b, t) = self.recent[(self.recent_at + RECENT_SAMPLES - 1) % RECENT_SAMPLES];
        (t > 0.0).then_some(b / t)
    }

    /// sched23: the newest closed sample as a range of its own; `None` if it
    /// holds too few arrivals (the guard of `rate_range_valid2`).
    fn rate_range_valid1(&self) -> Option<(f64, f64)> {
        if self.recent_n < 1 {
            return None;
        }
        let at = (self.recent_at + RECENT_SAMPLES - 1) % RECENT_SAMPLES;
        let (b, t) = self.recent[at];
        if !(t > 0.0) || GAP_FACTOR * self.gap_ring[at] > t {
            return None;
        }
        Some((b / t, b / t))
    }

    /// sched21: the range of the newest two closed samples without a sample
    /// that holds too few arrivals (`rate_range`); `None` until two samples
    /// have closed and `None` if the newest one is such a sample.
    fn rate_range_valid2(&self) -> Option<(f64, f64)> {
        if self.recent_n < 2 {
            return None;
        }
        let (mut lo, mut hi) = (f64::INFINITY, f64::NEG_INFINITY);
        for i in 0..2 {
            let at = (self.recent_at + RECENT_SAMPLES - 1 - i) % RECENT_SAMPLES;
            let (b, t) = self.recent[at];
            if !(t > 0.0) || GAP_FACTOR * self.gap_ring[at] > t {
                if i == 0 {
                    return None;
                }
                continue;
            }
            lo = lo.min(b / t);
            hi = hi.max(b / t);
        }
        Some((lo, hi))
    }

    /// sched21, reference estimators: bytes over time of the newest `k`
    /// closed samples, or the harmonic mean of their rates; `None` until `k`
    /// have closed and `None` with a sample that holds too few arrivals.
    fn rate_mean(&self, k: usize, harmonic: bool) -> Option<f64> {
        let k = k.clamp(1, RECENT_SAMPLES);
        if self.recent_n < k {
            return None;
        }
        let (mut bytes, mut secs, mut inv) = (0.0, 0.0, 0.0);
        for i in 0..k {
            let at = (self.recent_at + RECENT_SAMPLES - 1 - i) % RECENT_SAMPLES;
            let (b, t) = self.recent[at];
            if !(t > 0.0) || !(b > 0.0) || GAP_FACTOR * self.gap_ring[at] > t {
                return None;
            }
            bytes += b;
            secs += t;
            inv += t / b;
        }
        Some(if harmonic {
            k as f64 / inv
        } else {
            bytes / secs
        })
    }

    /// sched14: the range in which the last `RECENT_SAMPLES` closed samples put
    /// the rate; `None` until that many have closed. It is the smallest and the
    /// largest of them, except that a latest sample outside the range of the
    /// ones before it extends the range by as much again on its side: such a
    /// sample may hold a change that is not complete (a sample that straddles
    /// a step lies between the two rates), so that the samples do not bound
    /// the rate on that side. A lower end that is not positive means that no
    /// rate is excluded from below.
    fn rate_span(&self) -> Option<(f64, f64)> {
        if self.recent_n < RECENT_SAMPLES {
            return None;
        }
        let newest = (self.recent_at + RECENT_SAMPLES - 1) % RECENT_SAMPLES;
        let rate = |i: usize| {
            let (b, t) = self.recent[i];
            (t > 0.0).then_some(b / t)
        };
        let last = rate(newest)?;
        let (mut lo, mut hi) = (f64::INFINITY, f64::NEG_INFINITY);
        for i in (0..RECENT_SAMPLES).filter(|&i| i != newest) {
            let r = rate(i)?;
            lo = lo.min(r);
            hi = hi.max(r);
        }
        Some(if last < lo {
            (2.0 * last - lo, hi)
        } else if last > hi {
            (lo, 2.0 * last - hi)
        } else {
            (lo, hi)
        })
    }

    fn new(source: usize) -> Self {
        Conn {
            source,
            range: None,
            pos: 0,
            queued: None,
            rate_est: 0.0,
            detector: crate::detect::CollapseDetector::new(),
            rate_acc_bytes: 0,
            rate_acc_dt: 0.0,
            quiet_credited: 0.0,
            rate_last: 0.0,
            recent: [(0.0, 0.0); RECENT_SAMPLES],
            recent_n: 0,
            recent_at: 0,
            record: [0.0; RECORD],
            record_n: 0,
            record_at: 0,
            gap_ring: [0.0; RECENT_SAMPLES],
            gap_cur: 0.0,
            probe_wait: PROBE_AFTER,
            probe_until: f64::NEG_INFINITY,
            probe_at: f64::NEG_INFINITY,
            restart: 0,
            woke: false,
            steal_ties: 0,
            cut: false,
            last_progress: 0.0,
            setup_end: 0.0,
            started_at: f64::NEG_INFINITY,
            stalled: false,
        }
    }

    #[inline]
    fn busy(&self) -> bool {
        self.range.map(|r| self.pos < r.hi).unwrap_or(false)
    }

    /// Bytes still owed on the active range plus anything pipelined.
    #[inline]
    fn outstanding(&self) -> u64 {
        let active = self
            .range
            .map(|r| r.hi.saturating_sub(self.pos))
            .unwrap_or(0);
        active + self.queued.map(|r| r.len()).unwrap_or(0)
    }

    /// Warm and no longer climbing: the rate estimate describes the connection
    /// rather than how far into slow start it has got. See `pick_victim_taker`.
    fn is_settled(&self) -> bool {
        self.detector.samples() >= REPAIR_WARM_SAMPLES && !self.detector.rising()
    }

    /// Projected seconds to drain. A stalled or unmeasured connection projects
    /// to infinity so it is always chosen as the repair victim.
    fn eta(&self) -> f64 {
        let out = self.outstanding();
        if out == 0 {
            return 0.0;
        }
        if self.rate_est <= 0.0 {
            return f64::INFINITY;
        }
        out as f64 / self.rate_est
    }
}

/// Which rule an idle connection uses to rob a busy one.
///
/// Liveness is not a policy: a stalled or failed range is always reclaimed and
/// re-issued, and an unassigned range is always handed out, whatever is chosen
/// here. The divergence repair is a separate switch, [`StealConfig::divergence`].
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
#[non_exhaustive]
pub enum StealPolicy {
    /// An idle connection robs the busy connection with the most bytes left on its
    /// active range, and takes half of them.
    #[default]
    Bytes,
    /// An idle connection robs the settled busy connection projected to finish
    /// last over its whole backlog (active plus queued), and takes the amount that
    /// equalises the two projected finishes: from the victim's unstarted queued
    /// range first, then from the tail of its active range. Falls back to `Bytes`
    /// while no victim has a measured rate.
    Eta,
    /// No idle steal.
    Off,
}

impl StealPolicy {
    /// Parse `bytes`, `eta` or `off`, case-insensitively.
    pub fn from_name(name: &str) -> Option<Self> {
        match name.trim().to_ascii_lowercase().as_str() {
            "bytes" => Some(Self::Bytes),
            "eta" => Some(Self::Eta),
            "off" => Some(Self::Off),
            _ => None,
        }
    }

    /// The name `from_name` accepts.
    pub fn name(self) -> &'static str {
        match self {
            Self::Bytes => "bytes",
            Self::Eta => "eta",
            Self::Off => "off",
        }
    }
}

/// How a steal proves that it pays for its own setup.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
#[non_exhaustive]
pub enum ProfitTest {
    /// Shipped divergence test: the projected makespan over ALL connections must
    /// fall by more than one setup. A victim that is not the global laggard, or a
    /// laggard tied with another one, can never pass it.
    #[default]
    Global,
    /// The victim and the taker are judged alone: the later of their finishes
    /// after the steal must be at least the margin earlier than the victim's
    /// finish before it. Measured over the victim's whole backlog.
    Pair,
}

impl ProfitTest {
    /// Parse `global` or `pair`, case-insensitively.
    pub fn from_name(name: &str) -> Option<Self> {
        match name.trim().to_ascii_lowercase().as_str() {
            "global" => Some(Self::Global),
            "pair" => Some(Self::Pair),
            _ => None,
        }
    }

    /// The name `from_name` accepts.
    pub fn name(self) -> &'static str {
        match self {
            Self::Global => "global",
            Self::Pair => "pair",
        }
    }
}

/// Whether a steal is allowed at all near the end of a small transfer.
///
/// A steal costs a setup and, on a shared path, usually moves no bytes faster, so
/// on an object that finishes within a few setups it can only lose. The gate
/// withholds idle and divergence steals; a stalled or failed range is still
/// reclaimed and re-issued, and unassigned ranges are still handed out.
#[derive(Clone, Copy, Debug, Default, PartialEq)]
#[non_exhaustive]
pub enum StealGate {
    /// No gate: every steal the other switches allow is made.
    #[default]
    Off,
    /// No steal while the projected time to finish the whole object, remaining
    /// bytes over the aggregate measured rate, is at most `c` times the worst
    /// setup cost. An unmeasured aggregate rate leaves the gate open.
    Rem(f64),
    /// A steal needs the victim to project past `max(4 setups, 0.2 s)`, and a
    /// connection holding under 1 MiB takes part in at most one steal per request,
    /// as victim or as taker.
    Floor,
}

/// The smallest span a steal may move; smaller rebalances are not worth a request.
///
/// A range left on a collapsed connection that is smaller than the quantum can
/// never be stolen, and on a small object that residue is the whole tail.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
#[non_exhaustive]
pub enum StealQuantum {
    /// This many bytes, whatever the object.
    Fixed(u64),
    /// `clamp(size / (64 connections), 4 KiB, 64 KiB)`: the full quantum on large
    /// objects, scaled down so a small one can still be rebalanced.
    Adaptive,
    /// sched6: the quantum is a time, not a byte count. A steal from a victim
    /// must move at least what that victim delivers in two setup times,
    /// `2 * delta * rate`, clamped to [4 KiB, the shipped quantum]. A fast
    /// victim keeps the shipped quantum; a collapsed one can be relieved of a
    /// residue that would otherwise take it `2 * quantum / rate` seconds.
    Rate,
}

/// Floor of [`StealQuantum::Adaptive`].
const ADAPTIVE_QUANTUM_MIN: u64 = 4 * 1024;

impl StealQuantum {
    /// The shipped quantum, [`STEAL_QUANTUM`].
    pub const SHIPPED: Self = Self::Fixed(STEAL_QUANTUM);

    /// Parse `auto` or a byte count of at least one, case-insensitively.
    pub fn from_name(name: &str) -> Option<Self> {
        let name = name.trim().to_ascii_lowercase();
        if name == "auto" {
            return Some(Self::Adaptive);
        }
        if name == "rate" {
            return Some(Self::Rate);
        }
        name.parse::<u64>().ok().filter(|b| *b > 0).map(Self::Fixed)
    }

    /// The form `from_name` accepts.
    pub fn name(self) -> String {
        match self {
            Self::Fixed(b) => b.to_string(),
            Self::Adaptive => "auto".to_string(),
            Self::Rate => "rate".to_string(),
        }
    }

    /// Bytes for an object of `size` bytes over `conns` connections.
    pub fn bytes(self, size: u64, conns: usize) -> u64 {
        match self {
            Self::Fixed(b) => b,
            // The largest value the rate quantum takes; `Scheduler::quantum_for`
            // gives the per-victim value.
            Self::Rate => STEAL_QUANTUM,
            Self::Adaptive => {
                (size / (64 * conns.max(1) as u64)).clamp(ADAPTIVE_QUANTUM_MIN, STEAL_QUANTUM)
            }
        }
    }
}

/// Bytes below which a connection counts as nearly done for [`StealGate::Floor`].
const GATE_FLOOR_BYTES: u64 = 1 << 20;

/// Seconds the victim must project past, at least, for [`StealGate::Floor`].
const GATE_FLOOR_SECONDS: f64 = 0.2;

impl StealGate {
    /// Parse `off`, `floor` or `rem:<c>` with `c` finite and not negative,
    /// case-insensitively.
    pub fn from_name(name: &str) -> Option<Self> {
        let name = name.trim().to_ascii_lowercase();
        match name.as_str() {
            "off" => Some(Self::Off),
            "floor" => Some(Self::Floor),
            _ => name
                .strip_prefix("rem:")?
                .trim()
                .parse::<f64>()
                .ok()
                .filter(|c| c.is_finite() && *c >= 0.0)
                .map(Self::Rem),
        }
    }

    /// The form `from_name` accepts.
    pub fn name(self) -> String {
        match self {
            Self::Off => "off".to_string(),
            Self::Rem(c) => format!("rem:{c}"),
            Self::Floor => "floor".to_string(),
        }
    }
}

/// The independent steal switches and the optional relative deadband.
///
/// [`StealConfig::shipped`] is the released behaviour exactly. [`StealConfig::v2`] is
/// the queue-aware ETA idle steal with the pairwise profitability test.
/// [`StealConfig::letter`] is the rule of the letters and the `Default`.
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct StealConfig {
    /// The idle-steal rule.
    pub idle: StealPolicy,
    /// Whether the divergence repair runs at all.
    pub divergence: bool,
    /// The profitability test of the divergence repair; the idle steal always
    /// judges the victim and taker alone, and only its margin is shared.
    pub profit: ProfitTest,
    /// Relative deadband `alpha`. Zero keeps the margin at one setup; above zero
    /// the margin becomes `max(sqrt term, alpha * projected makespan, 2 setups)`.
    pub deadband_alpha: f64,
    /// Withholds steals near the end of a small transfer; see [`StealGate`].
    pub gate: StealGate,
    /// The smallest span a steal may move; see [`StealQuantum`].
    pub quantum: StealQuantum,
    /// Minimum-reduction rule (R_alpha) for the divergence repair: `Some(alpha)`
    /// refuses a repair unless it lowers the victim's projected finish by at
    /// least `max(2 * delta, alpha * victim ETA)`. `None` (shipped) applies no
    /// such floor. This is the design condition of Proposition 1(e) of the
    /// letter; it touches the divergence repair only, never the idle steal or
    /// the reclaim of a stalled range.
    pub min_reduction: Option<f64>,
}

impl StealConfig {
    /// Released rule: bytes idle steal, global test, divergence on, no relative deadband.
    pub const fn shipped() -> Self {
        StealConfig {
            idle: StealPolicy::Bytes,
            divergence: true,
            profit: ProfitTest::Global,
            deadband_alpha: 0.0,
            gate: StealGate::Off,
            quantum: StealQuantum::SHIPPED,
            min_reduction: None,
        }
    }

    /// Free-time allotment: a steal is decided when its taker is free, so no
    /// divergence repair queues one behind a busy connection.
    pub const fn letter() -> Self {
        StealConfig {
            divergence: false,
            quantum: StealQuantum::Rate,
            min_reduction: Some(0.1),
            ..Self::shipped()
        }
    }

    /// ETA idle steal over the whole backlog, pairwise test, divergence on.
    pub const fn v2() -> Self {
        StealConfig {
            idle: StealPolicy::Eta,
            divergence: true,
            profit: ProfitTest::Pair,
            deadband_alpha: 0.0,
            gate: StealGate::Off,
            quantum: StealQuantum::SHIPPED,
            min_reduction: None,
        }
    }
}

impl Default for StealConfig {
    fn default() -> Self {
        RuleSet::default().steal_config()
    }
}

/// Which generation of steal rules a [`Scheduler`] starts from.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum RuleSet {
    /// Free-time allotment with the corrected estimator and gated range sizing:
    /// the client of the letters on binding time and on the sizing rate.
    #[default]
    Letter,
    /// The rules of Hydra 1.2.
    Released,
}

impl RuleSet {
    /// Parse `letter` or `released`, case-insensitively.
    pub fn from_name(name: &str) -> Option<Self> {
        match name.trim().to_ascii_lowercase().as_str() {
            "letter" => Some(Self::Letter),
            "released" => Some(Self::Released),
            _ => None,
        }
    }

    /// The set `HYDRA_RULES` names, or the default if it is unset or unknown.
    pub fn from_env() -> Self {
        std::env::var("HYDRA_RULES")
            .ok()
            .and_then(|v| Self::from_name(&v))
            .unwrap_or_default()
    }

    pub const fn steal_config(self) -> StealConfig {
        match self {
            Self::Letter => StealConfig::letter(),
            Self::Released => StealConfig::shipped(),
        }
    }

    /// The value this set gives a named scheduler switch; `None` leaves it off.
    pub fn switch(self, name: &str) -> Option<&'static str> {
        if self == Self::Released {
            return None;
        }
        Some(match name {
            "HYDRA_STEAL_TOPUP" => "on",
            "HYDRA_RATE_EST" => "gap",
            "HYDRA_VICTIM_RATE" => "sure",
            "HYDRA_IDLE_PROBE" => "blind",
            "HYDRA_IDLE_VICTIM" => "share",
            "HYDRA_SCHED15" | "HYDRA_SCHED16" | "HYDRA_SCHED17" => "on",
            "HYDRA_SCHED20" => "end2p",
            _ => return None,
        })
    }

    fn switch_from_env(self, name: &str) -> String {
        match std::env::var(name) {
            Ok(v) => v.trim().to_string(),
            Err(_) => self.switch(name).unwrap_or_default().to_string(),
        }
    }
}

#[derive(Clone, Copy, Debug, Default)]
pub struct Stats {
    pub requests: u64,
    pub repairs: u64,
    /// The subset of `repairs` made by an idle connection rather than by the
    /// divergence test.
    pub idle_steals: u64,
    /// The subset of `idle_steals` that took bytes from a victim's queued range.
    pub queue_steals: u64,
    /// The subset of `queue_steals` that took nothing else, so no `Shrink` was needed.
    pub queue_only_steals: u64,
    /// `Action::Shrink` emitted, by either kind of steal.
    pub shrinks: u64,
    /// Connection-ticks spent idle with nothing unassigned to take, i.e. at the
    /// idle-steal site. Equals `idle_steals` plus the four counts below.
    pub idle_ticks: u64,
    /// Idle ticks with no victim to rob: nothing busy, or (ETA rule) nothing settled
    /// yet, which is warm-up.
    pub idle_ticks_no_victim: u64,
    /// Idle ticks where the taker itself could not take: graded suspect, or already
    /// holding a queued range it is about to start.
    pub idle_ticks_taker_blocked: u64,
    /// Idle ticks with an eligible victim where the steal was refused: below the
    /// quantum, unprofitable, or an unmeasured rate.
    pub idle_ticks_declined: u64,
    /// Wall-clock seconds of idle connection time behind `idle_ticks_no_victim`.
    pub idle_seconds_no_victim: f64,
    /// Wall-clock seconds of idle connection time behind `idle_ticks_taker_blocked`.
    pub idle_seconds_taker_blocked: f64,
    /// Wall-clock seconds of idle connection time behind `idle_ticks_declined`.
    pub idle_seconds_declined: f64,
    /// Idle ticks where a steal was available and [`StealGate`] withheld it.
    pub idle_ticks_gated: u64,
    /// Wall-clock seconds of idle connection time behind `idle_ticks_gated`.
    pub idle_seconds_gated: f64,
    /// Ticks at which a divergence repair passed the profitability test and
    /// [`StealGate`] withheld it. A repair that stays withheld counts once per tick.
    pub gated_repair_ticks: u64,
    /// Ticks at which a divergence repair was refused by the minimum-reduction
    /// rule ([`StealConfig::min_reduction`]). A repair that stays refused counts
    /// once per tick.
    pub min_reduction_refusals: u64,
    /// sched6: divergence repairs that enlarged a queued steal in place. They
    /// shrink the victim but issue no request, so they are not in `repairs`.
    pub topups: u64,
    /// sched6: queued steals (reservations) moved to another connection before
    /// they were requested. No request, no shrink.
    pub rebinds: u64,
    /// sched6: probe steals by connections whose estimate had gone stale.
    pub probes: u64,
    /// sched12: how many of those were blind probes.
    pub blind_probes: u64,
    /// sched13: steals issued early on a further connection, ticks at which
    /// the gate withheld one, and the setup time those issues kept hidden.
    pub early_issues: u64,
    pub early_waits: u64,
    pub early_hidden: f64,
    pub reclaims: u64,
    pub bytes_held: u64,
}

/// One connection's scheduling state as [`Scheduler::snapshot`] reports it.
#[derive(Clone, Debug, PartialEq)]
pub struct ConnSnapshot {
    pub source: usize,
    /// `(lo, cursor, hi)` of the range in flight.
    pub active: Option<(u64, u64, u64)>,
    /// `(lo, hi)` of the range waiting behind it.
    pub queued: Option<(u64, u64)>,
    pub rate: f64,
    pub health: crate::detect::Health,
    pub samples: u32,
    pub stalled: bool,
    pub setup_end: f64,
    pub last_progress: f64,
}

/// One source's state as [`Scheduler::snapshot`] reports it.
#[derive(Clone, Debug, PartialEq)]
pub struct SourceSnapshot {
    pub live: bool,
    pub suspended_until: f64,
    pub consecutive_stalls: u32,
}

/// Everything that decides where the bytes are, copied out for diagnostics and
/// replay tooling. Not a hot-path call: it allocates.
#[derive(Clone, Debug, PartialEq)]
pub struct Snapshot {
    pub conns: Vec<ConnSnapshot>,
    pub sources: Vec<SourceSnapshot>,
    /// Ranges nobody holds yet, as `(lo, hi)` in ascending order.
    pub unassigned: Vec<(u64, u64)>,
    pub held: u64,
    pub active_limit: usize,
    /// The connection the divergence test has been naming as victim, and since when.
    pub repair_candidate: Option<(usize, f64)>,
}

/// Why the active connection count sits below the budget.
///
/// The scheduler does not act on this. It is carried here because every front
/// end observes a transfer through a callback that receives `&Scheduler` and
/// nothing else, and a dormant connection row that cannot say WHY it is dormant
/// reads as a dropped connection. That is how a transfer behaving correctly —
/// the in-band search measured two connections as slower than one and settled at
/// one, matching a single-stream client on the same object — came to be filed as a bug: the rows
/// said "waiting (connection limit)" and nothing said a measurement had been
/// taken or what it concluded.
#[derive(Clone, Copy, Debug, Default, PartialEq)]
pub enum LimitReason {
    /// Nothing has lowered the count; every connection may be admitted.
    #[default]
    None,
    /// The in-band search is still measuring whether more connections pay.
    Measuring,
    /// The search finished: `tried` connections delivered `tried_rate` bytes/s
    /// against `chosen` at `chosen_rate`, and the smaller count won. Rates are
    /// zero when that level was never measured directly.
    Measured {
        chosen: usize,
        chosen_rate: f64,
        tried: usize,
        tried_rate: f64,
    },
    /// The origin refused requests (`429`/`503`) beyond `serving` at once.
    Refused { serving: usize },
    /// The origin accepted connections beyond `serving` and then served them
    /// nothing for a whole stall timeout while the others streamed.
    Starved { serving: usize },
}

pub struct Scheduler {
    size: u64,
    unassigned: IntervalSet,
    held: u64,
    conns: Vec<Conn>,
    sources: Vec<Source>,
    /// Repair deadband scale; theta = scale * sqrt(delta * T_rem / n).
    /// Reused index buffer for the per-tick stalled-connection scan.
    ///
    /// The scan runs 50 times a second at the default tick and allocated a fresh `Vec`
    /// each time, to hold at most `n_conns` indices. Reusing one buffer costs a field
    /// and removes the allocation from the hot loop.
    scratch_idx: Vec<usize>,
    /// Reused index buffer for the per-tick assignment visit order.
    ///
    /// Separate from `scratch_idx` because the stalled scan above is still
    /// holding that one when this is built, and for the same reason it exists:
    /// this runs every tick, and a fresh `Vec` per tick is the allocation the
    /// module header promises not to make.
    scratch_order: Vec<usize>,
    theta_scale: f64,
    stall_timeout: f64,
    /// How many connections may hold work at once. Adjustable mid-transfer so the
    /// concurrency search can run on the real transfer rather than on probe
    /// traffic; see `set_active_limit`.
    active_limit: usize,
    /// The largest `active_limit` this transfer can still reach.
    ///
    /// Distinct from `conns.len()`, which is the connection BUDGET, because the two
    /// stopped meaning the same thing once the transport learned to lower its own
    /// concurrency: an origin answering `429` teaches the transfer a ceiling well
    /// below the budget, and nothing above that ceiling will ever be admitted.
    ///
    /// Assignment reads it. While concurrency can still grow, an idle connection is
    /// handed a share of the remaining work rather than all of it, so the
    /// connections admitted later find work waiting instead of having to steal.
    /// Sizing that share against the budget when the ceiling is a fraction of it
    /// hands out shares a fraction of the right size, and the transfer pays a
    /// request — a round trip, and on a refused origin a fresh handshake — for
    /// every one of them. Measured on a hermetic origin that serves two connections
    /// and refuses the rest: 31 requests to deliver a 16 MB object at `-x 8`
    /// against 2 at `-x 2`, and the difference was almost entirely first-byte
    /// latency.
    conn_ceiling: usize,
    /// Why `active_limit` is where it is, for the UI. See [`LimitReason`].
    limit_reason: LimitReason,
    /// `HYDRA_TRACE_REPAIR` was set at construction: print every repair decision.
    trace_repair: bool,
    /// sched14: `HYDRA_TRACE_EARLY` was set at construction: print the
    /// estimates behind every idle steal and every early-issue decision.
    trace_early: bool,
    /// sched6: a divergence repair may enlarge a stolen range that is still
    /// queued (not yet requested) instead of waiting for a free backlog slot.
    topup: bool,
    /// sched6: the rate estimator runs on the wall clock (time-weighted samples,
    /// silence counted) instead of on byte arrivals.
    clocked: bool,
    /// sched11: a rate sample, silent or not, is closed only once it spans
    /// `GAP_FACTOR` of the connection's typical gap between arrivals.
    gap_scaled: bool,
    /// sched6: a divergence steal sizes its amount with the lower of the
    /// victim's averaged rate and its latest sample.
    victim_low: bool,
    /// sched7: size a divergence steal with the lower of the victim's average
    /// and its rate over the last `RECENT_SAMPLES` samples.
    victim_recent: bool,
    /// sched9: a steal counts its victim as owing one longest recent gap more
    /// than it holds, so the victim keeps only what it is certain to deliver
    /// (`HYDRA_VICTIM_RATE=sure`; implies the recent rate).
    victim_sure: bool,
    /// sched6: an idle connection whose estimate is stale takes a small probe.
    probe: bool,
    /// sched12: a path whose own last rate cannot carry a probe takes one sized
    /// by the victim's rate (`HYDRA_IDLE_PROBE=blind`; implies the probe).
    blind: bool,
    /// sched7: an idle connection that the victim with most bytes turns away
    /// tries the victim with the latest projected finish.
    idle_latest: bool,
    /// sched8: an idle connection at least `IDLE_LATEST_SPEEDUP` times as fast as
    /// the latest finisher takes the equalising share of its active range.
    idle_equal: bool,
    /// sched10: every idle connection takes its equalising share, from the queue
    /// first, of the connection that finishes last over everything it holds;
    /// between connections of one source only if at least twice as fast.
    idle_share: bool,
    /// sched13: early issue on a further connection of the taker's source:
    /// 0 off, 1 always, 2 gated by the error of the victim's estimate.
    early: u8,
    /// sched18 (`HYDRA_EARLY_ISSUE=first|never`): the largest number of early
    /// issues in a transfer. `first` issues the first tail early and decides
    /// every later one at the free time; `never` keeps the layout of the
    /// early issue (one receiving connection per source and a further
    /// stream) and issues nothing early. Both are mode 1 otherwise. No limit
    /// (`u64::MAX`) for every other value of the switch.
    early_cap: u64,
    /// sched19 (`HYDRA_STEAL_CAP=n`): the largest number of steals of an idle
    /// connection in a transfer, early issues included. No limit
    /// (`u64::MAX`) unless the switch is set.
    steal_cap: u64,
    /// sched19 (`HYDRA_FORCE_VICTIM_RATE=r`, bytes/s): the rate of the victim
    /// in the test and in the amount of a steal, in place of the estimate
    /// and without the allowances for a gap. `None` unless the switch is set.
    force_victim: Option<f64>,
    /// sched15 (`HYDRA_SCHED15=on`): the gate of mode 2 tests the divergence
    /// of the share as it was sized (`gate_divergence`), and an idle
    /// connection sizes its steal with the estimate of its source
    /// (`taker_rate`). Off: the decisions of sched14.
    fixes15: bool,
    /// sched16 (`HYDRA_SCHED16=on`): the test of an idle steal uses the
    /// estimate that sizes it (`share_from`), the gates of the early
    /// issue read the arrivals since the victim's last closed sample too
    /// (`open_range`), and the projection that admits a probe counts the
    /// connections that hold a range (`projected_remaining`). Off: the
    /// decisions of sched15.
    fixes16: bool,
    /// sched20 (`HYDRA_SCHED20`): range sizing. The rate of the victim in the
    /// test and in the amount of a steal is taken from the range of its recent
    /// samples: k = 1 to 4 (`min1` or `last`, `min2`, `min3`, `min`) the
    /// smallest of the newest k; 9 (`minimax` or `on`) the minimax rate of the
    /// range of the last four (`minimax_rate`). 0, off, by default.
    fixes20: u8,
    /// sched22: the taker's rate that sized the last share and the rate that
    /// chose the end of the victim's range, for the decision log.
    sized: std::cell::Cell<(f64, f64)>,
    /// sched25: the probability and the bound of the last gate and the samples
    /// that it looked ahead, for the decision log; (1, 0, 0) where no gate was
    /// applied.
    gate: std::cell::Cell<(f64, f64, f64)>,
    /// sched17 (`HYDRA_SCHED17=on`): a tail is sized with the setup of the
    /// request that will carry it (`lead_setup`), and the amount of a
    /// reservation counts the taker's longest gap as the idle share does.
    /// Off: every amount uses `delta_est`, the wall clock of the probe, and
    /// the decisions are those of sched16.
    fixes17: bool,
    /// sched17: per source, the connections that the transport holds open and
    /// idle. The probe leaves one; a request takes one if there is one, and a
    /// range that is read to the end it was requested with gives one back.
    pooled: Vec<u32>,
    /// sched17: per source, the shortest time from a request to its first
    /// byte so far (0: none yet). A request on a connection that is open
    /// takes this long; one that has to open its connection takes the
    /// handshakes more, which `delta_est` includes.
    setup_seen: Vec<f64>,
    /// The connection the divergence test has been naming as victim, and since
    /// when. A repair between two busy connections waits for the same victim to
    /// stay divergent for `REPAIR_PERSIST`; see the repair loop in `tick`.
    repair_candidate: Option<(usize, f64)>,
    /// When false, victim selection ignores detector health and ranks purely by
    /// projected ETA (the pre-detector behaviour). Exists so the detector's
    /// contribution can be A/B measured rather than assumed.
    health_ranking: bool,
    steal: StealConfig,
    started: bool,
    /// When the previous tick ran, to turn idle ticks into idle seconds.
    last_tick: Option<f64>,
    pub stats: Stats,
}

impl Scheduler {
    /// A scheduler running the rules [`RuleSet::from_env`] selects.
    pub fn new(size: u64, sources: Vec<Source>, conns_per_source: &[usize]) -> Self {
        Self::with_rules(RuleSet::from_env(), size, sources, conns_per_source)
    }

    /// A scheduler running `rules`, each switch still overridable by its own
    /// `HYDRA_*` variable.
    pub fn with_rules(
        rules: RuleSet,
        size: u64,
        sources: Vec<Source>,
        conns_per_source: &[usize],
    ) -> Self {
        let switch = |name: &str| rules.switch_from_env(name);
        let mut conns = Vec::new();
        for (i, &k) in conns_per_source.iter().enumerate() {
            for _ in 0..k {
                conns.push(Conn::new(i));
            }
        }
        Scheduler {
            size,
            unassigned: IntervalSet::full(size),
            held: 0,
            conns,
            pooled: vec![1; sources.len()],
            setup_seen: vec![0.0; sources.len()],
            sources,
            scratch_idx: Vec::new(),
            scratch_order: Vec::new(),
            theta_scale: 1.0,
            stall_timeout: 1.0,
            health_ranking: true,
            steal: rules.steal_config(),
            // Default: every connection active, so nothing changes for callers that
            // do not opt into the ramp.
            active_limit: usize::MAX,
            conn_ceiling: usize::MAX,
            limit_reason: LimitReason::None,
            trace_repair: std::env::var_os("HYDRA_TRACE_REPAIR").is_some(),
            trace_early: std::env::var_os("HYDRA_TRACE_EARLY").is_some(),
            topup: switch("HYDRA_STEAL_TOPUP") == "on",
            clocked: matches!(switch("HYDRA_RATE_EST").as_str(), "clock" | "gap"),
            gap_scaled: switch("HYDRA_RATE_EST") == "gap",
            victim_low: switch("HYDRA_VICTIM_RATE") == "low",
            victim_recent: matches!(switch("HYDRA_VICTIM_RATE").as_str(), "recent" | "sure"),
            victim_sure: switch("HYDRA_VICTIM_RATE") == "sure",
            probe: matches!(switch("HYDRA_IDLE_PROBE").as_str(), "on" | "blind"),
            blind: switch("HYDRA_IDLE_PROBE") == "blind",
            idle_latest: switch("HYDRA_IDLE_VICTIM") == "latest",
            idle_equal: matches!(switch("HYDRA_IDLE_VICTIM").as_str(), "equal" | "share"),
            idle_share: switch("HYDRA_IDLE_VICTIM") == "share",
            early: match switch("HYDRA_EARLY_ISSUE").as_str() {
                "on" | "first" | "never" => 1,
                "gated" => 2,
                "interval" => 3,
                _ => 0,
            },
            // sched19: `HYDRA_EARLY_CAP=n` sets the limit for any mode.
            early_cap: match std::env::var("HYDRA_EARLY_CAP")
                .ok()
                .and_then(|v| v.trim().parse::<u64>().ok())
            {
                Some(n) => n,
                None => match switch("HYDRA_EARLY_ISSUE").as_str() {
                    "first" => 1,
                    "never" => 0,
                    _ => u64::MAX,
                },
            },
            steal_cap: std::env::var("HYDRA_STEAL_CAP")
                .ok()
                .and_then(|v| v.trim().parse::<u64>().ok())
                .unwrap_or(u64::MAX),
            force_victim: std::env::var("HYDRA_FORCE_VICTIM_RATE")
                .ok()
                .and_then(|v| v.trim().parse::<f64>().ok())
                .filter(|r| *r > 0.0),
            fixes15: switch("HYDRA_SCHED15") == "on",
            sized: std::cell::Cell::new((0.0, 0.0)),
            gate: std::cell::Cell::new((1.0, 0.0, 0.0)),
            fixes20: match switch("HYDRA_SCHED20").as_str() {
                "on" | "minimax" => 9,
                "min" | "min4" => 4,
                "min3" => 3,
                "min2" => 2,
                "min1" | "last" => 1,
                "end2" => 12,
                "end2x" => 13,
                "end2g" => 14,
                "end2t" => 15,
                "low2x" => 16,
                "new1x" => 17,
                "mmx2" => 18,
                "end2p" => 19,
                "hyb2" => 32,
                "med3" => 42,
                "mean2" => 22,
                "harm" => 24,
                _ => 0,
            },
            fixes16: switch("HYDRA_SCHED16") == "on",
            fixes17: switch("HYDRA_SCHED17") == "on",
            repair_candidate: None,
            started: false,
            last_tick: None,
            stats: Stats::default(),
        }
    }

    /// Cap how many connections may hold work at once, adjustable mid-transfer.
    ///
    /// # Why the concurrency search belongs here and not in a probe
    ///
    /// Finding the useful connection count by *probing* — fetch a slab with one
    /// connection, then with two, then three, comparing goodput — is the standard
    /// approach and it is what this client did. HARP (Kim, Yildirim, Kosar, SC'16)
    /// names the cost directly: probing "may bring too much probing overhead",
    /// because the samples are extra transfers whose price is paid before the real
    /// one starts. Measured here on a 3.15 MB object over a live path, the climbing
    /// probe made the transfer **1.96x slower** than not probing at all
    /// (paired over 9 interleaved reps, p = 0.004) — the search cost more than the
    /// concurrency it found could save.
    ///
    /// The probe is only necessary because concurrency is fixed when the transfer
    /// starts. Make it adjustable and the same search runs on the *real* transfer:
    /// start at one connection, measure aggregate goodput over a short window,
    /// admit another connection while the marginal gain justifies it, and stop.
    /// Every byte moved during the search is a byte of the object, so the search
    /// is free — the object had to be fetched anyway. What HARP buys with a
    /// historical corpus, this buys by putting the measurement in-band.
    ///
    /// Connections above the limit stay dormant: they are not given work and open
    /// no socket. Raising the limit lets the next tick hand them work through the
    /// ordinary work-conserving path, so no new admission machinery is needed.
    pub fn set_active_limit(&mut self, n: usize) {
        self.active_limit = n.clamp(1, self.conns.len().max(1));
    }

    /// The current concurrency cap.
    pub fn active_limit(&self) -> usize {
        self.active_limit
    }

    /// Record why the cap is where it is. The transport owns the reasons: it is
    /// the one that sees refusals, starvation and the search's verdict.
    pub fn set_limit_reason(&mut self, why: LimitReason) {
        self.limit_reason = why;
    }

    /// Why `active_limit` sits below the budget, for a front end to explain a
    /// dormant connection. Meaningful only while `active_limit() < n_conns()`.
    pub fn limit_reason(&self) -> LimitReason {
        self.limit_reason
    }

    /// Would this tick reclaim connection `j` for silence?
    ///
    /// The exact predicate `tick` applies, exposed so the transport can act on a
    /// stall in the SAME tick that reclaims it rather than one round later. A
    /// connection that was requested and has delivered nothing by the time this
    /// fires — while others on the same origin stream — is an origin that admits
    /// more connections than it serves. Lowering the concurrency cap after `tick`
    /// has already re-requested the reclaimed range hands it straight back to a
    /// connection the origin is going to starve again, and the transfer pays a
    /// whole stall timeout to learn nothing.
    pub fn conn_stalling(&self, j: usize, now: f64) -> bool {
        self.conns
            .get(j)
            .map(|c| {
                c.busy()
                    && now >= c.setup_end
                    && (now - c.last_progress.max(c.setup_end)) > self.stall_timeout
            })
            .unwrap_or(false)
    }

    /// Declare the largest concurrency this transfer can still reach.
    ///
    /// Lowered when the origin refuses requests, raised when a refusal-free stretch
    /// earns a connection back. Assignment reserves work only for connections that
    /// can actually arrive, so telling the scheduler the real ceiling is what stops
    /// a throttled transfer from carving the object into budget-sized shares nobody
    /// will ever come for.
    pub fn set_conn_ceiling(&mut self, n: usize) {
        self.conn_ceiling = n.clamp(1, self.conns.len().max(1));
    }

    /// The largest concurrency still reachable, never above the budget.
    fn ceiling(&self) -> usize {
        self.conn_ceiling.min(self.conns.len()).max(1)
    }

    /// How much unassigned work to hand an idle connection.
    ///
    /// Everything, once concurrency has settled: maximal ranges mean the fewest
    /// requests. A budget-sized share while connections THIS PASS cannot reach
    /// are still expected — not yet admitted by the ramp (`active_limit <
    /// ceiling`), or `waiting` on a cooldown with a seat under the limit still
    /// free (`+ 1` counts the caller itself) — because the first idle
    /// connection would otherwise swallow the reserve those later admissions
    /// are meant to pick up, leaving each of them a steal: a repair per
    /// admission. One extra request later is the cheaper mistake.
    ///
    /// `limit` rather than `active_limit` alone: the latter is `usize::MAX` for
    /// every caller that never opted into the ramp, which would make the share
    /// path swallow the fixed `-x N` case whole. See
    /// `settled_concurrency_hands_out_maximal_ranges_not_shares` and
    /// `a_ramping_connection_that_drains_its_quota_does_not_swallow_the_reserve`.
    fn share_for(&self, waiting: usize, admitted: usize) -> u64 {
        let ceiling = self.ceiling();
        let limit = self.active_limit.min(self.conns.len());
        if self.active_limit < ceiling || (waiting > 0 && admitted + 1 < limit) {
            let share = self.unassigned.total() / ceiling as u64;
            share.max(STEAL_QUANTUM * 4)
        } else {
            u64::MAX
        }
    }

    /// When every source is deliberately suspended, the earliest time one returns.
    ///
    /// `None` means at least one source is usable now, so a lack of progress is a
    /// genuine stall. `Some(t)` means the scheduler has *chosen* to pause every
    /// source until `t` — nothing can move before then, and that silence is planned
    /// rather than pathological.
    ///
    /// # Why a caller must consult this
    ///
    /// The transport's no-progress watchdog exists to fail a transfer where nothing
    /// will ever happen again. A scheduled retry is the opposite of that, and
    /// conflating the two is not hypothetical: with one source (the common case —
    /// one URL, one CDN), `stall_timeout` 4.0s gives a watchdog of
    /// `4 * (4.0 + delta)` = 16.2s, while five consecutive stalls suspend that sole
    /// source for `min(4.0 * 2^3, 30)` = 30s. The transfer is then killed at 16.2s
    /// for failing to make progress it had itself forbidden.
    ///
    /// Measured consequence on a 121.7 MiB GitHub release asset: 4 of 8 runs at
    /// `-x 8`/`-x 16` aborted with a digest mismatch, three of them having already
    /// received 126.9-127.0 MB of 127.6 MB — 99.6% complete, killed during a
    /// deliberate backoff over the last half-megabyte.
    pub fn all_sources_suspended_until(&self, now: f64) -> Option<f64> {
        let mut earliest = f64::INFINITY;
        for s in &self.sources {
            // A retired source is not "coming back at time t" — it is gone. Its
            // (never-updated) `suspended_until` must not be reported as a time
            // the transfer should wait for, or a caller that retires a dead
            // mirror hears "everything resumes at 0.0" and treats real silence
            // as planned.
            if !s.live {
                continue;
            }
            if s.suspended_until <= now {
                return None;
            }
            earliest = earliest.min(s.suspended_until);
        }
        if earliest.is_finite() {
            Some(earliest)
        } else {
            None
        }
    }

    /// Whether any work is still unclaimed by any connection.
    ///
    /// Exposed so the ramp's contract is testable: while concurrency is below the
    /// budget, work must remain here for connections admitted later to pick up.
    pub fn unassigned_is_empty(&self) -> bool {
        self.unassigned.is_empty()
    }

    /// How many bytes are still unclaimed by any connection.
    ///
    /// The same contract as [`Self::unassigned_is_empty`], measured rather than
    /// merely asserted: a reserve that has been whittled down to one sliver is
    /// not empty and is not a reserve either.
    pub fn unassigned_total(&self) -> u64 {
        self.unassigned.total()
    }

    /// How many connections currently hold a range.
    pub fn busy_conns(&self) -> usize {
        self.conns.iter().filter(|c| c.busy()).count()
    }

    /// Connections that count against `active_limit` right now: busy, or already
    /// holding queued work one tick from starting.
    ///
    /// This is what "dormant" is measured against, not connection index. The
    /// budget is a COUNT of connections in play, not a privilege attached to
    /// low indices — a connection above `active_limit` that is still busy is
    /// not "excess", it is simply already spending the budget it was granted
    /// when it was admitted, and one at any index is free to spend it once
    /// something else stops.
    ///
    /// Queued connections are counted for the same reason `on_bytes` and
    /// divergence repair must not both admit into the same headroom in one
    /// tick: a connection with `queued` set has already been promised a slot,
    /// even though it has not opened a socket yet.
    fn admitted(&self) -> usize {
        self.conns
            .iter()
            .filter(|c| c.busy() || c.queued.is_some())
            .count()
    }

    /// Start with only `n` connections active, ramping up from there.
    pub fn with_active_limit(mut self, n: usize) -> Self {
        self.set_active_limit(n);
        self
    }

    pub fn with_theta_scale(mut self, s: f64) -> Self {
        self.theta_scale = s;
        self
    }

    /// Disable health-ranked victim selection (for A/B measurement only).
    pub fn with_health_ranking(mut self, on: bool) -> Self {
        self.health_ranking = on;
        self
    }

    /// Choose the idle-steal rule; see [`StealPolicy`].
    pub fn with_steal_policy(mut self, policy: StealPolicy) -> Self {
        self.steal.idle = policy;
        self
    }

    /// Switch the divergence repair on or off.
    pub fn with_divergence(mut self, on: bool) -> Self {
        self.steal.divergence = on;
        self
    }

    /// Choose the divergence repair's profitability test; see [`ProfitTest`].
    pub fn with_profit_test(mut self, profit: ProfitTest) -> Self {
        self.steal.profit = profit;
        self
    }

    /// Set the relative deadband `alpha`; a negative or non-finite value is zero.
    pub fn with_deadband_alpha(mut self, alpha: f64) -> Self {
        self.steal.deadband_alpha = if alpha.is_finite() && alpha > 0.0 {
            alpha
        } else {
            0.0
        };
        self
    }

    /// Set the smallest span a steal may move; see [`StealQuantum`].
    pub fn with_steal_quantum(mut self, quantum: StealQuantum) -> Self {
        self.steal.quantum = quantum;
        self
    }

    /// Set the small-object gate; see [`StealGate`].
    /// Set the minimum-reduction rule of the divergence repair; `None` is shipped.
    /// sched6: late binding of queued steals (see `topup`). Off by default;
    /// `HYDRA_STEAL_TOPUP=on` turns it on at construction.
    pub fn with_topup(mut self, on: bool) -> Self {
        self.topup = on;
        self
    }

    pub fn topup(&self) -> bool {
        self.topup
    }

    /// sched6: wall-clocked rate estimator. Off by default; `HYDRA_RATE_EST=clock`
    /// turns it on at construction.
    pub fn with_clocked_rates(mut self, on: bool) -> Self {
        self.clocked = on;
        self
    }

    pub fn clocked_rates(&self) -> bool {
        self.clocked
    }

    /// sched11: with the wall-clocked estimator, a rate sample is closed only once
    /// it spans `GAP_FACTOR` typical gaps between arrivals of its connection (at
    /// least `RATE_WINDOW`, at most `GAP_WINDOW_MAX`). A stream that arrives in
    /// batches every `g` seconds is silent for `g` between any two of them; that
    /// silence says nothing about a change of rate.
    /// `HYDRA_RATE_EST=gap` turns it on at construction (with the wall clock).
    pub fn with_gap_scaled_samples(mut self, on: bool) -> Self {
        self.gap_scaled = on;
        if on {
            self.clocked = true;
        }
        self
    }

    /// sched6: size a divergence steal with the lower of the victim's averaged
    /// rate and its latest sample. Off by default; `HYDRA_VICTIM_RATE=low`.
    pub fn with_low_victim_rate(mut self, on: bool) -> Self {
        self.victim_low = on;
        self
    }

    pub fn low_victim_rate(&self) -> bool {
        self.victim_low
    }

    /// sched7: size a divergence steal with the lower of the victim's averaged
    /// rate and its rate over the last `RECENT_SAMPLES` samples. Off by default;
    /// `HYDRA_VICTIM_RATE=recent`.
    pub fn with_recent_victim_rate(mut self, on: bool) -> Self {
        self.victim_recent = on;
        self
    }

    pub fn recent_victim_rate(&self) -> bool {
        self.victim_recent
    }

    /// sched9: leave a victim only what it is certain to deliver (see
    /// `Conn::longest_gap`). Implies the recent rate. Off by default;
    /// `HYDRA_VICTIM_RATE=sure`.
    pub fn with_sure_victim_rate(mut self, on: bool) -> Self {
        self.victim_sure = on;
        self.victim_recent = self.victim_recent || on;
        self
    }

    pub fn sure_victim_rate(&self) -> bool {
        self.victim_sure
    }

    /// The bytes by which a steal over-states what `victim` holds, so that the
    /// victim's share is what it delivers for certain: its sizing rate times the
    /// longest recent gap between its arrivals. Zero unless `victim_sure`.
    fn gap_allowance(&self, victim: usize, rate: f64, now: f64) -> f64 {
        if self.victim_sure && rate > 0.0 {
            rate * self.conns[victim].longest_gap(now)
        } else {
            0.0
        }
    }

    /// sched6: probe steals. Off by default; `HYDRA_IDLE_PROBE=on`.
    pub fn with_idle_probe(mut self, on: bool) -> Self {
        self.probe = on;
        self
    }

    /// sched7: let an idle connection fall back to the latest finisher. Off by
    /// default; `HYDRA_IDLE_VICTIM=latest`.
    pub fn with_idle_latest(mut self, on: bool) -> Self {
        self.idle_latest = on;
        self
    }

    pub fn idle_latest(&self) -> bool {
        self.idle_latest
    }

    /// sched8: let an idle connection that is at least twice as fast as the latest
    /// finisher take the equalising share of that connection's active range. Off
    /// by default; `HYDRA_IDLE_VICTIM=equal`.
    pub fn with_idle_equal(mut self, on: bool) -> Self {
        self.idle_equal = on;
        self
    }

    pub fn idle_equal(&self) -> bool {
        self.idle_equal
    }

    /// sched10: let every idle connection take its equalising share of the
    /// connection that finishes last over everything it holds (`with_idle_equal`
    /// is implied). Off by default; `HYDRA_IDLE_VICTIM=share`.
    pub fn with_idle_share(mut self, on: bool) -> Self {
        self.idle_share = on;
        self.idle_equal = self.idle_equal || on;
        self
    }

    pub fn idle_share(&self) -> bool {
        self.idle_share
    }

    /// sched13: early issue (`HYDRA_EARLY_ISSUE=on|gated`; 0 off, 1 on, 2 gated).
    ///
    /// A source keeps one connection receiving; its other connections are
    /// further streams that hold nothing. When the receiving connection is
    /// within one setup time of the end of its range, the steal it would take
    /// when free is decided now and requested on a further stream, so that
    /// the setup of the request runs while the source still delivers. The
    /// amount is the equalising share of the idle steal, with the taker's rate
    /// that of the receiving connection and the wait for the first byte the
    /// later of one setup and the end of the running range. Gated: only when
    /// the divergence that the error of the victim's estimate would leave
    /// costs no more than the setup time the early issue hides; otherwise the
    /// test is repeated at the next tick, and at the free time the ordinary
    /// idle steal decides. sched14, mode 3: the gate with an interval, see
    /// `early_issue_plan`.
    pub fn with_early_issue(mut self, mode: u8) -> Self {
        self.early = mode.min(3);
        self
    }

    /// sched18: see `early_cap`.
    pub fn with_early_cap(mut self, cap: u64) -> Self {
        self.early_cap = cap;
        self
    }

    pub fn early_cap(&self) -> u64 {
        self.early_cap
    }

    /// sched19: see `steal_cap`.
    pub fn with_steal_cap(mut self, cap: u64) -> Self {
        self.steal_cap = cap;
        self
    }

    pub fn steal_cap(&self) -> u64 {
        self.steal_cap
    }

    /// sched19: see `force_victim`.
    pub fn with_forced_victim_rate(mut self, rate: Option<f64>) -> Self {
        self.force_victim = rate.filter(|r| *r > 0.0);
        self
    }

    pub fn forced_victim_rate(&self) -> Option<f64> {
        self.force_victim
    }

    pub fn early_issue(&self) -> u8 {
        self.early
    }

    /// sched15: see `fixes15`. Off by default; `HYDRA_SCHED15=on`.
    pub fn with_sched15(mut self, on: bool) -> Self {
        self.fixes15 = on;
        self
    }

    pub fn sched15(&self) -> bool {
        self.fixes15
    }

    /// sched20: see `fixes20`. Off (0) by default; `HYDRA_SCHED20`.
    pub fn with_range_sizing(mut self, mode: u8) -> Self {
        self.fixes20 = if mode <= RECENT_SAMPLES as u8
            || matches!(
                mode,
                9 | 12 | 13 | 14 | 15 | 16 | 17 | 18 | 19 | 22 | 24 | 32 | 42
            ) {
            mode
        } else {
            0
        };
        self
    }

    pub fn range_sizing(&self) -> u8 {
        self.fixes20
    }

    /// sched16: see `fixes16`. Off by default; `HYDRA_SCHED16=on`.
    pub fn with_sched16(mut self, on: bool) -> Self {
        self.fixes16 = on;
        self
    }

    pub fn sched16(&self) -> bool {
        self.fixes16
    }

    /// sched17: see `fixes17`. Off by default; `HYDRA_SCHED17=on`.
    pub fn with_sched17(mut self, on: bool) -> Self {
        self.fixes17 = on;
        self
    }

    pub fn sched17(&self) -> bool {
        self.fixes17
    }

    /// sched17: the setup of the request that connection `taker` would issue
    /// for a tail, i.e. the time from that request to its first byte.
    ///
    /// Up to sched16 every amount used `delta_est`, which the client sets once
    /// to the wall clock of its probe: a connection is opened and one request
    /// is answered. A tail goes out as a request alone when the transport
    /// holds an open connection to the taker's source, which is the case when
    /// one is idle now or the taker's own range will have been read to its
    /// end. The lead of such a tail is one handshake shorter than the
    /// estimate (0.223 s against 0.244 s in the cells of stage k with a setup
    /// of 200 ms), the tail came out smaller than the equalising rule gives,
    /// and the victim ended that much after the taker. With the switch on,
    /// the lead is the shortest time from a request to its first byte that
    /// the source has shown, where an open connection will carry the tail,
    /// and `delta_est` where the request has to open one (the first early
    /// request on a further connection). Thresholds stay in `delta_est`.
    fn lead_setup(&self, taker: usize) -> f64 {
        let t = &self.conns[taker];
        let delta = self.sources[t.source].delta_est;
        if !self.fixes17 {
            return delta;
        }
        let seen = self.setup_seen[t.source];
        let open = self.pooled[t.source] > 0 || (t.busy() && !t.cut);
        if open && seen > 0.0 {
            seen.min(delta)
        } else {
            delta
        }
    }

    /// sched22: the connection whose estimate `taker_rate` returns.
    fn taker_conn(&self, j: usize, now: f64) -> usize {
        let c = &self.conns[j];
        if !self.fixes15 {
            return j;
        }
        let mut pick = j;
        let mut at = if c.rate_est > 0.0 {
            c.last_progress
        } else {
            f64::NEG_INFINITY
        };
        for (k, o) in self.conns.iter().enumerate() {
            if k != j
                && o.source == c.source
                && !o.busy()
                && o.rate_est > 0.0
                && o.last_progress <= now
                && o.last_progress > at
            {
                pick = k;
                at = o.last_progress;
            }
        }
        pick
    }

    /// sched15: the rate at which the idle connection `j` would deliver.
    ///
    /// A connection carries the capacity of its source. Up to sched14 an idle
    /// connection sized its steal with its own estimate alone, which is wrong
    /// in two cases that stages h and i contain. A further stream that has
    /// not delivered yet has no estimate, and `half_split` then gave it the
    /// rate of the VICTIM: the second connection of a mirror at 0.25 MB/s
    /// took half of a tail back from a mirror at 5 MB/s. And a further stream
    /// that inherited an estimate at an earlier early issue keeps it while
    /// the receiving connection goes on measuring: when both are idle at the
    /// free time, the one that is visited first decided with the older one.
    /// With the switch on, the rate is the estimate of the idle connection of
    /// the same source that delivered last, `j` included. A sibling that is
    /// receiving is left out: its estimate is its part of a capacity that the
    /// two would share.
    fn taker_rate(&self, j: usize, now: f64) -> f64 {
        let c = &self.conns[j];
        if !self.fixes15 {
            return c.rate_est;
        }
        let mut rate = c.rate_est;
        let mut at = if c.rate_est > 0.0 {
            c.last_progress
        } else {
            f64::NEG_INFINITY
        };
        for (k, o) in self.conns.iter().enumerate() {
            if k != j
                && o.source == c.source
                && !o.busy()
                && o.rate_est > 0.0
                && o.last_progress <= now
                && o.last_progress > at
            {
                rate = o.rate_est;
                at = o.last_progress;
            }
        }
        rate
    }

    pub fn idle_probe(&self) -> bool {
        self.probe
    }

    /// sched12: blind probes (the probe is implied). Off by default;
    /// `HYDRA_IDLE_PROBE=blind`.
    pub fn with_blind_probe(mut self, on: bool) -> Self {
        self.blind = on;
        self.probe = self.probe || on;
        self
    }

    pub fn blind_probe(&self) -> bool {
        self.blind
    }

    /// sched12: the probe of a path whose estimate says nothing any more.
    ///
    /// The probe of sched6 is at most `PROBE_HOLD` seconds at the prober's own
    /// last rate. A path that stopped has a last rate near zero, the probe is then
    /// smaller than the least piece of a steal and is never made, and a path that
    /// comes back is not found again. Here such a path takes `BLIND_PROBE_WINDOWS`
    /// rate windows at the victim's rate, from the queued range of the connection
    /// that holds most if it has one (nothing was requested for it) and from the
    /// tail of its active range otherwise.
    ///
    /// What a miss costs is bounded without the prober's estimate: the piece comes
    /// from the far end of the largest holding, the divergence repair leaves it
    /// alone for `PROBE_HOLD`, and after that, or once a connection runs dry, it
    /// is taken back like any late range: one request and one setup. One path
    /// has one such probe at a time, and the wait before its next one doubles.
    /// A path seen to deliver again (bytes after a counted silence, or since its
    /// probe) does not wait. A probe is made while the transfer is projected to
    /// last `BLIND_MIN_REMAINING_HOLDS` times what a path that is back needs for it.
    fn blind_probe_steal(&self, taker: usize, now: f64) -> Option<IdleSteal> {
        let t = &self.conns[taker];
        let src = t.source;
        let delta = self.sources[src].delta_est;
        if t.rate_est <= 0.0 {
            return None;
        }
        let mut wait = PROBE_AFTER;
        let mut last = f64::NEG_INFINITY;
        for c in self.conns.iter().filter(|c| c.source == src) {
            if c.busy() && now < c.probe_until {
                return None;
            }
            wait = wait.max(c.probe_wait);
            last = last.max(c.probe_at);
        }
        // A path that has delivered bytes since its probe, or after a counted
        // silence, without closing a sample is back: it does not wait.
        let idle_for = now - t.last_progress.max(t.setup_end);
        if t.restart != 2
            && !t.woke
            && (idle_for < PROBE_AFTER.max(10.0 * delta) || now - last < wait)
        {
            return None;
        }
        let mut best: Option<(usize, u64)> = None;
        for (j, c) in self.conns.iter().enumerate() {
            if j == taker || !c.busy() {
                continue;
            }
            let held = c.range.map(|r| r.hi.saturating_sub(c.pos)).unwrap_or(0)
                + c.queued.map(|q| q.len()).unwrap_or(0);
            if best.map(|(_, b)| held > b).unwrap_or(true) {
                best = Some((j, held));
            }
        }
        let (vi, _) = best?;
        let v = &self.conns[vi];
        let quantum = self.quantum_for(vi);
        // Only where the prober's own rate cannot carry the least piece: the
        // probe of sched6 covers every other case.
        if PROBE_HOLD * t.rate_est >= quantum as f64 {
            return None;
        }
        let hold = BLIND_PROBE_WINDOWS * RATE_WINDOW + delta;
        let remaining = self.projected_remaining(now)?;
        if !(remaining >= BLIND_MIN_REMAINING_HOLDS * hold) {
            return None;
        }
        let want = ((BLIND_PROBE_WINDOWS * RATE_WINDOW * v.rate_est.max(0.0)) as u64).max(quantum);
        let left = v.range?.hi.saturating_sub(v.pos);
        let (from_queue, from_tail) = match v.queued {
            Some(q) if q.len() / 2 >= ADAPTIVE_QUANTUM_MIN => (want.min(q.len() / 2), 0),
            _ => (0, want.min(left / 2)),
        };
        (from_queue + from_tail >= ADAPTIVE_QUANTUM_MIN).then_some(IdleSteal {
            victim: vi,
            from_queue,
            from_tail,
        })
    }

    /// sched6: a connection that has been idle receives nothing, so its estimate
    /// is the rate it had when it last held bytes. If that estimate made it
    /// decline every steal for `PROBE_AFTER`, it takes a probe from the
    /// connection with most bytes left: two rate windows at the victim's rate,
    /// but no more than `PROBE_HOLD` seconds at its own last rate, and never more
    /// than half the victim's range. A recovered path is found again within one
    /// probe; a path that is still slow holds a piece it can finish.
    fn probe_steal(&self, taker: usize, now: f64) -> Option<IdleSteal> {
        let t = &self.conns[taker];
        let delta = self.sources[t.source].delta_est;
        let idle_for = now - t.last_progress.max(t.setup_end);
        if t.rate_est <= 0.0 || idle_for < t.probe_wait.max(10.0 * delta) {
            return None;
        }
        let remaining = self.projected_remaining(now)?;
        if !(remaining >= PROBE_MIN_REMAINING_HOLDS * PROBE_HOLD) {
            return None;
        }
        let vi = self.worst_busy(taker)?;
        let v = &self.conns[vi];
        let left = v.range?.hi.saturating_sub(v.pos);
        let want = (2.0 * RATE_WINDOW * v.rate_est.max(0.0)).min(PROBE_HOLD * t.rate_est);
        let bytes = (want as u64).max(self.quantum_for(vi)).min(left / 2);
        // sched7: a probe is at most `PROBE_HOLD` of the prober's own time, also
        // when the quantum raised it; otherwise there is no probe. With at least
        // `PROBE_MIN_REMAINING_HOLDS` holds of transfer left, the prober then
        // ends before the transfer does.
        if bytes as f64 > PROBE_HOLD * t.rate_est {
            return None;
        }
        (bytes >= ADAPTIVE_QUANTUM_MIN).then_some(IdleSteal {
            victim: vi,
            from_queue: 0,
            from_tail: bytes,
        })
    }

    pub fn with_min_reduction(mut self, alpha: Option<f64>) -> Self {
        self.steal.min_reduction = alpha.filter(|a| a.is_finite() && *a >= 0.0);
        self
    }

    pub fn with_steal_gate(mut self, gate: StealGate) -> Self {
        self.steal.gate = gate;
        self
    }

    /// Set every steal switch at once.
    pub fn with_steal_config(mut self, config: StealConfig) -> Self {
        self.steal = config;
        self.with_deadband_alpha(config.deadband_alpha)
    }

    pub fn steal_policy(&self) -> StealPolicy {
        self.steal.idle
    }

    pub fn steal_config(&self) -> StealConfig {
        self.steal
    }

    pub fn with_stall_timeout(mut self, t: f64) -> Self {
        self.stall_timeout = t;
        self
    }

    /// Mark `[lo, hi)` as already held, for resuming a partial transfer.
    ///
    /// Must be called before the first `tick`: the initial split assigns all
    /// unassigned work, and bytes already on disk must not be part of it.
    pub fn mark_done(&mut self, lo: u64, hi: u64) {
        let (lo, hi) = (lo.min(self.size), hi.min(self.size));
        if hi <= lo {
            return;
        }
        // Credit only the bytes this call actually claims, measured as the drop in
        // the unassigned set — NOT the width of the span asked for.
        //
        // Callers legitimately overlap. A `-c` resume marks the sidecar's ranges
        // held, and the concurrency probe separately reports the bytes it fetched;
        // both start at offset 0, so the same prefix is marked twice. Crediting
        // `hi - lo` each time made `held` exceed the bytes that exist, and `held`
        // is what `is_complete()` tests: the transfer stopped early believing it
        // was finished, leaving a zero-filled hole in the tail of a file reported
        // as a success. Measured on an interrupted-then-resumed 11 200 900-byte
        // object: 240 138 bytes of tail never written, `ok: true`, and the gzip
        // refused to decompress.
        let before = self.unassigned.total();
        self.unassigned.remove(lo, hi);
        let claimed = before.saturating_sub(self.unassigned.total());
        self.held = self.held.saturating_add(claimed);
    }

    /// Health grade of a connection, for the progress UI and for tests.
    pub fn conn_health(&self, j: usize) -> crate::detect::Health {
        self.conns
            .get(j)
            .map(|c| c.detector.health())
            .unwrap_or_default()
    }

    /// Source index a connection belongs to, for the progress UI.
    pub fn conn_source(&self, j: usize) -> usize {
        self.conns.get(j).map(|c| c.source).unwrap_or(0)
    }

    /// Smoothed rate estimate of a connection (bytes/s), for the progress UI.
    pub fn conn_rate(&self, j: usize) -> f64 {
        self.conns.get(j).map(|c| c.rate_est).unwrap_or(0.0)
    }

    /// Active range of a connection, for the progress UI.
    pub fn conn_range(&self, j: usize) -> Option<(u64, u64, u64)> {
        self.conns
            .get(j)
            .and_then(|c| c.range.map(|r| (r.lo, c.pos, r.hi)))
    }

    /// Copy out where every byte is, for diagnostics and replay tooling.
    pub fn snapshot(&self) -> Snapshot {
        Snapshot {
            conns: self
                .conns
                .iter()
                .map(|c| ConnSnapshot {
                    source: c.source,
                    active: c.range.map(|r| (r.lo, c.pos, r.hi)),
                    queued: c.queued.map(|r| (r.lo, r.hi)),
                    rate: c.rate_est,
                    health: c.detector.health(),
                    samples: c.detector.samples(),
                    stalled: c.stalled,
                    setup_end: c.setup_end,
                    last_progress: c.last_progress,
                })
                .collect(),
            sources: self
                .sources
                .iter()
                .map(|s| SourceSnapshot {
                    live: s.live,
                    suspended_until: s.suspended_until,
                    consecutive_stalls: s.consecutive_stalls,
                })
                .collect(),
            unassigned: self
                .unassigned
                .ranges()
                .iter()
                .map(|r| (r.lo, r.hi))
                .collect(),
            held: self.held,
            active_limit: self.active_limit,
            repair_candidate: self.repair_candidate,
        }
    }

    pub fn n_conns(&self) -> usize {
        self.conns.len()
    }

    pub fn is_complete(&self) -> bool {
        self.held >= self.size
    }

    pub fn bytes_held(&self) -> u64 {
        self.held
    }

    /// The ranges that are complete on disk, as `(lo, hi)` pairs.
    ///
    /// This is the complement of the unassigned set minus what is still in flight, and
    /// it is what a resume record must contain. Reporting only a byte COUNT is not
    /// enough: positioned writes land ranges out of order, so "2 MB held" says nothing
    /// about which 2 MB, and a resume that assumed a contiguous prefix would skip holes
    /// and silently corrupt the file.
    pub fn held_ranges(&self) -> Vec<(u64, u64)> {
        // Start from everything, then subtract what is unassigned and what is
        // outstanding on a connection; what remains has arrived.
        let mut done = IntervalSet::full(self.size);
        for r in self.unassigned.ranges() {
            done.remove(r.lo, r.hi);
        }
        for c in &self.conns {
            if let Some(r) = c.range {
                // Bytes before the cursor have arrived; the rest has not.
                done.remove(c.pos, r.hi);
            }
            if let Some(q) = c.queued {
                done.remove(q.lo, q.hi);
            }
        }
        done.ranges().iter().map(|r| (r.lo, r.hi)).collect()
    }

    /// Coverage audit: held + outstanding + unassigned == size.
    ///
    /// This is a SAFETY invariant and it does NOT imply liveness -- the
    /// livelock this code is written to avoid (a fully-stolen range leaving a
    /// connection idle with a non-empty queue) satisfies it at every instant.
    /// `liveness_holds` is the property that matters.
    /// The largest measured request setup cost across sources, in seconds.
    ///
    /// Exposed because a transport-layer watchdog must express its patience in
    /// units of what a request actually costs on this path rather than as a
    /// hardcoded constant: `delta` differs by an order of magnitude between a
    /// LAN mirror and a TLS connection through a proxy, and a fixed timeout is
    /// either trigger-happy on the slow path or useless on the fast one.
    ///
    /// This is the same quantity the repair deadband is built from
    /// (`theta = scale * sqrt(delta * T_rem / n)`), so a client that widens
    /// `delta` widens both together, which is the intended coupling.
    pub fn worst_delta(&self) -> f64 {
        self.sources
            .iter()
            .map(|s| s.delta_est)
            .fold(0.0f64, f64::max)
    }

    /// The configured stall timeout, in seconds.
    pub fn stall_timeout(&self) -> f64 {
        self.stall_timeout
    }

    pub fn coverage_holds(&self) -> bool {
        let outstanding: u64 = self.conns.iter().map(|c| c.outstanding()).sum();
        self.held + outstanding + self.unassigned.total() == self.size
            && self.unassigned.invariant_holds()
    }

    /// True when some enabled transition strictly decreases the unheld-byte count.
    /// False means the scheduler is stuck.
    pub fn liveness_holds(&self) -> bool {
        if self.is_complete() {
            return true;
        }
        // progress possible if: someone is receiving, or work is assignable,
        // or a connection holds a queue it can start, or a stall can be reclaimed
        self.conns.iter().any(|c| c.busy() && !c.stalled)
            || !self.unassigned.is_empty()
            || self.conns.iter().any(|c| c.queued.is_some())
            || self.conns.iter().any(|c| c.stalled)
    }

    // ---------------------------------------------------------------- input

    /// Record `n` bytes arriving on `conn` at time `now` over `dt` seconds.
    ///
    /// Convenience wrapper that assumes the arrival is contiguous at the
    /// connection's cursor. Real transports must use [`Scheduler::on_bytes_at`]:
    /// a response still draining from a range that was completed or stolen would
    /// otherwise be credited against whatever range the connection holds NOW,
    /// silently advancing a cursor over bytes that never arrived and leaving a
    /// hole of zeros in the output file.
    pub fn on_bytes(&mut self, conn: usize, n: u64, now: f64, dt: f64) {
        let at = self.conns[conn].pos;
        self.on_bytes_at(conn, at, n, now, dt);
    }

    /// Record `n` bytes that landed at absolute offset `off`.
    ///
    /// Arrivals that do not begin exactly at the connection's cursor are stale
    /// (they belong to a superseded request) and are discarded: the bytes are
    /// still written to the file by the transport, but they are not credited,
    /// so the scheduler's coverage accounting stays exact.
    pub fn on_bytes_at(&mut self, conn: usize, off: u64, n: u64, now: f64, dt: f64) {
        let c = &mut self.conns[conn];
        let Some(r) = c.range else { return };
        if off != c.pos || off < r.lo {
            return; // stale arrival from a superseded range
        }
        // ---- and stale by TIME, not only by offset --------------------------
        //
        // Matching the cursor is not enough to prove an arrival belongs to the
        // request in flight. When a connection is reclaimed and re-requested, the
        // new request starts at exactly the cursor the old one stopped at — so
        // the last writes of the aborted request, still in the caller's queue,
        // land at precisely the offset the new request is waiting for.
        //
        // Crediting them is not a coverage error (the bytes are on disk) but it
        // desynchronises the connection: the cursor moves past where the new
        // response begins, so every arrival that response produces fails the test
        // above and is discarded. The connection then delivers bytes that are
        // never counted, reads as silent, and is rescued only by the stall
        // timeout — seconds of dead air, and the transfer visibly frozen for them
        // once the endgame has left one connection carrying the remainder.
        //
        // A request cannot be answered before it was issued, so the arrival's own
        // timestamp settles it.
        if now < c.started_at {
            return;
        }
        let room = r.hi.saturating_sub(c.pos);
        let step = n.min(room);
        if step == 0 {
            return;
        }
        // sched17: the first byte of a range, `now - started_at` after its
        // request. Read by `lead_setup` only.
        if off == r.lo && now > c.started_at {
            let seen = &mut self.setup_seen[c.source];
            let took = now - c.started_at;
            *seen = if *seen > 0.0 { seen.min(took) } else { took };
        }
        c.pos += step;
        self.held += step;
        // sched12: the first byte after a blind probe starts the estimate anew, and
        // the wait for it is not part of the sample.
        let first = c.restart == 1;
        if first {
            c.restart = 2;
            c.gap_cur = 0.0;
            c.quiet_credited = 0.0;
        } else {
            c.gap_cur = c.gap_cur.max(now - c.last_progress.max(c.setup_end));
        }
        c.last_progress = now;
        c.stalled = false;
        let src = c.source;
        self.sources[src].consecutive_stalls = 0;
        if dt > 0.0 {
            // Accumulate, and only take a rate sample once the window has enough
            // wall clock in it to mean something.
            // sched6: silence the tick has already counted is not counted again.
            let had_silence = self.clocked && c.quiet_credited > 0.0;
            let dt = if first {
                1e-6
            } else if self.clocked {
                let d = (dt - c.quiet_credited).max(1e-6);
                c.quiet_credited = 0.0;
                d
            } else {
                dt
            };
            c.rate_acc_bytes += step;
            c.rate_acc_dt += dt;
            // sched11: a sample spans at least `GAP_FACTOR` of the connection's own
            // gaps, so that the batch it may have missed is a bounded part of it.
            let need = if self.gap_scaled {
                (GAP_FACTOR * c.typical_gap()).clamp(RATE_WINDOW, GAP_WINDOW_MAX)
            } else {
                RATE_WINDOW
            };
            if c.rate_acc_dt >= need {
                let span = c.rate_acc_dt;
                let sample = c.rate_acc_bytes as f64 / span;
                let w = if self.clocked {
                    1.0 - (-span / RATE_TAU).exp()
                } else {
                    RATE_ALPHA
                };
                c.push_recent(c.rate_acc_bytes as f64, span);
                c.rate_acc_bytes = 0;
                c.rate_acc_dt = 0.0;
                c.detector.observe_rate(sample);
                c.rate_last = sample;
                c.rate_est = if c.rate_est <= 0.0 || c.restart == 2 {
                    sample
                } else {
                    w * sample + (1.0 - w) * c.rate_est
                };
                if c.restart == 2 {
                    c.restart = 0;
                }
                c.woke = false;
            }
            if had_silence {
                c.woke = true;
            }
        }
        if c.pos >= r.hi {
            // sched12: a probe that ends before its window is its own sample, if it
            // spans at least a quarter of one: the path is measured when it is back,
            // not one probe later.
            if c.restart == 2 && c.rate_acc_dt >= RATE_WINDOW / 4.0 {
                let span = c.rate_acc_dt;
                let sample = c.rate_acc_bytes as f64 / span;
                c.push_recent(c.rate_acc_bytes as f64, span);
                c.rate_acc_bytes = 0;
                c.rate_acc_dt = 0.0;
                c.detector.observe_rate(sample);
                c.rate_last = sample;
                c.rate_est = sample;
                c.restart = 0;
                c.woke = false;
            }
            c.range = None;
            if !c.cut {
                self.pooled[c.source] += 1;
            }
        }
    }

    /// Suspend a source (429/503 with Retry-After) and reclaim its ranges.
    pub fn suspend_source(&mut self, src: usize, until: f64) {
        self.sources[src].suspended_until = until;
        let idxs: Vec<usize> = (0..self.conns.len())
            .filter(|&j| self.conns[j].source == src)
            .collect();
        for j in idxs {
            self.reclaim(j);
        }
    }

    // ------------------------------------------------------- source failover

    /// Take a source out of the transfer permanently and reclaim its ranges.
    ///
    /// # Why permanent removal is a different operation from suspension
    ///
    /// [`suspend_source`](Self::suspend_source) is a pause: the source comes back
    /// when the clock says so, which is right for a `429` or a transient stall.
    /// Some failures are not pauses. A host that no longer resolves, a mirror
    /// serving a different build, a TLS certificate that will not validate — none
    /// of those get better on a timer, and retrying them costs a full setup every
    /// backoff for the rest of the download.
    ///
    /// Retiring reclaims whatever the source's connections were holding, so those
    /// bytes go back to the unassigned set and the surviving connections pick
    /// them up through the ordinary work-conserving path. Nothing is stranded.
    ///
    /// Returns the connection indices that were freed, so the caller can tear
    /// down their sockets. Retiring the LAST live source is permitted — a
    /// transfer with nowhere left to fetch from has to be able to say so, and
    /// [`live_sources`](Self::live_sources) returning zero is how the caller
    /// learns it — but it is never something the scheduler does on its own.
    pub fn retire_source(&mut self, src: usize) -> Vec<usize> {
        let Some(s) = self.sources.get_mut(src) else {
            return Vec::new();
        };
        if !s.live {
            return Vec::new();
        }
        s.live = false;
        let idxs: Vec<usize> = (0..self.conns.len())
            .filter(|&j| self.conns[j].source == src)
            .collect();
        for &j in &idxs {
            self.reclaim(j);
        }
        idxs
    }

    /// Point a retired source's connections at a replacement mirror.
    ///
    /// # The reserve bench
    ///
    /// This is what a mirror list is worth. A Metalink for a distribution image
    /// commonly names fifteen to twenty mirrors, while politeness and physics
    /// together justify perhaps four connections — so most of the list is not a
    /// source, it is a *reserve*. Without a way to substitute, those reserves are
    /// decoration: the transfer either survives on the mirrors it opened with or
    /// it does not.
    ///
    /// Substituting in place, rather than growing the connection set, is what
    /// keeps the aggregate socket count equal to what politeness authorised. The
    /// replaced source's connections are reused as they are — same indices, same
    /// detector state reset — so the caller's own per-connection bookkeeping
    /// (hostnames for the progress view, per-connection targets) stays index-
    /// aligned with the scheduler's.
    ///
    /// The replacement starts with the incoming `Source`'s estimates and a clean
    /// stall count. Carrying the dead mirror's `gamma_est` across would price the
    /// new host by the old one's failure and bias the very next repair against
    /// it.
    ///
    /// Returns the connection indices now belonging to the replacement, empty if
    /// `src` does not exist.
    pub fn replace_source(&mut self, src: usize, mut replacement: Source) -> Vec<usize> {
        if src >= self.sources.len() {
            return Vec::new();
        }
        // Reclaim first: whatever the outgoing source held must go back to the
        // unassigned set before its connections are relabelled, or those bytes
        // are owned by a connection that will never be asked for them again.
        let idxs: Vec<usize> = (0..self.conns.len())
            .filter(|&j| self.conns[j].source == src)
            .collect();
        for &j in &idxs {
            self.reclaim(j);
        }
        replacement.live = true;
        replacement.consecutive_stalls = 0;
        replacement.suspended_until = 0.0;
        self.sources[src] = replacement;
        for &j in &idxs {
            let c = &mut self.conns[j];
            // A fresh detector: the collapse grade belongs to the host that
            // earned it, and inheriting it would have the new mirror graded
            // Suspect before its first byte — which bars it from ever being
            // chosen as a repair taker.
            c.detector = crate::detect::CollapseDetector::default();
            c.rate_est = 0.0;
            c.rate_last = 0.0;
            c.clear_recent();
            c.stalled = false;
        }
        idxs
    }

    /// Sources that have not been retired.
    pub fn live_sources(&self) -> usize {
        self.sources.iter().filter(|s| s.live).count()
    }

    /// Is this source still in the transfer?
    pub fn source_is_live(&self, src: usize) -> bool {
        self.sources.get(src).is_some_and(|s| s.live)
    }

    /// Consecutive stalls charged against a source, for a caller deciding
    /// whether to substitute a reserve mirror for it.
    pub fn source_stalls(&self, src: usize) -> u32 {
        self.sources
            .get(src)
            .map(|s| s.consecutive_stalls)
            .unwrap_or(0)
    }

    /// The publisher-stated preference a source was created with.
    pub fn source_priority(&self, src: usize) -> u32 {
        self.sources
            .get(src)
            .map(|s| s.priority)
            .unwrap_or(NO_PRIORITY)
    }

    /// How many sources this transfer was built with, live or retired.
    pub fn n_sources(&self) -> usize {
        self.sources.len()
    }

    /// A connection's transport failed: reclaim its range NOW, and hold that
    /// connection back for `retry_after` seconds.
    ///
    /// # Why silence is not the right signal for a failure
    ///
    /// The stall timeout exists to grade a connection that is *delivering
    /// nothing*, and it has to be patient — several seconds at least, scaled to
    /// the measured setup cost, because a slow path is not a broken one. A fetch
    /// that has already returned an error needs none of that patience: the
    /// question the timeout is there to answer has been answered, by the
    /// transport, definitively.
    ///
    /// Without this the two are conflated, and the cost is paid in whole stall
    /// timeouts. A connection whose socket was closed by the peer, whose body was
    /// truncated, or whose request was refused looks exactly like a slow one, so
    /// the range is not re-requested for 4-45 s (the range `stall_timeout` covers
    /// on real paths). Early in a transfer the other connections cover for it and
    /// nothing is visible; at the end, when the remaining work has concentrated
    /// onto one or two connections, the whole transfer freezes for it — the
    /// reported "downloads stall past 90%, transfer rate falls to zero, every
    /// connection shows disconnected" failure.
    ///
    /// `retry_after` is the caller's backoff for THIS connection only. The range
    /// goes back to the unassigned set immediately either way, so an idle
    /// connection can pick it up on the next tick without waiting for it.
    pub fn on_conn_error(&mut self, conn: usize, now: f64, retry_after: f64) {
        if conn >= self.conns.len() {
            return;
        }
        self.reclaim(conn);
        let until = now + retry_after.max(0.0);
        let c = &mut self.conns[conn];
        c.setup_end = until;
        // The stall clock starts when the connection is allowed to work again;
        // otherwise the backoff it was told to take is charged against it as
        // silence and it is graded stalled the moment it comes back.
        c.last_progress = until;
    }

    fn reclaim(&mut self, j: usize) {
        let c = &mut self.conns[j];
        if let Some(r) = c.range {
            if c.pos < r.hi {
                let back = Range::new(c.pos, r.hi);
                c.range = None;
                let q = c.queued.take();
                self.unassigned.insert(back);
                if let Some(q) = q {
                    self.unassigned.insert(q);
                }
                self.stats.reclaims += 1;
            } else {
                c.range = None;
            }
        } else if let Some(q) = c.queued.take() {
            self.unassigned.insert(q);
            self.stats.reclaims += 1;
        }
        let c = &mut self.conns[j];
        c.rate_est = 0.0;
        c.rate_last = 0.0;
        c.clear_recent();
        c.stalled = true;
    }

    // ---------------------------------------------------------------- tick

    /// Advance the scheduler. Returns the actions the caller must perform.
    pub fn tick(&mut self, now: f64) -> Vec<Action> {
        let mut acts = Vec::new();
        let dt = self.last_tick.map_or(0.0, |t| (now - t).max(0.0));
        self.last_tick = Some(now);

        if !self.started {
            self.initial_split(now, &mut acts);
            self.started = true;
            return acts;
        }

        // ---- feed wall-clock silence to the detectors ----------------------
        // A connection delivering nothing produces no rate samples at all, so
        // silence is evidence that only the clock can supply. Grading it here
        // lets repair pre-empt at half the stall timeout instead of waiting for
        // the full timeout to expire.
        for j in 0..self.conns.len() {
            let c = &self.conns[j];
            if c.busy() && now >= c.setup_end {
                let quiet = now - c.last_progress.max(c.setup_end);
                let st = self.stall_timeout;
                self.conns[j].detector.observe_silence(quiet, st);
                // sched6: a connection that has delivered part of its range and
                // then goes quiet is delivering at a lower rate, and the
                // arrival-clocked estimator does not learn that until the next
                // byte. Count each further window of silence as a sample of what
                // actually arrived in it.
                let c = &mut self.conns[j];
                let started = c.range.map(|r| c.pos > r.lo).unwrap_or(false);
                let fresh = quiet - c.quiet_credited;
                let need = if self.gap_scaled {
                    (GAP_FACTOR * c.typical_gap()).clamp(RATE_WINDOW, GAP_WINDOW_MAX)
                } else {
                    RATE_WINDOW
                };
                if self.clocked && started && c.rate_est > 0.0 && fresh >= need {
                    let span = c.rate_acc_dt + fresh;
                    let sample = c.rate_acc_bytes as f64 / span;
                    let w = 1.0 - (-span / RATE_TAU).exp();
                    c.rate_est = (w * sample + (1.0 - w) * c.rate_est).max(1.0);
                    c.detector.observe_rate(sample);
                    c.rate_last = sample.max(1.0);
                    c.push_recent(c.rate_acc_bytes as f64, span);
                    c.rate_acc_bytes = 0;
                    c.rate_acc_dt = 0.0;
                    c.quiet_credited = quiet;
                }
            }
        }

        // ---- liveness path 1: reclaim stalled connections -----------------
        //
        // Collected into a reused buffer rather than a fresh `Vec` each tick. The
        // indices cannot be reclaimed in the same pass that finds them — `reclaim`
        // takes `&mut self` while the filter borrows `self.conns` — so the two-phase
        // shape stays, but the allocation does not have to. `std::mem::take` moves the
        // buffer out so the loop below can hold it while `self` is borrowed mutably,
        // and it is put back at the end for the next tick.
        let mut stalled = std::mem::take(&mut self.scratch_idx);
        stalled.clear();
        stalled.extend((0..self.conns.len()).filter(|&j| self.conn_stalling(j, now)));
        for j in stalled.drain(..) {
            self.reclaim(j);
            acts.push(Action::Cancel { conn: j });
            // A source that keeps stalling must be suspended, not merely
            // retried: otherwise work-conserving assignment hands it the same
            // bytes repeatedly without making forward progress.
            let src = self.conns[j].source;
            self.sources[src].consecutive_stalls += 1;
            let k = self.sources[src].consecutive_stalls;
            if k >= 2 {
                let mut backoff = (self.stall_timeout * (1u64 << (k - 2).min(5)) as f64).min(30.0);
                // Never suspend the LAST usable source for longer than a caller's
                // watchdog will wait. Exponential backoff is right when there is
                // somewhere else to send the work; when this is the only source it
                // is a self-inflicted outage, and a transport that fails on silence
                // cannot tell it apart from the source being gone.
                //
                // Callers should also consult `all_sources_suspended_until` so a
                // planned pause is not charged against a no-progress deadline. This
                // clamp is the second line of defence: it keeps the invariant local
                // to the scheduler, so a caller that does not know about deliberate
                // suspension still cannot be starved by it.
                if self.sources.len() == 1 {
                    backoff = backoff.min(self.stall_timeout.max(1.0));
                }
                self.sources[src].suspended_until = now + backoff;
            }
        }

        // ---- liveness path 2: an idle connection holding a queue MUST start it
        //
        // Mandatory: a connection whose active range was entirely stolen goes
        // idle WITHOUT completing, so the completion path in on_bytes never fires
        // and the queued bytes would be owned by an idle connection that never
        // requests them.
        for j in 0..self.conns.len() {
            if !self.conns[j].busy()
                && self.conns[j].queued.is_some()
                && now >= self.conns[j].setup_end
            {
                let r = self.conns[j].queued.take().unwrap();
                self.start(j, r, now);
                acts.push(Action::Request { conn: j, range: r });
            }
        }

        // ---- divergence-triggered repair ---------------------------------
        let theta = self.theta(now);
        let mut divergent = false;
        let max_repairs = if self.steal.divergence {
            MAX_REPAIRS_PER_TICK
        } else {
            0
        };
        for _ in 0..max_repairs {
            let Some((vi, ti)) = self.pick_victim_taker(now) else {
                break;
            };
            let (v_eta, t_eta) = (self.conns[vi].eta(), self.conns[ti].eta());
            // Explicit ordering test: an unknown ETA yields NaN, and a NaN
            // divergence must NOT trigger a repair (a repair costs a full delta,
            // so acting on an unmeasured quantity is strictly a loss).
            if !matches!(
                (v_eta - t_eta).partial_cmp(&theta),
                Some(core::cmp::Ordering::Greater)
            ) {
                break;
            }
            divergent = true;
            // Between two busy connections the divergence must PERSIST; see
            // `REPAIR_PERSIST`. A collapsing victim and an idle taker are exempt.
            let collapsing = self.conns[vi].detector.health().is_suspect_or_worse();
            if self.conns[ti].busy() && !collapsing {
                // Persistence in units of the setup cost as well as of samples:
                // a divergence that is really two flows at different points of
                // slow start lasts a number of round trips, and a fixed window
                // is one length on a LAN and another on a transatlantic path.
                let delta = self
                    .sources
                    .iter()
                    .map(|s| s.delta_est)
                    .fold(0.0f64, f64::max);
                let persist = REPAIR_PERSIST.max(REPAIR_PERSIST_DELTAS * delta);
                match self.repair_candidate {
                    Some((v, since)) if v == vi => {
                        if now - since < persist {
                            break;
                        }
                    }
                    _ => {
                        self.repair_candidate = Some((vi, now));
                        break;
                    }
                }
            }
            // sched6, late binding: the victim's queued steal is a reservation it has
            // not requested. It moves to the taker's free slot, at no cost, when the
            // taker would finish it sooner: by more than the deadband, or under
            // (R_alpha) no later than (1 - alpha) of the victim's projected finish,
            // so that the taker does not end above the next phase threshold.
            if self.topup {
                if let (Some(q), None) = (self.conns[vi].queued, self.conns[ti].queued) {
                    let rt = self.conns[ti].rate_est;
                    let delta = self.sources[self.conns[ti].source].delta_est;
                    let limit = match self.steal.min_reduction {
                        Some(alpha) if v_eta.is_finite() => (1.0 - alpha) * v_eta,
                        _ => v_eta - theta,
                    };
                    if rt > 0.0 && t_eta + delta + q.len() as f64 / rt <= limit {
                        self.conns[ti].queued = Some(q);
                        self.conns[vi].queued = None;
                        self.stats.rebinds += 1;
                        if self.trace_repair {
                            eprintln!(
                                "rebind: t={now:.2} holder={vi} (eta {v_eta:.2}s) taker={ti} (eta {t_eta:.2}s) {:.1}MB",
                                q.len() as f64 / 1e6
                            );
                        }
                        continue;
                    }
                }
            }
            let Some(vr) = self.conns[vi].range else {
                break;
            };
            // A taker's single backlog slot is normally a hard stop. With late
            // binding on, a slot that holds the tail stolen from this same
            // victim (contiguous with what the victim still holds) may grow:
            // the range has not been requested, so moving its start costs no
            // request, and its size then follows the estimates up to the moment
            // the taker issues it rather than freezing when it was queued.
            let grow = match self.conns[ti].queued {
                None => None,
                Some(q) if self.topup && q.lo == vr.hi => Some(q),
                Some(_) => break,
            };
            let left = vr.hi.saturating_sub(self.conns[vi].pos) as f64;
            let rv = self.conns[vi].rate_est;
            let rt = self.conns[ti].rate_est;
            let delta = self.sources[self.conns[ti].source].delta_est;
            // sched6: the amount (not the trigger, and not the minimum-reduction
            // test) uses the lower of the victim's two rates, so a steal from a
            // connection whose rate is falling is not sized on the lagging average.
            let ra = {
                let last = self.conns[vi].rate_last;
                if self.victim_recent && rv > 0.0 {
                    match self.conns[vi].rate_recent() {
                        Some(recent) => rv.min(recent.max(1.0)),
                        None => rv,
                    }
                } else if self.victim_low && last > 0.0 && rv > 0.0 {
                    rv.min(last)
                } else {
                    rv
                }
            };
            // Equalise projected finishes, charging the taker one setup:
            //   (left - x)/ra == t_eta + delta + x/rt
            let x = if rv <= 0.0 {
                // Victim is stalled: hand over everything it has not received.
                left
            } else if rt <= 0.0 {
                0.0
            } else if self.steal.profit == ProfitTest::Pair {
                // The pairwise test prices the victim's whole backlog, so the
                // amount that equalises finishes does too; only the active range
                // can be given up here, hence the clamp.
                let owed = self.conns[vi].outstanding() as f64;
                ((owed / ra - t_eta - delta) * (ra * rt) / (ra + rt)).clamp(0.0, left)
            } else {
                // sched9: the victim is certain to deliver `left` only one gap
                // after `left / ra`; equalise against that.
                let owed = left + self.gap_allowance(vi, ra, now);
                // sched17: the lead is the setup of the request that will carry
                // the tail, and the taker's bytes are certain one of its gaps
                // after `x / rt`, as in the idle share (sched10).
                let lead = if self.fixes17 {
                    let own = if self.victim_sure {
                        self.conns[ti].longest_gap(now)
                    } else {
                        0.0
                    };
                    self.lead_setup(ti) + own
                } else {
                    delta
                };
                ((owed / ra - t_eta - lead) * (ra * rt) / (ra + rt)).clamp(0.0, left)
            };
            // sched6 under (R_alpha): a top-up is exempt from the minimum reduction
            // (it issues no request), so it is capped instead: it may not raise the
            // taker's projected finish above (1 - alpha) of the victim's. No party
            // of a top-up then ends above the next phase threshold, and the count
            // of Proposition 1(e) holds for requests.
            let x = match (self.steal.min_reduction, grow) {
                (Some(alpha), Some(_)) if rt > 0.0 && v_eta.is_finite() => {
                    x.min((((1.0 - alpha) * v_eta - t_eta) * rt).max(0.0))
                }
                // sched7: sized on a rate below the average, a steal that issues
                // a request could leave its taker above the victim's new finish.
                // The same cap, with the taker's setup charged, keeps it at or
                // below (1 - alpha) of the victim's finish before the steal.
                (Some(alpha), None) if self.victim_recent && rt > 0.0 && v_eta.is_finite() => {
                    x.min((((1.0 - alpha) * v_eta - t_eta - delta) * rt).max(0.0))
                }
                _ => x,
            };
            if x <= self.quantum_for(vi) as f64 {
                break;
            }
            // (R_alpha), Proposition 1(e): the repair must lower the victim's
            // projected finish by at least max(2 delta, alpha * its ETA). A
            // stalled or unmeasured victim (rate 0, ETA infinite) is exempt:
            // nothing it projects can be compared, and rescuing it is the
            // repair's purpose.
            if let (Some(alpha), None) = (self.steal.min_reduction, grow) {
                if rv > 0.0 && v_eta.is_finite() {
                    let reduction = x / rv;
                    let floor = (2.0 * delta).max(alpha * v_eta);
                    if !matches!(
                        reduction.partial_cmp(&floor),
                        Some(core::cmp::Ordering::Greater | core::cmp::Ordering::Equal)
                    ) {
                        self.stats.min_reduction_refusals += 1;
                        break;
                    }
                }
            }
            if self.trace_repair {
                eprintln!(
                    "repair: t={now:.2} victim={vi} (eta {v_eta:.2}s rate {:.1}MB/s left {:.1}MB {:?} rising={}) \
                     taker={ti} (eta {t_eta:.2}s rate {:.1}MB/s busy={}) theta={theta:.2} x={:.1}MB",
                    rv / 1e6,
                    left / 1e6,
                    self.conns[vi].detector.health(),
                    self.conns[vi].detector.rising(),
                    rt / 1e6,
                    self.conns[ti].busy(),
                    x / 1e6
                );
            }

            // ---- does this repair actually pay for itself? -------------------
            //
            // The equalisation above solves `(left - x)/rv == t_eta + delta + x/rt`,
            // which treats `rt` as capacity that `x` bytes can be moved ONTO. That
            // is true when the connections have independent bottlenecks — separate
            // mirrors, separate paths. It is false in the case that dominates real
            // use: several connections to one origin, sharing one bottleneck. There
            // the taker's rate is not spare capacity, it is a share of the same
            // capacity the victim is using, so moving bytes across does not make
            // them arrive faster. It only re-labels which connection carries them,
            // and charges a setup for the privilege.
            //
            // Worse, the per-connection rate divergence that triggers the repair is
            // largely a property of the PATH, not of the assignment: flows sharing
            // a bottleneck settle at persistently unequal shares (roughly 1/RTT,
            // with cwnd history making the asymmetry outlive any round trip). A
            // repair cannot move that. So the divergence survives the repair, and
            // re-triggers it.
            //
            // The test: compare the makespan now against the makespan after, where
            // "after" charges the setup and credits only the improvement in the
            // WORST finishing time — because the makespan is a max, not a sum, and
            // improving anything other than the laggard buys nothing.
            let margin = self.steal_margin(now, delta);
            let pays = match self.steal.profit {
                ProfitTest::Global => {
                    let makespan_now =
                        self.conns
                            .iter()
                            .map(|c| c.eta())
                            .fold(0.0f64, |a, b| if b > a { b } else { a });
                    // The victim keeps `left - x` at its own rate; the taker takes on
                    // `x` after paying `delta`, on top of what it already owes.
                    let v_after = if rv > 0.0 {
                        (left - x) / rv
                    } else {
                        f64::INFINITY
                    };
                    let t_after = if rt > 0.0 {
                        t_eta + delta + x / rt
                    } else {
                        f64::INFINITY
                    };
                    // Every other connection is unaffected by this particular exchange.
                    let others = self
                        .conns
                        .iter()
                        .enumerate()
                        .filter(|(j, _)| *j != vi && *j != ti)
                        .map(|(_, c)| c.eta())
                        .fold(0.0f64, |a, b| if b > a { b } else { a });
                    let makespan_after = v_after.max(t_after).max(others);
                    // Explicit ordering, matching the theta test above: an unmeasured
                    // rate makes this difference NaN, and a NaN must REFUSE the repair
                    // rather than fall through either way. Acting on an unmeasured
                    // quantity is strictly a loss, because the setup cost is certain
                    // and the gain is not.
                    matches!(
                        (makespan_now - makespan_after).partial_cmp(&margin),
                        Some(core::cmp::Ordering::Greater)
                    )
                }
                ProfitTest::Pair => {
                    let owed = self.conns[vi].outstanding() as f64;
                    let v_new = if rv > 0.0 {
                        (owed - x) / rv
                    } else {
                        f64::INFINITY
                    };
                    let t_new = if rt > 0.0 {
                        t_eta + delta + x / rt
                    } else {
                        f64::INFINITY
                    };
                    pair_pays(v_eta, v_new, t_new, margin)
                }
            };
            if !pays {
                break;
            }
            if self.gate_withholds(vi, ti, now) {
                self.stats.gated_repair_ticks += 1;
                break;
            }

            let x = x as u64;
            let new_hi = vr.hi - x;
            let stolen = Range::new(new_hi, vr.hi);
            // Client-side shrink: the victim's target end moves and the server is
            // never told. Free on the WIRE — no cancellation, no round trip — but
            // only if the local fetch loop is told, which is what `Shrink` does.
            // Without it the victim streams the stolen span anyway; see the
            // `Action::Shrink` docs for what that costs.
            self.conns[vi].range = Some(Range::new(vr.lo, new_hi));
            self.conns[vi].cut = true;
            match grow {
                Some(q) => {
                    // sched6 top-up: the queued range grows downwards; no request.
                    self.conns[ti].queued = Some(Range::new(new_hi, q.hi));
                    self.stats.topups += 1;
                }
                None => {
                    self.conns[ti].queued = Some(stolen);
                    self.conns[vi].steal_ties += 1;
                    self.conns[ti].steal_ties += 1;
                    self.stats.repairs += 1;
                }
            }
            acts.push(Action::Shrink {
                conn: vi,
                hi: new_hi,
            });
            self.stats.shrinks += 1;
            // The next repair earns its own persistence: a shrink changes every
            // ETA that justified this one, and a cascade of repairs each riding
            // on the previous one's disturbance is the storm this damps.
            self.repair_candidate = None;
        }
        if !divergent {
            self.repair_candidate = None;
        }
        // sched17: a tail reserved in this tick for a connection that is idle
        // is requested in this tick. Left for the next tick (liveness path 2
        // above), the idle step below sees a connection with nothing in flight
        // and may give it a probe, and the reserved tail then waits for the
        // probe and pays a second setup.
        if self.fixes17 {
            for j in 0..self.conns.len() {
                if !self.conns[j].busy()
                    && self.conns[j].queued.is_some()
                    && now >= self.conns[j].setup_end
                {
                    let r = self.conns[j].queued.take().unwrap();
                    self.start(j, r, now);
                    acts.push(Action::Request { conn: j, range: r });
                }
            }
        }

        // ---- work-conserving assignment (Lemma 2) -------------------------
        //
        // A connection is DORMANT once the budget is spent: it is skipped here, so
        // it is never given work and never opens a socket. This is the whole
        // mechanism behind the in-band concurrency ramp — raising the limit makes
        // the next tick admit a connection through this ordinary path, and
        // lowering it lets an already-busy connection finish its range and then go
        // quiet, with no cancellation and no wasted bytes.
        //
        // The budget is spent by COUNT (`admitted`), not by index. All connections
        // are dispatched at once — a fixed `-x N`, or the opening burst before any
        // refusal has taught the transfer anything — so which ones an origin
        // happens to grant is not correlated with index at all. Gating eligibility
        // on `j < active_limit` let a refusal-driven cap retire a connection the
        // origin was actively serving just because its index was too high, while
        // leaving a lower-index connection that was cooling down from its OWN
        // refusal as the only thing still allowed to pick up new work — collapsing
        // realised concurrency below what the origin would serve, which is the one
        // thing this cap exists to prevent. See `admitted` for what counts.
        //
        // Candidates are visited proven connections first, unproven ones after —
        // "proven" meaning `rate_est > 0.0`, which only a connection that has
        // actually delivered bytes on this source carries; a reclaim resets it to
        // zero. Plain index order reopens the exact bug above from the other
        // side: the moment one of two settled, working connections finishes a
        // chunk and goes idle for the one tick before this loop re-admits it, it
        // is indistinguishable BY INDEX from a connection that has never
        // delivered a byte and is only here because its OWN refusal cooldown
        // happens to have expired on the same tick. Whichever has the lower
        // index wins the freed slot — sometimes the untested one — and an origin
        // that only ever grants the same two connections now refuses the
        // newcomer, while the settled connection that actually earned the slot
        // sits idle for another tick waiting its turn. Repeated over a transfer's
        // life this is exactly the churn the ceiling exists to stop, just paid
        // in requests instead of in stranded concurrency.
        let mut order = std::mem::take(&mut self.scratch_order);
        order.clear();
        // One predicate and its exact complement, rather than `> 0.0` and
        // `<= 0.0`: the two passes must partition the connections, and BOTH of
        // those comparisons are false for a NaN rate. A connection that fell into
        // neither would be dropped from the visit order entirely — never assigned
        // work, and never reclaimed into service either, since reclaim only fires
        // on connections that HOLD a range. Silent permanent idleness is not a
        // failure mode worth leaving to the float rules.
        let proven = |c: &Conn| c.rate_est > 0.0;
        order.extend((0..self.conns.len()).filter(|&j| proven(&self.conns[j])));
        order.extend((0..self.conns.len()).filter(|&j| !proven(&self.conns[j])));
        // Connections that will want work on a LATER tick: idle, holding nothing,
        // and held back by their own cooldown or a suspended source rather than by
        // anything this pass can resolve. These are who the reserve below is for.
        // Counted once: assigning work in the loop only turns reachable
        // connections busy, and those were never in this set.
        let waiting = (0..self.conns.len())
            .filter(|&k| {
                let c = &self.conns[k];
                !c.busy()
                    && c.queued.is_none()
                    && (now < c.setup_end || !self.sources[c.source].usable_at(now))
            })
            .count();
        let mut admitted = self.admitted();
        for &j in &order {
            if admitted >= self.active_limit {
                break;
            }
            if self.conns[j].busy() || now < self.conns[j].setup_end {
                continue;
            }
            let src = self.conns[j].source;
            if !self.sources[src].usable_at(now) {
                continue;
            }
            if self.early != 0 {
                let sib = (0..self.conns.len())
                    .find(|&k| k != j && self.conns[k].source == src && self.conns[k].busy());
                if let Some(sib) = sib {
                    // sched13: a further stream of a source that is receiving.
                    // Only the early issue gives it work: by itself it would
                    // add a request and no capacity.
                    // sched18: no further early issue once the limit of the
                    // switch is reached; the stream then waits for the free time.
                    // sched19: nor once the limit on the steals is reached.
                    if self.conns[j].queued.is_none()
                        && self.stats.early_issues < self.early_cap
                        && self.stats.idle_steals < self.steal_cap
                    {
                        match self.early_issue_plan(j, sib, now, dt) {
                            Early::Take(plan, hidden)
                                if !self.gate_withholds(plan.victim, j, now) =>
                            {
                                self.inherit_estimate(j, sib);
                                self.apply_idle_steal(j, plan, now, &mut acts);
                                self.stats.early_issues += 1;
                                self.stats.early_hidden += hidden;
                                admitted += 1;
                            }
                            Early::Wait => self.stats.early_waits += 1,
                            _ => {}
                        }
                    }
                    continue;
                }
            }
            let want = self.share_for(waiting, admitted);
            if let Some(r) = self.unassigned.take_front(want) {
                self.start(j, r, now);
                acts.push(Action::Request { conn: j, range: r });
                admitted += 1;
                continue;
            }
            // Nothing unassigned: steal from the worst laggard.
            //
            // This is the steal-half heuristic, and it fires on a DIFFERENT
            // trigger from the divergence repair above: not "the finishes have
            // diverged" but "a connection has gone idle and there is nothing left
            // to give it". Splitting the laggard's remainder down the middle is the
            // right move when the idle connection has capacity the laggard cannot
            // use. It is churn when they share one bottleneck — the same span is
            // re-requested, a setup is paid, and the aggregate rate is unchanged
            // because it was never the assignment that limited it.
            //
            // So the same profitability test applies. An idle connection is not a
            // reason to move work; it is a reason to ASK whether moving work helps.
            let steal = match self.steal.idle {
                StealPolicy::Bytes => self.bytes_idle_steal(j, now),
                StealPolicy::Eta => self.eta_idle_steal(j, now),
                StealPolicy::Off => None,
            };
            self.stats.idle_ticks += 1;
            let (steal, probing) = match steal {
                None if self.probe && self.steal.idle != StealPolicy::Off => {
                    (self.probe_steal(j, now), true)
                }
                other => (other, false),
            };
            // sched12: where the probe's own bound leaves nothing, the blind probe.
            let (steal, blind) = match steal {
                None if self.blind && self.steal.idle != StealPolicy::Off => {
                    (self.blind_probe_steal(j, now), true)
                }
                other => (other, false),
            };
            if blind && steal.is_some() {
                let src = self.conns[j].source;
                let delta = self.sources[src].delta_est;
                let mut wait = PROBE_AFTER;
                for c in self.conns.iter().filter(|c| c.source == src) {
                    wait = wait.max(c.probe_wait);
                }
                let alive = self.conns[j].restart == 2 || self.conns[j].woke;
                let wait = if alive {
                    wait
                } else {
                    (wait * 2.0).min(PROBE_WAIT_MAX)
                };
                for c in self.conns.iter_mut().filter(|c| c.source == src) {
                    c.probe_wait = wait;
                }
                let c = &mut self.conns[j];
                c.probe_at = now;
                c.probe_until = now + delta + PROBE_HOLD;
                c.woke = false;
                // A second probe of a path that is delivering adds to the sample
                // the first one opened; any other starts the estimate anew.
                if c.restart != 2 {
                    c.restart = 1;
                    c.recent_n = 0;
                    c.recent_at = 0;
                    c.record_n = 0;
                    c.record_at = 0;
                    c.gap_ring = [0.0; RECENT_SAMPLES];
                    c.gap_cur = 0.0;
                    c.rate_acc_bytes = 0;
                    c.rate_acc_dt = 0.0;
                }
                self.stats.probes += 1;
                self.stats.blind_probes += 1;
            } else if steal.is_some() {
                if self.blind {
                    // An ordinary steal: the path is in use, its next probe waits
                    // the shortest time again.
                    let src = self.conns[j].source;
                    for c in self.conns.iter_mut().filter(|c| c.source == src) {
                        c.probe_wait = PROBE_AFTER;
                    }
                }
                let c = &mut self.conns[j];
                if probing {
                    self.stats.probes += 1;
                    c.probe_wait = (c.probe_wait * 2.0).min(PROBE_WAIT_MAX);
                } else {
                    c.probe_wait = PROBE_AFTER;
                }
            }
            match steal {
                // sched19: the limit on the steals of a transfer is reached.
                Some(_) if self.stats.idle_steals >= self.steal_cap => {
                    self.count_idle_tick(j, now, dt)
                }
                Some(plan) if self.gate_withholds(plan.victim, j, now) => {
                    self.stats.idle_ticks_gated += 1;
                    self.stats.idle_seconds_gated += dt;
                }
                Some(plan) => {
                    if self.trace_early {
                        self.trace_size("idle:", self.taker_rate(j, now), &plan, now, 0.0, 0.0, j);
                    }
                    self.apply_idle_steal(j, plan, now, &mut acts);
                    admitted += 1;
                }
                None => self.count_idle_tick(j, now, dt),
            }
            // NOTE: no hedging. Redundant requests waste bandwidth on non-erasure channels.
        }

        self.stats.bytes_held = self.held;
        // Hand the scratch buffers back so their capacity survives to the next tick.
        // Without this the `mem::take` above would leave an empty Vec in the field and
        // the next tick would allocate again — the reuse would be nominal only.
        self.scratch_idx = stalled;
        self.scratch_order = order;
        acts
    }

    fn start(&mut self, j: usize, r: Range, now: f64) {
        let delta = self.sources[self.conns[j].source].delta_est;
        let src = self.conns[j].source;
        self.pooled[src] = self.pooled[src].saturating_sub(1);
        let c = &mut self.conns[j];
        c.cut = false;
        c.range = Some(r);
        c.pos = r.lo;
        c.started_at = now;
        c.setup_end = now + delta;
        c.last_progress = now + delta;
        c.quiet_credited = 0.0;
        c.stalled = false;
        c.steal_ties = 0;
        self.stats.requests += 1;
    }

    fn initial_split(&mut self, now: f64, acts: &mut Vec<Action>) {
        // Maximal ranges, proportional to rate estimate where known, else equal.
        //
        // Only the ACTIVE prefix takes part. With the ramp enabled the transfer
        // opens one connection, and the rest are admitted by `set_active_limit` as
        // the in-band search finds them worth their setup cost. Splitting the
        // object across connections that will not run would strand those bytes in
        // a quota nobody fetches.
        let n = self.conns.len().min(self.active_limit);
        if n == 0 || self.size == 0 {
            return;
        }
        // sched13: with early issue the first connection of each source takes the
        // start, and the others are the further streams, which hold nothing.
        let firsts: Vec<usize> = if self.early != 0 {
            (0..n)
                .filter(|&j| j == 0 || self.conns[j - 1].source != self.conns[j].source)
                .collect()
        } else {
            (0..n).collect()
        };
        let n = firsts.len();
        let weights: Vec<f64> = firsts
            .iter()
            .map(|&j| &self.conns[j])
            .map(|c| {
                let src = &self.sources[c.source];
                let g = if src.gamma_est > 0.0 {
                    src.gamma_est
                } else {
                    1.0
                };
                // The publisher's ranking enters HERE and only here. This is the
                // one moment in the transfer at which nothing has been measured,
                // so a stated preference is the best information available; from
                // the next tick onward `gamma_est` and the per-connection rate
                // estimates are real samples and the prior is not consulted
                // again. See `Source::priority`.
                g * src.priority_weight()
            })
            .collect();
        let total: f64 = weights.iter().sum();

        // Split what is ACTUALLY unassigned, not `[0, size)`.
        //
        // An earlier version partitioned the whole object arithmetically, which
        // silently ignored `mark_done`. That broke both features that depend on
        // it: `--range` fetched from offset 0 instead of the requested interval,
        // and `--continue` re-fetched bytes already on disk. The unassigned set is
        // the single source of truth for what remains, so the split must be taken
        // from it.
        let remaining: Vec<Range> = self.unassigned.ranges().to_vec();
        let avail: u64 = remaining.iter().map(|r| r.hi - r.lo).sum();
        if avail == 0 {
            return;
        }
        // Per-connection byte quotas, proportional to rate estimate.
        //
        // Divided over the FULL connection budget, not just the active prefix, and
        // this matters specifically when the ramp is running. With one connection
        // active, dividing by the active count alone hands that connection the
        // entire object — so a connection admitted later finds the unassigned set
        // empty and its only route to work is to STEAL, which pays a repair to
        // undo a split that should never have been made. Measured cost of getting
        // this wrong: every ramped transfer of a 3.15 MB object took ~21 s against
        // 6.3 s for fixed concurrency, and several were reported as failures
        // despite delivering byte-exact files.
        //
        // Quotas over the full budget leave the remainder UNASSIGNED, which is
        // exactly where a newly admitted connection takes work from through
        // ordinary work-conserving assignment — no repair, no steal, no duplicate
        // request. If the ramp never grows, nothing is lost: the active connection
        // finishes its quota and work-conserving assignment gives it the next
        // piece, which connection reuse now makes nearly free.
        let budget = if self.early != 0 { n } else { self.ceiling() };
        let mut quota: Vec<u64> = weights
            .iter()
            .map(|w| ((w / total) * (avail as f64 / budget as f64) * n as f64) as u64)
            .collect();
        // Rounding must not strand bytes — but only when every connection is
        // active. While ramping, the unclaimed remainder is deliberate.
        if n >= budget {
            let assigned: u64 = quota.iter().sum();
            if let Some(last) = quota.last_mut() {
                *last += avail.saturating_sub(assigned);
            }
        }

        // Walk the unassigned ranges, carving each connection's quota out of them
        // in order. A connection may receive a range that is not contiguous with
        // its neighbours' — that is fine, since ranges are independent requests.
        let mut it = remaining.into_iter();
        let mut cur = it.next();
        for (k, want_total) in quota.iter().enumerate() {
            let j = firsts[k];
            let mut want = *want_total;
            while want > 0 {
                let Some(seg) = cur else { break };
                let take = want.min(seg.hi - seg.lo);
                let r = Range::new(seg.lo, seg.lo + take);
                // A connection holds one active range plus a one-slot pipeline.
                // Anything beyond that stays UNASSIGNED rather than being stashed:
                // work-conserving assignment will hand it out as connections free
                // up, and leaving it in the set is what keeps the coverage
                // invariant checkable.
                if self.conns[j].range.is_none() {
                    self.unassigned.remove(r.lo, r.hi);
                    self.start(j, r, now);
                    acts.push(Action::Request { conn: j, range: r });
                } else if self.conns[j].queued.is_none() {
                    self.unassigned.remove(r.lo, r.hi);
                    self.conns[j].queued = Some(r);
                } else {
                    break;
                }
                want -= take;
                cur = if seg.hi - seg.lo > take {
                    Some(Range::new(seg.lo + take, seg.hi))
                } else {
                    it.next()
                };
            }
        }
    }

    /// The current repair deadband, in seconds. Exposed for measurement.
    pub fn theta_now(&self, now: f64) -> f64 {
        self.theta(now)
    }

    /// The granularity band `scale * sqrt(delta * T_rem / n)`, before any floor.
    fn theta_band(&self, now: f64) -> f64 {
        // One fold, no allocation. This is called from the tick loop — 50 times a
        // second at the default 20 ms tick, for the whole transfer — and it collected
        // a `Vec<&Conn>` on every call only to take its length and sum one field.
        // Nothing here needs the intermediate collection.
        let (live_count, agg) = self
            .conns
            .iter()
            .filter(|c| self.sources[c.source].usable_at(now))
            .fold((0usize, 0.0f64), |(k, sum), c| {
                (k + 1, sum + c.rate_est.max(0.0))
            });
        let n = live_count.max(1) as f64;
        let agg = if agg > 0.0 { agg } else { 1.0 };
        let remaining = self.size.saturating_sub(self.held) as f64;
        let t_rem = remaining / agg;
        let delta = self
            .sources
            .iter()
            .map(|s| s.delta_est)
            .fold(0.0f64, f64::max);
        self.theta_scale * (delta * t_rem.max(0.0) / n).sqrt()
    }

    fn theta(&self, now: f64) -> f64 {
        let band = self.theta_band(now);
        let delta = self.worst_delta();

        // ---- floor the deadband at what a repair actually costs --------------
        //
        // `sqrt(delta * T_rem / n)` is the right SHAPE — it is the granularity
        // trade-off — but it is unbounded below, and it approaches zero from two
        // directions that both make repair a worse idea, not a better one:
        // `T_rem` shrinks as the transfer finishes, and `n` grows with
        // concurrency. So the deadband is narrowest exactly when a repair has the
        // least remaining time to earn its cost back and the most competitors to
        // pay it against.
        //
        // Measured on the shared-bottleneck harness (examples/storm.rs, 12 seeds):
        // theta reached 0.061-0.081 s against a delta of 0.12 s. Every repair
        // triggered in that regime spends one full setup to recover a divergence
        // smaller than the setup — a guaranteed loss, taken deliberately, dozens
        // of times per transfer.
        //
        // A repair cannot be worth making unless the divergence it corrects
        // exceeds what correcting it costs, so `delta` is the floor. This is not a
        // tuning constant: it is the break-even point, and it is measured per
        // source rather than guessed, so a high-RTT path widens it automatically.
        band.max(delta)
    }

    fn pick_victim_taker(&self, now: f64) -> Option<(usize, usize)> {
        // Victim ranking is (health, ETA), health first. A connection the
        // detector has graded Suspect is a victim even when its *projected* ETA
        // still looks acceptable -- which is the whole point of detecting a
        // collapse early, since the ETA is computed from a rate estimate that
        // the collapse has not yet dragged down.
        let mut victim: Option<(usize, crate::detect::Health, f64)> = None;
        let mut taker: Option<(usize, f64)> = None;
        // A dormant connection — idle, and not already counted in `admitted` —
        // may only become a taker if the budget has room for it: as taker,
        // admitting one would open a socket the concurrency ramp, or a refusal
        // that has capped the transfer, has not justified — quietly defeating the
        // limit through the repair path. An already-busy connection spends no new
        // budget by taking on queued work, so it is never gated on room. Index
        // plays no part: the budget is a count (`admitted`), not a privilege
        // attached to low indices — see `admitted` for why that distinction is
        // the fix, not decoration.
        let room = self.admitted() < self.active_limit;
        for j in 0..self.conns.len() {
            let c = &self.conns[j];
            if now < c.setup_end || !self.sources[c.source].usable_at(now) {
                continue;
            }
            let e = c.eta();
            let h = if self.health_ranking {
                c.detector.health()
            } else {
                crate::detect::Health::Healthy
            };
            // Neither role may be filled by a connection that has not been
            // MEASURED yet, and a rate is not a measurement until it has been
            // sampled a few times.
            //
            // Traced on a uniform 4-connection transfer with a 100 ms round trip:
            // 1109 repair decisions were evaluated, almost all in the first
            // 0.6 s, and the ones that executed had a victim reporting 0.2 MB/s
            // with a projected 1092 s to finish, against a taker whose first
            // sample happened to be larger. Both numbers were slow-start
            // artefacts a second away from 70 MB/s, the "gain" was hundreds of
            // seconds that did not exist, and the repair moved half of a range
            // that would have arrived on its own — costing a fresh request on
            // each side. The imbalance that left behind is what the endgame
            // repairs were then correcting. Four requests would have done;
            // there were 13 to 19, and the transfer ran 22% behind `aria2c`.
            //
            // A guard on the VICTIM alone was tried first and made things worse
            // (repairs 2-10 became 9-15), because the taker was just as unmeasured
            // and the choice merely shifted. Both sides have to be warm. The one
            // exception is a victim the detector has graded as collapsing: that
            // grade is itself a measurement, and pre-empting a collapse before the
            // stall timeout is what the detector is for.
            let warm = c.detector.samples() >= REPAIR_WARM_SAMPLES;
            // A rate that is still climbing is not a measurement of how slow the
            // connection is, it is a measurement of how far into slow start it
            // has got — see `CollapseDetector::rising`. Warm-up in samples cannot
            // catch this, because slow start lasts a number of ROUND TRIPS and
            // the sample window is fixed: on a 100 ms path the first repair fired
            // at t=1.4 s on a 3:1 ratio that was 1:1 by t=2.0 s, and moved 256 MB.
            let settled = warm && !c.detector.rising();
            // As victim a connection needs no room check: it already holds a
            // range, so it is not being newly admitted, wherever its index falls.
            // sched12: a blind probe is not a laggard while its hold lasts.
            let probing = self.blind && now < c.probe_until;
            if c.busy()
                && !probing
                && (settled || h.is_suspect_or_worse())
                && victim.map(|(_, vh, ve)| (h, e) > (vh, ve)).unwrap_or(true)
            {
                victim = Some((j, h, e));
            }
            // A degraded connection must never be chosen as the TAKER: handing
            // work to a collapsing connection is the failure mode this whole
            // mechanism exists to prevent. A busy taker must be warm for the same
            // reason as the victim; a dormant one has no rate at all and the
            // profitability test below refuses it on its own.
            if !h.is_suspect_or_worse()
                && ((c.busy() && warm) || (!c.busy() && room))
                && taker.map(|(_, te)| e < te).unwrap_or(true)
            {
                taker = Some((j, e));
            }
        }
        let (vi, _, _) = victim?;
        let (ti, _) = taker?;
        if vi == ti {
            return None;
        }
        Some((vi, ti))
    }

    /// The profitability margin: one setup, or with `deadband_alpha > 0` the
    /// relative deadband `max(sqrt term, alpha * projected makespan, 2 setups)`.
    fn steal_margin(&self, now: f64, delta: f64) -> f64 {
        let alpha = self.steal.deadband_alpha;
        if alpha > 0.0 {
            self.theta_band(now)
                .max(alpha * self.projected_makespan())
                .max(2.0 * delta)
        } else {
            delta
        }
    }

    /// The latest finite projected finish over every connection still owing bytes.
    /// The smallest span a steal may move on this transfer.
    fn quantum(&self) -> u64 {
        self.steal.quantum.bytes(self.size, self.conns.len())
    }

    /// The smallest span worth stealing from `victim`. Under the rate quantum
    /// (sched6) this is what the victim delivers in two setup times; otherwise
    /// the configured byte quantum.
    fn quantum_for(&self, victim: usize) -> u64 {
        match self.steal.quantum {
            StealQuantum::Rate => {
                let rate = self.conns[victim].rate_est.max(0.0);
                let q = 2.0 * self.worst_delta() * rate;
                if q.is_finite() {
                    (q as u64).clamp(ADAPTIVE_QUANTUM_MIN, STEAL_QUANTUM)
                } else {
                    STEAL_QUANTUM
                }
            }
            _ => self.quantum(),
        }
    }

    /// Projected seconds to finish the whole object at the aggregate measured rate
    /// of the usable connections; `None` while no rate is measured.
    fn projected_remaining(&self, now: f64) -> Option<f64> {
        let aggregate: f64 = self
            .conns
            .iter()
            .filter(|c| self.sources[c.source].usable_at(now))
            // sched16: an idle connection delivers nothing. Its estimate is the
            // rate it had when it last held bytes, and where it shares a mirror
            // with a busy connection, counting it halves the projection: the
            // probe of a source that is back is then refused with twice the
            // time left that the rule asks for.
            .filter(|c| !self.fixes16 || c.busy())
            .map(|c| c.rate_est.max(0.0))
            .sum();
        (aggregate > 0.0).then(|| self.size.saturating_sub(self.held) as f64 / aggregate)
    }

    /// Whether [`StealGate`] withholds a steal that is otherwise profitable.
    fn gate_withholds(&self, victim: usize, taker: usize, now: f64) -> bool {
        match self.steal.gate {
            StealGate::Off => false,
            StealGate::Rem(c) => self
                .projected_remaining(now)
                .is_some_and(|rem| rem <= c * self.worst_delta()),
            StealGate::Floor => {
                let (v, t) = (&self.conns[victim], &self.conns[taker]);
                let setup = self.sources[t.source].delta_est;
                let spent = |c: &Conn| c.outstanding() < GATE_FLOOR_BYTES && c.steal_ties >= 1;
                let floor = (4.0 * setup).max(GATE_FLOOR_SECONDS);
                let late = matches!(
                    v.eta().partial_cmp(&floor),
                    Some(core::cmp::Ordering::Greater)
                );
                !late || spent(v) || (t.busy() && spent(t))
            }
        }
    }

    fn projected_makespan(&self) -> f64 {
        self.conns
            .iter()
            .map(|c| c.eta())
            .filter(|e| e.is_finite())
            .fold(0.0f64, f64::max)
    }

    /// The shipped idle steal: the busy connection with the most bytes left
    /// gives up half of them, if the taker would finish that half sooner.
    /// sched6, late binding: an idle connection takes over the queued steal whose
    /// holder would finish it latest, when it would finish it sooner itself. The
    /// request the holder would have issued is issued by the idle connection.
    fn idle_rebind(&self, taker: usize) -> Option<IdleSteal> {
        let t = &self.conns[taker];
        let delta = self.sources[t.source].delta_est;
        let mut best: Option<(usize, f64, u64)> = None;
        for (j, c) in self.conns.iter().enumerate() {
            let Some(q) = c.queued else { continue };
            if j == taker || !c.busy() {
                continue;
            }
            let held = c.eta();
            let rt = if t.rate_est > 0.0 {
                t.rate_est
            } else {
                c.rate_est
            };
            let mine = if rt > 0.0 {
                delta + q.len() as f64 / rt
            } else {
                f64::INFINITY
            };
            if mine < held && best.is_none_or(|(_, h, _)| held > h) {
                best = Some((j, held, q.len()));
            }
        }
        best.map(|(victim, _, from_queue)| IdleSteal {
            victim,
            from_queue,
            from_tail: 0,
        })
    }

    fn bytes_idle_steal(&self, taker: usize, now: f64) -> Option<IdleSteal> {
        if self.topup {
            if let Some(plan) = self.idle_rebind(taker) {
                return Some(plan);
            }
        }
        if self.idle_equal {
            if let Some(plan) = self.equal_split(taker, now) {
                return Some(plan);
            }
        }
        let vi = self.worst_busy(taker)?;
        let first = self.half_split(taker, vi, now);
        if first.is_some() || !self.idle_latest {
            if first.is_none() && self.trace_repair {
                self.trace_idle_decline(taker, now);
            }
            return first;
        }
        // sched7: the connection with most bytes is not always the one that
        // finishes last. If it turns the taker away, the latest finisher gets
        // the same test with its own quantum, provided the taker is at least
        // `IDLE_LATEST_SPEEDUP` times as fast: a taker of about the victim's own
        // rate is typically its sibling on the same slow path, which adds a
        // request and no capacity.
        match self.latest_busy(taker) {
            Some(lj) if lj != vi => {
                let (rt, rv) = (self.conns[taker].rate_est, self.conns[lj].rate_est);
                if rv > 0.0 && rt < IDLE_LATEST_SPEEDUP * rv {
                    return None;
                }
                self.half_split(taker, lj, now)
            }
            _ => None,
        }
    }

    /// sched8: the idle steal of a fast taker from the latest finisher. Halving
    /// leaves a slow victim half of its remaining time whatever the taker's rate,
    /// so a transfer ends on a slow tail of two to four setup times. A taker at
    /// least `IDLE_LATEST_SPEEDUP` times as fast as the connection whose active
    /// range finishes last takes the share that makes both finish together,
    /// when that saves more than the steal margin (one setup time). The test
    /// uses the average rates; the amount uses the lower of the victim's average
    /// and recent rate, as a divergence steal does.
    ///
    /// sched10 (`idle_share`): the same share for every idle connection. A slow
    /// connection that a steal has emptied (during a loss stall, say) would
    /// otherwise sit idle for the rest of the transfer: halving never pays for
    /// it, and its capacity is lost. Its equalising share is small, in
    /// proportion to its rate, and ends with the transfer. The candidates are
    /// the busy connections in the order of the projected finish of everything
    /// they hold; the share is taken from a queued range first, which costs
    /// nothing on the wire. Between two connections of one source the taker
    /// must still be `IDLE_LATEST_SPEEDUP` times as fast: siblings behind one
    /// limit add a request and no capacity.
    fn equal_split(&self, taker: usize, now: f64) -> Option<IdleSteal> {
        if !self.idle_share {
            let lj = self.latest_busy(taker)?;
            return self.equal_share_from(taker, lj, now);
        }
        let mut candidates: Vec<(usize, f64)> = (0..self.conns.len())
            .filter(|&j| j != taker && self.conns[j].busy())
            .map(|j| (j, self.conns[j].eta()))
            .filter(|&(_, e)| e > 0.0)
            .collect();
        candidates.sort_by(|a, b| b.1.partial_cmp(&a.1).unwrap_or(std::cmp::Ordering::Equal));
        candidates
            .into_iter()
            .find_map(|(j, _)| self.equal_share_from(taker, j, now))
    }

    fn equal_share_from(&self, taker: usize, lj: usize, now: f64) -> Option<IdleSteal> {
        self.share_from(taker, lj, now, None, None)
    }

    /// sched25: the probability, the bound and the samples ahead of the gate for a share that the
    /// spare stream `taker` of the receiving connection 0 would take from `lj`.
    #[cfg(test)]
    fn gate_of(&self, taker: usize, lj: usize) -> (f64, f64, f64) {
        self.gate.set((1.0, 0.0, 0.0));
        let _ = self.share_from(taker, lj, 1.0, Some((0, 0.2)), None);
        self.gate.get()
    }

    /// sched23: the range that the rule reads on connection `k`: its newest two
    /// samples, or its newest sample alone under `new1x`.
    fn rule_range(&self, k: usize) -> Option<(f64, f64)> {
        if self.fixes20 == 17 {
            self.conns[k].rate_range_valid1()
        } else {
            self.conns[k].rate_range_valid2()
        }
    }

    /// sched20: the rate of the victim `lj` under range sizing, for a taker at
    /// `rt`; `None` with the switch off, with a forced rate, or until
    /// `RECENT_SAMPLES` samples of the victim have closed.
    fn ranged_rate(&self, lj: usize, rt: f64) -> Option<f64> {
        if self.fixes20 == 0 || self.force_victim.is_some() {
            return None;
        }
        // sched21: the end of the range of the newest two samples that has the
        // smaller largest excess for this taker, and the two reference means.
        if matches!(
            self.fixes20,
            12 | 13 | 14 | 15 | 16 | 17 | 18 | 19 | 32 | 42
        ) {
            let v = &self.conns[lj];
            let avg = match v.rate_recent() {
                Some(recent) if self.victim_recent => v.rate_est.min(recent.max(1.0)),
                _ => v.rate_est,
            };
            let (lo, hi) = match self.rule_range(lj) {
                Some(range) => range,
                None => {
                    // sched22: the newest sample holds too few arrivals for the
                    // range. It still bounds the rate from the side that is cheap
                    // for a taker at least as fast: the smaller of it and the
                    // capped average decides. A slower taker keeps the average.
                    return match v.newest_rate() {
                        Some(last)
                            if matches!(self.fixes20, 13 | 14 | 16 | 17 | 19) && rt >= last =>
                        {
                            Some(avg.min(last).max(1.0))
                        }
                        _ => None,
                    };
                }
            };
            let end = if rt >= lo || self.fixes20 == 16 {
                lo
            } else {
                hi
            };
            let r = match self.fixes20 {
                // sched24: the rate whose tail has the smallest largest excess
                // over the range, for a taker at `rt`.
                18 => minimax_rate(lo, hi, rt),
                32 if avg >= lo && avg <= hi => avg,
                42 => avg.clamp(lo, hi),
                _ => end,
            };
            return Some(r.max(1.0));
        }
        if self.fixes20 == 22 || self.fixes20 == 24 {
            return self.conns[lj]
                .rate_mean(self.range_width(), self.fixes20 == 24)
                .map(|r| r.max(1.0));
        }
        let (lo, hi) = self.conns[lj].rate_range(self.range_width())?;
        let r = if self.fixes20 == 9 {
            minimax_rate(lo, hi, rt)
        } else {
            lo
        };
        Some(r.max(1.0))
    }

    /// sched20: how many of the newest samples make the range.
    fn range_width(&self) -> usize {
        match self.fixes20 {
            9 | 24 => RECENT_SAMPLES,
            12 | 13 | 14 | 15 | 16 | 18 | 19 | 22 | 32 | 42 => 2,
            17 => 1,
            k => k as usize,
        }
    }

    /// The equalising share. `early`: the taker is a further stream of a source
    /// whose connection `sib` is receiving and will be free in `rem` seconds;
    /// its rate is that connection's, and its first byte comes after the later
    /// of one setup and `rem`.
    fn share_from(
        &self,
        taker: usize,
        lj: usize,
        now: f64,
        early: Option<(usize, f64)>,
        victim_rate: Option<f64>,
    ) -> Option<IdleSteal> {
        let share = self.idle_share;
        let (t, v) = (&self.conns[taker], &self.conns[lj]);
        let (rt, rv) = match early {
            Some((sib, _)) => (self.conns[sib].rate_est, v.rate_est),
            None => (self.taker_rate(taker, now), v.rate_est),
        };
        if !(rv > 0.0 && rt > 0.0) || t.queued.is_some() {
            return None;
        }
        let twice = rt >= IDLE_LATEST_SPEEDUP * rv;
        if !(twice || (share && t.source != v.source)) {
            return None;
        }
        let left = v.range?.hi.saturating_sub(v.pos);
        let queued = if share {
            v.queued.map(|q| q.len()).unwrap_or(0)
        } else {
            0
        };
        let held = (left + queued) as f64;
        let delta = self.sources[t.source].delta_est;
        // sched9: the victim is certain to deliver what it keeps only one gap
        // after `kept / rate`, so both the test and the amount count it as owing
        // that much more; the amount is what it actually holds at most.
        // sched10: the taker's own bytes are certain one of its gaps after
        // `x / rate`, so its gap counts as setup time.
        let gap = if self.victim_sure {
            v.longest_gap(now)
        } else {
            0.0
        };
        let own = if self.victim_sure && share {
            match early {
                Some((sib, _)) => self.conns[sib].longest_gap(now),
                None => t.longest_gap(now),
            }
        } else {
            0.0
        };
        // sched19: with a forced rate the share is that of eq. (6) alone.
        let (gap, own) = if self.force_victim.is_some() {
            (0.0, 0.0)
        } else {
            (gap, own)
        };
        // sched17: `lead` is `delta` with the switch off.
        let lead = self.lead_setup(taker);
        let setup = match early {
            Some((_, rem)) => rem.max(lead) + own,
            None => lead + own,
        };
        // The victim's estimate as the letter states it: the average, capped by
        // the mean of the last `RECENT_SAMPLES` samples.
        let capped = if self.victim_recent {
            match v.rate_recent() {
                Some(recent) => rv.min(recent.max(1.0)),
                None => rv,
            }
        } else {
            rv
        };
        // sched16: the test uses the estimate that sizes the share. Up to
        // sched15 the cap entered the amount alone, and the test asked whether
        // a steal pays at the average: after a fall of the victim's rate the
        // average is above the capped estimate for seconds, the projected
        // finish of the victim is too early by that factor, and an idle
        // connection declined every steal of a remainder that it then sized
        // correctly. On an origin that writes 64 KiB at a time the allowance
        // for the victim's longest gap hid this (a quarter second at 0.25
        // MB/s); with writes by time nothing was moved in every run of the
        // cell with the cut 0.2 s after the early decision (stage j).
        // sched19: a forced rate takes the place of the estimate in the test
        // and in the amount.
        let capped = self.force_victim.unwrap_or(capped);
        // sched20: a rate from the range of the victim's samples takes the
        // place of the capped average, in the test and in the amount.
        // sched22: the range of the taker's own newest two samples. Its lower
        // end says which end of the victim's range is the better one.
        let t_conn = match early {
            Some((sib, _)) => sib,
            None => self.taker_conn(taker, now),
        };
        let t_range =
            if matches!(self.fixes20, 13 | 15 | 16 | 17 | 19) && self.force_victim.is_none() {
                self.rule_range(t_conn).filter(|&(lo, _)| lo > 0.0)
            } else {
                None
            };
        let orient = t_range.map(|(lo, _)| lo).unwrap_or(rt);
        let ranged = self.ranged_rate(lj, orient);
        // sched25: the gate of `end2p`. If the rates are the corner (a_c, b_c)
        // with probability p and the averages otherwise, the corner's tail has
        // the smaller expected excess of the two tails exactly when p/(1 - p)
        // is at least b_c over the taker's average where it moves more, and
        // a_c over the victim's capped average where it moves less (Lemma 1 and
        // Proposition 3 of the letter on the sizing rate). p is the estimated
        // probability that both levels last until both connections end, at
        // most `GATE_SAMPLES` samples; a taker that is read by its average
        // counts as steady. Below the bound the move is tested and sized as
        // with the switch off.
        let mut gate = (1.0, 0.0, 0.0);
        let (ranged, t_range) = match (self.fixes20, ranged) {
            (19, Some(b_c)) => {
                let (a_lo, a_hi) = t_range.unwrap_or((rt, rt));
                let b_lo = self.rule_range(lj).map(|(lo, _)| lo).unwrap_or(b_c);
                let a_c = if a_lo >= b_lo { a_hi } else { a_lo };
                let b_avg = capped.max(1.0);
                let ahead = ((held + b_c * gap + a_c * setup) / (a_c + b_c) / RATE_WINDOW)
                    .min(GATE_SAMPLES);
                let lasts = self.conns[lj].persistence(ahead)
                    * if t_range.is_some() {
                        self.conns[t_conn].persistence(ahead)
                    } else {
                        1.0
                    };
                let x_c = equalising_steal(held + b_c * gap, b_c, a_c, setup).min(held);
                let x_a = equalising_steal(held + b_avg * gap, b_avg, rt, setup).min(held);
                let odds = if x_c >= x_a { b_c / rt } else { a_c / b_avg };
                gate = (lasts, odds / (1.0 + odds), ahead);
                if gate.0 >= gate.1 {
                    (ranged, t_range)
                } else {
                    (None, None)
                }
            }
            _ => (ranged, t_range),
        };
        self.gate.set(gate);
        let capped = ranged.unwrap_or(capped);
        let rv = if self.fixes16 || ranged.is_some() || self.force_victim.is_some() {
            capped
        } else {
            rv
        };
        // sched22: the largest tail (a_hi, b_lo) if the taker's lower end is at
        // least the victim's, the smallest (a_lo, b_hi) otherwise.
        let rt = match (t_range, ranged) {
            (Some((lo, hi)), Some(r)) => {
                let v_lo = self.rule_range(lj).map(|(l, _)| l).unwrap_or(r);
                if self.fixes20 == 16 || lo >= v_lo {
                    hi
                } else {
                    lo
                }
            }
            _ => rt,
        };
        self.sized.set((rt, orient));
        let finish = |kept: f64| if kept > 0.0 { kept / rv + gap } else { 0.0 };
        let before = finish(held);
        let x0 = equalising_steal(held + rv * gap, rv, rt, setup).min(held);
        let after = finish(held - x0).max(setup + x0 / rt);
        if !(before - after > self.steal_margin(now, delta)) {
            return None;
        }
        // sched14: `victim_rate` replaces the estimate in the amount only; the
        // tests above stay those of every other steal.
        let rs = if let Some(given) = victim_rate {
            given
        } else {
            capped
        };
        let x = equalising_steal(held + rs * gap, rs, rt, setup).min(held) as u64;
        // Proposition 1(b), hypothesis on idle steals: the taker must end below
        // the largest projected finish. The test above implies it for a smooth
        // victim; with a gap allowance it is checked. sched10: or below two
        // setup times, under which no divergence steal can issue a request (it
        // must save two setup times), so the budget argument is not affected and
        // the last bytes of a bursty victim can be taken.
        let ceiling = if share {
            self.projected_makespan().max(2.0 * delta)
        } else {
            self.projected_makespan()
        };
        // sched16: the largest projected finish counts the victim with the
        // estimate of the test, as `before` does.
        let ceiling = if self.fixes16 {
            ceiling.max(before)
        } else {
            ceiling
        };
        if !(setup + x as f64 / rt < ceiling) {
            return None;
        }
        // sched10: the test above is in time, and with a gap allowance a few
        // bytes can be worth a request (they arrive only with the victim's next
        // burst), so the share has no floor in bytes.
        if x == 0 || (!share && x <= ADAPTIVE_QUANTUM_MIN) {
            return None;
        }
        let from_queue = x.min(queued);
        Some(IdleSteal {
            victim: lj,
            from_queue,
            from_tail: x - from_queue,
        })
    }

    /// sched13: the steal that connection `sib` would take when free, decided
    /// now for the further stream `spare` of the same source.
    fn early_issue_plan(&self, spare: usize, sib: usize, now: f64, dt: f64) -> Early {
        let s = &self.conns[sib];
        let Some(r) = s.range else { return Early::No };
        if s.queued.is_some() || !(s.rate_est > 0.0) || now < s.setup_end || s.pos <= r.lo {
            return Early::No;
        }
        // sched17: the setup of the request on `spare`; `delta_est` with the
        // switch off, and with it on while `spare` has to open its connection.
        let delta = self.lead_setup(spare);
        let rem = r.hi.saturating_sub(s.pos) as f64 / s.rate_est;
        // One tick of lead, so that the first byte does not come after the
        // free time for the tick alone.
        if rem > delta + dt {
            return Early::No;
        }
        let mut candidates: Vec<(usize, f64)> = (0..self.conns.len())
            .filter(|&j| j != spare && j != sib && self.conns[j].busy())
            .map(|j| (j, self.conns[j].eta()))
            .filter(|&(_, e)| e > 0.0)
            .collect();
        candidates.sort_by(|a, b| b.1.partial_cmp(&a.1).unwrap_or(std::cmp::Ordering::Equal));
        let Some(plan) = candidates
            .into_iter()
            .find_map(|(j, _)| self.share_from(spare, j, now, Some((sib, rem)), None))
        else {
            return Early::No;
        };
        let hidden = rem.min(delta);
        if self.early == 3 {
            // sched14: the gate with an interval. The victim's rate is known
            // only to lie between the smallest and the largest of its recent
            // samples, `lo` and `hi` (`rate_span`, which widens the range when
            // the latest sample sets a new extreme). A share sized with `est` leaves the two
            // finishes `(est - b) * k / (b * (rt + est))` apart if the rate is
            // `b`, with `k` what the victim holds plus what the taker's source
            // delivers before the first byte of the share (Proposition 2, case
            // (b)); the taker's source idles for that long if `est > b`, the
            // victim's if `est < b`, which costs `b / rt` of it. The worst
            // case over the interval is at one of its ends, and it is smallest
            // for the `est` at which the two ends cost the same,
            // `lo * (rt + hi) / (rt + lo)`. The share is sized with that rate
            // and issued early if its worst case costs no more than the setup
            // it hides; otherwise the test is repeated at the next tick.
            let v = &self.conns[plan.victim];
            let rt = s.rate_est;
            let Some((lo, hi)) = v.rate_span() else {
                return Early::Wait;
            };
            // sched16: the sample in progress belongs to the range. The four
            // closed samples are up to one sample old: a change that is
            // younger is in none of them, or in the latest one together
            // with the rate before it.
            let (lo, hi) = if self.fixes16 {
                let (open_lo, open_hi) = v.open_range(now);
                (lo.min(open_hi), hi.max(open_lo))
            } else {
                (lo, hi)
            };
            let lo = lo.max(1.0);
            let hi = hi.max(lo);
            let est = lo * (rt + hi) / (rt + lo);
            let left = v.range.map(|r| r.hi.saturating_sub(v.pos)).unwrap_or(0);
            let queued = if self.idle_share {
                v.queued.map(|q| q.len()).unwrap_or(0)
            } else {
                0
            };
            let k = (left + queued) as f64 + rt * rem.max(delta);
            let cost = (est - lo) * k / (lo * (rt + est));
            let sized = if cost <= hidden {
                self.share_from(spare, plan.victim, now, Some((sib, rem)), Some(est))
            } else {
                None
            };
            if self.trace_early {
                eprintln!(
                    "early: t={now:.3} mode=3 take={} spare={spare} victim={} rt={rt:.0} rv={:.0} last={:.0} lo={lo:.0} hi={hi:.0} est={est:.0} held={} rem={rem:.3} hidden={hidden:.3} cost={cost:.3} x={}",
                    sized.is_some() as u8,
                    plan.victim,
                    v.rate_est,
                    v.rate_last,
                    left + queued,
                    sized.map(|p| p.from_queue + p.from_tail).unwrap_or(0)
                );
            }
            return match sized {
                Some(p) => Early::Take(p, hidden),
                None => Early::Wait,
            };
        }
        if self.trace_early && self.early == 1 {
            self.trace_size(
                "early: mode=1 take=1",
                s.rate_est,
                &plan,
                now,
                rem,
                hidden,
                spare,
            );
        }
        if self.early == 2 {
            // The gate. The victim's rate enters the share as `rs`; its latest
            // sample says how far that estimate is off. An estimate that is
            // off by `eps` leaves the two finishes `eps * horizon * kappa`
            // apart, and for that long one of the two sources is idle: the
            // taker's if the victim was over-estimated, the victim's if not.
            // The early issue hides `hidden` seconds of setup of the taker's
            // source. It is taken when the first costs no more than the second.
            let v = &self.conns[plan.victim];
            let rt = s.rate_est;
            let rs = if self.victim_recent {
                match v.rate_recent() {
                    Some(recent) => v.rate_est.min(recent.max(1.0)),
                    None => v.rate_est,
                }
            } else {
                v.rate_est
            };
            // sched16: the latest sample is the one in progress where it says
            // more than the last closed one. The closed sample may end up to a
            // sample before the test and may hold the rate before a change
            // together with the rate after it (in stage j the gate passed a
            // tail on such a sample in 10 of 30 runs with the cut 0.26 s
            // before the early decision, and each of them ended late). The
            // arrivals since then bound the rate from above (`open_range`);
            // the error is read against the lower of the two, and against
            // the higher of the closed sample and their lower bound if that
            // costs more.
            let (open_lo, open_hi) = if self.fixes16 {
                v.open_range(now)
            } else {
                (v.rate_last, v.rate_last)
            };
            let sample = v.rate_last.min(open_hi);
            let above = v.rate_last.max(open_lo);
            if !(sample > 0.0 && rs > 0.0 && rt > 0.0) {
                return Early::Wait;
            }
            let x = (plan.from_queue + plan.from_tail) as f64;
            let horizon = rem.max(delta) + x / rt;
            let eps = (rs - sample) / sample;
            // `horizon` is the taker's finish with the share as sized, so
            // that an estimate that is off by `eps` leaves the two finishes
            // `eps * horizon` apart (Proposition 2 of the letter: `eps * H *
            // (a + b) / (a + b^)` with `H` the finish under the true rate,
            // and `H * (a + b) / (a + b^)` is this `horizon`). sched13 and
            // sched14 multiply by `(a + b) / (a + b^)` once more. sched15
            // takes the difference of the two finishes itself, which is the
            // same number for a share without allowances and counts the
            // allowances of `share_from` where there are any.
            let apart = if self.fixes15 {
                let left = v.range.map(|r| r.hi.saturating_sub(v.pos)).unwrap_or(0);
                let queued = if self.idle_share {
                    v.queued.map(|q| q.len()).unwrap_or(0)
                } else {
                    0
                };
                gate_divergence((left + queued) as f64, x, rem.max(delta), rt, sample)
            } else {
                eps * horizon * (rt + sample) / (rt + rs)
            };
            let cost = if apart >= 0.0 {
                apart
            } else {
                -apart * sample / rt
            };
            let cost = if self.fixes16 && above > sample {
                let left = v.range.map(|r| r.hi.saturating_sub(v.pos)).unwrap_or(0);
                let queued = if self.idle_share {
                    v.queued.map(|q| q.len()).unwrap_or(0)
                } else {
                    0
                };
                let other = gate_divergence((left + queued) as f64, x, rem.max(delta), rt, above);
                cost.max(if other >= 0.0 {
                    other
                } else {
                    -other * above / rt
                })
            } else {
                cost
            };
            if self.trace_repair {
                eprintln!(
                    "early-gate: t={now:.3} spare={spare} victim={} rem={rem:.3} eps={eps:.3} horizon={horizon:.3} cost={cost:.3} hidden={hidden:.3}",
                    plan.victim
                );
            }
            if self.trace_early {
                let tag = if cost <= hidden {
                    "early: mode=2 take=1"
                } else {
                    "early: mode=2 take=0"
                };
                self.trace_size(tag, rt, &plan, now, rem, hidden, spare);
                eprintln!("early-cost: t={now:.3} eps={eps:.4} horizon={horizon:.3} cost={cost:.3} hidden={hidden:.3}");
            }
            if !(cost <= hidden) {
                return Early::Wait;
            }
        }
        Early::Take(plan, hidden)
    }

    /// sched14, `HYDRA_TRACE_EARLY`: the estimates behind one sizing.
    fn trace_size(
        &self,
        tag: &str,
        rt: f64,
        plan: &IdleSteal,
        now: f64,
        rem: f64,
        hidden: f64,
        taker: usize,
    ) {
        let v = &self.conns[plan.victim];
        let rs = if self.victim_recent {
            match v.rate_recent() {
                Some(recent) => v.rate_est.min(recent.max(1.0)),
                None => v.rate_est,
            }
        } else {
            v.rate_est
        };
        // sched20: the log shows the rate that sized the share, and in `lo`
        // and `hi` the range of the samples that it was taken from.
        let (ru, orient) = if matches!(self.fixes20, 13 | 15 | 16 | 17 | 19) {
            self.sized.get()
        } else {
            (rt, rt)
        };
        // sched25: below the bound of the gate the capped average sized the share.
        let gate = self.gate.get();
        let gate_note = if self.fixes20 == 19 {
            format!(" pi={:.3} need={:.3} ahead={:.2}", gate.0, gate.1, gate.2)
        } else {
            String::new()
        };
        let (rs, span) = match self
            .ranged_rate(plan.victim, orient)
            .filter(|_| self.fixes20 != 19 || gate.0 >= gate.1)
        {
            Some(r)
                if matches!(
                    self.fixes20,
                    12 | 13 | 14 | 15 | 16 | 17 | 18 | 19 | 32 | 42
                ) =>
            {
                (r, self.rule_range(plan.victim))
            }
            Some(r) => (r, v.rate_range(self.range_width())),
            None => (rs, v.rate_span()),
        };
        let (lo, hi) = span.unwrap_or((-1.0, -1.0));
        let left = v.range.map(|r| r.hi.saturating_sub(v.pos)).unwrap_or(0);
        let queued = v.queued.map(|q| q.len()).unwrap_or(0);
        // sched17: the setup that sized this share, after the fields of sched14.
        let lead = if self.fixes17 {
            let src = self.conns[taker].source;
            format!(
                " setup={:.3} seen={:.3} pooled={}",
                self.lead_setup(taker),
                self.setup_seen[src],
                self.pooled[src]
            )
        } else {
            String::new()
        };
        eprintln!(
            "{tag} t={now:.3} victim={} rt={rt:.0} rv={:.0} rs={rs:.0} last={:.0} lo={lo:.0} hi={hi:.0} held={} rem={rem:.3} hidden={hidden:.3} x={}{lead} ru={ru:.0}{gate_note}",
            plan.victim,
            v.rate_est,
            v.rate_last,
            left + queued,
            plan.from_queue + plan.from_tail
        );
    }

    /// sched13: a further stream carries its source's capacity, so it starts
    /// with the estimate of the connection it follows.
    fn inherit_estimate(&mut self, spare: usize, sib: usize) {
        let (record, record_n, record_at) = {
            let s = &self.conns[sib];
            (s.record, s.record_n, s.record_at)
        };
        let (rate_est, rate_last, recent, recent_n, recent_at, gap_ring, detector) = {
            let s = &self.conns[sib];
            (
                s.rate_est,
                s.rate_last,
                s.recent,
                s.recent_n,
                s.recent_at,
                s.gap_ring,
                s.detector.clone(),
            )
        };
        let c = &mut self.conns[spare];
        c.rate_est = rate_est;
        c.rate_last = rate_last;
        c.recent = recent;
        c.recent_n = recent_n;
        c.recent_at = recent_at;
        c.record = record;
        c.record_n = record_n;
        c.record_at = record_at;
        c.gap_ring = gap_ring;
        c.gap_cur = 0.0;
        c.detector = detector;
        c.rate_acc_bytes = 0;
        c.rate_acc_dt = 0.0;
        c.restart = 0;
        c.woke = false;
    }

    /// `HYDRA_TRACE_REPAIR`: what an idle connection saw when it stole nothing.
    fn trace_idle_decline(&self, taker: usize, now: f64) {
        let t = &self.conns[taker];
        let mut line = format!(
            "idle-decline: t={now:.3} taker={taker} rate={:.0} delta={:.3}",
            t.rate_est, self.sources[t.source].delta_est
        );
        for (j, c) in self.conns.iter().enumerate() {
            if j == taker || !c.busy() {
                continue;
            }
            let left = c.range.unwrap().hi.saturating_sub(c.pos);
            line.push_str(&format!(
                " | {j}: left={left} rate={:.0} recent={:.0} queued={} setup_end={:.3}",
                c.rate_est,
                c.rate_recent().unwrap_or(-1.0),
                c.queued.map(|q| q.len()).unwrap_or(0),
                c.setup_end
            ));
        }
        eprintln!("{line}");
    }

    /// The shipped idle steal from one named victim: half of what it has left,
    /// if the half exceeds the quantum and the taker gains by it.
    fn half_split(&self, taker: usize, vi: usize, now: f64) -> Option<IdleSteal> {
        let vr = self.conns[vi].range.unwrap();
        let left = vr.hi.saturating_sub(self.conns[vi].pos);
        let half = left / 2;
        // Will the taker, paying one setup, actually finish this half
        // sooner than the victim would have finished the whole remainder?
        // With `rt` unknown (a connection that has just gone idle may have
        // no estimate yet) fall back to the victim's own rate, which makes
        // the test neutral rather than optimistic.
        let rv = self.conns[vi].rate_est;
        let own = self.taker_rate(taker, now);
        let rt = if own > 0.0 { own } else { rv };
        let delta = self.sources[self.conns[taker].source].delta_est;
        let worth_it = if rv <= 0.0 {
            // The victim is delivering nothing measurable: anything is better.
            true
        } else if rt <= 0.0 {
            false
        } else {
            let before = left as f64 / rv;
            let after = (half as f64 / rv).max(delta + half as f64 / rt);
            before - after > self.steal_margin(now, delta)
        };
        (half > self.quantum_for(vi) && worth_it).then_some(IdleSteal {
            victim: vi,
            from_queue: 0,
            from_tail: half,
        })
    }

    /// The ETA idle steal: the settled busy connection projected to finish last
    /// over its whole backlog gives up the amount that equalises its finish with
    /// the taker's.
    ///
    /// Choosing by projected finish rather than by bytes matters when rates
    /// differ: a connection with fewer bytes left but a slower rate is the real
    /// laggard, and so is one whose active range is short but whose queued range
    /// is long. The amount is taken from the unstarted queued range first, which
    /// costs nothing on the wire, and only then from the tail of the active
    /// range. Falls back to [`Self::bytes_idle_steal`] while nothing can be
    /// projected (no settled victim, or either rate unmeasured), and declines
    /// outright when the taker is graded worse than the victim (an idle grade is
    /// stale, so it only counts against a better-graded victim), already holds a
    /// queued range (it is not idle, it is about to start that range), or the
    /// steal does not pay.
    /// The ETA rule's victim: the eligible busy connection (past setup, on a
    /// usable source, settled or graded suspect or worse) projected to finish
    /// last over its whole backlog.
    fn eta_victim(&self, taker: usize, now: f64) -> Option<(usize, f64)> {
        let mut victim: Option<(usize, f64)> = None;
        for (j, c) in self.conns.iter().enumerate() {
            let eligible = j != taker
                && c.busy()
                && now >= c.setup_end
                && self.sources[c.source].usable_at(now)
                && (c.is_settled() || c.detector.health().is_suspect_or_worse());
            let e = c.eta();
            if eligible && victim.map(|(_, ve)| e > ve).unwrap_or(true) {
                victim = Some((j, e));
            }
        }
        victim
    }

    /// Whether the ETA rule refuses `taker` on its grade: an idle connection's
    /// grade is frozen at whatever it was when its last range ended (no samples
    /// arrive while idle), so it may only veto a steal from a victim graded
    /// BETTER than the taker. With every idle taker graded Degraded and the
    /// victim Degraded too, an absolute veto left 38 MB on a 139 kB/s connection
    /// for good (replay trace rand_051); the pairwise test, which uses the
    /// taker's last rate estimate, is the guard that applies then.
    fn eta_taker_outranked(&self, taker: usize, victim: usize) -> bool {
        self.conns[taker].detector.health() > self.conns[victim].detector.health()
    }

    fn eta_idle_steal(&self, taker: usize, now: f64) -> Option<IdleSteal> {
        let victim = self.eta_victim(taker, now);
        let t = &self.conns[taker];
        let Some((vi, _)) =
            victim.filter(|&(vi, _)| self.conns[vi].rate_est > 0.0 && t.rate_est > 0.0)
        else {
            return self.bytes_idle_steal(taker, now);
        };
        // A taker graded worse than its victim is refused (see
        // `eta_taker_outranked`); one that already holds a queued range is not
        // idle, it is about to start that range, and is refused too.
        if self.eta_taker_outranked(taker, vi) || t.queued.is_some() {
            return None;
        }
        let v = &self.conns[vi];
        let (rv, rt) = (v.rate_est, t.rate_est);
        let left = v.range.map(|r| r.hi.saturating_sub(v.pos)).unwrap_or(0);
        let queued = v.queued.map(|r| r.len()).unwrap_or(0);
        let owed = (left + queued) as f64;
        let delta = self.sources[t.source].delta_est;
        let margin = self.steal_margin(now, delta);
        let quantum = self.quantum_for(vi);
        let pays = |from_queue: u64, from_tail: u64| {
            let setups = if from_queue > 0 && from_tail > 0 {
                2.0
            } else {
                1.0
            };
            let moved = (from_queue + from_tail) as f64;
            let v_new = (owed - moved) / rv;
            let t_new = setups * delta + moved / rt;
            let ok = pair_pays(owed / rv, v_new, t_new, margin);
            ok && moved > quantum as f64
        };
        let x = equalising_steal(owed, rv, rt, delta);
        if queued == 0 {
            let from_tail = (x.min(left as f64)) as u64;
            return pays(0, from_tail).then_some(IdleSteal {
                victim: vi,
                from_queue: 0,
                from_tail,
            });
        }
        if x as u64 <= queued {
            let from_queue = x as u64;
            return pays(from_queue, 0).then_some(IdleSteal {
                victim: vi,
                from_queue,
                from_tail: 0,
            });
        }
        // The queued range is not enough, and it is not contiguous with the tail
        // of the active range, so the taker pays a second setup for the tail.
        let rest = (queued as f64 / rt) + 2.0 * delta;
        let y = (((owed - queued as f64) / rv - rest) / (1.0 / rv + 1.0 / rt))
            .clamp(0.0, left as f64) as u64;
        if y > quantum && pays(queued, y) {
            return Some(IdleSteal {
                victim: vi,
                from_queue: queued,
                from_tail: y,
            });
        }
        pays(queued, 0).then_some(IdleSteal {
            victim: vi,
            from_queue: queued,
            from_tail: 0,
        })
    }

    /// Attribute one idle tick that did not steal to its cause.
    fn count_idle_tick(&mut self, taker: usize, now: f64, dt: f64) {
        let t = &self.conns[taker];
        let blocked = t.queued.is_some()
            || match self.steal.idle {
                StealPolicy::Eta => self
                    .eta_victim(taker, now)
                    .is_some_and(|(vi, _)| self.eta_taker_outranked(taker, vi)),
                StealPolicy::Bytes | StealPolicy::Off => false,
            };
        let victim_exists = match self.steal.idle {
            StealPolicy::Bytes => self.worst_busy(taker).is_some(),
            StealPolicy::Eta | StealPolicy::Off => self.conns.iter().enumerate().any(|(j, c)| {
                j != taker
                    && c.busy()
                    && now >= c.setup_end
                    && self.sources[c.source].usable_at(now)
                    && (c.is_settled() || c.detector.health().is_suspect_or_worse())
            }),
        };
        let stats = &mut self.stats;
        if blocked {
            stats.idle_ticks_taker_blocked += 1;
            stats.idle_seconds_taker_blocked += dt;
        } else if !victim_exists {
            stats.idle_ticks_no_victim += 1;
            stats.idle_seconds_no_victim += dt;
        } else {
            stats.idle_ticks_declined += 1;
            stats.idle_seconds_declined += dt;
        }
    }

    /// Move the planned bytes from the victim to the idle taker and emit the
    /// actions. The queued span (never requested) becomes the taker's request;
    /// a tail span needs a `Shrink` for the victim.
    fn apply_idle_steal(
        &mut self,
        taker: usize,
        plan: IdleSteal,
        now: f64,
        acts: &mut Vec<Action>,
    ) {
        let IdleSteal {
            victim: vi,
            from_queue,
            from_tail,
        } = plan;
        let from_queue_span = (from_queue > 0).then(|| {
            let q = self.conns[vi].queued.expect("a queue steal needs a queue");
            let cut = q.hi - from_queue;
            self.conns[vi].queued = (cut > q.lo).then(|| Range::new(q.lo, cut));
            Range::new(cut, q.hi)
        });
        let from_tail_span = (from_tail > 0).then(|| {
            let vr = self.conns[vi]
                .range
                .expect("a tail steal needs an active range");
            let new_hi = vr.hi - from_tail;
            self.conns[vi].range = Some(Range::new(vr.lo, new_hi));
            self.conns[vi].cut = true;
            // Same shrink discipline as the divergence repair: the victim must
            // be told its far end moved, or it streams the span just handed away.
            acts.push(Action::Shrink {
                conn: vi,
                hi: new_hi,
            });
            self.stats.shrinks += 1;
            Range::new(new_hi, vr.hi)
        });
        let (first, second) = match (from_queue_span, from_tail_span) {
            (Some(q), t) => (q, t),
            (None, Some(t)) => (t, None),
            (None, None) => return,
        };
        self.start(taker, first, now);
        self.conns[taker].steal_ties = 1;
        self.conns[vi].steal_ties += 1;
        acts.push(Action::Request {
            conn: taker,
            range: first,
        });
        if second.is_some() {
            self.conns[taker].queued = second;
        }
        self.stats.repairs += 1;
        self.stats.idle_steals += 1;
        if from_queue > 0 {
            self.stats.queue_steals += 1;
            if from_tail == 0 {
                self.stats.queue_only_steals += 1;
            }
        }
        if self.trace_repair {
            eprintln!(
                "idle-steal: t={now:.2} policy={} victim={vi} taker={taker} queue={:.1}MB tail={:.1}MB",
                self.steal.idle.name(),
                from_queue as f64 / 1e6,
                from_tail as f64 / 1e6
            );
        }
    }

    /// sched7: the busy connection, other than `exclude`, whose active range has
    /// the latest projected finish (a connection with no rate estimate first).
    fn latest_busy(&self, exclude: usize) -> Option<usize> {
        let mut best: Option<(usize, f64)> = None;
        for (j, c) in self.conns.iter().enumerate() {
            if j == exclude || !c.busy() {
                continue;
            }
            let left = c.range.unwrap().hi.saturating_sub(c.pos) as f64;
            if left <= 0.0 {
                continue;
            }
            let eta = if c.rate_est > 0.0 {
                left / c.rate_est
            } else {
                f64::INFINITY
            };
            if best.map(|(_, be)| eta > be).unwrap_or(true) {
                best = Some((j, eta));
            }
        }
        best.map(|(j, _)| j)
    }

    fn worst_busy(&self, exclude: usize) -> Option<usize> {
        let mut best: Option<(usize, u64)> = None;
        for (j, c) in self.conns.iter().enumerate() {
            if j == exclude || !c.busy() {
                continue;
            }
            let left = c.range.unwrap().hi.saturating_sub(c.pos);
            if best.map(|(_, bl)| left > bl).unwrap_or(true) {
                best = Some((j, left));
            }
        }
        best.map(|(j, _)| j)
    }
}

/// sched13: what the early issue decided for a further stream: nothing to
/// take, a steal that the gate holds back for now, or a steal and the setup
/// time it hides.
#[derive(Clone, Copy, Debug, PartialEq)]
enum Early {
    No,
    Wait,
    Take(IdleSteal, f64),
}

/// A planned idle steal: how many bytes the taker takes from the victim's
/// unstarted queued range and from the tail of its active range.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
struct IdleSteal {
    victim: usize,
    from_queue: u64,
    from_tail: u64,
}

/// The pairwise profitability test: the later of the two finishes after a steal
/// must be at least `margin` earlier than the victim's finish before it. Any NaN
/// refuses, because acting on an unmeasured quantity is a certain cost for an
/// uncertain gain.
fn pair_pays(victim_old: f64, victim_new: f64, taker_new: f64, margin: f64) -> bool {
    if victim_new.is_nan() || taker_new.is_nan() {
        return false;
    }
    matches!(
        (victim_old - victim_new.max(taker_new)).partial_cmp(&margin),
        Some(core::cmp::Ordering::Greater | core::cmp::Ordering::Equal)
    )
}

/// Bytes to move from a victim owing `outstanding` at `victim_rate` to an idle
/// taker at `taker_rate`, so that both finish together once the taker has paid
/// one setup of `delta`: solves `(o - x)/rv == delta + x/rt`, clamped to `[0, o]`.
fn equalising_steal(outstanding: f64, victim_rate: f64, taker_rate: f64, delta: f64) -> f64 {
    ((outstanding / victim_rate - delta) / (1.0 / victim_rate + 1.0 / taker_rate))
        .clamp(0.0, outstanding)
}

/// sched20: the rate that sizes a steal from a victim whose rate is only
/// known to lie in `[lo, hi]`, for a taker at `taker_rate`. A share sized
/// with a rate above the true one leaves the victim a remainder that it
/// ends late; with a rate below it the taker ends late, by less for the
/// same error when the taker is the faster. This rate makes the largest
/// lateness over the range the same at both ends, and no rate has a
/// smaller one: `lo (a^2 + 2 a hi + lo hi) / (a^2 + a hi + a lo + lo^2)`.
/// It is `lo` for `lo == hi` and tends to `lo` for a fast taker.
fn minimax_rate(lo: f64, hi: f64, taker_rate: f64) -> f64 {
    let lo = lo.max(0.0);
    let (hi, a) = (hi.max(lo), taker_rate);
    if !(a > 0.0) || !(hi > 0.0) {
        return lo;
    }
    lo * (a * a + 2.0 * a * hi + lo * hi) / (a * a + a * hi + a * lo + lo * lo)
}

/// sched15: how long after the taker the victim finishes when `x` of the
/// `held` bytes of a victim that delivers at `rate` go to a taker whose first
/// byte comes after `lead` and which delivers at `taker_rate`. Negative: the
/// victim finishes first. For a share sized by `equalising_steal` with an
/// estimate that is off by `eps` this is `eps * (held + taker_rate * lead) /
/// (taker_rate + estimate)`, equation (7) of the letter.
fn gate_divergence(held: f64, x: f64, lead: f64, taker_rate: f64, rate: f64) -> f64 {
    (held - x) / rate - (lead + x / taker_rate)
}

/// Greedy concurrency allocation across multiple sources.
pub fn greedy_concurrency(
    rho: &[f64],
    gamma: &[f64],
    access_cap: f64,
    budget: usize,
) -> Vec<usize> {
    let m = rho.len();
    let mut n = vec![0usize; m];
    let g = |n: &[usize]| -> f64 {
        let sum: f64 = (0..m).map(|i| rho[i].min(n[i] as f64 * gamma[i])).sum();
        sum.min(access_cap)
    };
    let mut cur = g(&n);
    for _ in 0..budget {
        let mut best = (0usize, 0.0f64);
        for i in 0..m {
            n[i] += 1;
            let gain = g(&n) - cur;
            n[i] -= 1;
            if gain > best.1 {
                best = (i, gain);
            }
        }
        if best.1 <= 0.0 {
            break; // saturated: further connections are pure cost
        }
        n[best.0] += 1;
        cur += best.1;
    }
    n
}

#[cfg(test)]
mod tests {
    use super::*;

    fn src(gamma: f64) -> Source {
        Source {
            gamma_est: gamma,
            delta_est: 0.05,
            ..Default::default()
        }
    }

    /// An arrival from a request that has already been superseded must not be
    /// credited against the request that replaced it.
    ///
    /// The bytes are real and on disk, so crediting them looks harmless — but it
    /// advances the cursor past where the NEW request starts reading, and every
    /// arrival from that request then fails the `off == pos` test and is
    /// discarded. The connection delivers bytes the scheduler never counts, so it
    /// reads as silent and is only rescued by the stall timeout, seconds later.
    /// That is the same dead air the transport's error handling exists to remove,
    /// reintroduced through the arrival path.
    #[test]
    fn a_late_arrival_from_a_superseded_request_is_not_credited() {
        let mut s = Scheduler::with_rules(RuleSet::Released, 1000, vec![src(1.0)], &[1]);
        s.tick(0.0);
        assert_eq!(s.conn_range(0), Some((0, 0, 1000)));
        s.on_bytes_at(0, 0, 100, 1.0, 0.5);
        assert_eq!(s.bytes_held(), 100);
        s.on_conn_error(0, 9.0, 0.0);
        let acts = s.tick(10.0);
        assert!(
            matches!(acts.as_slice(), [Action::Request { conn: 0, range }] if range.lo == 100),
            "the reclaimed remainder must be re-requested from 100: {acts:?}"
        );
        s.on_bytes_at(0, 100, 50, 9.5, 0.1);
        assert_eq!(
            s.bytes_held(),
            100,
            "an arrival older than the request in flight was credited to it"
        );
        s.on_bytes_at(0, 100, 50, 10.2, 0.1);
        assert_eq!(
            s.bytes_held(),
            150,
            "the live request's arrival was discarded as stale"
        );
    }

    #[test]
    fn initial_split_covers_exactly() {
        let mut s =
            Scheduler::with_rules(RuleSet::Released, 1000, vec![src(1.0), src(1.0)], &[1, 1]);
        let acts = s.tick(0.0);
        assert_eq!(acts.len(), 2);
        assert!(s.coverage_holds());
        assert!(s.unassigned.is_empty());
    }

    #[test]
    fn coverage_and_liveness_hold_through_a_transfer() {
        let mut s = Scheduler::with_rules(
            RuleSet::Released,
            1_000_000,
            vec![src(1e5), src(5e4)],
            &[2, 2],
        );
        let mut now = 0.0;
        for _ in 0..4000 {
            s.tick(now);
            for j in 0..s.n_conns() {
                s.on_bytes(j, 500, now, 0.01);
            }
            assert!(s.coverage_holds(), "coverage broke at t={now}");
            assert!(s.liveness_holds(), "stuck at t={now}");
            now += 0.01;
            if s.is_complete() {
                break;
            }
        }
        assert!(
            s.is_complete(),
            "did not finish: {} / {}",
            s.bytes_held(),
            1_000_000
        );
    }

    /// A connection whose active range is stolen down to its current position
    /// goes idle WITHOUT completing; without the queue-start path its queued
    /// bytes were never requested.
    #[test]
    fn fully_stolen_range_does_not_livelock() {
        let mut s = Scheduler::with_rules(
            RuleSet::Released,
            200_000,
            vec![src(1e5), src(1e5)],
            &[1, 1],
        );
        s.tick(0.0);
        let mut now = 0.06;
        for _ in 0..50 {
            s.on_bytes(0, 1000, now, 0.01);
            now += 0.01;
            s.tick(now);
        }
        for _ in 0..20000 {
            s.tick(now);
            s.on_bytes(0, 1000, now, 0.01);
            now += 0.01;
            assert!(s.liveness_holds(), "livelocked at t={now}");
            if s.is_complete() {
                break;
            }
        }
        assert!(s.is_complete());
    }

    /// Feed `conn` a window of arrivals at `rate` bytes/s ending at `now`.
    fn deliver(s: &mut Scheduler, conn: usize, pos: &mut u64, rate: f64, now: f64, dt: f64) {
        let n = (rate * dt) as u64;
        s.on_bytes_at(conn, *pos, n, now, dt);
        *pos += n;
    }

    /// A connection whose rate is still climbing is in slow start, not slow, and
    /// repair must leave it alone.
    ///
    /// Traced on a 100 ms path: one flow at 16 MB/s against its twin at 49 had
    /// 256 MB taken from it at t=1.4 s, and both were at 90 MB/s by t=2.0 s. The
    /// cascade of repairs undoing that is what put `-x 2` at 7-8 s against
    /// `aria2c`'s 5.9 s on a path where two plain ranges finish together.
    #[test]
    fn a_victim_still_in_slow_start_is_not_robbed() {
        const SIZE: u64 = 1_000_000_000;
        let mut s = Scheduler::with_rules(RuleSet::Released, SIZE, vec![src(9e7)], &[2])
            .with_stall_timeout(30.0);
        let acts = s.tick(0.0);
        let (lo0, lo1) = (acts_range(&acts, 0).0, acts_range(&acts, 1).0);
        let (mut p0, mut p1) = (lo0, lo1);
        let mut shrinks = 0;
        let mut t = 0.0;
        // Conn 0 is settled at 90 MB/s. Conn 1 doubles every 0.4 s from 8 MB/s:
        // a textbook slow start that reaches its twin's rate at about t=2.
        while t < 3.0 {
            t += 0.1;
            let r1 = (8e6 * 2f64.powf(t / 0.4)).min(9e7);
            deliver(&mut s, 0, &mut p0, 9e7, t, 0.1);
            deliver(&mut s, 1, &mut p1, r1, t, 0.1);
            shrinks += s
                .tick(t)
                .iter()
                .filter(|a| matches!(a, Action::Shrink { .. }))
                .count();
        }
        assert_eq!(
            shrinks, 0,
            "a connection whose rate was still climbing was repaired against"
        );
        assert!(s.coverage_holds());
    }

    /// The other direction still works: a connection that has SETTLED at a
    /// fraction of its peer's rate is a real laggard, and repair must move work
    /// off it once its rate is established.
    #[test]
    fn a_settled_laggard_is_still_repaired() {
        const SIZE: u64 = 1_000_000_000;
        let mut s = Scheduler::with_rules(RuleSet::Released, SIZE, vec![src(9e7)], &[2])
            .with_stall_timeout(30.0);
        let acts = s.tick(0.0);
        let (lo0, lo1) = (acts_range(&acts, 0).0, acts_range(&acts, 1).0);
        let (mut p0, mut p1) = (lo0, lo1);
        let mut shrinks = 0;
        let mut t = 0.0;
        // Conn 1 is flat at 30 MB/s from its first sample: no climb to wait out.
        while t < 4.0 && shrinks == 0 {
            t += 0.1;
            deliver(&mut s, 0, &mut p0, 9e7, t, 0.1);
            deliver(&mut s, 1, &mut p1, 3e7, t, 0.1);
            shrinks += s
                .tick(t)
                .iter()
                .filter(|a| matches!(a, Action::Shrink { .. }))
                .count();
        }
        assert!(
            shrinks > 0,
            "a connection settled at a third of its peer's rate was never repaired"
        );
        assert!(s.coverage_holds());
    }

    fn acts_range(acts: &[Action], conn: usize) -> (u64, u64) {
        acts.iter()
            .find_map(|a| match a {
                Action::Request { conn: c, range } if *c == conn => Some((range.lo, range.hi)),
                _ => None,
            })
            .expect("initial split requests every connection")
    }

    #[test]
    fn stall_reclaim_returns_bytes() {
        let mut s = Scheduler::with_rules(
            RuleSet::Released,
            100_000,
            vec![src(1e5), src(1e5)],
            &[1, 1],
        );
        s.tick(0.0);
        let before = s.stats.reclaims;
        let acts = s.tick(5.0);
        assert!(s.stats.reclaims > before);
        assert!(acts.iter().any(|a| matches!(a, Action::Cancel { .. })));
        assert!(s.coverage_holds());
        assert!(s.liveness_holds());
    }

    #[test]
    fn suspend_source_reclaims_and_reassigns() {
        let mut s = Scheduler::with_rules(
            RuleSet::Released,
            100_000,
            vec![src(1e5), src(1e5)],
            &[1, 1],
        );
        s.tick(0.0);
        s.suspend_source(0, 10.0);
        // Reclaimed bytes are now unassigned. They are NOT reassigned instantly:
        // the surviving connection is still streaming its own range, and taking
        // work from it would violate nothing but achieve nothing either. Work
        // conservation only requires that no connection sit IDLE while work
        // remains -- so the reassignment happens when conn 1 next goes idle.
        assert!(s.coverage_holds());
        assert!(s.unassigned.total() > 0);

        let mut now = 0.2;
        let mut served_by_1 = false;
        for _ in 0..20_000 {
            let acts = s.tick(now);
            if acts
                .iter()
                .any(|a| matches!(a, Action::Request { conn, .. } if s.conns[*conn].source == 1))
            {
                served_by_1 = true;
            }
            s.on_bytes(1, 1000, now, 0.01);
            now += 0.01;
            assert!(s.coverage_holds());
            assert!(s.liveness_holds());
            if s.is_complete() {
                break;
            }
        }
        assert!(
            served_by_1,
            "surviving source never picked up the reclaimed work"
        );
        assert!(s.is_complete(), "held {} of 100000", s.bytes_held());
    }

    #[test]
    fn a_retired_source_never_gets_work_again_and_its_bytes_are_not_stranded() {
        // Suspension is a pause; retirement is not. A host that no longer
        // resolves does not get better on a timer, and retrying it costs a full
        // setup every backoff for the rest of the download.
        let mut s = Scheduler::with_rules(
            RuleSet::Released,
            100_000,
            vec![src(1e5), src(1e5)],
            &[1, 1],
        );
        s.tick(0.0);
        let freed = s.retire_source(0);
        assert_eq!(freed, vec![0], "the dead source's connections come back");
        assert_eq!(s.live_sources(), 1);
        assert!(!s.source_is_live(0));
        assert!(s.coverage_holds(), "reclaimed bytes must be accounted for");

        let mut now = 0.2;
        for _ in 0..20_000 {
            let acts = s.tick(now);
            assert!(
                !acts.iter().any(
                    |a| matches!(a, Action::Request { conn, .. } if s.conns[*conn].source == 0)
                ),
                "a retired source was handed work at t={now}"
            );
            s.on_bytes(1, 1000, now, 0.01);
            now += 0.01;
            assert!(s.coverage_holds());
            assert!(s.liveness_holds());
            if s.is_complete() {
                break;
            }
        }
        // The whole object still arrives: retirement reclaims, it does not strand.
        assert!(s.is_complete(), "held {} of 100000", s.bytes_held());
        // Retiring twice is a no-op rather than a second reclaim.
        assert!(s.retire_source(0).is_empty());
    }

    #[test]
    fn a_retired_source_is_not_reported_as_a_planned_pause() {
        // `all_sources_suspended_until` tells the transport that silence is
        // deliberate. A retired source has no return time, and reporting its
        // never-updated `suspended_until` of 0.0 would answer "everything is
        // available now" while nothing is.
        let mut s =
            Scheduler::with_rules(RuleSet::Released, 1000, vec![src(1e5), src(1e5)], &[1, 1]);
        s.tick(0.0);
        s.retire_source(0);
        s.suspend_source(1, 10.0);
        assert_eq!(
            s.all_sources_suspended_until(1.0),
            Some(10.0),
            "the only LIVE source's return time is the answer"
        );
        // With every live source gone there is no return time at all.
        s.retire_source(1);
        assert_eq!(s.live_sources(), 0);
        assert_eq!(s.all_sources_suspended_until(1.0), None);
    }

    #[test]
    fn a_replacement_mirror_reuses_the_connections_the_dead_one_held() {
        // The reserve bench: a mirror list names far more sources than
        // politeness authorises sockets for. Substituting in place is what keeps
        // the aggregate socket count equal to what was authorised.
        let mut s = Scheduler::with_rules(
            RuleSet::Released,
            100_000,
            vec![src(1e5), src(1e5)],
            &[2, 2],
        );
        s.tick(0.0);
        let before = s.n_conns();
        let moved = s.replace_source(
            0,
            Source {
                priority: 3,
                ..src(2e5)
            },
        );
        assert_eq!(moved, vec![0, 1], "the same connection indices, relabelled");
        assert_eq!(s.n_conns(), before, "no new sockets are authorised");
        assert_eq!(s.n_sources(), 2);
        assert!(s.source_is_live(0));
        assert_eq!(s.source_priority(0), 3);
        assert!(s.coverage_holds());

        // The replacement is not graded by the dead host's failure: a connection
        // inheriting a Suspect grade could never be chosen as a repair taker.
        for j in moved {
            assert_eq!(s.conn_health(j), crate::detect::Health::Healthy);
            assert_eq!(s.conn_rate(j), 0.0);
        }

        let mut now = 0.2;
        for _ in 0..20_000 {
            s.tick(now);
            for j in 0..s.n_conns() {
                s.on_bytes(j, 500, now, 0.01);
            }
            now += 0.01;
            assert!(s.coverage_holds());
            if s.is_complete() {
                break;
            }
        }
        assert!(s.is_complete(), "held {} of 100000", s.bytes_held());
    }

    #[test]
    fn a_stated_priority_biases_the_first_split_and_nothing_after_it() {
        // The prior is worth having because the first split has to be made from
        // something. It is worth having ONLY as a prior: a ranking cannot know
        // the preferred mirror is overloaded, and defending it against evidence
        // would be strictly worse than having no ranking at all.
        let ranked = |p: u32| Source {
            priority: p,
            ..src(1e5)
        };
        let mut s = Scheduler::with_rules(
            RuleSet::Released,
            120_000,
            vec![ranked(1), ranked(4)],
            &[1, 1],
        );
        let acts = s.tick(0.0);
        let mut got = [0u64; 2];
        for a in &acts {
            if let Action::Request { conn, range } = a {
                got[s.conn_source(*conn)] += range.hi - range.lo;
            }
        }
        assert!(
            got[0] > got[1],
            "rank 1 must open with more than rank 4: {got:?}"
        );

        // Unranked sources split as they did before priorities existed, so
        // nothing changes for a caller that states none.
        let mut flat = Scheduler::with_rules(
            RuleSet::Released,
            120_000,
            vec![src(1e5), src(1e5)],
            &[1, 1],
        );
        let acts = flat.tick(0.0);
        let mut even = [0u64; 2];
        for a in &acts {
            if let Action::Request { conn, range } = a {
                even[flat.conn_source(*conn)] += range.hi - range.lo;
            }
        }
        assert_eq!(even[0], even[1], "no ranking must mean no bias: {even:?}");

        // And the prior does not survive contact with measurement: give the
        // top-ranked source nothing and the transfer still finishes off the
        // other one.
        let mut now = 0.2;
        for _ in 0..40_000 {
            s.tick(now);
            s.on_bytes(1, 400, now, 0.01);
            now += 0.01;
            assert!(s.coverage_holds());
            if s.is_complete() {
                break;
            }
        }
        assert!(
            s.is_complete(),
            "a silent top-ranked mirror must not hold the transfer: held {}",
            s.bytes_held()
        );
    }

    #[test]
    fn greedy_matches_exhaustive_small() {
        // rho/gamma chosen so the optimum is interior
        let rho = [2.2e6, 1.1e6, 0.7e6];
        let gam = [0.55e6, 0.45e6, 0.35e6];
        let cap = 5.0e6;
        for budget in 1..10usize {
            let n = greedy_concurrency(&rho, &gam, cap, budget);
            let g = |n: &[usize]| -> f64 {
                let s: f64 = (0..3).map(|i| rho[i].min(n[i] as f64 * gam[i])).sum();
                s.min(cap)
            };
            let mut best = 0.0f64;
            for a in 0..=budget {
                for b in 0..=budget {
                    for c in 0..=budget {
                        if a + b + c <= budget {
                            best = best.max(g(&[a, b, c]));
                        }
                    }
                }
            }
            assert!(
                (g(&n) - best).abs() < 1.0,
                "budget {budget}: greedy {} vs {}",
                g(&n),
                best
            );
        }
    }

    #[test]
    fn saturation_stops_allocation() {
        // one source, rho = 2*gamma: two connections saturate it
        let n = greedy_concurrency(&[2.0e6], &[1.0e6], 1e9, 10);
        assert_eq!(
            n[0], 2,
            "allocated {n:?}, expected exactly the saturation point"
        );
    }
    /// The detector must make the SCHEDULER act sooner, not merely grade sooner.
    ///
    /// A connection collapsing to 3% of its rate must be chosen as a repair
    /// victim well before the stall timeout would have reclaimed it. Without
    /// health-ranked victim selection the scheduler waits for the projected ETA
    /// to drift, which is the fixed detection cost measured at 0.25-0.9 s.
    #[test]
    fn collapsed_connection_becomes_a_repair_victim_before_the_stall_timeout() {
        const S: u64 = 40_000_000;
        let mut sc = Scheduler::with_rules(RuleSet::Released, S, vec![src(4e6), src(4e6)], &[1, 1])
            .with_stall_timeout(10.0);
        sc.tick(0.0);
        let mut now = 0.0;
        // Both healthy for a while.
        for _ in 0..12 {
            now += 0.1;
            sc.on_bytes(0, 400_000, now, 0.1);
            sc.on_bytes(1, 400_000, now, 0.1);
            sc.tick(now);
        }
        assert_eq!(sc.conn_health(0), crate::detect::Health::Healthy);

        // Connection 0 collapses; connection 1 keeps its rate.
        let mut flagged_at = None;
        for _ in 0..8 {
            now += 0.1;
            sc.on_bytes(0, 12_000, now, 0.1);
            sc.on_bytes(1, 400_000, now, 0.1);
            sc.tick(now);
            if flagged_at.is_none() && sc.conn_health(0).is_suspect_or_worse() {
                flagged_at = Some(now);
            }
        }
        let t = flagged_at.expect("collapse must be graded");
        assert!(
            t < 1.2 + 10.0,
            "must be flagged well before the 10 s stall timeout, was {t}"
        );
        // And the healthy connection must never be the one downgraded.
        assert_eq!(
            sc.conn_health(1),
            crate::detect::Health::Healthy,
            "the connection holding its rate must stay Healthy"
        );
        assert!(sc.coverage_holds() && sc.liveness_holds());
    }
    /// The repair deadband must never fall below what a repair costs.
    ///
    /// `theta = scale*sqrt(delta*T_rem/n)` has the right shape but is unbounded
    /// below, and it approaches zero from two directions that both make repair a
    /// worse idea: `T_rem` shrinks as the transfer ends, `n` grows with
    /// concurrency. Measured on the shared-bottleneck harness, theta reached
    /// 0.061-0.081 s against a delta of 0.12 s — so the scheduler was spending a
    /// 0.12 s setup to recover a 0.06 s divergence, dozens of times per transfer.
    #[test]
    fn the_repair_deadband_never_drops_below_one_setup_cost() {
        const S: u64 = 8_000_000;
        const D: f64 = 0.12;
        let mk = |n: usize| {
            let sources = vec![Source {
                gamma_est: 1.4e6 / n as f64,
                delta_est: D,
                ..Default::default()
            }];
            Scheduler::with_rules(RuleSet::Released, S, sources, &[n])
        };
        // Sweep concurrency and progress: both drive theta down.
        for &n in &[1usize, 2, 4, 8, 16, 64] {
            let mut sc = mk(n);
            sc.tick(0.0);
            let mut now = 0.0;
            // Deliver most of the object, so T_rem — and with it the unfloored
            // band — becomes small.
            for _ in 0..60 {
                now += 0.05;
                for j in 0..n {
                    if sc.conn_range(j).is_some() {
                        sc.on_bytes(j, 100_000 / n as u64, now, 0.05);
                    }
                }
                sc.tick(now);
                let th = sc.theta_now(now);
                assert!(
                    th >= D - 1e-12,
                    "theta {th} fell below delta {D} at n={n}, progress {}/{S}: \
                     the scheduler would pay a full setup to recover a smaller divergence",
                    sc.bytes_held()
                );
            }
        }
    }

    /// A stable unequal split settles after ONE equalisation; a collapse still
    /// gets answered.
    ///
    /// These two assertions are one test on purpose. Suppressing spurious repair is
    /// trivial in isolation — never repair — and that would be a regression, not a
    /// fix: the mechanism exists for the mirror that dies mid-transfer. The
    /// property worth pinning is the DISCRIMINATION between the two cases.
    ///
    /// # What this test does NOT cover
    ///
    /// It does not reproduce the repair storm, and no test in this crate can. The
    /// storm was a feedback loop between the scheduler and the transport: a repair
    /// shrank the victim's range, the victim's socket kept streaming the span
    /// anyway, the duplicate traffic slowed the honest connections, and that
    /// slowdown re-diverged the finish times into another repair. The core cannot
    /// see any of that — it has no sockets — so it cannot close the loop. Feeding
    /// it a stable unequal split, as here, correctly produces exactly one repair
    /// (equalising a persistent 60/40 asymmetry IS profitable) and then stops.
    ///
    /// The loop itself is tested where it lives, against a served-byte count at the
    /// origin: `hydra-net/tests/shrink_e2e.rs`.
    #[test]
    fn a_stable_unequal_split_settles_and_a_collapse_is_still_answered() {
        const S: u64 = 40_000_000;
        let src4 = || Source {
            gamma_est: 2e6,
            delta_est: 0.12,
            ..Default::default()
        };

        // --- stationary: two connections at persistently unequal but stable shares.
        // This is what flows sharing one bottleneck look like (share ~ 1/RTT), and
        // no repair can change it — the asymmetry is a property of the path.
        let mut sc = Scheduler::with_rules(RuleSet::Released, S, vec![src4(), src4()], &[1, 1]);
        sc.tick(0.0);
        let mut now = 0.0;
        for k in 0..60 {
            now += 0.1;
            // 60/40 split, with a little jitter, conserving the aggregate.
            let wobble = if k % 3 == 0 { 12_000 } else { -8_000 };
            sc.on_bytes(0, (240_000i64 + wobble) as u64, now, 0.1);
            sc.on_bytes(1, (160_000i64 - wobble) as u64, now, 0.1);
            sc.tick(now);
        }
        // One equalisation is correct here and the scheduler must then SETTLE: the
        // 60/40 share ratio is a property of the path, so re-equalising cannot
        // improve it and every further repair is a pure setup cost. 60 ticks over
        // 6 s of simulated transfer would be ample room for a storm.
        let stationary_repairs = sc.stats.repairs;
        assert!(
            stationary_repairs <= 1,
            "a stable unequal split provoked {stationary_repairs} repairs over 60 \
             ticks; one equalisation is profitable, repeated ones only pay setups"
        );

        // --- collapse: connection 0 drops to 2% and stays there.
        let mut sc = Scheduler::with_rules(RuleSet::Released, S, vec![src4(), src4()], &[1, 1]);
        sc.tick(0.0);
        let mut now = 0.0;
        for _ in 0..20 {
            now += 0.1;
            sc.on_bytes(0, 200_000, now, 0.1);
            sc.on_bytes(1, 200_000, now, 0.1);
            sc.tick(now);
        }
        let before = sc.stats.repairs;
        for _ in 0..40 {
            now += 0.1;
            sc.on_bytes(0, 4_000, now, 0.1);
            sc.on_bytes(1, 200_000, now, 0.1);
            sc.tick(now);
        }
        assert!(
            sc.stats.repairs > before,
            "a connection collapsing to 2% of its rate produced no repair: the \
             profitability test is suppressing the case repair exists for"
        );
        assert!(sc.coverage_holds() && sc.liveness_holds());
    }

    /// A sole source must never be suspended past a caller's patience.
    ///
    /// Exponential backoff is right when work can go somewhere else. With one source
    /// it is a self-inflicted outage: nothing can move until the suspension expires,
    /// and a transport whose watchdog fails on silence cannot distinguish that from
    /// the source being gone.
    ///
    /// The numbers that made this real: `stall_timeout` 4.0s gives the transport a
    /// no-progress deadline of `4 * (4.0 + delta)` = 16.2s, while five consecutive
    /// stalls suspended the sole source for `min(4.0 * 2^3, 30)` = 30s. Measured on a
    /// 121.7 MiB GitHub release asset, 4 of 8 multi-connection runs aborted with a
    /// digest mismatch — three holding 126.9-127.0 MB of 127.6 MB, killed during a
    /// deliberate backoff over the final half-megabyte.
    #[test]
    fn a_sole_source_is_never_suspended_longer_than_its_stall_timeout() {
        const S: u64 = 8_000_000;
        let st = 4.0;
        let mut sc = Scheduler::with_rules(RuleSet::Released, S, vec![src(4e6)], &[4])
            .with_stall_timeout(st);
        sc.tick(0.0);

        // Drive it through many consecutive stalls, which is what escalates backoff.
        let mut now = 0.0;
        let mut worst_suspension = 0.0f64;
        for _ in 0..12 {
            now += st * 1.5;
            sc.tick(now);
            if let Some(until) = sc.all_sources_suspended_until(now) {
                worst_suspension = worst_suspension.max(until - now);
            }
        }
        assert!(
            worst_suspension <= st.max(1.0) + 1e-9,
            "sole source suspended for {worst_suspension:.1}s against a {st:.1}s stall \
             timeout: a caller's no-progress watchdog will kill the transfer during a \
             pause the scheduler chose"
        );
    }

    /// Ramping concurrency must find work WAITING, not have to steal it.
    ///
    /// With the ramp enabled the transfer starts with one connection active. If the
    /// initial split gives that connection the whole object, every connection
    /// admitted afterwards finds the unassigned set empty and its only route to
    /// work is a steal — paying a repair to undo a split that should not have been
    /// made. Measured cost of that mistake on a live 3.15 MB transfer: ~21 s
    /// against 6.3 s for fixed concurrency, with several runs reported as failures
    /// despite delivering byte-exact files.
    ///
    /// The invariant: while the active limit is below the connection budget, some
    /// work stays unassigned, and raising the limit produces `Request` actions
    /// rather than repairs.
    #[test]
    fn a_ramping_transfer_finds_unassigned_work_instead_of_stealing() {
        const S: u64 = 40_000_000;
        let sources = vec![Source {
            gamma_est: 2e6,
            delta_est: 0.05,
            ..Default::default()
        }];
        let mut sc =
            Scheduler::with_rules(RuleSet::Released, S, sources, &[8]).with_active_limit(1);
        let acts = sc.tick(0.0);
        assert_eq!(
            acts.iter()
                .filter(|a| matches!(a, Action::Request { .. }))
                .count(),
            1,
            "only the active connection may be given work"
        );
        assert!(
            !sc.unassigned_is_empty(),
            "the whole object was handed to one connection: connections admitted \
             later can only steal, which costs a repair each"
        );

        // Deliver some bytes, then admit more connections as the ramp would.
        let mut now = 0.0;
        for _ in 0..5 {
            now += 0.1;
            sc.on_bytes(0, 200_000, now, 0.1);
            sc.tick(now);
        }
        let repairs_before = sc.stats.repairs;
        sc.set_active_limit(4);
        now += 0.1;
        let acts = sc.tick(now);
        let reqs = acts
            .iter()
            .filter(|a| matches!(a, Action::Request { .. }))
            .count();
        assert!(
            reqs >= 3,
            "admitting 3 connections produced {reqs} requests: they are not being \
             given the reserved work"
        );
        assert_eq!(
            sc.stats.repairs, repairs_before,
            "admitting a connection must not cost a repair"
        );
        assert!(sc.coverage_holds() && sc.liveness_holds());
    }

    /// The reserve must survive the ramping connection RUNNING OUT OF WORK.
    ///
    /// [`a_ramping_transfer_finds_unassigned_work_instead_of_stealing`] pins the
    /// reserve as `initial_split` leaves it, and never lets the one active
    /// connection finish what it was given. That is the easy half. The half that
    /// actually decides whether a ramped transfer is fast is what work-conserving
    /// assignment hands out on the tick AFTER the active connection drains its
    /// quota — which, with the ramp still at one connection, is the common case on
    /// any object larger than a few of those quotas.
    ///
    /// Getting it wrong looks exactly like never having reserved at all: the idle
    /// connection takes `u64::MAX`, the reserve `initial_split` carefully held back
    /// is swallowed whole, and every connection the ramp admits afterwards finds
    /// nothing unassigned and must steal — the ~21 s against 6.3 s regression the
    /// sibling test above quotes, arrived at one tick later.
    ///
    /// The invariant, stated where it belongs: while the ramp can still grow, no
    /// single assignment may consume the reserve, whoever asks and whenever.
    #[test]
    fn a_ramping_connection_that_drains_its_quota_does_not_swallow_the_reserve() {
        const S: u64 = 40_000_000;
        let sources = vec![Source {
            gamma_est: 2e6,
            delta_est: 0.05,
            ..Default::default()
        }];
        let mut sc =
            Scheduler::with_rules(RuleSet::Released, S, sources, &[8]).with_active_limit(1);
        sc.tick(0.0);
        let (lo, _, hi) = sc
            .conn_range(0)
            .expect("the active connection holds a range");
        let quota = hi - lo;
        assert!(
            quota < S,
            "initial_split handed the whole object to one connection"
        );

        // Drain that quota completely, so the connection goes idle with the ramp
        // still at one and the reserve still untouched.
        let mut now = 0.0;
        now += 0.1;
        sc.on_bytes(0, quota, now, 0.1);
        assert!(
            sc.conn_range(0).is_none(),
            "the connection should have finished its range"
        );

        // The tick that re-assigns it. This is the one under test.
        now += 0.1;
        sc.tick(now);
        assert!(
            !sc.unassigned_is_empty(),
            "the idle connection took the entire remainder while the ramp was still \
             at one: every connection admitted later can only steal, which costs a \
             repair each"
        );

        // And the reserve must still be big enough to matter — not a token sliver
        // left by a rounding accident.
        let held_back = sc.unassigned_total();
        assert!(
            held_back > (S - quota) / 2,
            "only {held_back} of {} remaining bytes stayed unassigned: the reserve \
             is nominal, and connections admitted later will still have to steal",
            S - quota
        );
        assert!(sc.coverage_holds() && sc.liveness_holds());
    }

    /// Settled concurrency must hand out MAXIMAL ranges, not shares.
    ///
    /// The reserve exists for connections that are still to be admitted. A caller
    /// that never opted into the ramp has none: `active_limit` is left at
    /// `usize::MAX` ("every connection active"), nothing is waiting in the wings,
    /// and holding work back only guarantees the connection that was given a
    /// share has to come back for the rest — a request per share, where range
    /// scheduling exists to make it one.
    ///
    /// This pins the sentinel specifically. Any test of the reserve condition
    /// written as `admitted < active_limit` is comparing against `usize::MAX` for
    /// this caller, is therefore always true, and silently turns every fixed
    /// `-x N` transfer into the share path with no test noticing — the maximal
    /// branch becomes unreachable outside the ramp.
    #[test]
    fn settled_concurrency_hands_out_maximal_ranges_not_shares() {
        const S: u64 = 40_000_000;
        let sources = vec![Source {
            gamma_est: 2e6,
            delta_est: 0.05,
            ..Default::default()
        }];
        // No `with_active_limit`: the default, fixed-concurrency caller.
        let mut sc = Scheduler::with_rules(RuleSet::Released, S, sources, &[4]);
        sc.tick(0.0);
        assert_eq!(
            sc.active_limit(),
            usize::MAX,
            "this test is about the usize::MAX sentinel; it is not being used"
        );

        // Hand two connections' ranges back, so there is unassigned work and two
        // idle connections to give it to. Their ranges are adjacent, so they
        // coalesce into one block.
        sc.on_conn_error(2, 0.0, 0.0);
        sc.on_conn_error(3, 0.0, 0.0);
        let reserve = sc.unassigned_total();
        assert!(reserve > 0, "nothing was handed back");

        let acts = sc.tick(0.1);
        let biggest = acts
            .iter()
            .filter_map(|a| match a {
                Action::Request { range, .. } => Some(range.hi - range.lo),
                _ => None,
            })
            .max()
            .expect("an idle connection must be given the returned work");
        assert_eq!(
            biggest, reserve,
            "the idle connection was handed {biggest} of {reserve} available bytes: \
             concurrency has settled and nothing is waiting to be admitted, so \
             holding a reserve back only buys a second request for the same work"
        );
        assert!(sc.coverage_holds() && sc.liveness_holds());
    }

    /// Every range shrink must be ANNOUNCED, not just performed.
    ///
    /// Regression test for the repair storm. The scheduler used to move
    /// `conns[victim].range` and emit nothing, so the transport's fetch loop —
    /// which tests `off < hi` against the bound it captured at request time —
    /// went on pulling the span that had just been handed to another connection.
    /// Both connections then fetched the same bytes over the same bottleneck, the
    /// resulting slowdown read as fresh divergence, and that triggered further
    /// repairs: measured at 32-49 repairs on a stationary 5.3 MB transfer whose
    /// correct repair count is zero, for ~2.2x the fluid optimum.
    ///
    /// The invariant is therefore stronger than "a repair happened": for every
    /// repair counted, the victim whose far end moved must appear in a `Shrink`
    /// carrying the new bound. A caller cannot honour what it is not told.
    #[test]
    fn every_repair_announces_the_victims_new_far_end() {
        const S: u64 = 40_000_000;
        let mut sc = Scheduler::with_rules(RuleSet::Released, S, vec![src(4e6), src(4e6)], &[1, 1])
            .with_stall_timeout(10.0);
        sc.tick(0.0);
        let mut now = 0.0;
        for _ in 0..12 {
            now += 0.1;
            sc.on_bytes(0, 400_000, now, 0.1);
            sc.on_bytes(1, 400_000, now, 0.1);
            sc.tick(now);
        }

        // Collapse connection 0 so a divergence repair becomes correct to make.
        let mut shrinks: Vec<(usize, u64)> = Vec::new();
        let mut repairs_before = sc.stats.repairs;
        let mut saw_repair = false;
        for _ in 0..25 {
            now += 0.1;
            sc.on_bytes(0, 4_000, now, 0.1);
            sc.on_bytes(1, 400_000, now, 0.1);
            // Snapshot each victim's far end before the tick that may move it.
            let before: Vec<Option<u64>> = (0..sc.n_conns())
                .map(|j| sc.conn_range(j).map(|(_, _, hi)| hi))
                .collect();
            let acts = sc.tick(now);
            for a in &acts {
                if let Action::Shrink { conn, hi } = a {
                    shrinks.push((*conn, *hi));
                    // The announced bound must be the one actually installed, and
                    // it must be a genuine reduction — never a raise, which would
                    // hand out bytes another connection may already hold.
                    assert_eq!(
                        sc.conn_range(*conn).map(|(_, _, h)| h),
                        Some(*hi),
                        "announced bound must match the installed one"
                    );
                    if let Some(Some(b)) = before.get(*conn) {
                        assert!(*hi <= *b, "a shrink must lower the far end: {b} -> {hi}");
                    }
                }
            }
            if sc.stats.repairs > repairs_before {
                saw_repair = true;
                assert!(
                    !shrinks.is_empty(),
                    "a repair was counted with no Shrink announced: the victim's \
                     socket would keep streaming the stolen span"
                );
                repairs_before = sc.stats.repairs;
            }
        }
        assert!(saw_repair, "the scenario must produce at least one repair");
        assert!(sc.coverage_holds() && sc.liveness_holds());
    }

    /// The initial split must respect `mark_done`.
    ///
    /// Regression test: an earlier version partitioned `[0, size)` arithmetically
    /// and never consulted the unassigned set, so `mark_done` was silently
    /// ignored. That broke `--range` (fetched from offset 0 instead of the
    /// requested interval) and `--continue` (re-fetched bytes already on disk).
    #[test]
    fn initial_split_never_requests_bytes_marked_done() {
        let size = 100_000u64;
        let mut s =
            Scheduler::with_rules(RuleSet::Released, size, vec![src(1e6), src(1e6)], &[1, 1]);
        // Range mode: only [90_000, 90_512) is wanted.
        s.mark_done(0, 90_000);
        s.mark_done(90_512, size);
        let acts = s.tick(0.0);
        assert!(
            !acts.is_empty(),
            "the wanted interval must still be requested"
        );
        for a in &acts {
            if let Action::Request { range, .. } = a {
                assert!(
                    range.lo >= 90_000 && range.hi <= 90_512,
                    "requested {range:?} outside the wanted interval"
                );
            }
        }
        assert!(s.coverage_holds());
    }

    /// Overlapping `mark_done` calls must not inflate the held count.
    ///
    /// Regression test for a silent truncation. `mark_done` credited the width of
    /// the span it was given rather than the bytes it actually claimed, so two
    /// callers marking the same prefix — a `-c` resume replaying its sidecar, and
    /// the concurrency probe reporting the bytes it fetched, both of which start
    /// at offset 0 — pushed `held` past the object's real length. `is_complete()`
    /// tests exactly that counter, so the transfer stopped believing it was
    /// finished and left a zero-filled hole in the tail of a file it reported as
    /// a success: measured at 240 138 unwritten bytes on an 11 200 900-byte
    /// object whose gzip then refused to decompress.
    #[test]
    fn overlapping_mark_done_credits_each_byte_once() {
        let size = 100_000u64;
        let mut s = Scheduler::with_rules(RuleSet::Released, size, vec![src(1e6)], &[1]);
        s.mark_done(0, 30_000); // a resume record
        s.mark_done(0, 10_000); // the probe, re-reporting part of the same prefix
        assert_eq!(
            s.bytes_held(),
            30_000,
            "the overlap must be credited once, not twice"
        );
        assert!(!s.is_complete(), "70 000 bytes are still missing");

        // Marking every byte, in overlapping pieces, is completion — and exactly
        // completion, never more.
        s.mark_done(20_000, size);
        s.mark_done(0, size);
        assert_eq!(s.bytes_held(), size);
        assert!(s.is_complete());
    }

    /// After the probe's ranges are marked, `held_ranges` must describe them.
    ///
    /// This is what the pre-transfer checkpoint writes into the sidecar, so that a
    /// ^C during or shortly after the concurrency probe does not discard bytes the
    /// probe already fetched at true offsets. The periodic checkpoint inside the
    /// transfer only fires after 2 seconds, which an early interrupt beats.
    #[test]
    fn held_ranges_reports_probe_bytes_before_any_transfer() {
        let size = 11_200_900u64;
        let mut s = Scheduler::with_rules(RuleSet::Released, size, vec![Source::default()], &[1]);
        // Nothing fetched yet: nothing to checkpoint, and an empty record must not
        // be written as though it were progress.
        assert!(s.held_ranges().is_empty());

        // The probe fetched a 3 MiB prefix into the real output.
        s.mark_done(0, 3 << 20);
        assert_eq!(s.held_ranges(), vec![(0, 3 << 20)]);
        assert_eq!(s.bytes_held(), 3 << 20);

        // A second, disjoint probe range is reported as its own span rather than
        // merged into a count: a byte count cannot describe a hole, which is why
        // the sidecar stores ranges.
        s.mark_done(5 << 20, 6 << 20);
        assert_eq!(s.held_ranges(), vec![(0, 3 << 20), (5 << 20, 6 << 20)]);

        // Adjacent spans DO coalesce, so the record stays compact across a long run.
        s.mark_done(3 << 20, 5 << 20);
        assert_eq!(s.held_ranges(), vec![(0, 6 << 20)]);
    }

    /// Resume: bytes already on disk must never be re-requested.
    #[test]
    fn resume_does_not_refetch_held_prefix() {
        let size = 64_000u64;
        let mut s = Scheduler::with_rules(RuleSet::Released, size, vec![src(1e6)], &[2]);
        s.mark_done(0, 48_000); // three quarters already fetched
        let acts = s.tick(0.0);
        for a in &acts {
            if let Action::Request { range, .. } = a {
                assert!(
                    range.lo >= 48_000,
                    "re-requested a held byte at {}",
                    range.lo
                );
            }
        }
        assert_eq!(
            s.bytes_held(),
            48_000,
            "held count must include the resumed prefix"
        );
        assert!(s.coverage_holds());
    }

    fn feed(s: &mut Scheduler, conn: usize, rate: f64, now: f64, dt: f64) {
        if let Some((_, pos, _)) = s.conn_range(conn) {
            s.on_bytes_at(conn, pos, (rate * dt) as u64, now, dt);
        }
    }

    /// Two near-tied laggards and a fast connection that has just finished and
    /// has nothing left to take.
    ///
    /// Conn 0 holds more bytes and is slightly faster; conn 1 holds fewer and is
    /// the real laggard by 30 ms of projected finish. The gap is inside one
    /// setup, so the divergence test finds no repair that pays and the idle steal
    /// is the only mover. Steps 0.1 s; returns the actions of the tick at which
    /// conn 2 goes idle.
    fn idle_steal_scenario(policy: StealPolicy) -> (Scheduler, Vec<Action>) {
        let sources = vec![src(6.0), src(5.0), src(2.0)];
        let mut s = Scheduler::with_rules(RuleSet::Released, 260_000_000, sources, &[1, 1, 1])
            .with_stall_timeout(30.0)
            .with_steal_config(StealConfig::shipped())
            .with_steal_policy(policy);
        s.tick(0.0);
        let mut acts = Vec::new();
        for step in 1..=8 {
            let t = step as f64 * 0.1;
            feed(&mut s, 0, 12e6, t, 0.1);
            feed(&mut s, 1, 9.97e6, t, 0.1);
            feed(&mut s, 2, 50e6, t, 0.1);
            acts = s.tick(t);
        }
        (s, acts)
    }

    const NO_STEALS: StealConfig = StealConfig {
        idle: StealPolicy::Off,
        divergence: false,
        profit: ProfitTest::Global,
        deadband_alpha: 0.0,
        gate: StealGate::Off,
        quantum: StealQuantum::SHIPPED,
        min_reduction: None,
    };

    fn shrink_of(acts: &[Action]) -> Option<(usize, u64)> {
        acts.iter().find_map(|a| match a {
            Action::Shrink { conn, hi } => Some((*conn, *hi)),
            _ => None,
        })
    }

    #[test]
    fn the_default_config_is_the_shipped_one_unless_the_feature_flips_it() {
        let s = Scheduler::with_rules(RuleSet::Released, 1000, vec![src(1.0)], &[1]);
        assert_eq!(s.steal_config(), StealConfig::shipped());
        assert_eq!(StealConfig::default(), StealConfig::letter());
        assert_eq!(StealPolicy::default(), StealPolicy::Bytes);
        assert_eq!(ProfitTest::default(), ProfitTest::Global);
    }

    #[test]
    fn shipped_and_v2_differ_exactly_in_the_idle_rule_and_the_profit_test() {
        let (a, b) = (StealConfig::shipped(), StealConfig::v2());
        assert_eq!((a.idle, a.profit), (StealPolicy::Bytes, ProfitTest::Global));
        assert_eq!((b.idle, b.profit), (StealPolicy::Eta, ProfitTest::Pair));
        assert!(a.divergence && b.divergence);
        assert_eq!((a.deadband_alpha, b.deadband_alpha), (0.0, 0.0));
    }

    #[test]
    fn builders_set_one_switch_and_leave_the_others() {
        let s = Scheduler::with_rules(RuleSet::Released, 1000, vec![src(1.0)], &[1])
            .with_steal_config(StealConfig::shipped());
        let t = s.with_divergence(false);
        assert_eq!(
            t.steal_config(),
            StealConfig {
                divergence: false,
                ..StealConfig::shipped()
            }
        );
        let u = t
            .with_profit_test(ProfitTest::Pair)
            .with_steal_policy(StealPolicy::Off);
        assert_eq!(u.steal_config().profit, ProfitTest::Pair);
        assert_eq!(u.steal_policy(), StealPolicy::Off);
        assert!(!u.steal_config().divergence);
    }

    #[test]
    fn a_nonsense_deadband_alpha_is_zero() {
        for a in [-1.0, f64::NAN, f64::INFINITY, 0.0] {
            let s = Scheduler::with_rules(RuleSet::Released, 1000, vec![src(1.0)], &[1])
                .with_deadband_alpha(a);
            assert_eq!(s.steal_config().deadband_alpha, 0.0, "alpha {a}");
        }
        let s = Scheduler::with_rules(RuleSet::Released, 1000, vec![src(1.0)], &[1])
            .with_deadband_alpha(0.25);
        assert_eq!(s.steal_config().deadband_alpha, 0.25);
    }

    #[test]
    fn profit_test_names_round_trip_and_junk_is_rejected() {
        for p in [ProfitTest::Global, ProfitTest::Pair] {
            assert_eq!(ProfitTest::from_name(p.name()), Some(p));
        }
        assert_eq!(ProfitTest::from_name(" PAIR "), Some(ProfitTest::Pair));
        assert_eq!(ProfitTest::from_name("local"), None);
        assert_eq!(ProfitTest::from_name(""), None);
    }

    #[test]
    fn policy_names_round_trip_and_junk_is_rejected() {
        for p in [StealPolicy::Bytes, StealPolicy::Eta, StealPolicy::Off] {
            assert_eq!(StealPolicy::from_name(p.name()), Some(p));
        }
        assert_eq!(StealPolicy::from_name(" ETA "), Some(StealPolicy::Eta));
        assert_eq!(StealPolicy::from_name("half"), None);
        assert_eq!(StealPolicy::from_name(""), None);
    }

    #[test]
    fn equalising_amount_finishes_both_sides_together() {
        let cases = [
            (100.0, 10.0, 10.0, 0.0, 50.0),
            (100.0, 10.0, 10.0, 2.0, 40.0),
            (100.0, 10.0, 40.0, 0.0, 80.0),
            (100.0, 40.0, 10.0, 0.0, 20.0),
        ];
        for (o, rv, rt, delta, want) in cases {
            let x = equalising_steal(o, rv, rt, delta);
            assert!((x - want).abs() < 1e-9, "o={o} rv={rv} rt={rt}: {x}");
            let (victim_done, taker_done) = ((o - x) / rv, delta + x / rt);
            assert!((victim_done - taker_done).abs() < 1e-9);
        }
    }

    #[test]
    fn equalising_amount_is_clamped_to_what_the_victim_owes() {
        assert_eq!(equalising_steal(10.0, 10.0, 10.0, 5.0), 0.0);
        assert_eq!(equalising_steal(10.0, 10.0, 10.0, 1.0), 0.0);
        assert_eq!(equalising_steal(0.0, 10.0, 10.0, 0.0), 0.0);
        assert_eq!(equalising_steal(100.0, 10.0, 1e18, -1.0), 100.0);
    }

    #[test]
    fn bytes_policy_robs_the_connection_with_the_most_bytes_left() {
        let (s, acts) = idle_steal_scenario(StealPolicy::Bytes);
        let (victim, new_hi) = shrink_of(&acts).expect("the idle connection steals");
        assert_eq!(victim, 0);
        let (_, pos, hi) = s.conn_range(0).unwrap();
        assert_eq!(hi, new_hi);
        let stolen = match acts.last() {
            Some(Action::Request { conn: 2, range }) => range.len(),
            other => panic!("expected conn 2 to request the stolen span: {other:?}"),
        };
        let kept = hi - pos;
        assert!(
            stolen.abs_diff(kept) <= 1,
            "half and half: kept {kept}, stole {stolen}"
        );
        assert_eq!(s.stats.idle_steals, 1);
        assert_eq!(s.stats.repairs, 1);
    }

    #[test]
    fn eta_policy_robs_the_connection_projected_to_finish_last() {
        let (mut s, acts) = idle_steal_scenario(StealPolicy::Eta);
        let (victim, new_hi) = shrink_of(&acts).expect("the idle connection steals");
        assert_eq!(victim, 1, "conn 1 has fewer bytes left but finishes last");
        let (_, pos, hi) = s.conn_range(1).unwrap();
        assert_eq!(hi, new_hi);
        let (rv, rt) = (s.conn_rate(1), s.conn_rate(2));
        let left_after = (new_hi - pos) as f64;
        let stolen = match acts.last() {
            Some(Action::Request { conn: 2, range }) => range.len() as f64,
            other => panic!("expected conn 2 to request the stolen span: {other:?}"),
        };
        let (victim_done, taker_done) = (left_after / rv, 0.05 + stolen / rt);
        assert!(
            (victim_done - taker_done).abs() < 0.01,
            "finishes not equalised: victim {victim_done:.4}s, taker {taker_done:.4}s"
        );
        assert!(
            stolen > 70e6,
            "the taker should carry most of the laggard: {stolen}"
        );
        assert_eq!((s.stats.idle_steals, s.stats.repairs), (1, 1));
        assert!(s.coverage_holds());
        let mut t = 0.8;
        while !s.is_complete() && t < 60.0 {
            t += 0.1;
            for (j, r) in [12e6, 9.97e6, 50e6].into_iter().enumerate() {
                feed(&mut s, j, r, t, 0.1);
            }
            s.tick(t);
            assert!(s.coverage_holds());
        }
        assert!(s.is_complete());
    }

    #[test]
    fn eta_policy_behaves_as_bytes_while_no_victim_has_a_settled_rate() {
        let run = |policy| {
            let sources = vec![src(6.0), src(5.0), src(0.5)];
            let mut s = Scheduler::with_rules(RuleSet::Released, 250_000_000, sources, &[1, 1, 1])
                .with_stall_timeout(30.0)
                .with_steal_config(StealConfig::shipped())
                .with_steal_policy(policy);
            s.tick(0.0);
            let mut acts = Vec::new();
            for step in 1..=2 {
                let t = step as f64 * 0.1;
                feed(&mut s, 0, 12e6, t, 0.1);
                feed(&mut s, 1, 9.97e6, t, 0.1);
                feed(&mut s, 2, 60e6, t, 0.1);
                acts = s.tick(t);
            }
            format!("{acts:?}")
        };
        let bytes = run(StealPolicy::Bytes);
        assert!(bytes.contains("Shrink"), "the scenario must steal: {bytes}");
        assert_eq!(run(StealPolicy::Eta), bytes);
    }

    #[test]
    fn off_policy_makes_no_idle_steal() {
        let (mut s, acts) = idle_steal_scenario(StealPolicy::Off);
        assert!(
            acts.is_empty(),
            "an idle connection must stay idle: {acts:?}"
        );
        assert_eq!(s.stats.repairs, 0);
        let mut t = 0.8;
        while !s.is_complete() && t < 60.0 {
            t += 0.1;
            for (j, r) in [12e6, 9.97e6, 50e6].into_iter().enumerate() {
                feed(&mut s, j, r, t, 0.1);
            }
            let acts = s.tick(t);
            assert!(shrink_of(&acts).is_none());
            assert!(s.coverage_holds());
        }
        assert!(
            s.is_complete(),
            "the transfer must still finish without steals"
        );
        assert_eq!(s.stats.repairs, 0);
    }

    fn laggard_shrinks(config: StealConfig) -> usize {
        let mut s = Scheduler::with_rules(RuleSet::Released, 1_000_000_000, vec![src(9e7)], &[2])
            .with_stall_timeout(30.0)
            .with_steal_config(config);
        s.tick(0.0);
        let mut n = 0;
        for step in 1..=40 {
            let t = step as f64 * 0.1;
            feed(&mut s, 0, 9e7, t, 0.1);
            feed(&mut s, 1, 3e7, t, 0.1);
            n += s
                .tick(t)
                .iter()
                .filter(|a| matches!(a, Action::Shrink { .. }))
                .count();
        }
        n
    }

    #[test]
    fn divergence_off_ignores_a_settled_laggard_that_the_shipped_config_repairs() {
        assert!(laggard_shrinks(StealConfig::shipped()) > 0);
        let off = StealConfig {
            divergence: false,
            ..StealConfig::shipped()
        };
        assert_eq!(laggard_shrinks(off), 0);
    }

    #[test]
    fn the_minimum_reduction_rule_is_off_in_both_named_configurations() {
        assert_eq!(StealConfig::shipped().min_reduction, None);
        assert_eq!(StealConfig::v2().min_reduction, None);
    }

    #[test]
    fn a_small_minimum_reduction_still_repairs_a_settled_laggard() {
        // The laggard's finish falls by seconds, far above max(2 delta, 10 % of
        // its ETA): (R_alpha) with alpha = 0.1 lets the repair through unchanged.
        let shipped = laggard_shrinks(StealConfig::shipped());
        let minred = StealConfig {
            min_reduction: Some(0.1),
            ..StealConfig::shipped()
        };
        assert!(shipped > 0);
        assert_eq!(laggard_shrinks(minred), shipped);
    }

    #[test]
    fn a_minimum_reduction_no_steal_can_meet_refuses_the_repair_and_counts_it() {
        // alpha = 0.99 asks a repair to remove 99 % of the victim's projected
        // finish; an equalising steal between a 3:1 pair cannot, so every repair
        // the shipped rule makes is refused, tick by tick, and counted.
        let config = StealConfig {
            idle: StealPolicy::Off,
            min_reduction: Some(0.99),
            ..StealConfig::shipped()
        };
        let mut s = Scheduler::with_rules(RuleSet::Released, 1_000_000_000, vec![src(9e7)], &[2])
            .with_stall_timeout(30.0)
            .with_steal_config(config);
        s.tick(0.0);
        for step in 1..=40 {
            let t = step as f64 * 0.1;
            feed(&mut s, 0, 9e7, t, 0.1);
            feed(&mut s, 1, 3e7, t, 0.1);
            let acts = s.tick(t);
            assert!(shrink_of(&acts).is_none());
            assert!(s.coverage_holds() && s.liveness_holds());
        }
        assert_eq!(s.stats.repairs, 0);
        assert!(s.stats.min_reduction_refusals > 0, "{:?}", s.stats);
    }

    #[test]
    fn a_nonsense_minimum_reduction_is_off() {
        assert_eq!(
            Scheduler::with_rules(RuleSet::Released, 1_000_000, vec![src(1e6)], &[2])
                .with_min_reduction(Some(f64::NAN))
                .steal_config()
                .min_reduction,
            None
        );
    }

    #[test]
    fn idle_off_still_repairs_a_settled_laggard_by_divergence() {
        let idle_off = StealConfig {
            idle: StealPolicy::Off,
            ..StealConfig::shipped()
        };
        assert!(laggard_shrinks(idle_off) > 0);
    }

    #[test]
    fn off_policy_still_reissues_a_failed_range() {
        let mut s = Scheduler::with_rules(
            RuleSet::Released,
            200_000_000,
            vec![src(1.0), src(1.0)],
            &[1, 1],
        )
        .with_stall_timeout(30.0)
        .with_steal_config(NO_STEALS);
        s.tick(0.0);
        feed(&mut s, 0, 10e6, 0.1, 0.1);
        let (_, pos, hi) = s.conn_range(0).unwrap();
        s.on_conn_error(0, 0.2, 0.0);
        let acts = s.tick(0.3);
        let reissued = acts.iter().find_map(|a| match a {
            Action::Request { range, .. } => Some(*range),
            _ => None,
        });
        let range = reissued.expect("the failed range must be requested again");
        assert_eq!((range.lo, range.hi), (pos, hi));
        assert_eq!(s.stats.repairs, 0);
        assert!(s.coverage_holds());
    }

    #[test]
    fn off_policy_still_reclaims_a_stalled_range() {
        let mut s = Scheduler::with_rules(
            RuleSet::Released,
            200_000_000,
            vec![src(1.0), src(1.0)],
            &[1, 1],
        )
        .with_stall_timeout(1.0)
        .with_steal_config(NO_STEALS);
        s.tick(0.0);
        let mut cancelled = false;
        for step in 1..=60 {
            let t = step as f64 * 0.1;
            feed(&mut s, 1, 10e6, t, 0.1);
            cancelled |= s
                .tick(t)
                .iter()
                .any(|a| matches!(a, Action::Cancel { conn: 0 }));
        }
        assert!(cancelled, "a silent connection must be reclaimed");
        assert_eq!(s.stats.repairs, 0);
        assert!(s.coverage_holds());
    }

    const MB: u64 = 1_000_000;

    struct Stage {
        active: Option<(u64, u64)>,
        pos: u64,
        queued: Option<(u64, u64)>,
        rate: f64,
    }

    fn busy(lo: u64, hi: u64, rate: f64) -> Stage {
        Stage {
            active: Some((lo, hi)),
            pos: lo,
            queued: None,
            rate,
        }
    }

    fn with_queue(mut st: Stage, lo: u64, hi: u64) -> Stage {
        st.queued = Some((lo, hi));
        st
    }

    fn idle(rate: f64) -> Stage {
        Stage {
            active: None,
            pos: 0,
            queued: None,
            rate,
        }
    }

    /// A scheduler in a chosen mid-transfer state: every connection settled at its
    /// stated rate, one source per connection, `held` whatever the ranges leave.
    fn staged(size: u64, delta: f64, stages: &[Stage]) -> Scheduler {
        let one = Source {
            gamma_est: 1.0,
            delta_est: delta,
            ..Default::default()
        };
        let mut s = Scheduler::with_rules(
            RuleSet::Released,
            size,
            vec![one; stages.len()],
            &vec![1; stages.len()],
        )
        .with_stall_timeout(30.0)
        .with_steal_config(StealConfig::shipped());
        s.tick(0.0);
        s.unassigned = IntervalSet::new();
        for (c, st) in s.conns.iter_mut().zip(stages) {
            c.range = st.active.map(|(lo, hi)| Range::new(lo, hi));
            c.pos = st.pos;
            c.queued = st.queued.map(|(lo, hi)| Range::new(lo, hi));
            c.rate_est = st.rate;
            c.detector = crate::detect::CollapseDetector::new();
            if st.rate > 0.0 {
                for _ in 0..5 {
                    c.detector.observe_rate(st.rate);
                }
            }
            c.setup_end = 0.0;
            c.started_at = 0.0;
            c.last_progress = 1.0;
            c.stalled = false;
        }
        let owed: u64 = s.conns.iter().map(|c| c.outstanding()).sum();
        s.held = size - owed;
        assert!(s.coverage_holds());
        s
    }

    const ETA_IDLE_ONLY: StealConfig = StealConfig {
        idle: StealPolicy::Eta,
        divergence: false,
        profit: ProfitTest::Pair,
        deadband_alpha: 0.0,
        gate: StealGate::Off,
        quantum: StealQuantum::SHIPPED,
        min_reduction: None,
    };

    /// Conn 0 owes 20 MB on its active range and 80 MB queued behind it; conn 1
    /// owes 40 MB, all active; conn 2 is idle. All run at 10 MB/s. By active bytes
    /// conn 1 is the laggard; by work owed it is conn 0.
    fn deep_queue_stage() -> Vec<Stage> {
        vec![
            with_queue(busy(0, 20 * MB, 10e6), 20 * MB, 100 * MB),
            busy(100 * MB, 140 * MB, 10e6),
            idle(10e6),
        ]
    }

    #[test]
    fn eta_victim_is_chosen_by_total_work_not_active_bytes() {
        let mut s = staged(160 * MB, 0.05, &deep_queue_stage()).with_steal_config(ETA_IDLE_ONLY);
        let acts = s.tick(1.0);
        let stolen = acts
            .iter()
            .find_map(|a| match a {
                Action::Request { conn: 2, range } => Some(*range),
                _ => None,
            })
            .expect("the idle connection takes work");
        assert!(
            (stolen.hi - 100 * MB) == 0 && stolen.lo > 20 * MB,
            "taken from the tail of conn 0's queue: {stolen:?}"
        );
        assert!(s.conns[1].range == Some(Range::new(100 * MB, 140 * MB)));
        assert!(s.coverage_holds());
    }

    #[test]
    fn the_bytes_rule_robs_the_connection_with_more_active_bytes_in_the_same_state() {
        let mut s = staged(160 * MB, 0.05, &deep_queue_stage()).with_steal_config(StealConfig {
            idle: StealPolicy::Bytes,
            ..ETA_IDLE_ONLY
        });
        let acts = s.tick(1.0);
        assert_eq!(shrink_of(&acts).map(|(v, _)| v), Some(1));
        assert_eq!(s.stats.queue_steals, 0);
    }

    #[test]
    fn a_steal_from_the_queue_leaves_the_active_range_untouched() {
        let mut s = staged(160 * MB, 0.05, &deep_queue_stage()).with_steal_config(ETA_IDLE_ONLY);
        let acts = s.tick(1.0);
        assert_eq!(shrink_of(&acts), None, "a queued range was never requested");
        assert_eq!(s.conn_range(0), Some((0, 0, 20 * MB)));
        let x = equalising_steal(100e6, 10e6, 10e6, 0.05) as u64;
        assert_eq!(x, 49_750_000);
        assert_eq!(s.conns[0].queued, Some(Range::new(20 * MB, 100 * MB - x)));
        assert_eq!(
            acts.last(),
            Some(&Action::Request {
                conn: 2,
                range: Range::new(100 * MB - x, 100 * MB)
            })
        );
        let st = s.stats;
        assert_eq!(
            (
                st.repairs,
                st.idle_steals,
                st.queue_steals,
                st.queue_only_steals,
                st.shrinks
            ),
            (1, 1, 1, 1, 0)
        );
        assert!(s.coverage_holds());
    }

    #[test]
    fn a_steal_that_empties_the_queue_continues_into_the_active_tail() {
        let stages = vec![
            with_queue(busy(0, 60 * MB, 10e6), 60 * MB, 80 * MB),
            busy(80 * MB, 90 * MB, 10e6),
            idle(10e6),
        ];
        let mut s = staged(100 * MB, 0.05, &stages).with_steal_config(ETA_IDLE_ONLY);
        let acts = s.tick(1.0);
        let (victim, new_hi) = shrink_of(&acts).expect("the tail is shrunk");
        assert_eq!(victim, 0);
        let y = 60 * MB - new_hi;
        assert!(y.abs_diff(19_500_000) <= 2, "tail share {y}");
        assert_eq!(s.conns[0].queued, None);
        assert_eq!(
            acts.iter().find_map(|a| match a {
                Action::Request { conn: 2, range } => Some(*range),
                _ => None,
            }),
            Some(Range::new(60 * MB, 80 * MB)),
            "the queued span is requested first"
        );
        assert_eq!(s.conns[2].queued, Some(Range::new(new_hi, 60 * MB)));
        let moved = (20 * MB + y) as f64;
        let (victim_done, taker_done) = ((80e6 - moved) / 10e6, 2.0 * 0.05 + moved / 10e6);
        assert!(
            (victim_done - taker_done).abs() < 1e-6,
            "{victim_done} {taker_done}"
        );
        let st = s.stats;
        assert_eq!(
            (st.queue_steals, st.queue_only_steals, st.shrinks),
            (1, 0, 1)
        );
        assert!(s.coverage_holds() && s.liveness_holds());
    }

    #[test]
    fn a_steal_equal_to_the_whole_queue_takes_the_queue_and_nothing_else() {
        let stages = vec![
            with_queue(busy(0, 50 * MB, 10e6), 50 * MB, 100 * MB),
            busy(100 * MB, 110 * MB, 10e6),
            idle(10e6),
        ];
        let mut s = staged(120 * MB, 0.0, &stages).with_steal_config(ETA_IDLE_ONLY);
        let acts = s.tick(1.0);
        assert_eq!(shrink_of(&acts), None);
        assert!(s.conns[0].queued.map(|q| q.len()).unwrap_or(0) <= 1);
        assert_eq!(s.conn_range(0), Some((0, 0, 50 * MB)));
        assert!(s.coverage_holds());
    }

    #[test]
    fn eta_declines_to_give_a_suspect_taker_anything() {
        let mut s = staged(160 * MB, 0.05, &deep_queue_stage()).with_steal_config(ETA_IDLE_ONLY);
        s.conns[2].detector.mark_dead();
        let acts = s.tick(1.0);
        assert!(acts.is_empty(), "{acts:?}");
        assert_eq!(s.stats.repairs, 0);
    }

    #[test]
    fn eta_does_not_let_a_stale_idle_grade_strand_a_collapsed_victim() {
        // Every connection collapsed at some point, so every idle taker carries a
        // Dead grade from its last range; the victim is Dead too. The stale grades
        // must not veto the steal (replay trace rand_051 never finished).
        let mut s = staged(160 * MB, 0.05, &deep_queue_stage()).with_steal_config(ETA_IDLE_ONLY);
        s.conns[0].detector.mark_dead();
        s.conns[2].detector.mark_dead();
        s.tick(1.0);
        assert_eq!(
            (s.stats.idle_steals, s.stats.idle_ticks_taker_blocked),
            (1, 0)
        );
        assert!(idle_partition_holds(&s));
    }

    #[test]
    fn eta_falls_back_to_the_bytes_rule_while_the_taker_has_no_rate() {
        let mut stages = deep_queue_stage();
        stages[2] = idle(0.0);
        let mut s = staged(160 * MB, 0.05, &stages).with_steal_config(ETA_IDLE_ONLY);
        let acts = s.tick(1.0);
        let (victim, new_hi) = shrink_of(&acts).expect("the bytes rule steals");
        assert_eq!((victim, new_hi), (1, 120 * MB));
        assert_eq!(s.stats.queue_steals, 0);
    }

    #[test]
    fn eta_declines_a_steal_below_the_quantum_even_when_it_would_pay() {
        let stages = vec![
            busy(0, 120_000, 10e6),
            busy(MB, MB + 100_000, 10e6),
            idle(10e6),
        ];
        let x = equalising_steal(120_000.0, 10e6, 10e6, 0.0);
        assert!(x > 0.0 && x < STEAL_QUANTUM as f64, "scenario amount {x}");
        let mut s = staged(2 * MB, 0.0, &stages).with_steal_config(ETA_IDLE_ONLY);
        let acts = s.tick(1.0);
        assert!(acts.is_empty(), "{acts:?}");
        assert_eq!(s.stats.repairs, 0);
    }

    fn idle_partition_holds(s: &Scheduler) -> bool {
        let st = s.stats;
        st.idle_ticks
            == st.idle_steals
                + st.idle_ticks_no_victim
                + st.idle_ticks_taker_blocked
                + st.idle_ticks_declined
                + st.idle_ticks_gated
    }

    #[test]
    fn idle_ticks_with_nothing_busy_to_rob_are_counted_as_no_victim() {
        let stages = vec![
            Stage {
                active: None,
                pos: 0,
                queued: Some((0, 50 * MB)),
                rate: 10e6,
            },
            idle(10e6),
        ];
        let mut s = staged(100 * MB, 0.05, &stages).with_steal_config(ETA_IDLE_ONLY);
        s.conns[0].setup_end = 5.0;
        s.last_tick = Some(0.9);
        s.tick(1.0);
        s.tick(1.1);
        let st = s.stats;
        assert_eq!((st.idle_ticks, st.idle_ticks_no_victim), (2, 2));
        assert_eq!(
            (st.idle_ticks_taker_blocked, st.idle_ticks_declined),
            (0, 0)
        );
        assert!(
            (st.idle_seconds_no_victim - 0.2).abs() < 1e-9,
            "{}",
            st.idle_seconds_no_victim
        );
        assert!(idle_partition_holds(&s));
    }

    #[test]
    fn idle_ticks_while_victims_warm_up_fall_back_to_the_bytes_steal_and_are_not_lost() {
        let mut s = staged(160 * MB, 0.05, &deep_queue_stage()).with_steal_config(ETA_IDLE_ONLY);
        s.conns[0].detector = crate::detect::CollapseDetector::new();
        s.conns[1].detector = crate::detect::CollapseDetector::new();
        s.tick(1.0);
        let st = s.stats;
        assert_eq!((st.idle_ticks, st.idle_steals, st.queue_steals), (1, 1, 0));
        assert!(idle_partition_holds(&s));
    }

    #[test]
    fn idle_ticks_of_a_suspect_or_queued_taker_are_counted_as_taker_blocked() {
        let mut s = staged(160 * MB, 0.05, &deep_queue_stage()).with_steal_config(ETA_IDLE_ONLY);
        s.conns[2].detector.mark_dead();
        s.last_tick = Some(0.9);
        s.tick(1.0);
        assert_eq!(s.stats.idle_ticks_taker_blocked, 1);
        assert!((s.stats.idle_seconds_taker_blocked - 0.1).abs() < 1e-9);

        // The divergence repair hands the idle connection a queued range earlier in
        // the same tick, so at the idle site it holds a queue and is not a taker.
        let both = StealConfig {
            divergence: true,
            ..ETA_IDLE_ONLY
        };
        let mut s = near_tie_state().with_steal_config(both);
        s.tick(1.0);
        let st = s.stats;
        assert_eq!(
            (st.repairs, st.idle_steals, st.idle_ticks_taker_blocked),
            (1, 0, 1)
        );
        assert!(idle_partition_holds(&s));
    }

    #[test]
    fn idle_ticks_of_a_refused_steal_are_counted_as_declined_and_a_steal_is_not_idle_loss() {
        let stages = vec![
            busy(0, 120_000, 10e6),
            busy(MB, MB + 100_000, 10e6),
            idle(10e6),
        ];
        let mut s = staged(2 * MB, 0.0, &stages).with_steal_config(ETA_IDLE_ONLY);
        s.tick(1.0);
        assert_eq!((s.stats.idle_ticks, s.stats.idle_ticks_declined), (1, 1));
        assert!(idle_partition_holds(&s));

        let mut s = staged(160 * MB, 0.05, &deep_queue_stage()).with_steal_config(ETA_IDLE_ONLY);
        s.tick(1.0);
        let st = s.stats;
        assert_eq!((st.idle_ticks, st.idle_steals), (1, 1));
        assert_eq!(
            st.idle_ticks_no_victim + st.idle_ticks_taker_blocked + st.idle_ticks_declined,
            0
        );
    }

    #[test]
    fn a_connection_that_is_not_idle_adds_no_idle_ticks() {
        let stages = vec![busy(0, 10 * MB, 10e6), busy(10 * MB, 20 * MB, 10e6)];
        let mut s = staged(20 * MB, 0.05, &stages).with_steal_config(StealConfig::v2());
        s.tick(1.0);
        s.tick(1.1);
        assert_eq!(s.stats.idle_ticks, 0);
    }

    #[test]
    fn the_pairwise_divergence_repair_sizes_its_steal_by_the_victims_whole_backlog() {
        let config = StealConfig {
            idle: StealPolicy::Off,
            divergence: true,
            profit: ProfitTest::Pair,
            deadband_alpha: 0.0,
            gate: StealGate::Off,
            quantum: StealQuantum::SHIPPED,
            min_reduction: None,
        };
        let mut s = staged(160 * MB, 0.05, &deep_queue_stage()).with_steal_config(config);
        let acts = s.tick(1.0);
        assert_eq!(
            shrink_of(&acts),
            Some((0, 0)),
            "the backlog asks for more than the active range holds, so all of it goes"
        );
        let mut shipped =
            staged(160 * MB, 0.05, &deep_queue_stage()).with_steal_config(StealConfig {
                profit: ProfitTest::Global,
                ..config
            });
        let (_, hi) = shrink_of(&shipped.tick(1.0)).expect("the shipped test repairs here too");
        assert!(hi > 10 * MB, "the active-only amount leaves {hi} bytes");
    }

    #[test]
    fn pair_accepts_equalising_exactly_at_the_margin_and_refuses_nan() {
        assert!(pair_pays(10.0, 4.0, 4.0, 6.0));
        assert!(!pair_pays(10.0, 4.0, 4.0, 6.0001));
        assert!(!pair_pays(10.0, 12.0, 1.0, 0.0));
        assert!(!pair_pays(f64::INFINITY, f64::INFINITY, 1.0, 0.05));
        assert!(!pair_pays(f64::NAN, 1.0, 1.0, 0.05));
        assert!(!pair_pays(10.0, 1.0, f64::NAN, 0.05));
    }

    /// Two laggards on one slow source finish 30 ms apart, with a fast connection
    /// idle. The global test sees a makespan that cannot fall by a setup, because
    /// the other laggard is nearly as late; the pairwise test sees the victim's
    /// own finish fall by seconds.
    fn near_tie_state() -> Scheduler {
        let stages = vec![
            busy(0, 40 * MB, 2e6),
            busy(40 * MB, 79_940_000, 2e6),
            idle(20e6),
        ];
        staged(80 * MB, 0.05, &stages)
    }

    #[test]
    fn the_pairwise_test_serves_a_near_tied_laggard_that_the_global_test_refused() {
        let cfg = |profit| StealConfig {
            idle: StealPolicy::Off,
            divergence: true,
            profit,
            deadband_alpha: 0.0,
            gate: StealGate::Off,
            quantum: StealQuantum::SHIPPED,
            min_reduction: None,
        };
        let mut global = near_tie_state().with_steal_config(cfg(ProfitTest::Global));
        let acts = global.tick(1.0);
        assert_eq!((global.stats.repairs, shrink_of(&acts)), (0, None));

        let mut pair = near_tie_state().with_steal_config(cfg(ProfitTest::Pair));
        let acts = pair.tick(1.0);
        let (victim, _) = shrink_of(&acts).expect("the pairwise test accepts");
        assert_eq!(victim, 0);
        assert_eq!((pair.stats.repairs, pair.stats.idle_steals), (1, 0));
        assert!(pair.coverage_holds() && pair.liveness_holds());
    }

    #[test]
    fn the_relative_deadband_refuses_a_steal_that_gains_less_than_alpha_of_the_makespan() {
        let steals = |alpha: f64| {
            let mut s = staged(160 * MB, 0.05, &deep_queue_stage())
                .with_steal_config(ETA_IDLE_ONLY)
                .with_deadband_alpha(alpha);
            s.tick(1.0);
            s.stats.repairs
        };
        assert_eq!(steals(0.0), 1);
        assert_eq!(steals(0.3), 1);
        assert_eq!(steals(0.9), 0);
    }

    #[test]
    fn the_deadband_never_drops_below_two_setups_once_it_is_on() {
        let s = staged(160 * MB, 0.05, &deep_queue_stage()).with_deadband_alpha(1e-9);
        assert!(s.steal_margin(1.0, 0.05) >= 0.1);
        let off = staged(160 * MB, 0.05, &deep_queue_stage());
        assert_eq!(off.steal_margin(1.0, 0.05), 0.05);
    }

    #[test]
    fn the_projected_makespan_ignores_a_connection_with_no_rate() {
        let mut stages = deep_queue_stage();
        stages[1] = busy(100 * MB, 140 * MB, 0.0);
        let s = staged(160 * MB, 0.05, &stages);
        assert_eq!(s.projected_makespan(), 10.0);
    }

    fn run_staged(mut s: Scheduler, rates: &[f64]) -> (f64, Scheduler, usize) {
        let mut t = 1.0;
        let mut shrinks = 0;
        while !s.is_complete() && t < 120.0 {
            t += 0.02;
            for (j, r) in rates.iter().enumerate() {
                feed(&mut s, j, *r, t, 0.02);
            }
            shrinks += s
                .tick(t)
                .iter()
                .filter(|a| matches!(a, Action::Shrink { .. }))
                .count();
            assert!(s.coverage_holds(), "coverage broke at t={t}");
            assert!(s.liveness_holds(), "livelock at t={t}");
        }
        assert!(s.is_complete(), "no completion by t={t}");
        (t, s, shrinks)
    }

    #[test]
    fn a_victim_holding_active_and_queued_work_is_drained_with_both_invariants_intact() {
        let rates = [10e6, 10e6, 10e6];
        for config in [StealConfig::v2(), ETA_IDLE_ONLY, StealConfig::shipped()] {
            let s = staged(160 * MB, 0.05, &deep_queue_stage()).with_steal_config(config);
            let (_, s, shrinks) = run_staged(s, &rates);
            assert_eq!(s.stats.shrinks as usize, shrinks, "{config:?}");
            let st = s.stats;
            assert!(st.repairs >= st.idle_steals && st.idle_steals >= st.queue_steals);
            assert!(st.queue_steals >= st.queue_only_steals);
            assert!(idle_partition_holds(&s), "{config:?}");
        }
    }

    #[test]
    fn the_eta_idle_rule_alone_finishes_a_deep_queue_near_the_fluid_optimum() {
        let rates = [10e6, 10e6, 10e6];
        let time = |idle| {
            let config = StealConfig {
                idle,
                ..ETA_IDLE_ONLY
            };
            let s = staged(160 * MB, 0.05, &deep_queue_stage()).with_steal_config(config);
            run_staged(s, &rates).0
        };
        let (bytes, eta) = (time(StealPolicy::Bytes), time(StealPolicy::Eta));
        let ideal = 1.0 + 140e6 / 30e6;
        assert!(
            eta < ideal + 0.2,
            "eta {eta:.2}s against an ideal of {ideal:.2}s"
        );
        assert!(eta <= bytes + 0.05, "eta {eta:.2}s vs bytes {bytes:.2}s");
    }

    #[test]
    fn every_switch_combination_still_completes_and_reissues_failed_ranges() {
        for idle in [StealPolicy::Bytes, StealPolicy::Eta, StealPolicy::Off] {
            for divergence in [false, true] {
                for profit in [ProfitTest::Global, ProfitTest::Pair] {
                    let config = StealConfig {
                        idle,
                        divergence,
                        profit,
                        deadband_alpha: 0.0,
                        gate: StealGate::Off,
                        quantum: StealQuantum::SHIPPED,
                        min_reduction: None,
                    };
                    let mut s =
                        staged(160 * MB, 0.05, &deep_queue_stage()).with_steal_config(config);
                    s.on_conn_error(0, 1.0, 0.0);
                    assert!(s.coverage_holds(), "{config:?}");
                    let (_, s, _) = run_staged(s, &[10e6, 10e6, 10e6]);
                    assert!(s.coverage_holds(), "{config:?}");
                }
            }
        }
    }

    const IDLE_ONLY: StealConfig = StealConfig {
        divergence: false,
        ..StealConfig::shipped()
    };

    const DIVERGENCE_ONLY: StealConfig = StealConfig {
        idle: StealPolicy::Off,
        divergence: true,
        profit: ProfitTest::Global,
        deadband_alpha: 0.0,
        gate: StealGate::Off,
        quantum: StealQuantum::SHIPPED,
        min_reduction: None,
    };

    /// Conn 0 owes 40 MB and conn 1 owes 20 MB, both at 10 MB/s; conn 2 is idle.
    /// The whole object is 60 MB at 30 MB/s aggregate, so it projects to finish in
    /// exactly 2 s.
    fn endgame_stage() -> Vec<Stage> {
        vec![
            busy(0, 40 * MB, 10e6),
            busy(40 * MB, 60 * MB, 10e6),
            idle(10e6),
        ]
    }

    fn steals_of(acts: &[Action]) -> usize {
        acts.iter()
            .filter(|a| matches!(a, Action::Shrink { .. }))
            .count()
    }

    #[test]
    fn gate_names_round_trip_and_junk_is_rejected() {
        for g in [StealGate::Off, StealGate::Floor, StealGate::Rem(3.5)] {
            assert_eq!(StealGate::from_name(&g.name()), Some(g));
        }
        assert_eq!(StealGate::from_name(" REM:4 "), Some(StealGate::Rem(4.0)));
        assert_eq!(StealGate::from_name("Floor"), Some(StealGate::Floor));
        for junk in [
            "", "rem", "rem:", "rem:x", "rem:-1", "rem:nan", "rem:inf", "on",
        ] {
            assert_eq!(StealGate::from_name(junk), None, "{junk:?}");
        }
        assert_eq!(StealConfig::shipped().gate, StealGate::Off);
        assert_eq!(StealConfig::v2().gate, StealGate::Off);
    }

    #[test]
    fn rem_gate_withholds_the_idle_steal_while_the_object_is_nearly_done() {
        let steals = |gate| {
            let mut s = staged(60 * MB, 0.5, &endgame_stage())
                .with_steal_config(IDLE_ONLY)
                .with_steal_gate(gate);
            let acts = s.tick(1.0);
            assert!(s.coverage_holds() && idle_partition_holds(&s));
            (steals_of(&acts), s.stats)
        };
        let (open, st) = steals(StealGate::Off);
        assert_eq!((open, st.idle_ticks_gated), (1, 0));
        let (gated, st) = steals(StealGate::Rem(4.0));
        assert_eq!((gated, st.repairs, st.idle_ticks_gated), (0, 0, 1));
        let (open, st) = steals(StealGate::Rem(3.99));
        assert_eq!((open, st.idle_ticks_gated), (1, 0));
    }

    #[test]
    fn rem_gate_withholds_the_divergence_repair_and_counts_it() {
        let stages = vec![
            busy(0, 40 * MB, 1e6),
            busy(40 * MB, 60 * MB, 10e6),
            idle(10e6),
        ];
        let run = |gate| {
            let mut s = staged(60 * MB, 0.5, &stages)
                .with_steal_config(DIVERGENCE_ONLY)
                .with_steal_gate(gate);
            let acts = s.tick(1.0);
            assert!(s.coverage_holds());
            (steals_of(&acts), s.stats)
        };
        assert_eq!(run(StealGate::Off).0, 1);
        let (n, st) = run(StealGate::Rem(1e6));
        assert_eq!((n, st.repairs, st.gated_repair_ticks), (0, 0, 1), "{st:?}");
    }

    #[test]
    fn an_unmeasured_aggregate_rate_leaves_the_rem_gate_open() {
        let stages = vec![busy(0, 40 * MB, 0.0), idle(0.0)];
        let s = staged(40 * MB, 0.5, &stages).with_steal_gate(StealGate::Rem(1e9));
        assert_eq!(s.projected_remaining(1.0), None);
        assert!(!s.gate_withholds(0, 1, 1.0));
    }

    #[test]
    fn floor_gate_needs_the_victim_to_project_past_the_floor() {
        let floor_run = |left: u64, gate| {
            let stages = vec![busy(0, left, 10e6), idle(10e6)];
            let mut s = staged(left, 0.01, &stages)
                .with_steal_config(IDLE_ONLY)
                .with_steal_gate(gate);
            let acts = s.tick(1.0);
            (steals_of(&acts), s.stats.idle_ticks_gated)
        };
        assert_eq!(floor_run(2 * MB, StealGate::Off), (1, 0));
        assert_eq!(floor_run(2 * MB, StealGate::Floor), (0, 1));
        assert_eq!(floor_run(3 * MB, StealGate::Floor), (1, 0));
    }

    #[test]
    fn floor_gate_allows_one_steal_per_nearly_done_connection() {
        let stages = vec![busy(0, 800_000, 1e6), idle(10e6), idle(10e6)];
        let run = |gate| {
            let mut s = staged(800_000, 0.01, &stages)
                .with_steal_config(IDLE_ONLY)
                .with_steal_gate(gate);
            let acts = s.tick(1.0);
            assert!(s.coverage_holds() && idle_partition_holds(&s));
            (steals_of(&acts), s.stats.idle_ticks_gated)
        };
        assert_eq!(run(StealGate::Off), (2, 0));
        assert_eq!(run(StealGate::Floor), (1, 1));
    }

    #[test]
    fn a_stalled_range_is_reissued_whatever_the_gate_says() {
        for gate in [StealGate::Rem(1e9), StealGate::Floor] {
            let mut s = Scheduler::with_rules(RuleSet::Released, 4 * MB, vec![src(1e6)], &[2])
                .with_stall_timeout(1.0)
                .with_steal_gate(gate);
            let mut acts = s.tick(0.0);
            let mut now = 0.0;
            while !s.is_complete() && now < 60.0 {
                now += 0.02;
                if let Some((_, pos, _)) = s.conn_range(1) {
                    s.on_bytes_at(1, pos, 20_000, now, 0.02);
                }
                acts = s.tick(now);
                assert!(s.coverage_holds() && s.liveness_holds());
            }
            assert!(s.is_complete(), "{gate:?}: stopped at {}", s.bytes_held());
            assert!(s.stats.reclaims >= 1, "{gate:?}");
            drop(acts);
        }
    }

    /// Two busy connections, the slow one holding most of the object. The repair's
    /// taker is the fast one, still busy, so the stolen range waits in its queue slot
    /// until its own range ends.
    #[test]
    fn a_stolen_range_waits_in_a_busy_takers_queue_with_both_invariants_intact() {
        let size = 100 * MB;
        let rates = [8e6, 1e6];
        let mut s =
            Scheduler::with_rules(RuleSet::Released, size, vec![src(1e6), src(1e6)], &[1, 1])
                .with_stall_timeout(30.0)
                .with_steal_config(StealConfig {
                    idle: StealPolicy::Off,
                    ..StealConfig::shipped()
                });
        let dt = 0.02;
        let mut now = 0.0;
        let mut queued_at = None;
        let mut pending = 0u32;
        let mut stolen = None;
        let mut started_stolen = false;
        let mut steps = 0;
        s.tick(now);
        while !s.is_complete() && steps < 20_000 {
            for (j, r) in rates.iter().enumerate() {
                feed(&mut s, j, *r, now, dt);
            }
            now += dt;
            steps += 1;
            let acts = s.tick(now);
            assert!(s.coverage_holds(), "coverage broke at t={now}");
            assert!(s.liveness_holds(), "livelock at t={now}");
            if stolen.is_none() {
                if let Some(q) = s.conns[0].queued {
                    assert!(
                        s.conns[0].busy(),
                        "the taker must be busy for this scenario"
                    );
                    let (victim, new_hi) = shrink_of(&acts).expect("the victim is shrunk");
                    assert_eq!((victim, new_hi), (1, q.lo));
                    assert_eq!(s.conn_range(1).map(|r| r.2), Some(q.lo));
                    stolen = Some(q);
                    queued_at = Some(steps);
                }
                continue;
            }
            let q = stolen.unwrap();
            if !started_stolen {
                let begins = acts
                    .iter()
                    .any(|a| matches!(a, Action::Request { conn: 0, range } if *range == q));
                if begins {
                    started_stolen = true;
                    assert_eq!(s.conns[0].queued, None);
                } else {
                    pending += 1;
                    assert_eq!(
                        s.conns[0].queued,
                        Some(q),
                        "queue slot changed while pending"
                    );
                    assert_eq!(
                        s.stats.repairs, 1,
                        "a second repair landed on a taker with a queue"
                    );
                    assert!(
                        !acts.iter().any(|a| matches!(a, Action::Request { range, .. } if range.lo < q.hi && q.lo < range.hi)),
                        "the stolen span was requested twice: {acts:?}"
                    );
                    assert!(!s.unassigned_is_empty() || s.unassigned_total() == 0);
                }
            }
        }
        assert!(
            queued_at.is_some(),
            "no repair ever queued behind a busy taker"
        );
        assert!(
            pending >= 10,
            "queued range left after only {pending} ticks"
        );
        assert!(started_stolen, "the queued range was never started");
        assert!(s.is_complete());
    }

    #[test]
    fn an_idle_connection_blocked_by_the_active_limit_is_not_an_eligible_taker() {
        let stages = vec![busy(0, 80 * MB, 1e6), idle(10e6)];
        let mut s = staged(80 * MB, 0.05, &stages).with_steal_config(StealConfig::shipped());
        s.set_active_limit(1);
        assert_eq!(s.pick_victim_taker(1.0), None);
        for k in 0..50 {
            let acts = s.tick(1.0 + k as f64 * 0.02);
            assert!(acts.is_empty(), "{acts:?}");
        }
        assert_eq!((s.stats.repairs, s.stats.requests), (0, 2));
        assert_eq!(
            s.stats.idle_ticks, 0,
            "a blocked connection is not at the steal site"
        );
        s.set_active_limit(2);
        assert_eq!(s.pick_victim_taker(2.0), Some((0, 1)));
        let acts = s.tick(2.0);
        assert_eq!(shrink_of(&acts).map(|(victim, _)| victim), Some(0));
        let handed = s.conns[1]
            .queued
            .expect("the repair queued a span on conn 1");
        let acts = s.tick(2.02);
        assert!(acts.contains(&Action::Request {
            conn: 1,
            range: handed
        }));
        assert_eq!(s.stats.repairs, 1);
        assert!(s.coverage_holds() && s.liveness_holds());
    }

    #[test]
    fn lowering_the_active_limit_mid_run_stops_new_takers_without_dropping_work() {
        let stages = vec![
            busy(0, 40 * MB, 1e6),
            busy(40 * MB, 60 * MB, 10e6),
            idle(10e6),
        ];
        let mut s = staged(60 * MB, 0.05, &stages).with_steal_config(StealConfig::shipped());
        s.set_active_limit(2);
        let acts = s.tick(1.0);
        assert!(!acts
            .iter()
            .any(|a| matches!(a, Action::Request { conn: 2, .. })));
        assert_eq!(s.pick_victim_taker(1.02), Some((0, 1)));
        assert!(s.coverage_holds() && s.liveness_holds());
    }

    #[test]
    fn quantum_names_round_trip_and_junk_is_rejected() {
        for q in [StealQuantum::Adaptive, StealQuantum::Fixed(4096)] {
            assert_eq!(StealQuantum::from_name(&q.name()), Some(q));
        }
        assert_eq!(
            StealQuantum::from_name(" AUTO "),
            Some(StealQuantum::Adaptive)
        );
        assert_eq!(
            StealQuantum::from_name(" 4096 "),
            Some(StealQuantum::Fixed(4096))
        );
        for junk in ["", "0", "-1", "4k", "1.5", "auto2"] {
            assert_eq!(StealQuantum::from_name(junk), None, "{junk:?}");
        }
        assert_eq!(StealQuantum::SHIPPED, StealQuantum::Fixed(STEAL_QUANTUM));
        assert_eq!(StealConfig::shipped().quantum, StealQuantum::SHIPPED);
        assert_eq!(StealConfig::v2().quantum, StealQuantum::SHIPPED);
    }

    #[test]
    fn the_adaptive_quantum_scales_with_the_object_and_stays_in_bounds() {
        let q = StealQuantum::Adaptive;
        assert_eq!(q.bytes(1_000_000, 4), 4096, "floor");
        assert_eq!(q.bytes(8_000_000, 4), 31_250);
        assert_eq!(q.bytes(1_000_000_000, 4), STEAL_QUANTUM, "ceiling");
        assert_eq!(q.bytes(0, 0), 4096, "no connections is one");
        assert_eq!(StealQuantum::Fixed(7).bytes(1 << 40, 8), 7);
    }

    /// 60 kB left on the victim: below the 64 KiB quantum, above a 4 KiB one.
    fn residue_stage() -> Vec<Stage> {
        vec![busy(0, 60_000, 1e6), idle(10e6)]
    }

    #[test]
    fn a_residue_below_the_shipped_quantum_is_stolen_once_the_quantum_is_lowered() {
        let steals = |config: StealConfig, quantum| {
            let mut s = staged(60_000, 0.001, &residue_stage())
                .with_steal_config(config)
                .with_steal_quantum(quantum);
            let acts = s.tick(1.0);
            assert!(s.coverage_holds() && s.liveness_holds());
            (steals_of(&acts), s.quantum())
        };
        for config in [IDLE_ONLY, DIVERGENCE_ONLY, ETA_IDLE_ONLY] {
            assert_eq!(
                steals(config, StealQuantum::SHIPPED),
                (0, STEAL_QUANTUM),
                "{config:?}"
            );
            assert_eq!(
                steals(config, StealQuantum::Fixed(4096)),
                (1, 4096),
                "{config:?}"
            );
            assert_eq!(
                steals(config, StealQuantum::Adaptive),
                (1, 4096),
                "{config:?}"
            );
        }
    }

    #[test]
    fn a_lowered_quantum_still_refuses_what_is_below_it() {
        let mut s = staged(60_000, 0.001, &residue_stage())
            .with_steal_config(IDLE_ONLY)
            .with_steal_quantum(StealQuantum::Fixed(40_000));
        assert_eq!(
            steals_of(&s.tick(1.0)),
            0,
            "half of 60 kB is 30 kB, under 40 kB"
        );
    }

    #[test]
    fn the_quantum_leaves_the_opening_share_alone() {
        let make = |quantum| {
            Scheduler::with_rules(RuleSet::Released, 8 * MB, vec![src(1e6)], &[4])
                .with_active_limit(2)
                .with_steal_quantum(quantum)
        };
        let (a, b) = (make(StealQuantum::SHIPPED), make(StealQuantum::Fixed(4096)));
        assert_eq!(a.share_for(1, 0), b.share_for(1, 0));
    }

    #[test]
    fn a_new_request_clears_the_steal_ties_of_the_connection_that_makes_it() {
        let stages = vec![busy(0, 800_000, 1e6), idle(10e6)];
        let mut s = staged(800_000, 0.01, &stages)
            .with_steal_config(IDLE_ONLY)
            .with_steal_gate(StealGate::Floor);
        s.tick(1.0);
        assert_eq!((s.conns[0].steal_ties, s.conns[1].steal_ties), (1, 1));
        s.start(1, Range::new(0, 10), 2.0);
        assert_eq!((s.conns[0].steal_ties, s.conns[1].steal_ties), (1, 0));
    }

    // ---- sched6: rate-scaled quantum and late-bound (top-up) queued steals ----

    #[test]
    fn the_rate_quantum_is_two_setups_of_the_victims_rate_within_its_bounds() {
        let stages = vec![
            busy(0, 10 * MB, 125e3),
            busy(10 * MB, 20 * MB, 5e6),
            busy(20 * MB, 30 * MB, 1e3),
        ];
        let s = staged(30 * MB, 0.05, &stages).with_steal_quantum(StealQuantum::Rate);
        assert_eq!(s.quantum_for(0), 12_500, "2 * 0.05 s * 125 kB/s");
        assert_eq!(
            s.quantum_for(1),
            STEAL_QUANTUM,
            "a fast victim keeps the shipped quantum"
        );
        assert_eq!(s.quantum_for(2), ADAPTIVE_QUANTUM_MIN, "floor");
        assert_eq!(s.quantum(), STEAL_QUANTUM);
        let shipped = staged(30 * MB, 0.05, &stages);
        assert_eq!(shipped.quantum_for(0), STEAL_QUANTUM);
        assert_eq!(StealQuantum::from_name("rate"), Some(StealQuantum::Rate));
        assert_eq!(StealQuantum::Rate.name(), "rate");
    }

    /// 100 kB left on a connection that has collapsed to 125 kB/s is 0.8 s of
    /// tail. Half of it is below the shipped 64 KiB quantum, so the shipped rule
    /// leaves it; the rate quantum (12.5 kB here) lets an idle fast connection
    /// take it.
    #[test]
    fn a_collapsed_connections_residue_is_stolen_under_the_rate_quantum_only() {
        let steals = |config: StealConfig, quantum| {
            let mut s = staged(100_000, 0.05, &[busy(0, 100_000, 125e3), idle(5e6)])
                .with_steal_config(config)
                .with_steal_quantum(quantum);
            let acts = s.tick(1.0);
            assert!(s.coverage_holds() && s.liveness_holds());
            steals_of(&acts)
        };
        // The bytes rule halves, and half of the residue is below the shipped quantum.
        assert_eq!(steals(IDLE_ONLY, StealQuantum::SHIPPED), 0);
        for config in [IDLE_ONLY, ETA_IDLE_ONLY] {
            assert_eq!(steals(config, StealQuantum::Rate), 1, "{config:?}");
        }
    }

    /// The victim keeps slowing after a steal has been queued behind a busy
    /// taker. Without late binding the queued range keeps the size it had when
    /// it was queued; with it, the range grows in place (shrinks of the victim,
    /// no request) until the taker issues it, and the one request the taker
    /// makes covers the grown range.
    fn slowing_victim_run(topup: bool) -> (Scheduler, u64, u64, Option<Range>) {
        let size = 100 * MB;
        let mut s =
            Scheduler::with_rules(RuleSet::Released, size, vec![src(1e6), src(1e6)], &[1, 1])
                .with_stall_timeout(30.0)
                .with_steal_config(StealConfig {
                    idle: StealPolicy::Off,
                    ..StealConfig::shipped()
                })
                .with_topup(topup);
        let dt = 0.02;
        let mut now = 0.0;
        let (mut first, mut requested) = (None, None);
        let mut repairs_while_pending = 0;
        let mut steps = 0;
        s.tick(now);
        while !s.is_complete() && steps < 40_000 {
            // conn 1 delivers 1 MB/s until the first steal is queued, then 0.2 MB/s
            let victim_rate = if first.is_some() { 0.2e6 } else { 1e6 };
            feed(&mut s, 0, 8e6, now, dt);
            feed(&mut s, 1, victim_rate, now, dt);
            now += dt;
            steps += 1;
            let acts = s.tick(now);
            assert!(s.coverage_holds(), "coverage broke at t={now}");
            assert!(s.liveness_holds(), "livelock at t={now}");
            if first.is_none() {
                first = s.conns[0].queued;
                continue;
            }
            if requested.is_none() {
                if let Some(q) = s.conns[0].queued {
                    assert_eq!(
                        q.hi,
                        first.unwrap().hi,
                        "a queued steal only grows downwards"
                    );
                    assert!(q.lo <= first.unwrap().lo);
                    assert_eq!(
                        s.conn_range(1).map(|r| r.2),
                        Some(q.lo),
                        "victim and queue stay contiguous"
                    );
                    repairs_while_pending = repairs_while_pending.max(s.stats.repairs);
                }
                for a in &acts {
                    if let Action::Request { conn: 0, range } = a {
                        requested = Some(*range);
                    }
                }
            }
        }
        assert!(s.is_complete());
        let first = first.expect("a repair was queued behind the busy taker");
        assert_eq!(
            repairs_while_pending, 1,
            "no second steal while the slot was held"
        );
        (
            s,
            first.len(),
            requested.expect("the queued range was issued").len(),
            requested,
        )
    }

    #[test]
    fn late_binding_grows_a_queued_steal_in_place_and_issues_it_as_one_request() {
        let (off, first_off, issued_off, _) = slowing_victim_run(false);
        assert_eq!(off.stats.topups, 0);
        assert_eq!(
            issued_off, first_off,
            "without late binding the queued size is frozen"
        );
        let (on, first_on, issued_on, _) = slowing_victim_run(true);
        assert!(on.stats.topups >= 1, "{:?}", on.stats);
        assert!(
            issued_on > first_on,
            "the queued steal did not grow: {first_on} -> {issued_on}"
        );
        assert!(
            on.stats.repairs <= off.stats.repairs,
            "late binding must not add requests: {} vs {}",
            on.stats.repairs,
            off.stats.repairs
        );
        assert!(on.stats.shrinks >= on.stats.repairs + on.stats.topups);
    }

    #[test]
    fn late_binding_is_off_unless_asked_for() {
        let s = Scheduler::with_rules(RuleSet::Released, 10 * MB, vec![src(1e6)], &[1]);
        assert!(!s.topup() || std::env::var("HYDRA_STEAL_TOPUP").is_ok());
        assert!(s.with_topup(true).topup());
    }

    /// A connection at 2.5 MB/s collapses to one 64 KiB read every 0.5 s (131 kB/s).
    /// Two seconds later the arrival-clocked estimate has seen four samples and is
    /// still several times too high; the wall-clocked one has followed the change.
    #[test]
    fn the_wall_clocked_estimator_follows_a_collapse_that_arrives_sparsely() {
        let est_after = |clocked: bool| {
            let mut s = Scheduler::with_rules(RuleSet::Released, 400 * MB, vec![src(1e6)], &[1])
                .with_stall_timeout(30.0)
                .with_clocked_rates(clocked);
            let dt = 0.02;
            let mut now = 0.0;
            s.tick(now);
            for _ in 0..200 {
                feed(&mut s, 0, 2.5e6, now, dt);
                now += dt;
                s.tick(now);
            }
            let before = s.conn_rate(0);
            assert!((before - 2.5e6).abs() < 0.1e6, "{before}");
            for step in 1..=100 {
                now += dt;
                if step % 25 == 0 {
                    let pos = s.conn_range(0).unwrap().1;
                    s.on_bytes_at(0, pos, 65_536, now, 0.5);
                }
                s.tick(now);
            }
            s.conn_rate(0)
        };
        let (arrival, clock) = (est_after(false), est_after(true));
        assert!(arrival > 0.6e6, "arrival-clocked estimate {arrival}");
        assert!(clock < 0.3e6, "wall-clocked estimate {clock}");
        assert!(clock > 0.1e6, "wall-clocked estimate undershoots: {clock}");
    }

    /// A slow connection delivers batches at irregular intervals of 0.1 to 0.5 s.
    /// The wall-clocked estimator of sched6 takes every 0.2 s of silence as a
    /// sample of zero and its estimate swings; with gap-scaled samples it stays
    /// near the mean, and it still follows a collapse.
    #[test]
    fn gap_scaled_samples_are_steady_on_a_bursty_stream_and_follow_a_collapse() {
        let run = |gap: bool| {
            let mut s = Scheduler::with_rules(RuleSet::Released, 400 * MB, vec![src(1e6)], &[1])
                .with_stall_timeout(60.0)
                .with_clocked_rates(true)
                .with_gap_scaled_samples(gap);
            let dt = 0.02;
            let mut now = 0.0;
            s.tick(now);
            let pattern = [5usize, 25, 10, 20, 15];
            let (mut lo, mut hi) = (f64::INFINITY, 0.0f64);
            let (mut k, mut since) = (0usize, 0usize);
            for step in 1..=3000 {
                now += dt;
                since += 1;
                if since == pattern[k % pattern.len()] {
                    let pos = s.conn_range(0).unwrap().1;
                    s.on_bytes_at(0, pos, 6_000, now, since as f64 * dt);
                    since = 0;
                    k += 1;
                }
                s.tick(now);
                if step > 1000 {
                    lo = lo.min(s.conn_rate(0));
                    hi = hi.max(s.conn_rate(0));
                }
            }
            for _ in 0..300 {
                now += dt;
                s.tick(now);
            }
            (lo, hi, s.conn_rate(0))
        };
        let mean = 5.0 * 6_000.0 / 1.5;
        let (lo, hi, after) = run(true);
        let (lo0, hi0, _) = run(false);
        assert!(
            hi / lo < 0.85 * (hi0 / lo0),
            "gap-scaled {lo}..{hi}, fixed window {lo0}..{hi0}"
        );
        assert!(
            lo > 0.8 * mean && hi < 1.2 * mean,
            "gap-scaled estimate ranges over {lo}..{hi}"
        );
        assert!(
            after < 0.35 * mean,
            "gap-scaled estimate after the collapse: {after}"
        );
    }

    #[test]
    fn the_two_estimators_agree_on_a_steady_stream() {
        let est = |clocked: bool| {
            let mut s = Scheduler::with_rules(RuleSet::Released, 400 * MB, vec![src(1e6)], &[1])
                .with_stall_timeout(30.0)
                .with_clocked_rates(clocked);
            let mut now = 0.0;
            s.tick(now);
            for _ in 0..300 {
                feed(&mut s, 0, 3e6, now, 0.02);
                now += 0.02;
                s.tick(now);
            }
            s.conn_rate(0)
        };
        assert!(
            (est(false) - est(true)).abs() < 1e3,
            "{} vs {}",
            est(false),
            est(true)
        );
    }

    /// Under (R_alpha) a top-up never leaves its taker above (1 - alpha) of the
    /// victim's projected finish before it.
    #[test]
    fn a_top_up_under_the_reduction_rule_keeps_the_taker_below_the_next_threshold() {
        let alpha = 0.1;
        let mut s = Scheduler::with_rules(
            RuleSet::Released,
            100 * MB,
            vec![src(1e6), src(1e6)],
            &[1, 1],
        )
        .with_stall_timeout(30.0)
        .with_steal_config(StealConfig {
            idle: StealPolicy::Off,
            min_reduction: Some(alpha),
            ..StealConfig::shipped()
        })
        .with_topup(true);
        let dt = 0.02;
        let (mut now, mut checked, mut steps, mut queued_once) = (0.0, 0, 0, false);
        s.tick(now);
        while !s.is_complete() && steps < 40_000 {
            // conn 1 delivers 1 MB/s until the first steal is queued, then 0.2 MB/s
            let victim_rate = if queued_once { 0.2e6 } else { 1e6 };
            feed(&mut s, 0, 8e6, now, dt);
            feed(&mut s, 1, victim_rate, now, dt);
            now += dt;
            steps += 1;
            let victim_before = s.conns[1].eta();
            let topups = s.stats.topups;
            s.tick(now);
            queued_once |= s.conns[0].queued.is_some();
            if s.stats.topups > topups {
                let taker = s.conns[0].eta();
                assert!(
                    taker <= (1.0 - alpha) * victim_before + 1e-6,
                    "{taker} vs {victim_before}"
                );
                checked += 1;
            }
        }
        assert!(s.is_complete());
        assert!(checked > 0, "the run made no top-up");
    }

    /// A connection that was fast when it took a queued steal and then collapses
    /// must not be left to request it: with late binding an idle connection takes
    /// the reservation over, and the transfer does not wait for the slow one.
    #[test]
    fn a_reservation_on_a_collapsed_connection_is_taken_over() {
        let run = |late: bool| {
            let mut s = Scheduler::with_rules(
                RuleSet::Released,
                60 * MB,
                vec![src(1e6), src(1e6), src(1e6)],
                &[1, 1, 1],
            )
            .with_stall_timeout(60.0)
            .with_topup(late);
            let dt = 0.02;
            let (mut now, mut steps, mut collapsed, mut rebinds) = (0.0, 0, false, 0);
            s.tick(now);
            while !s.is_complete() && steps < 60_000 {
                // conn 0 is fast until it holds a queued steal, then collapses;
                // conn 1 is slow throughout (the first victim); conn 2 is fast.
                collapsed |= s.conns[0].queued.is_some();
                feed(&mut s, 0, if collapsed { 0.05e6 } else { 6e6 }, now, dt);
                feed(&mut s, 1, 0.5e6, now, dt);
                feed(&mut s, 2, 4e6, now, dt);
                now += dt;
                steps += 1;
                s.tick(now);
                assert!(s.coverage_holds(), "coverage broke at t={now}");
                rebinds = s.stats.rebinds + s.stats.queue_only_steals;
            }
            assert!(s.is_complete(), "late={late}: not complete");
            assert!(collapsed, "late={late}: conn 0 never held a queued steal");
            (now, rebinds)
        };
        let (plain, _) = run(false);
        let (late, moved) = run(true);
        assert!(moved > 0, "no reservation was moved");
        assert!(
            late < plain,
            "late binding {late}s is not faster than {plain}s"
        );
    }

    /// Conn 1 collapses, is relieved of its range and goes idle with the collapsed
    /// rate as its estimate; its path then recovers. Without probing it declines
    /// every steal and its capacity stays unused; with probing it is found again.
    #[test]
    fn an_idle_connection_whose_path_recovered_is_found_by_a_probe() {
        let run = |probe: bool| {
            let mut s = Scheduler::with_rules(
                RuleSet::Released,
                400 * MB,
                vec![src(1e6), src(1e6)],
                &[1, 1],
            )
            .with_stall_timeout(60.0)
            .with_idle_probe(probe);
            let dt = 0.02;
            let (mut now, mut steps) = (0.0, 0);
            s.tick(now);
            while !s.is_complete() && steps < 60_000 {
                // conn 1: 4 MB/s, 0.05 MB/s from 1 s to 6 s, then 6 MB/s
                let r1 = if now < 1.0 {
                    4e6
                } else if now < 6.0 {
                    0.05e6
                } else {
                    6e6
                };
                feed(&mut s, 0, 6e6, now, dt);
                feed(&mut s, 1, r1, now, dt);
                now += dt;
                steps += 1;
                s.tick(now);
                assert!(s.coverage_holds(), "coverage broke at t={now}");
            }
            assert!(s.is_complete(), "probe={probe}: not complete");
            (now, s.stats.probes)
        };
        let (plain, none) = run(false);
        let (probed, probes) = run(true);
        assert_eq!(none, 0);
        assert!(
            probed <= plain + 1e-9,
            "probing {probed}s is slower than {plain}s"
        );
        let _ = probes;
    }

    // ---- sched7: the recent victim rate ----

    /// One 64 KiB write every 0.5 s is 131 kB/s. A single 0.2 s sample of it is
    /// zero most of the time; the rate over the last four samples is within one
    /// write per window (64 KiB / 0.8 s) of the truth at every tick.
    #[test]
    fn the_recent_rate_is_within_one_write_of_a_sparse_stream() {
        let mut s = Scheduler::with_rules(RuleSet::Released, 400 * MB, vec![src(1e6)], &[1])
            .with_stall_timeout(30.0)
            .with_clocked_rates(true);
        let dt = 0.02;
        let mut now = 0.0;
        s.tick(now);
        for _ in 0..100 {
            feed(&mut s, 0, 2.5e6, now, dt);
            now += dt;
            s.tick(now);
        }
        assert!((s.conns[0].rate_recent().unwrap() - 2.5e6).abs() < 0.05e6);
        let truth = 65_536.0 / 0.5;
        let slack = 65_536.0 / (RECENT_SAMPLES as f64 * RATE_WINDOW);
        let (mut lowest_single, mut checked) = (f64::INFINITY, 0);
        for step in 1..=250 {
            now += dt;
            if step % 25 == 0 {
                let pos = s.conn_range(0).unwrap().1;
                s.on_bytes_at(0, pos, 65_536, now, 0.5);
            }
            s.tick(now);
            if step > 60 {
                let recent = s.conns[0].rate_recent().unwrap();
                assert!(
                    (recent - truth).abs() <= slack + 1.0,
                    "step {step}: {recent}"
                );
                lowest_single = lowest_single.min(s.conns[0].rate_last);
                checked += 1;
            }
        }
        assert!(checked > 100);
        assert!(
            lowest_single <= 1.0,
            "a single sample reads zero: {lowest_single}"
        );
    }

    /// The window is empty after the estimate is reset, and a steal is then
    /// sized on the average alone.
    #[test]
    fn the_recent_rate_needs_a_full_window() {
        let mut s = Scheduler::with_rules(RuleSet::Released, 400 * MB, vec![src(1e6)], &[1])
            .with_stall_timeout(30.0)
            .with_clocked_rates(true);
        let mut now = 0.0;
        s.tick(now);
        for _ in 0..30 {
            feed(&mut s, 0, 2.5e6, now, 0.02);
            now += 0.02;
            s.tick(now);
        }
        assert!(
            s.conns[0].rate_recent().is_none(),
            "three samples are not a window"
        );
        for _ in 0..20 {
            feed(&mut s, 0, 2.5e6, now, 0.02);
            now += 0.02;
            s.tick(now);
        }
        assert!(s.conns[0].rate_recent().is_some());
        assert!(!s.recent_victim_rate() || std::env::var("HYDRA_VICTIM_RATE").is_ok());
        assert!(s.with_recent_victim_rate(true).recent_victim_rate());
    }

    /// Two connections on two sources; the second collapses to one 64 KiB write
    /// every 0.5 s. Sized on the latest single sample the first divergence steal
    /// takes nearly everything and leaves the slow path with no work; sized on
    /// the recent rate, and followed by late binding while the stolen range is
    /// still queued, it leaves the slow connection what it can deliver.
    #[test]
    fn a_sparse_victim_keeps_what_it_can_deliver_under_the_recent_rate() {
        let kept = |recent: bool| {
            let mut s = Scheduler::with_rules(
                RuleSet::Released,
                64 * MB,
                vec![src(1e6), src(1e6)],
                &[1, 1],
            )
            .with_stall_timeout(30.0)
            .with_steal_quantum(StealQuantum::Rate)
            .with_clocked_rates(true)
            .with_topup(true)
            .with_low_victim_rate(!recent)
            .with_recent_victim_rate(recent);
            let dt = 0.02;
            let mut now = 0.0;
            s.tick(now);
            for _ in 0..50 {
                feed(&mut s, 0, 2.5e6, now, dt);
                feed(&mut s, 1, 2.5e6, now, dt);
                now += dt;
                s.tick(now);
            }
            let mut step = 0;
            while s.stats.repairs == 0 && step < 500 {
                step += 1;
                feed(&mut s, 0, 2.5e6, now, dt);
                now += dt;
                if step % 25 == 0 {
                    let pos = s.conn_range(1).unwrap().1;
                    s.on_bytes_at(1, pos, 65_536, now, 0.5);
                }
                s.tick(now);
            }
            assert!(s.stats.repairs > 0, "no divergence steal");
            // The steal waits behind the busy taker; give late binding three
            // seconds to follow the estimates before reading what the victim kept.
            for _ in 0..150 {
                step += 1;
                feed(&mut s, 0, 2.5e6, now, dt);
                now += dt;
                if step % 25 == 0 {
                    if let Some((_, pos, _)) = s.conn_range(1) {
                        s.on_bytes_at(1, pos, 65_536, now, 0.5);
                    }
                }
                s.tick(now);
            }
            let Some((_, pos, hi)) = s.conn_range(1) else {
                return (0.0, s.conns[0].outstanding() as f64 / 2.5e6);
            };
            let taker_eta = s.conns[0].outstanding() as f64 / 2.5e6;
            ((hi - pos) as f64, taker_eta)
        };
        let (low, _) = kept(false);
        let (recent, taker_eta) = kept(true);
        eprintln!("kept: low {low} recent {recent} taker eta {taker_eta}");
        let truth = 65_536.0 / 0.5;
        assert!(
            recent >= 0.5 * truth * taker_eta,
            "recent keeps {recent} for {taker_eta} s"
        );
        assert!(
            recent <= 1.6 * truth * taker_eta,
            "recent keeps {recent} for {taker_eta} s"
        );
        assert!(
            low < 0.1 * truth * taker_eta,
            "the single sample keeps {low}"
        );
    }

    /// A fast connection holds the most bytes (100 kB, 20 ms of work) and a slow
    /// one holds fewer (80 kB at 100 kB/s: 0.8 s). The shipped idle steal asks
    /// only the connection with most bytes and is turned away, so the transfer
    /// waits 0.8 s for the slow tail; with the latest-finisher fallback the idle
    /// connection halves the slow tail.
    #[test]
    fn an_idle_connection_falls_back_to_the_latest_finisher() {
        let steal = |latest: bool| {
            let mut s = staged(
                180_000,
                0.05,
                &[
                    busy(0, 100_000, 5e6),
                    busy(100_000, 180_000, 100e3),
                    idle(5e6),
                ],
            )
            .with_steal_config(IDLE_ONLY)
            .with_steal_quantum(StealQuantum::Rate)
            .with_idle_latest(latest);
            let acts = s.tick(1.0);
            assert!(s.coverage_holds() && s.liveness_holds());
            (steals_of(&acts), s.conn_range(1).map(|r| r.2))
        };
        assert_eq!(steal(false), (0, Some(180_000)));
        assert_eq!(
            steal(true),
            (1, Some(140_000)),
            "half of the slow tail moved"
        );
        // An idle connection of about the slow one's own rate is not sent to it.
        let mut s = staged(
            180_000,
            0.05,
            &[
                busy(0, 100_000, 5e6),
                busy(100_000, 180_000, 100e3),
                idle(150e3),
            ],
        )
        .with_steal_config(IDLE_ONLY)
        .with_steal_quantum(StealQuantum::Rate)
        .with_idle_latest(true);
        assert_eq!(steals_of(&s.tick(1.0)), 0);
        assert!(
            !staged(1, 0.05, &[idle(1.0)]).idle_latest()
                || std::env::var("HYDRA_IDLE_VICTIM").is_ok()
        );
    }

    /// A slow connection has 0.3 s of work left (37.5 kB at 125 kB/s) and the
    /// setup time is 95 ms: half of it is below what the halving rule will move,
    /// so the released rule and the sched7 fallback wait out the 0.3 s. The
    /// equalising share (finish together 0.105 s from now) saves 0.195 s, more
    /// than one setup time, and is taken; a remainder of 0.18 s is not worth it,
    /// and a taker of about the victim's rate is not sent to it.
    #[test]
    fn a_fast_idle_connection_takes_the_equalising_share_of_a_slow_tail() {
        let run = |left: u64, taker_rate: f64, equal: bool, latest: bool| {
            let mut s = staged(
                1_000_000,
                0.095,
                &[busy(1_000_000 - left, 1_000_000, 125e3), idle(taker_rate)],
            )
            .with_steal_config(IDLE_ONLY)
            .with_steal_quantum(StealQuantum::Rate)
            .with_idle_latest(latest)
            .with_idle_equal(equal);
            let acts = s.tick(1.0);
            assert!(s.coverage_holds() && s.liveness_holds());
            (steals_of(&acts), s.conn_range(0).map(|r| r.2))
        };
        assert_eq!(run(37_500, 2.5e6, false, false).0, 0, "released rule");
        assert_eq!(run(37_500, 2.5e6, false, true).0, 0, "sched7 fallback");
        let (n, hi) = run(37_500, 2.5e6, true, false);
        assert_eq!(n, 1);
        // victim keeps 125 kB/s * (0.095 + 37.5k/2.5M) / 1.05 = 13.1 kB
        let kept = hi.unwrap() - (1_000_000 - 37_500);
        assert!(
            (12_500..13_700).contains(&kept),
            "the victim keeps {kept} bytes"
        );
        assert_eq!(
            run(23_000, 2.5e6, true, false).0,
            0,
            "0.18 s is below (2 + lambda) setup times"
        );
        assert_eq!(
            run(37_500, 200e3, true, false).0,
            0,
            "a taker of about the same rate"
        );
        // Above four setup times the equalising share replaces the half.
        let (n, hi) = run(125_000, 2.5e6, true, false);
        let kept = hi.unwrap() - (1_000_000 - 125_000);
        assert!(
            n == 1 && (16_000..18_500).contains(&kept),
            "the victim keeps {kept} bytes"
        );
        assert!(
            !staged(1, 0.05, &[idle(1.0)]).idle_equal()
                || std::env::var("HYDRA_IDLE_VICTIM").is_ok()
        );
    }

    /// A fast connection holds 5 MB active and a 6 MB reservation; a slow
    /// connection on another source, emptied earlier, is idle. Halving never
    /// pays for it and the sched9 share is for fast takers only, so its capacity
    /// was lost. Under `idle_share` it takes the tail of the reservation, sized
    /// so that both finish together; the active range is not touched. A sibling
    /// of the holder (same source) at the same slow rate takes nothing, and a
    /// taker whose own bytes arrive in bursts takes less.
    #[test]
    fn a_slow_idle_connection_takes_its_share_of_a_reservation() {
        let run = |share: bool, sibling: bool, own_gap: f64| {
            let mut s = staged(
                20 * MB,
                0.1,
                &[
                    with_queue(busy(0, 5 * MB, 2.5e6), 5 * MB, 11 * MB),
                    idle(0.5e6),
                ],
            )
            .with_steal_config(IDLE_ONLY)
            .with_steal_quantum(StealQuantum::Rate)
            .with_sure_victim_rate(true)
            .with_idle_equal(true)
            .with_idle_share(share);
            if sibling {
                s.conns[1].source = s.conns[0].source;
            }
            s.conns[1].gap_ring = [own_gap; RECENT_SAMPLES];
            s.conns[1].recent_n = RECENT_SAMPLES;
            let acts = s.tick(1.0);
            assert!(s.coverage_holds() && s.liveness_holds());
            let shrunk = acts.iter().any(|a| matches!(a, Action::Shrink { .. }));
            let taken = s.conns[1].range.map(|r| (r.lo, r.hi));
            let requests = acts
                .iter()
                .filter(|a| matches!(a, Action::Request { conn: 1, .. }))
                .count();
            (
                requests,
                shrunk,
                taken,
                s.conns[0].queued.map(|q| q.len()).unwrap_or(0),
            )
        };
        assert_eq!(
            run(false, false, 0.0).0,
            0,
            "sched9: a slow taker is turned away"
        );
        let (n, shrunk, taken, kept) = run(true, false, 0.0);
        assert!(
            n == 1 && !shrunk,
            "one request, no shrink of the active range"
        );
        let (lo, hi) = taken.unwrap();
        assert_eq!(hi, 11 * MB, "the tail of the reservation");
        // both finish together: 0.1 + x / 0.5 = (11 MB - x) / 2.5  =>  x = 1.79 MB
        let x = (hi - lo) as f64;
        assert!((1.70e6..1.90e6).contains(&x), "the share is {x} bytes");
        assert_eq!(kept, 6 * MB - (hi - lo));
        let (taker_end, holder_end) = (0.1 + x / 0.5e6, (11.0 * MB as f64 - x) / 2.5e6);
        assert!(
            (taker_end - holder_end).abs() < 0.05,
            "{taker_end} against {holder_end}"
        );
        assert_eq!(
            run(true, true, 0.0).0,
            0,
            "a sibling of the same rate adds no capacity"
        );
        // a taker whose bytes arrive every 0.5 s is certain of them 0.5 s later
        let (n, _, taken, _) = run(true, false, 0.5);
        let (lo, hi) = taken.unwrap();
        assert!(
            n == 1 && ((hi - lo) as f64) < x - 150e3,
            "a bursty taker takes less: {}",
            hi - lo
        );
        assert!(
            !staged(1, 0.05, &[idle(1.0)]).idle_share()
                || std::env::var("HYDRA_IDLE_VICTIM").is_ok()
        );
    }

    /// Without a reservation the share comes from the tail of the active range
    /// of the connection that finishes last, also when that connection is the
    /// faster one; and near the end of a transfer a slow connection declines.
    #[test]
    fn a_slow_idle_connection_takes_its_share_of_an_active_range() {
        let run = |left: u64| {
            let mut s = staged(
                20 * MB,
                0.1,
                &[busy(20 * MB - left, 20 * MB, 2.5e6), idle(0.5e6)],
            )
            .with_steal_config(IDLE_ONLY)
            .with_steal_quantum(StealQuantum::Rate)
            .with_idle_share(true);
            let acts = s.tick(1.0);
            assert!(s.coverage_holds() && s.liveness_holds());
            (
                steals_of(&acts),
                s.conns[1].range.map(|r| r.hi - r.lo).unwrap_or(0),
            )
        };
        // 10 MB at 2.5 MB/s is 4 s: x = 2.5 MB/s * (4 - 0.1) / 6 = 1.625 MB
        let (n, x) = run(10 * MB);
        assert!(
            n == 1 && (1_550_000..1_800_000).contains(&x),
            "{n} steal of {x} bytes"
        );
        // 1.5 MB is 0.6 s, below (2 + 5) setup times of 0.1 s: not worth a request
        assert_eq!(run(1_500_000), (0, 0));
    }

    /// Bytes that arrive in 64 KiB writes every 0.52 s (125 kB/s). The victim
    /// has 21 kB left: at the mean rate that is 0.17 s, below what an equalising
    /// steal needs at a 95 ms setup, but the bytes arrive only with the next
    /// write, up to 0.52 s away. Counting one gap, the idle connection takes the
    /// whole remainder; and a divergence steal leaves the victim one gap less.
    #[test]
    fn a_bursty_victim_keeps_only_what_it_is_certain_to_deliver() {
        let run = |sure: bool, gap: f64| {
            let mut s = staged(
                1_000_000,
                0.095,
                &[busy(1_000_000 - 21_210, 1_000_000, 125e3), idle(2.5e6)],
            )
            .with_steal_config(IDLE_ONLY)
            .with_steal_quantum(StealQuantum::Rate)
            .with_sure_victim_rate(sure)
            .with_idle_equal(true);
            // the last four samples of the victim each saw a gap of `gap` seconds
            s.conns[0].gap_ring = [gap; RECENT_SAMPLES];
            s.conns[0].recent = [(26_000.0, 0.208); RECENT_SAMPLES];
            s.conns[0].recent_n = RECENT_SAMPLES;
            let acts = s.tick(1.0);
            assert!(s.coverage_holds() && s.liveness_holds());
            let kept = s.conns[0].range.map(|r| r.hi - s.conns[0].pos).unwrap_or(0);
            (steals_of(&acts), kept)
        };
        assert_eq!(
            run(false, 0.52),
            (0, 21_210),
            "at the mean rate 0.17 s is not worth a request"
        );
        assert_eq!(
            run(true, 0.52),
            (1, 0),
            "the remainder arrives with the next write, up to 0.52 s away"
        );
        assert_eq!(
            run(true, 0.01),
            (0, 21_210),
            "a smooth stream is treated as before"
        );
        // The gap is measured from arrivals and from the silence still running.
        let mut s = staged(1_000_000, 0.095, &[busy(0, 1_000_000, 125e3)]);
        s.on_bytes(0, 65_536, 1.52, 0.52);
        assert!((s.conns[0].longest_gap(1.6) - 0.52).abs() < 1e-9);
        assert!((s.conns[0].longest_gap(2.3) - 0.78).abs() < 1e-9);
    }

    /// A bursty victim has 220 bytes left: the last write brought all but these.
    /// They arrive with its next write, up to 0.52 s away, so a request for them
    /// saves time although it carries almost nothing. The share is tested in
    /// time and has no floor in bytes; the sched9 form declined below 4 KiB.
    #[test]
    fn the_last_bytes_of_a_bursty_victim_are_worth_a_request() {
        let run = |share: bool, gap: f64| {
            let mut s = staged(
                1_000_000,
                0.1,
                &[busy(1_000_000 - 220, 1_000_000, 125e3), idle(2.5e6)],
            )
            .with_steal_config(IDLE_ONLY)
            .with_steal_quantum(StealQuantum::Rate)
            .with_sure_victim_rate(true)
            .with_idle_equal(true)
            .with_idle_share(share);
            s.conns[0].gap_ring = [gap; RECENT_SAMPLES];
            s.conns[0].recent = [(26_000.0, 0.208); RECENT_SAMPLES];
            s.conns[0].recent_n = RECENT_SAMPLES;
            let acts = s.tick(1.0);
            assert!(s.coverage_holds() && s.liveness_holds());
            let kept = s.conns[0].range.map(|r| r.hi - s.conns[0].pos).unwrap_or(0);
            (steals_of(&acts), kept)
        };
        assert_eq!(run(false, 0.52), (0, 220), "sched9: below the 4 KiB floor");
        assert_eq!(
            run(true, 0.52),
            (1, 0),
            "0.52 s of waiting against 0.1 s of setup"
        );
        assert_eq!(
            run(true, 0.05),
            (0, 220),
            "a smooth victim delivers them sooner than a request would"
        );
    }

    /// A probe that the quantum would push past the prober's own hold is not made.
    #[test]
    fn a_probe_never_exceeds_the_probers_hold() {
        let stages = [busy(0, 100 * MB, 5e6), idle(2e3)];
        let mut s = staged(100 * MB, 0.05, &stages).with_idle_probe(true);
        s.conns[1].last_progress = 0.0;
        s.conns[1].probe_wait = 1.0;
        let plan = s.probe_steal(1, 60.0);
        assert!(
            plan.is_none(),
            "64 KiB at 2 kB/s is 33 s, far past the 2 s hold: {plan:?}"
        );
    }

    /// sched12: where the prober's own hold leaves no probe, the blind probe takes
    /// two rate windows at the victim's rate; a prober whose own rate carries the
    /// least piece is left to the probe of sched6.
    #[test]
    fn a_blind_probe_is_sized_by_the_victim() {
        let stages = [busy(0, 100 * MB, 5e6), idle(2e3)];
        let mut s = staged(100 * MB, 0.05, &stages).with_idle_probe(true);
        s.conns[1].last_progress = 0.0;
        assert!(s.probe_steal(1, 60.0).is_none());
        let plan = s.blind_probe_steal(1, 60.0).expect("a blind probe");
        assert_eq!(
            (plan.victim, plan.from_queue, plan.from_tail),
            (0, 0, 2_000_000)
        );

        let stages = [busy(0, 100 * MB, 5e6), idle(1e6)];
        let mut s = staged(100 * MB, 0.05, &stages).with_idle_probe(true);
        s.conns[1].last_progress = 0.0;
        assert!(
            s.blind_probe_steal(1, 60.0).is_none(),
            "its own rate carries a probe"
        );
    }

    /// sched12: the piece comes from the victim's queued range when it has one, so
    /// that no request of the victim is cut short for it.
    #[test]
    fn a_blind_probe_takes_from_the_queue_first() {
        let stages = [
            with_queue(busy(0, 40 * MB, 5e6), 40 * MB, 100 * MB),
            idle(2e3),
        ];
        let mut s = staged(100 * MB, 0.05, &stages).with_idle_probe(true);
        s.conns[1].last_progress = 0.0;
        let plan = s.blind_probe_steal(1, 60.0).expect("a blind probe");
        assert_eq!(
            (plan.victim, plan.from_queue, plan.from_tail),
            (0, 2_000_000, 0)
        );
    }

    /// sched12: none near the end of the transfer, where a path that is back could
    /// no longer use what the probe tells.
    #[test]
    fn no_blind_probe_in_the_last_holds() {
        let stages = [busy(0, 4 * MB, 5e6), idle(2e3)];
        let mut s = staged(4 * MB, 0.05, &stages).with_idle_probe(true);
        s.conns[1].last_progress = 0.0;
        // 4 MB at 5 MB/s is 0.84 s; twice (0.4 s + 0.05 s) is 0.9 s.
        assert!(s.blind_probe_steal(1, 60.0).is_none());
        let stages = [busy(0, 5 * MB, 5e6), idle(2e3)];
        let mut s = staged(5 * MB, 0.05, &stages).with_idle_probe(true);
        s.conns[1].last_progress = 0.0;
        assert!(s.blind_probe_steal(1, 60.0).is_some());
    }

    /// sched12: the switch issues the probe, the divergence repair leaves the
    /// piece alone while its hold lasts and then cuts it back to what a laggard
    /// keeps, and the path has no second probe while it holds that rest.
    #[test]
    fn a_blind_probe_is_held_then_cut_back() {
        let run = |blind: bool| {
            let stages = [busy(0, 100 * MB, 5e6), idle(2e3)];
            let mut s = staged(100 * MB, 0.05, &stages)
                .with_steal_quantum(StealQuantum::Rate)
                .with_clocked_rates(true)
                .with_idle_probe(true)
                .with_blind_probe(blind);
            s.conns[1].last_progress = 0.0;
            let (mut now, dt) = (2.0f64, 0.02f64);
            let (mut whole_at, mut cut_at) = (None, None);
            while now < 9.0 {
                s.tick(now);
                s.on_bytes(0, (5e6 * dt) as u64, now, dt);
                assert!(s.coverage_holds() && s.liveness_holds());
                let owed = s.conns[1].outstanding();
                if owed == 2_000_000 {
                    whole_at = Some(now);
                } else if s.stats.blind_probes == 1 && cut_at.is_none() {
                    cut_at = Some((now, owed));
                }
                now += dt;
            }
            (s.stats.blind_probes, s.stats.probes, whole_at, cut_at)
        };
        assert_eq!(
            run(false),
            (0, 0, None, None),
            "without the switch there is no probe"
        );
        let (blind, probes, whole_at, cut_at) = run(true);
        assert_eq!((blind, probes), (1, 1));
        let whole = whole_at.expect("the probe is two windows at the victim's rate");
        assert!(
            whole >= 4.0,
            "untouched for its hold of 2 s and a setup: {whole}"
        );
        let (t, rest) = cut_at.expect("then it is a laggard like any other");
        assert!(t < 5.0 && rest < 100_000, "cut back at {t} to {rest} bytes");
    }

    /// sched12: a path that delivered bytes after a counted silence does not wait
    /// for its probe; one that did not waits a second.
    #[test]
    fn a_path_that_woke_probes_at_once() {
        let stages = [busy(0, 100 * MB, 5e6), idle(2e3)];
        let mut s = staged(100 * MB, 0.05, &stages).with_idle_probe(true);
        s.conns[1].last_progress = 59.9;
        assert!(
            s.blind_probe_steal(1, 60.0).is_none(),
            "idle for 0.1 s only"
        );
        s.conns[1].woke = true;
        assert!(s.blind_probe_steal(1, 60.0).is_some());
    }

    /// sched12: a path that is back is measured by its probe: the first sample
    /// replaces the stale estimate, and the wait for the first byte is no part of it.
    #[test]
    fn a_blind_probe_restarts_the_estimate() {
        let stages = [busy(0, 100 * MB, 5e6), idle(2e3)];
        let mut s = staged(100 * MB, 0.05, &stages)
            .with_steal_quantum(StealQuantum::Rate)
            .with_clocked_rates(true)
            .with_idle_probe(true)
            .with_blind_probe(true);
        s.conns[1].last_progress = 0.0;
        let (mut now, dt) = (2.0f64, 0.02f64);
        while now < 4.0 {
            s.tick(now);
            s.on_bytes(0, (5e6 * dt) as u64, now, dt);
            // The path delivers nothing for a second, then 4 MB/s.
            if now >= 3.0 && s.conns[1].busy() {
                s.on_bytes(
                    1,
                    (4e6 * dt) as u64,
                    now,
                    if now < 3.0 + dt { 1.0 } else { dt },
                );
            }
            assert!(s.coverage_holds() && s.liveness_holds());
            now += dt;
        }
        let r = s.conns[1].rate_est;
        assert!((3.5e6..4.5e6).contains(&r), "estimate after the probe: {r}");
        assert!(s.stats.idle_steals >= 2, "and the path takes work again");
        assert!(
            s.stats.blind_probes <= 2,
            "without probing over and over: {}",
            s.stats.blind_probes
        );
    }

    // ------------------------------------------------------------- sched13

    /// Two sources. Source 0 has connection 0, receiving at 5 MB/s with `rem0`
    /// seconds of its range left, and connection 1, a further stream that
    /// holds nothing. Source 1 has connection 2 at `rate2` (latest sample
    /// `last2`) with 40 MB left. Setup 0.2 s.
    fn early_stage(mode: u8, rem0: f64, rate2: f64, last2: f64) -> Scheduler {
        let one = Source {
            gamma_est: 1.0,
            delta_est: 0.2,
            ..Default::default()
        };
        let size = 100_000_000u64;
        let mut s = Scheduler::with_rules(RuleSet::Released, size, vec![one; 2], &[2, 1])
            .with_stall_timeout(30.0)
            .with_steal_config(StealConfig::shipped())
            .with_divergence(false)
            .with_idle_equal(true)
            .with_idle_share(true)
            .with_early_issue(mode);
        s.tick(0.0);
        s.unassigned = IntervalSet::new();
        let left0 = (5.0e6 * rem0) as u64;
        let stages = [
            (
                Some((0u64, 50_000_000u64)),
                50_000_000 - left0,
                5.0e6,
                5.0e6,
            ),
            (None, 0, 0.0, 0.0),
            (Some((50_000_000, 100_000_000)), 60_000_000, rate2, last2),
        ];
        for (c, (range, pos, rate, last)) in s.conns.iter_mut().zip(stages) {
            c.range = range.map(|(lo, hi)| Range::new(lo, hi));
            c.pos = pos;
            c.queued = None;
            c.rate_est = rate;
            c.rate_last = last;
            c.detector = crate::detect::CollapseDetector::new();
            if rate > 0.0 {
                for _ in 0..5 {
                    c.detector.observe_rate(rate);
                }
            }
            c.setup_end = 0.0;
            c.started_at = 0.0;
            c.last_progress = 1.0;
            c.stalled = false;
        }
        let owed: u64 = s.conns.iter().map(|c| c.outstanding()).sum();
        s.held = size - owed;
        assert!(s.coverage_holds());
        s.last_tick = Some(0.98);
        s
    }

    #[test]
    fn early_issue_is_off_unless_asked_for() {
        let one = Source::default();
        let s = Scheduler::with_rules(RuleSet::Released, 1000, vec![one], &[1]);
        assert!(s.early_issue() == 0 || std::env::var("HYDRA_EARLY_ISSUE").is_ok());
        assert_eq!(s.with_early_issue(7).early_issue(), 3);
    }

    #[test]
    fn early_issue_starts_one_connection_per_source() {
        let one = Source {
            gamma_est: 1.0,
            delta_est: 0.05,
            ..Default::default()
        };
        let requests = |mode: u8| {
            let mut s =
                Scheduler::with_rules(RuleSet::Released, 8_000_000, vec![one.clone(); 2], &[2, 2])
                    .with_stall_timeout(30.0)
                    .with_early_issue(mode);
            let acts = s.tick(0.0);
            assert!(s.coverage_holds());
            assert!(s.unassigned_is_empty());
            acts.iter()
                .filter_map(|a| match a {
                    Action::Request { conn, range } => Some((*conn, range.len())),
                    _ => None,
                })
                .collect::<Vec<_>>()
        };
        assert_eq!(requests(0).len(), 4);
        let early = requests(1);
        assert_eq!(early.iter().map(|r| r.0).collect::<Vec<_>>(), vec![0, 2]);
        assert_eq!(early.iter().map(|r| r.1).sum::<u64>(), 8_000_000);
    }

    #[test]
    fn early_issue_requests_the_share_one_setup_before_the_free_time() {
        // 0.2 s of the running range left, setup 0.2 s: the first byte of the
        // further stream is due when connection 0 is free.
        let mut s = early_stage(1, 0.2, 0.25e6, 0.25e6);
        let acts = s.tick(1.0);
        let want = equalising_steal(40.0e6, 0.25e6, 5.0e6, 0.2) as u64;
        assert!(acts.contains(&Action::Request {
            conn: 1,
            range: Range::new(100_000_000 - want, 100_000_000)
        }));
        assert!(acts.contains(&Action::Shrink {
            conn: 2,
            hi: 100_000_000 - want
        }));
        assert_eq!((s.stats.early_issues, s.stats.idle_steals), (1, 1));
        assert!((s.stats.early_hidden - 0.2).abs() < 1e-9);
        assert_eq!(
            s.conns[1].rate_est, 5.0e6,
            "the stream starts with its source's estimate"
        );
        assert!(s.coverage_holds());
        // Connection 0 is not disturbed, and nothing more is issued while both run.
        assert!(s.conns[0].busy());
        assert!(s.tick(1.02).is_empty());
    }

    #[test]
    fn early_issue_leaves_a_further_stream_idle_until_then() {
        let mut s = early_stage(1, 0.5, 0.25e6, 0.25e6);
        assert!(
            s.tick(1.0).is_empty(),
            "0.5 s left is more than a setup and a tick"
        );
        assert_eq!(
            (s.stats.early_issues, s.stats.idle_steals, s.stats.requests),
            (0, 0, 2)
        );
        // With the switch off the same connection takes the ordinary idle steal.
        let mut off = early_stage(0, 0.5, 0.25e6, 0.25e6);
        off.conns[1].rate_est = 5.0e6;
        assert!(!off.tick(1.0).is_empty());
        assert_eq!(off.stats.idle_steals, 1);
    }

    #[test]
    fn early_issue_gate_waits_for_an_estimate_that_is_still_moving() {
        // Estimate 1 MB/s, latest sample 0.25 MB/s: off by a factor of four, over
        // a horizon of seconds, against 0.2 s of setup to hide.
        let mut s = early_stage(2, 0.2, 1.0e6, 0.25e6);
        assert!(s.tick(1.0).is_empty());
        assert_eq!((s.stats.early_issues, s.stats.early_waits), (0, 1));
        // The same state without the gate issues.
        let mut on = early_stage(1, 0.2, 1.0e6, 0.25e6);
        assert!(!on.tick(1.0).is_empty());
        // An estimate that agrees with its latest sample passes the gate.
        let mut settled = early_stage(2, 0.2, 0.25e6, 0.25e6);
        assert!(!settled.tick(1.0).is_empty());
        assert_eq!(
            (settled.stats.early_issues, settled.stats.early_waits),
            (1, 0)
        );
        // An under-estimate idles the victim's source, the slow one: it costs
        // less by the ratio of the two rates, and a small one passes.
        let mut under = early_stage(2, 0.2, 0.25e6, 0.26e6);
        assert!(!under.tick(1.0).is_empty());
    }

    #[test]
    fn early_issue_interval_takes_a_narrow_span_and_waits_for_a_wide_one() {
        let ring = |s: &mut Scheduler, rates: [f64; 4]| {
            for (slot, r) in s.conns[2].recent.iter_mut().zip(rates) {
                *slot = (r * 0.2, 0.2);
            }
            s.conns[2].recent_n = RECENT_SAMPLES;
            s.conns[2].recent_at = 0;
        };
        // Three samples from before a cut and one after it: the rate may be
        // anything from 0.25 to 5 MB/s, and no share is safe against both.
        let mut wide = early_stage(3, 0.2, 3.8e6, 0.25e6);
        ring(&mut wide, [5.0e6, 5.0e6, 5.0e6, 0.25e6]);
        assert!(wide.tick(1.0).is_empty());
        assert_eq!((wide.stats.early_issues, wide.stats.early_waits), (0, 1));
        // Four samples that agree: issued, and sized with their rate although
        // the average still says four times as much.
        let mut narrow = early_stage(3, 0.2, 1.0e6, 0.25e6);
        ring(&mut narrow, [0.25e6; 4]);
        let acts = narrow.tick(1.0);
        assert_eq!(
            (narrow.stats.early_issues, narrow.stats.early_waits),
            (1, 0)
        );
        let taken = |acts: &[Action]| {
            acts.iter()
                .find_map(|a| match a {
                    Action::Request { range, .. } => Some(range.len()),
                    _ => None,
                })
                .unwrap()
        };
        let mut on = early_stage(1, 0.2, 1.0e6, 0.25e6);
        ring(&mut on, [0.25e6; 4]);
        let ungated = on.tick(1.0);
        let mut exact = early_stage(1, 0.2, 0.25e6, 0.25e6);
        ring(&mut exact, [0.25e6; 4]);
        let right = exact.tick(1.0);
        assert!(taken(&acts) > taken(&ungated));
        assert_eq!(taken(&acts), taken(&right));
        // A latest sample below the three before it may straddle a step: the
        // range is extended by as much again, here to below zero, and the
        // rule waits although the four samples lie within 5 to 1.9 MB/s.
        let mut falling = early_stage(3, 0.2, 3.4e6, 1.9e6);
        ring(&mut falling, [5.0e6, 5.0e6, 5.0e6, 1.9e6]);
        let (lo, hi) = falling.conns[2].rate_span().unwrap();
        assert!(lo < 0.0 && (hi - 5.0e6).abs() < 1.0);
        assert!(falling.tick(1.0).is_empty());
        let mut noise = early_stage(3, 0.2, 5.0e6, 4.9e6);
        ring(&mut noise, [5.0e6, 5.1e6, 5.0e6, 4.9e6]);
        let (lo, hi) = noise.conns[2].rate_span().unwrap();
        assert!((lo - 4.8e6).abs() < 1.0 && (hi - 5.1e6).abs() < 1.0);
        ring(&mut noise, [5.0e6, 5.1e6, 4.9e6, 5.3e6]);
        let (lo, hi) = noise.conns[2].rate_span().unwrap();
        assert!((lo - 4.9e6).abs() < 1.0 && (hi - 5.5e6).abs() < 1.0);
        // Fewer than four samples: nothing is known about the span.
        let mut young = early_stage(3, 0.2, 0.25e6, 0.25e6);
        assert!(young.tick(1.0).is_empty());
        assert_eq!(young.stats.early_waits, 1);
    }

    #[test]
    fn sched15_gate_divergence_is_that_of_proposition_2() {
        // A share sized with twice the victim's rate: the victim finishes
        // `eps * H * (a + b) / (a + b^)` after the taker.
        let (a, b, est, y, lead) = (5.0e6, 0.25e6, 0.5e6, 4.0e6, 0.2);
        let x = equalising_steal(y, est, a, lead);
        assert!(x > 0.0 && x < y);
        let eps = (est - b) / b;
        let h = (y + a * lead) / (a + b);
        let d = gate_divergence(y, x, lead, a, b);
        assert!((d - eps * h * (a + b) / (a + est)).abs() < 1e-9);
        // sched14 tested `eps * horizon * (a + b) / (a + b^)` with `horizon`
        // the taker's finish, which is smaller by that factor once more.
        let horizon = lead + x / a;
        assert!((d - eps * horizon).abs() < 1e-9);
        assert!(eps * horizon * (a + b) / (a + est) < d);
        // An exact estimate leaves the two finishes together.
        let x = equalising_steal(y, b, a, lead);
        assert!(gate_divergence(y, x, lead, a, b).abs() < 1e-9);
    }

    #[test]
    fn sched15_an_idle_connection_sizes_with_the_estimate_of_its_source() {
        // Connection 0 has delivered its range at 5 MB/s; connection 1 of the
        // same source has never delivered; connection 2 is another source.
        let mut s = early_stage(0, 0.2, 0.25e6, 0.25e6).with_sched15(false);
        s.conns[0].range = None;
        assert_eq!(s.taker_rate(1, 1.0), 0.0);
        let mut s = s.with_sched15(true);
        assert!(s.sched15());
        assert_eq!(s.taker_rate(1, 1.0), 5.0e6);
        assert_eq!(s.taker_rate(0, 1.0), 5.0e6);
        assert_eq!(s.taker_rate(2, 1.0), 0.25e6);
        // An estimate of its own that is older gives way to the one of the
        // connection that delivered last, and not the other way round.
        s.conns[1].rate_est = 1.0e6;
        s.conns[1].last_progress = 0.5;
        assert_eq!(s.taker_rate(1, 1.0), 5.0e6);
        assert_eq!(s.taker_rate(0, 1.0), 5.0e6);
        // A sibling that is receiving lends nothing.
        s.conns[0].range = Some(Range::new(0, 50_000_000));
        s.conns[0].pos = 1;
        assert_eq!(s.taker_rate(1, 1.0), 1.0e6);
    }

    #[test]
    fn sched16_the_test_of_an_idle_steal_uses_the_estimate_that_sizes_it() {
        // Connection 0 is free and the victim holds 0.5 MB. Its average says
        // 2 MB/s, its last four samples 0.25 MB/s. At the average the share
        // saves 0.04 s and is declined; at the capped estimate, with which
        // the share is sized in either case, it saves 1.7 s.
        let stage = |on: bool| {
            let mut s = early_stage(0, 0.2, 2.0e6, 0.25e6)
                .with_recent_victim_rate(true)
                .with_sched16(on);
            for slot in s.conns[2].recent.iter_mut() {
                *slot = (0.25e6 * 0.2, 0.2);
            }
            s.conns[2].recent_n = RECENT_SAMPLES;
            s.conns[2].recent_at = 0;
            let done = s.conns[0].range.unwrap().hi - s.conns[0].pos;
            s.conns[0].pos = s.conns[0].range.unwrap().hi;
            let moved = 100_000_000 - 500_000 - s.conns[2].pos;
            s.conns[2].pos += moved;
            s.held += done + moved;
            assert!(s.coverage_holds());
            s
        };
        let mut off = stage(false);
        assert!(!off.sched16());
        assert!(off.tick(1.0).is_empty());
        assert_eq!(off.stats.idle_steals, 0);
        let mut on = stage(true);
        let acts = on.tick(1.0);
        assert_eq!(on.stats.idle_steals, 1);
        let x = acts
            .iter()
            .find_map(|a| match a {
                Action::Request { range, .. } => Some(range.len()),
                _ => None,
            })
            .unwrap();
        // (0.5e6 / 0.25e6 - 0.2) / (1 / 0.25e6 + 1 / 5e6)
        assert!((x as f64 - 428_571.0).abs() < 2.0);
    }

    /// sched16: two connections of one mirror, one delivering 6 MB at 5 MB/s
    /// and one idle with the same estimate, and a source that is back.
    #[test]
    fn sched16_the_projection_of_a_probe_counts_the_connections_that_deliver() {
        let state = |on: bool| {
            let stages = [busy(0, 6 * MB, 5e6), idle(5e6), idle(2e3)];
            let mut s = staged(6 * MB, 0.05, &stages)
                .with_idle_probe(true)
                .with_sched16(on);
            s.conns[2].last_progress = 0.0;
            s
        };
        // 6 MB at 5 MB/s is 1.2 s, and at the sum of the estimates 0.6 s; a
        // probe asks for twice (0.4 s + 0.05 s), 0.9 s.
        let off = state(false);
        assert!((off.projected_remaining(60.0).unwrap() - 6.0 / 10.002).abs() < 1e-6);
        assert!(off.blind_probe_steal(2, 60.0).is_none());
        let on = state(true);
        assert!((on.projected_remaining(60.0).unwrap() - 1.2).abs() < 1e-9);
        assert!(on.blind_probe_steal(2, 60.0).is_some());
    }

    /// sched17: mirror A (two connections, 5 MB/s) and a victim on mirror B at
    /// 0.25 MB/s; the client's estimate of a setup is 0.2 s.
    #[test]
    fn sched17_a_tail_is_sized_with_the_setup_of_its_request() {
        // Connection 0 has read its range to the end and is free; the victim
        // holds 40 MB. The source of connection 0 has answered a request in
        // 0.18 s, on the connection that the probe left open.
        let stage = |on: bool, open: bool| {
            let mut s = early_stage(0, 0.2, 0.25e6, 0.25e6).with_sched17(on);
            let done = s.conns[0].range.unwrap().hi - s.conns[0].pos;
            s.conns[0].pos = s.conns[0].range.unwrap().hi;
            s.conns[0].range = None;
            s.held += done;
            s.setup_seen[0] = 0.18;
            s.pooled[0] = open as u32;
            assert!(s.coverage_holds());
            s
        };
        let tail = |s: &mut Scheduler| {
            s.tick(1.0)
                .iter()
                .find_map(|a| match a {
                    Action::Request { range, .. } => Some(range.len()),
                    _ => None,
                })
                .unwrap()
        };
        let share = |setup: f64| equalising_steal(40.0e6, 0.25e6, 5.0e6, setup) as u64;
        // Off: the estimate, whatever the source has shown.
        let mut off = stage(false, true);
        assert!(!off.sched17());
        assert_eq!(off.lead_setup(0), 0.2);
        assert_eq!(tail(&mut off), share(0.2));
        // On, with an open connection to carry the tail: what a request took.
        let mut on = stage(true, true);
        assert_eq!(on.lead_setup(0), 0.18);
        assert_eq!(tail(&mut on), share(0.18));
        assert_eq!(share(0.18) - share(0.2), 4_761);
        // On, and the request has to open its connection: the estimate.
        let mut cold = stage(true, false);
        assert_eq!(cold.lead_setup(0), 0.2);
        assert_eq!(tail(&mut cold), share(0.2));
        // A setup longer than the estimate does not lengthen the lead.
        let mut slow = stage(true, true);
        slow.setup_seen[0] = 0.5;
        assert_eq!(slow.lead_setup(0), 0.2);
        // Nothing seen yet: the estimate.
        let mut none = stage(true, true);
        none.setup_seen[0] = 0.0;
        assert_eq!(none.lead_setup(0), 0.2);
    }

    /// sched17: the scheduler follows the connections that the transport keeps.
    #[test]
    fn sched17_the_first_byte_measures_the_setup_and_a_whole_range_returns_its_connection() {
        let one = Source {
            gamma_est: 1.0,
            delta_est: 0.2,
            ..Default::default()
        };
        let mut s = Scheduler::with_rules(RuleSet::Released, 1_000_000, vec![one; 2], &[1, 1])
            .with_steal_config(StealConfig::shipped())
            .with_sched17(true);
        // The probe leaves one open connection per source; the first requests take them.
        assert_eq!(s.pooled, vec![1, 1]);
        s.tick(0.0);
        assert_eq!(s.pooled, vec![0, 0]);
        assert_eq!(s.setup_seen, vec![0.0, 0.0]);
        let (r0, r1) = (s.conns[0].range.unwrap(), s.conns[1].range.unwrap());
        // First bytes 0.18 s and 0.21 s after the requests.
        s.on_bytes_at(0, r0.lo, 1_000, 0.18, 0.001);
        s.on_bytes_at(1, r1.lo, 1_000, 0.21, 0.001);
        assert!((s.setup_seen[0] - 0.18).abs() < 1e-12 && (s.setup_seen[1] - 0.21).abs() < 1e-12);
        // Later bytes of a range are not first bytes.
        s.on_bytes_at(0, r0.lo + 1_000, 1_000, 0.19, 0.01);
        assert!((s.setup_seen[0] - 0.18).abs() < 1e-12);
        // While connection 0 holds a whole range, a tail queued behind it will
        // go out on the connection it is reading from.
        assert!((s.lead_setup(0) - 0.18).abs() < 1e-12);
        // A range that is shortened in flight loses its connection ...
        s.conns[1].cut = true;
        assert_eq!(s.lead_setup(1), 0.2);
        let left1 = r1.hi - s.conns[1].pos;
        s.on_bytes_at(1, s.conns[1].pos, left1, 0.5, 0.01);
        assert!(!s.conns[1].busy());
        assert_eq!(s.pooled[1], 0);
        // ... and one that is read to its end returns it.
        let left0 = r0.hi - s.conns[0].pos;
        s.on_bytes_at(0, s.conns[0].pos, left0, 0.5, 0.01);
        assert!(!s.conns[0].busy());
        assert_eq!(s.pooled[0], 1);
        assert!((s.lead_setup(0) - 0.18).abs() < 1e-12);
    }

    /// sched17: the amount of a reservation uses the lead of the idle share.
    #[test]
    fn sched17_a_reservation_is_sized_as_the_idle_share() {
        // Connection 0 delivers 8 MB/s and connection 1, on the other source,
        // 1 MB/s, in arrivals 20 ms apart. The source of connection 0 has
        // answered a request in 0.03 s; the estimate of a setup is 0.05 s.
        let fresh = |on: bool| {
            let mut s = Scheduler::with_rules(
                RuleSet::Released,
                100 * MB,
                vec![src(1e6), src(1e6)],
                &[1, 1],
            )
            .with_stall_timeout(30.0)
            .with_steal_config(StealConfig {
                idle: StealPolicy::Off,
                ..StealConfig::shipped()
            })
            .with_topup(true)
            .with_sure_victim_rate(true)
            .with_sched17(on);
            s.tick(0.0);
            s.setup_seen[0] = 0.03;
            s
        };
        let (mut off, mut on) = (fresh(false), fresh(true));
        let dt = 0.02;
        let mut now = 0.0;
        let mut seen = None;
        for _ in 0..2_000 {
            for s in [&mut off, &mut on] {
                feed(s, 0, 8e6, now, dt);
                feed(s, 1, 1e6, now, dt);
            }
            now += dt;
            // What the amount reads, before the tick that reserves the tail.
            let (rv, rt) = (off.conns[1].rate_est, off.conns[0].rate_est);
            let ra = match off.conns[1].rate_recent() {
                Some(recent) => rv.min(recent.max(1.0)),
                None => rv,
            };
            let own = off.conns[0].longest_gap(now);
            off.tick(now);
            on.tick(now);
            if let (Some(a), Some(b)) = (off.conns[0].queued, on.conns[0].queued) {
                seen = Some((a.len() as f64, b.len() as f64, ra, rt, own));
                break;
            }
            assert!(off.conns[0].queued.is_none() && on.conns[0].queued.is_none());
        }
        let (x_off, x_on, ra, rt, own) = seen.expect("no tail was reserved");
        assert!(own > 0.0 && on.lead_setup(0) == 0.03 && off.lead_setup(0) == 0.05);
        // Off: one setup of 0.05 s. On: 0.03 s and the taker's longest gap.
        let want = (0.03 + own - 0.05) * ra * rt / (ra + rt);
        assert!(((x_off - x_on) - want).abs() < 2.0, "{x_off} {x_on} {want}");
    }

    #[test]
    fn sched17_a_tail_reserved_for_an_idle_connection_is_requested_in_that_tick() {
        // Connection 0 ends its half of 8 MB in half a second, before the
        // divergence has lasted long enough for a reservation at a busy taker.
        // The tick that finds it idle reserves a tail of connection 1 for it.
        let fresh = |on: bool| {
            let mut s =
                Scheduler::with_rules(RuleSet::Released, 8 * MB, vec![src(1e6), src(1e6)], &[1, 1])
                    .with_stall_timeout(30.0)
                    .with_steal_config(StealConfig {
                        idle: StealPolicy::Off,
                        ..StealConfig::shipped()
                    })
                    .with_topup(true)
                    .with_sure_victim_rate(true)
                    .with_sched17(on);
            s.tick(0.0);
            s
        };
        for on in [false, true] {
            let mut s = fresh(on);
            let dt = 0.02;
            let mut now = 0.0;
            let mut seen = false;
            for _ in 0..200 {
                feed(&mut s, 0, 8e6, now, dt);
                feed(&mut s, 1, 1e6, now, dt);
                now += dt;
                let acts = s.tick(now);
                if s.stats.repairs == 0 {
                    assert!(s.conns[0].queued.is_none());
                    continue;
                }
                let asked = acts
                    .iter()
                    .any(|a| matches!(a, Action::Request { conn: 0, .. }));
                if on {
                    // Requested in the tick that reserved it.
                    assert!(asked && s.conns[0].busy() && s.conns[0].queued.is_none());
                } else {
                    // Held for a tick, in which the idle step may give the
                    // connection other work.
                    assert!(!asked && !s.conns[0].busy() && s.conns[0].queued.is_some());
                }
                seen = true;
                break;
            }
            assert!(seen, "no tail was reserved");
        }
    }

    #[test]
    fn sched16_the_gates_read_the_sample_in_progress() {
        // The estimate agrees with the last closed sample, 0.25 MB/s, and the
        // gate of sched15 passes. Since that sample closed, 2500 bytes have
        // arrived in 0.15 s with gaps of 10 ms: at most 17.9 kB/s.
        let open = |s: &mut Scheduler, bytes: u64| {
            s.conns[2].rate_acc_bytes = bytes;
            s.conns[2].rate_acc_dt = 0.15;
            s.conns[2].gap_cur = 0.01;
        };
        let mut s = early_stage(2, 0.2, 0.25e6, 0.25e6).with_sched16(true);
        open(&mut s, 2_500);
        let (lo, hi) = s.conns[2].open_range(1.0);
        assert!((lo - 2_500.0 / 0.16).abs() < 1e-6 && (hi - 2_500.0 / 0.14).abs() < 1e-6);
        assert!(s.tick(1.0).is_empty());
        assert_eq!((s.stats.early_issues, s.stats.early_waits), (0, 1));
        let mut off = early_stage(2, 0.2, 0.25e6, 0.25e6).with_sched16(false);
        open(&mut off, 2_500);
        assert!(!off.tick(1.0).is_empty());
        // Arrivals that agree with the closed sample leave the gate as it was.
        let mut same = early_stage(2, 0.2, 0.25e6, 0.25e6).with_sched16(true);
        open(&mut same, 37_500);
        assert!(!same.tick(1.0).is_empty());
        assert_eq!((same.stats.early_issues, same.stats.early_waits), (1, 0));
        // A span that is no longer than the longest gap excludes nothing.
        let mut young = early_stage(2, 0.2, 0.25e6, 0.25e6).with_sched16(true);
        young.conns[2].rate_acc_bytes = 0;
        young.conns[2].rate_acc_dt = 0.01;
        young.conns[2].gap_cur = 0.01;
        assert!(young.conns[2].open_range(1.0).1.is_infinite());
        assert!(!young.tick(1.0).is_empty());
        // The interval rule: four closed samples that agree are issued early;
        // with the same arrivals in progress the range reaches down to them.
        let ring = |s: &mut Scheduler| {
            for slot in s.conns[2].recent.iter_mut() {
                *slot = (0.25e6 * 0.2, 0.2);
            }
            s.conns[2].recent_n = RECENT_SAMPLES;
            s.conns[2].recent_at = 0;
        };
        let mut narrow = early_stage(3, 0.2, 1.0e6, 0.25e6).with_sched16(true);
        ring(&mut narrow);
        open(&mut narrow, 37_500);
        assert!(!narrow.tick(1.0).is_empty());
        let mut fallen = early_stage(3, 0.2, 1.0e6, 0.25e6).with_sched16(true);
        ring(&mut fallen);
        open(&mut fallen, 2_500);
        assert!(fallen.tick(1.0).is_empty());
        assert_eq!(
            (fallen.stats.early_issues, fallen.stats.early_waits),
            (0, 1)
        );
    }

    #[test]
    fn early_issue_falls_back_to_the_idle_steal_at_the_free_time() {
        // Connection 0 has finished: the source is not receiving, so one of its
        // connections takes the ordinary idle steal, and only one.
        let mut s = early_stage(1, 0.2, 0.25e6, 0.25e6);
        let done = s.conns[0].range.unwrap().hi - s.conns[0].pos;
        s.conns[0].pos = s.conns[0].range.unwrap().hi;
        s.held += done;
        assert!(s.coverage_holds());
        let acts = s.tick(1.0);
        let requests = acts
            .iter()
            .filter(|a| matches!(a, Action::Request { .. }))
            .count();
        assert_eq!(requests, 1);
        assert_eq!((s.stats.early_issues, s.stats.idle_steals), (0, 1));
        assert!(
            s.tick(1.02).is_empty(),
            "the other connection is now a further stream"
        );
    }

    /// sched18: there is no limit on the early issues unless the switch sets one.
    #[test]
    fn sched18_no_limit_unless_asked_for() {
        let s = early_stage(1, 0.2, 0.25e6, 0.25e6);
        assert!(s.early_cap() == u64::MAX || std::env::var("HYDRA_EARLY_ISSUE").is_ok());
        let mut free = early_stage(1, 0.2, 0.25e6, 0.25e6).with_early_cap(u64::MAX);
        free.tick(1.0);
        assert_eq!(free.stats.early_issues, 1);
    }

    /// sched18, `never`: where mode 1 issues early the further stream stays
    /// idle, and at the free time one connection takes the ordinary idle steal.
    #[test]
    fn sched18_never_keeps_the_layout_and_issues_nothing_early() {
        let mut s = early_stage(1, 0.2, 0.25e6, 0.25e6).with_early_cap(0);
        assert!(s.tick(1.0).is_empty());
        assert_eq!((s.stats.early_issues, s.stats.idle_steals), (0, 0));
        let done = s.conns[0].range.unwrap().hi - s.conns[0].pos;
        s.conns[0].pos = s.conns[0].range.unwrap().hi;
        s.held += done;
        assert!(s.coverage_holds());
        let acts = s.tick(1.2);
        let requests = acts
            .iter()
            .filter(|a| matches!(a, Action::Request { .. }))
            .count();
        assert_eq!(requests, 1);
        assert_eq!((s.stats.early_issues, s.stats.idle_steals), (0, 1));
    }

    /// sched19: no limit on the steals and no forced rate unless a switch
    /// asks for one.
    #[test]
    fn sched19_no_limit_and_no_forced_rate_unless_asked_for() {
        let s = early_stage(1, 0.2, 0.25e6, 0.25e6);
        assert!(s.steal_cap() == u64::MAX || std::env::var("HYDRA_STEAL_CAP").is_ok());
        assert!(
            s.forced_victim_rate().is_none() || std::env::var("HYDRA_FORCE_VICTIM_RATE").is_ok()
        );
        assert!(early_stage(1, 0.2, 0.25e6, 0.25e6)
            .with_forced_victim_rate(Some(0.0))
            .forced_victim_rate()
            .is_none());
    }

    /// sched19: the limit on the steals counts the early issue, and it
    /// stops the idle steal at the free time.
    #[test]
    fn sched19_steal_cap_counts_early_issues_and_stops_the_idle_steal() {
        let mut none = early_stage(1, 0.2, 0.25e6, 0.25e6).with_steal_cap(0);
        assert!(none.tick(1.0).is_empty());
        assert_eq!((none.stats.early_issues, none.stats.idle_steals), (0, 0));
        let mut one = early_stage(1, 0.2, 0.25e6, 0.25e6).with_steal_cap(1);
        let acts = one.tick(1.0);
        assert!(acts
            .iter()
            .any(|a| matches!(a, Action::Request { conn: 1, .. })));
        assert_eq!((one.stats.early_issues, one.stats.idle_steals), (1, 1));
        // The layout without an early issue: at the free time sched18 takes
        // the ordinary idle steal; with the limit at zero nothing is moved.
        let mut s = early_stage(1, 0.2, 0.25e6, 0.25e6)
            .with_early_cap(0)
            .with_steal_cap(0);
        assert!(s.tick(1.0).is_empty());
        let done = s.conns[0].range.unwrap().hi - s.conns[0].pos;
        s.conns[0].pos = s.conns[0].range.unwrap().hi;
        s.held += done;
        assert!(s.coverage_holds());
        let acts = s.tick(1.2);
        assert!(!acts.iter().any(|a| matches!(a, Action::Request { .. })));
        assert_eq!((s.stats.early_issues, s.stats.idle_steals), (0, 0));
    }

    /// sched19: with a forced rate the early tail is the share of eq. (6)
    /// for that rate, whatever the estimate of the victim says.
    #[test]
    fn sched19_forced_rate_sizes_the_share() {
        let tail = |s: &mut Scheduler| {
            s.tick(1.0).iter().find_map(|a| match a {
                Action::Request { conn: 1, range } => Some(range.len() as f64),
                _ => None,
            })
        };
        // 40 MB held by the victim, the taker's source at 5 MB/s, a lead of 0.2 s.
        let want = |r: f64| equalising_steal(40.0e6, r, 5.0e6, 0.2);
        for (est, forced) in [(0.25e6, 0.5e6), (0.25e6, 0.125e6), (1.0e6, 0.25e6)] {
            let mut s = early_stage(1, 0.2, est, est).with_forced_victim_rate(Some(forced));
            let got = tail(&mut s).expect("an early tail");
            assert!((got - want(forced)).abs() < 2.0, "{got} {}", want(forced));
            assert!((got - want(est)).abs() > 1.0e5);
        }
    }

    /// sched20: the minimax rate lies in the range, is the rate itself for a
    /// range of one point, makes the lateness the same at both ends, and no
    /// other rate has a smaller largest lateness.
    #[test]
    fn sched20_minimax_rate_equalises_the_lateness_at_both_ends() {
        // a share of eq. (6) sized with r, the victim at b: lateness over y + a l
        let late = |r: f64, b: f64, a: f64| {
            if r >= b {
                a * (r - b) / (b * (a + r) * (a + b))
            } else {
                (b - r) / ((a + r) * (a + b))
            }
        };
        for (lo, hi, a) in [
            (0.25e6, 5.0e6, 5.0e6),
            (1.0e6, 1.2e6, 5.0e6),
            (4.5e6, 5.5e6, 5.0e6),
            (0.1e6, 0.4e6, 1.0e6),
            (2.0e6, 9.0e6, 1.0e6),
        ] {
            let r = minimax_rate(lo, hi, a);
            assert!(r >= lo && r <= hi, "{r}");
            let (under, over) = (late(r, hi, a), late(r, lo, a));
            assert!(
                (under - over).abs() <= 1e-9 * under.max(over),
                "{under} {over}"
            );
            for other in [lo, hi, 0.5 * (lo + hi), r * 1.05, r * 0.95] {
                let worst = late(other, hi, a).max(late(other, lo, a));
                assert!(worst >= under * (1.0 - 1e-9), "{other}");
            }
        }
        assert!((minimax_rate(2.0e6, 2.0e6, 5.0e6) - 2.0e6).abs() < 1e-3);
        assert_eq!(minimax_rate(0.0, 3.0e6, 5.0e6), 0.0);
        assert_eq!(minimax_rate(-1.0, 3.0e6, 5.0e6), 0.0);
    }

    /// sched20: off unless the switch asks for it. With it, a victim whose
    /// samples agree is sized as before, and a victim whose samples span a
    /// fall is sized with the minimax rate of their range: more is moved.
    #[test]
    fn sched21_takes_the_end_of_the_range_by_the_takers_rate_and_leaves_a_sparse_sample_out() {
        let set = |mode: u8, samples: [f64; 4], gaps: [f64; 4]| {
            let mut s = early_stage(1, 0.2, 5e6, samples[3])
                .with_sched16(true)
                .with_range_sizing(mode);
            for (slot, r) in s.conns[2].recent.iter_mut().zip(samples) {
                *slot = (r * 0.2, 0.2);
            }
            for (slot, g) in s.conns[2].gap_ring.iter_mut().zip(gaps) {
                *slot = g;
            }
            s.conns[2].recent_at = 0;
            s.conns[2].recent_n = RECENT_SAMPLES;
            s
        };
        let near = |x: Option<f64>, y: f64| (x.expect("a rate") - y).abs() < 1.0;
        let none = [0.0; 4];
        // the lower end for a taker that is at least as fast as it, the upper end for a slower one
        let s = set(12, [5e6, 5e6, 2e6, 1e6], none);
        assert!(near(s.ranged_rate(2, 5e6), 1e6));
        assert!(near(s.ranged_rate(2, 0.5e6), 2e6));
        // after a rise the lower end is the older sample
        let s = set(12, [1e6, 1e6, 1e6, 4e6], none);
        assert!(near(s.ranged_rate(2, 5e6), 1e6));
        // a sparse older sample is left out; a sparse newest sample gives the decision back
        let s = set(12, [5e6, 5e6, 2e6, 1e6], [0.0, 0.0, 0.1, 0.0]);
        assert!(near(s.ranged_rate(2, 5e6), 1e6));
        assert!(near(s.ranged_rate(2, 0.5e6), 1e6));
        assert!(set(12, [5e6, 5e6, 2e6, 1e6], [0.0, 0.0, 0.0, 0.1])
            .ranged_rate(2, 5e6)
            .is_none());
        // the capped average while it lies in the range, and brought into it
        let mut s = set(32, [5e6, 5e6, 2e6, 1e6], none);
        s.conns[2].rate_est = 1.5e6;
        assert!(near(s.ranged_rate(2, 5e6), 1.5e6));
        s.conns[2].rate_est = 2.5e6;
        assert!(near(s.ranged_rate(2, 5e6), 1e6));
        assert!(near(s.ranged_rate(2, 0.5e6), 2e6));
        s.conns[2].rate_est = 0.5e6;
        assert!(near(s.ranged_rate(2, 5e6), 1e6));
        let mut s = set(42, [1e6, 1e6, 1e6, 2e6], none);
        s.conns[2].rate_est = 0.5e6;
        assert!(near(s.ranged_rate(2, 5e6), 1e6));
        s.conns[2].rate_est = 1.2e6;
        assert!(near(s.ranged_rate(2, 5e6), 1.2e6));
        // the two reference estimators
        assert!(near(
            set(22, [5e6, 5e6, 2e6, 1e6], none).ranged_rate(2, 5e6),
            1.5e6
        ));
        assert!(near(
            set(24, [4e6, 4e6, 2e6, 1e6], none).ranged_rate(2, 5e6),
            2e6
        ));
        assert!(set(22, [5e6, 5e6, 2e6, 1e6], [0.0, 0.0, 0.1, 0.0])
            .ranged_rate(2, 5e6)
            .is_none());
        assert_eq!(
            early_stage(1, 0.2, 0.25e6, 0.25e6)
                .with_range_sizing(20)
                .range_sizing(),
            0
        );
        assert_eq!(
            early_stage(1, 0.2, 0.25e6, 0.25e6)
                .with_range_sizing(12)
                .range_sizing(),
            12
        );
    }

    #[test]
    fn sched24_sizes_with_the_minimax_rate_of_the_newest_two() {
        let set = |mode: u8, samples: [f64; 4], est: f64| {
            let mut s = early_stage(1, 0.2, 5e6, samples[3])
                .with_sched16(true)
                .with_range_sizing(mode);
            for (slot, r) in s.conns[2].recent.iter_mut().zip(samples) {
                *slot = (r * 0.2, 0.2);
            }
            for slot in s.conns[2].gap_ring.iter_mut() {
                *slot = 0.0;
            }
            s.conns[2].recent_at = 0;
            s.conns[2].recent_n = RECENT_SAMPLES;
            s.conns[2].rate_est = est;
            s
        };
        let near = |x: Option<f64>, y: f64| (x.expect("a rate") - y).abs() < 1.0;
        // the minimax rate of the range of the newest two, whatever the older samples and the average
        let s = set(18, [9e6, 9e6, 4e6, 1e6], 3e6);
        assert!(near(s.ranged_rate(2, 5e6), minimax_rate(1e6, 4e6, 5e6)));
        assert!(near(s.ranged_rate(2, 0.5e6), minimax_rate(1e6, 4e6, 0.5e6)));
        let r = s.ranged_rate(2, 5e6).unwrap();
        assert!(r > 1e6 && r < 4e6, "{r}");
        // the largest lateness is the same at both ends of the range (Proposition 2 for a known taker's rate)
        let (a, y, l) = (5e6, 40e6, 0.2);
        let x = equalising_steal(y, r, a, l);
        let (too_small, too_large) = (
            gate_divergence(y, x, l, a, 1e6),
            -gate_divergence(y, x, l, a, 4e6),
        );
        let (t_lo, t_hi) = ((y + a * l) / (a + 1e6), (y + a * l) / (a + 4e6));
        let late_lo = (y - x) / 1e6 - t_lo;
        let late_hi = l + x / a - t_hi;
        assert!(too_small > 0.0 && too_large > 0.0);
        assert!(
            (late_lo - late_hi).abs() < 1e-6 * late_lo,
            "{late_lo} {late_hi}"
        );
        // end2 takes an end of the same range
        assert!(near(
            set(12, [9e6, 9e6, 4e6, 1e6], 3e6).ranged_rate(2, 5e6),
            1e6
        ));
        assert!(near(
            set(12, [9e6, 9e6, 4e6, 1e6], 3e6).ranged_rate(2, 0.5e6),
            4e6
        ));
        // a range of one point is that point
        assert!(near(
            set(18, [9e6, 9e6, 2e6, 2e6], 3e6).ranged_rate(2, 5e6),
            2e6
        ));
        assert_eq!(
            early_stage(1, 0.2, 0.25e6, 0.25e6)
                .with_range_sizing(18)
                .range_sizing(),
            18
        );
    }

    #[test]
    fn sched25_uses_the_corner_only_if_the_record_says_that_it_lasts() {
        let fill = |s: &mut Scheduler, conn: usize, record: &[f64], est: f64| {
            for (slot, r) in s.conns[conn]
                .recent
                .iter_mut()
                .zip(&record[record.len() - 4..])
            {
                *slot = (r * 0.2, 0.2);
            }
            for slot in s.conns[conn].gap_ring.iter_mut() {
                *slot = 0.0;
            }
            s.conns[conn].recent_at = 0;
            s.conns[conn].recent_n = RECENT_SAMPLES;
            s.conns[conn].record_n = 0;
            s.conns[conn].record_at = 0;
            for &r in record {
                s.conns[conn].push_record(r);
            }
            s.conns[conn].rate_est = est;
        };
        let set = |mode: u8, record: &[f64], est: f64| {
            let mut s = early_stage(1, 0.2, 5e6, *record.last().unwrap())
                .with_sched16(true)
                .with_range_sizing(mode);
            fill(&mut s, 2, record, est);
            s
        };
        let moved = |s: &Scheduler| {
            s.share_from(1, 2, 1.0, Some((0, 0.2)), None)
                .map(|p| p.from_queue + p.from_tail)
        };
        let close = |x: f64, y: f64| (x - y).abs() < 1e-12;
        let kt = |c: f64, k: f64| (1.0 - (c + 0.5) / 17.0f64).powf(k);
        // the record: no sample, a steady one, one step with a sample across it, two steps, every pair differing
        let fall: Vec<f64> = (0..17)
            .map(|i| {
                if i < 14 {
                    5e6
                } else if i == 14 {
                    3e6
                } else {
                    1e6
                }
            })
            .collect();
        let rise: Vec<f64> = (0..17)
            .map(|i| {
                if i < 14 {
                    1e6
                } else if i == 14 {
                    2e6
                } else {
                    4e6
                }
            })
            .collect();
        let two: Vec<f64> = (0..17)
            .map(|i| {
                if i < 5 {
                    5e6
                } else if i < 10 {
                    2e6
                } else if i < 15 {
                    5e6
                } else {
                    1e6
                }
            })
            .collect();
        let swing: Vec<f64> = (0..17)
            .map(|i| if i % 2 == 0 { 1e6 } else { 4e6 })
            .collect();
        let s = early_stage(1, 0.2, 5e6, 5e6);
        assert_eq!(s.conns[2].record_changes(), (0, 0));
        assert!(close(s.conns[2].persistence(2.0), 0.25));
        assert_eq!(set(19, &[5e6; 17], 5e6).conns[2].record_changes(), (0, 16));
        assert_eq!(set(19, &fall, 3e6).conns[2].record_changes(), (0, 16));
        assert_eq!(set(19, &two, 3e6).conns[2].record_changes(), (2, 16));
        assert_eq!(set(19, &swing, 2.5e6).conns[2].record_changes(), (14, 16));
        assert!(close(
            set(19, &fall, 3e6).conns[2].persistence(6.0),
            kt(0.0, 6.0)
        ));
        assert!(close(
            set(19, &swing, 2.5e6).conns[2].persistence(1.5),
            kt(14.0, 1.5)
        ));
        // the record keeps the newest RECORD samples
        let mut s = set(19, &swing, 2.5e6);
        for _ in 0..RECORD {
            s.conns[2].push_record(2e6);
        }
        assert_eq!(s.conns[2].record_changes(), (0, 16));
        // after a fall out of a steady record the move is that of end2x, and not that of the capped average: the
        // corner moves more, and the bound is b_c over the sum of b_c and the taker's average
        let (gated, corner, average) = (
            moved(&set(19, &fall, 3e6)),
            moved(&set(13, &fall, 3e6)),
            moved(&set(0, &fall, 3e6)),
        );
        assert!(
            gated.is_some() && gated == corner && gated > average,
            "{gated:?} {corner:?} {average:?}"
        );
        let (p, need, ahead) = set(19, &fall, 3e6).gate_of(1, 2);
        assert!(
            ahead > 0.0
                && ahead <= GATE_SAMPLES
                && close(p, kt(0.0, ahead))
                && close(need, 1e6 / 6e6),
            "{p} {need} {ahead}"
        );
        // on a record in which every pair differs it is that of the capped average
        let (gated, corner, average) = (
            moved(&set(19, &swing, 2.5e6)),
            moved(&set(13, &swing, 2.5e6)),
            moved(&set(0, &swing, 2.5e6)),
        );
        assert!(
            gated.is_some() && gated == average && gated != corner,
            "{gated:?} {corner:?} {average:?}"
        );
        let (p, need, ahead) = set(19, &swing, 2.5e6).gate_of(1, 2);
        assert!(close(p, kt(14.0, ahead)) && p < need, "{p} {need} {ahead}");
        // after a rise the corner moves less, and the bound is a_c over the sum of a_c and the victim's average:
        // with the average at 1 MB/s it is 5/6, which no record reaches over six samples, and with it at 3.5 MB/s
        // it is 5/8.5, which a steady record before the rise does
        let (p, need, ahead) = set(19, &rise, 1e6).gate_of(1, 2);
        assert!(
            close(p, kt(0.0, ahead)) && close(need, 5.0 / 6.0),
            "{p} {need} {ahead}"
        );
        let (p, need, _) = set(19, &rise, 3.5e6).gate_of(1, 2);
        assert!(close(need, 5.0 / 8.5) && p >= need, "{p} {need}");
        let (gated, corner, average) = (
            moved(&set(19, &rise, 3.5e6)),
            moved(&set(13, &rise, 3.5e6)),
            moved(&set(0, &rise, 3.5e6)),
        );
        assert!(
            gated.is_some() && gated == corner && gated < average,
            "{gated:?} {corner:?} {average:?}"
        );
        // the taker's record counts where the taker is read by its range
        let with_taker = |record: &[f64]| {
            let mut s = set(19, &fall, 3e6);
            fill(&mut s, 0, record, 5e6);
            s
        };
        let (p, _, ahead) = with_taker(&[5e6; 17]).gate_of(1, 2);
        assert!(close(p, kt(0.0, ahead).powi(2)), "{p} {ahead}");
        let (p, _, ahead) = with_taker(
            &(0..17)
                .map(|i| if i % 2 == 0 { 4e6 } else { 6e6 })
                .collect::<Vec<_>>(),
        )
        .gate_of(1, 2);
        assert!(close(p, kt(0.0, ahead) * kt(14.0, ahead)), "{p} {ahead}");
        // the gate is that of end2p alone
        assert_eq!(set(13, &swing, 2.5e6).gate_of(1, 2), (1.0, 0.0, 0.0));
        // a sparse newest sample: end2x decides with the smaller of it and the capped average; the gate applies
        let sparse = |mode: u8, record: &[f64], est: f64| {
            let mut s = set(mode, record, est);
            s.conns[2].gap_ring[3] = 0.1;
            s
        };
        assert_eq!(
            moved(&sparse(19, &fall, 3e6)),
            moved(&sparse(13, &fall, 3e6))
        );
        assert!(moved(&sparse(13, &swing, 2.5e6)) != moved(&sparse(0, &swing, 2.5e6)));
        assert_eq!(
            moved(&sparse(19, &swing, 2.5e6)),
            moved(&sparse(0, &swing, 2.5e6))
        );
        let (p, need, _) = sparse(19, &swing, 2.5e6).gate_of(1, 2);
        assert!(p < need && need > 0.0, "{p} {need}");
        // a stall clears the record with the samples
        let mut s = set(19, &swing, 2.5e6);
        s.conns[2].clear_recent();
        assert_eq!(s.conns[2].record_changes(), (0, 0));
        assert_eq!(
            early_stage(1, 0.2, 0.25e6, 0.25e6)
                .with_range_sizing(19)
                .range_sizing(),
            19
        );
    }

    #[test]
    fn sched23_reads_the_newest_sample_alone() {
        let set = |mode: u8, samples: [f64; 4], gaps: [f64; 4], est: f64| {
            let mut s = early_stage(1, 0.2, 5e6, samples[3])
                .with_sched16(true)
                .with_range_sizing(mode);
            for (slot, r) in s.conns[2].recent.iter_mut().zip(samples) {
                *slot = (r * 0.2, 0.2);
            }
            for (slot, g) in s.conns[2].gap_ring.iter_mut().zip(gaps) {
                *slot = g;
            }
            s.conns[2].recent_at = 0;
            s.conns[2].recent_n = RECENT_SAMPLES;
            s.conns[2].rate_est = est;
            s
        };
        let near = |x: Option<f64>, y: f64| (x.expect("a rate") - y).abs() < 1.0;
        let (none, sparse) = ([0.0; 4], [0.0, 0.0, 0.0, 0.1]);
        // the newest sample whatever the taker's rate and whatever the sample before it
        let s = set(17, [5e6, 5e6, 2e6, 1e6], none, 3e6);
        assert!(near(s.ranged_rate(2, 5e6), 1e6));
        assert!(near(s.ranged_rate(2, 0.5e6), 1e6));
        let s = set(17, [1e6, 1e6, 1e6, 4e6], none, 3e6);
        assert!(near(s.ranged_rate(2, 5e6), 4e6));
        assert_eq!(s.rule_range(2), Some((4e6, 4e6)));
        // end2x keeps the range of two
        assert!(near(
            set(13, [1e6, 1e6, 1e6, 4e6], none, 3e6).ranged_rate(2, 5e6),
            1e6
        ));
        // a sparse sample before the newest one does not matter; a sparse newest one is handled as in end2x
        assert!(near(
            set(17, [5e6, 5e6, 2e6, 1e6], [0.0, 0.0, 0.1, 0.0], 3e6).ranged_rate(2, 0.5e6),
            1e6
        ));
        assert!(near(
            set(17, [5e6, 5e6, 2e6, 1e6], sparse, 3e6).ranged_rate(2, 5e6),
            1e6
        ));
        assert!(near(
            set(17, [5e6, 5e6, 2e6, 1e6], sparse, 0.5e6).ranged_rate(2, 5e6),
            0.5e6
        ));
        assert!(set(17, [5e6, 5e6, 2e6, 1e6], sparse, 3e6)
            .ranged_rate(2, 0.5e6)
            .is_none());
        assert_eq!(
            early_stage(1, 0.2, 0.25e6, 0.25e6)
                .with_range_sizing(17)
                .range_sizing(),
            17
        );
    }

    #[test]
    fn sched22_keeps_the_ends_and_falls_back_to_a_sparse_newest_sample() {
        let set = |mode: u8, samples: [f64; 4], gaps: [f64; 4], est: f64| {
            let mut s = early_stage(1, 0.2, 5e6, samples[3])
                .with_sched16(true)
                .with_range_sizing(mode);
            for (slot, r) in s.conns[2].recent.iter_mut().zip(samples) {
                *slot = (r * 0.2, 0.2);
            }
            for (slot, g) in s.conns[2].gap_ring.iter_mut().zip(gaps) {
                *slot = g;
            }
            s.conns[2].recent_at = 0;
            s.conns[2].recent_n = RECENT_SAMPLES;
            s.conns[2].rate_est = est;
            s
        };
        let near = |x: Option<f64>, y: f64| (x.expect("a rate") - y).abs() < 1.0;
        let (none, sparse) = ([0.0; 4], [0.0, 0.0, 0.0, 0.1]);
        // the ends of end2 while the newest two samples hold enough arrivals
        for mode in [13, 14, 15] {
            let s = set(mode, [5e6, 5e6, 2e6, 1e6], none, 3e6);
            assert!(near(s.ranged_rate(2, 5e6), 1e6));
            assert!(near(s.ranged_rate(2, 0.5e6), 2e6));
        }
        // the reference always takes the lower end
        assert!(near(
            set(16, [5e6, 5e6, 2e6, 1e6], none, 3e6).ranged_rate(2, 0.5e6),
            1e6
        ));
        // a sparse newest sample: the smaller of it and the capped average for a taker at least as fast
        for mode in [13, 14, 16] {
            assert!(near(
                set(mode, [5e6, 5e6, 2e6, 1e6], sparse, 3e6).ranged_rate(2, 5e6),
                1e6
            ));
            assert!(near(
                set(mode, [5e6, 5e6, 2e6, 1e6], sparse, 0.5e6).ranged_rate(2, 5e6),
                0.5e6
            ));
            assert!(set(mode, [5e6, 5e6, 2e6, 1e6], sparse, 3e6)
                .ranged_rate(2, 0.5e6)
                .is_none());
        }
        // end2 and the form with the taker's range alone leave it to the capped average
        assert!(set(12, [5e6, 5e6, 2e6, 1e6], sparse, 3e6)
            .ranged_rate(2, 5e6)
            .is_none());
        assert!(set(15, [5e6, 5e6, 2e6, 1e6], sparse, 3e6)
            .ranged_rate(2, 5e6)
            .is_none());
        assert_eq!(
            early_stage(1, 0.2, 0.25e6, 0.25e6)
                .with_range_sizing(16)
                .range_sizing(),
            16
        );
    }

    #[test]
    fn sched20_sizes_with_the_range_of_the_samples() {
        let s = early_stage(1, 0.2, 0.25e6, 0.25e6);
        assert!(s.range_sizing() == 0 || std::env::var("HYDRA_SCHED20").is_ok());
        assert_eq!(
            early_stage(1, 0.2, 0.25e6, 0.25e6)
                .with_range_sizing(7)
                .range_sizing(),
            0
        );
        let tail = |mode: u8, rate: f64, samples: [f64; 4]| {
            let mut s = early_stage(1, 0.2, rate, samples[3])
                .with_sched16(true)
                .with_range_sizing(mode);
            for (slot, r) in s.conns[2].recent.iter_mut().zip(samples) {
                *slot = (r * 0.2, 0.2);
            }
            s.conns[2].recent_n = RECENT_SAMPLES;
            s.tick(1.0).iter().find_map(|a| match a {
                Action::Request { conn: 1, range } => Some(range.len() as f64),
                _ => None,
            })
        };
        let same = [0.25e6; 4];
        for mode in [1, 2, 3, 4, 9] {
            assert_eq!(tail(mode, 0.25e6, same), tail(0, 0.25e6, same));
        }
        assert!(tail(2, 0.25e6, same).is_some());
        let fall = [5.0e6, 5.0e6, 5.0e6, 0.25e6];
        let size = |mode: u8| tail(mode, 3.0e6, fall).expect("a tail");
        let (off, minimax, min) = (size(0), size(9), size(4));
        assert!(
            minimax > off + 5.0e6 && min > minimax,
            "{off} {minimax} {min}"
        );
        assert_eq!(size(4), size(2));
        assert_eq!(size(4), size(1));
        // the shares of eq. (6) for the two rates, up to the allowances for a gap
        let r = minimax_rate(0.25e6, 5.0e6, 5.0e6);
        assert!((r - 371_498.0).abs() < 1.0, "{r}");
        assert!(
            (minimax - equalising_steal(40.0e6, r, 5.0e6, 0.2)).abs() < 0.5e6,
            "{minimax}"
        );
        assert!(
            (min - equalising_steal(40.0e6, 0.25e6, 5.0e6, 0.2)).abs() < 0.5e6,
            "{min}"
        );
        // a sample with a gap of more than a quarter of its span measures no
        // rate: the capped average sizes the share, as with the switch off
        let sparse = |mode: u8| {
            let mut s = early_stage(1, 0.2, 3.0e6, fall[3])
                .with_sched16(true)
                .with_range_sizing(mode);
            for (slot, r) in s.conns[2].recent.iter_mut().zip(fall) {
                *slot = (r * 0.2, 0.2);
            }
            s.conns[2].recent_n = RECENT_SAMPLES;
            s.conns[2].gap_ring = [0.0, 0.0, 0.0, 0.06];
            s.tick(1.0).iter().find_map(|a| match a {
                Action::Request { conn: 1, range } => Some(range.len() as f64),
                _ => None,
            })
        };
        // the allowance for the gap enters the share of either rule
        assert_eq!(sparse(2), sparse(0));
        assert_eq!(sparse(9), sparse(0));
        // after a rise the lower end stays at the old rate until every sample
        // of the range lies after it: the last four still hold the old rate,
        // the newest two no longer do
        let rise = [0.25e6, 5.0e6, 5.0e6, 5.0e6];
        assert_eq!(tail(4, 0.25e6, rise), tail(4, 0.25e6, same));
        let (two, level) = (
            tail(2, 0.25e6, rise).expect("a tail"),
            tail(0, 5.0e6, [5.0e6; 4]).expect("a tail"),
        );
        assert!((two - level).abs() < 2.0, "{two} {level}");
    }

    /// sched18, `first`: one tail is issued early; when the limit is reached
    /// a further stream of a receiving source is given nothing more.
    #[test]
    fn sched18_first_issues_one_tail_early_and_no_second() {
        let mut s = early_stage(1, 0.2, 0.25e6, 0.25e6).with_early_cap(1);
        let acts = s.tick(1.0);
        assert!(acts
            .iter()
            .any(|a| matches!(a, Action::Request { conn: 1, .. })));
        assert_eq!(s.stats.early_issues, 1);
        // The same state with the limit already reached: nothing is issued.
        let mut t = early_stage(1, 0.2, 0.25e6, 0.25e6).with_early_cap(1);
        t.stats.early_issues = 1;
        assert!(t.tick(1.0).is_empty());
        assert_eq!(t.stats.early_issues, 1);
    }

    #[test]
    fn a_new_scheduler_runs_the_letter_rules_and_released_turns_every_one_off() {
        if std::env::vars().any(|(k, _)| k.starts_with("HYDRA_")) {
            return;
        }
        let s = Scheduler::new(10 * MB, vec![src(1e6)], &[2]);
        assert_eq!(s.steal_config(), StealConfig::letter());
        assert!(!s.steal_config().divergence && s.early_issue() == 0);
        assert!(s.topup() && s.clocked_rates() && s.gap_scaled);
        assert!(s.sure_victim_rate() && s.blind_probe() && s.idle_share());
        assert!(s.sched15() && s.sched16() && s.sched17());
        assert_eq!(s.range_sizing(), 19);

        let s = Scheduler::with_rules(RuleSet::Released, 10 * MB, vec![src(1e6)], &[2]);
        assert_eq!(s.steal_config(), StealConfig::shipped());
        assert!(!(s.topup() || s.clocked_rates() || s.gap_scaled));
        assert!(!(s.sure_victim_rate() || s.idle_probe() || s.idle_equal()));
        assert!(!(s.sched15() || s.sched16() || s.sched17()));
        assert_eq!(s.range_sizing(), 0);
    }

    #[test]
    fn rule_sets_parse_by_name_and_reject_anything_else() {
        assert_eq!(RuleSet::from_name(" Letter "), Some(RuleSet::Letter));
        assert_eq!(RuleSet::from_name("RELEASED"), Some(RuleSet::Released));
        assert_eq!(RuleSet::from_name("shipped"), None);
    }
}
