//! Property tests for the two invariants that matter.
//!
//! `coverage_holds` is SAFETY: no byte is lost or double-owned.
//! `liveness_holds` is PROGRESS: some enabled transition reduces the unheld
//! count. The distinction is not academic -- the reference simulator once
//! livelocked with coverage intact, because a fully-stolen range left a
//! connection idle while holding a pipelined queue it would never start.

use hya_core::intervals::{IntervalSet, Range};
use hya_core::sched::{
    greedy_concurrency, ProfitTest, Scheduler, Source, StealConfig, StealGate, StealPolicy,
    StealQuantum,
};
use proptest::prelude::*;

fn src(gamma: f64) -> Source {
    Source {
        gamma_est: gamma,
        delta_est: 0.05,
        ..Default::default()
    }
}

/// A scheduler over `n` equal 1 MB/s sources with one connection each — the
/// standard rig for the failure-injection properties, which perturb ONE
/// source and need the rest uniform.
fn uniform_sched(n: usize, size: u64) -> Scheduler {
    let sources: Vec<Source> = (0..n).map(|_| src(1.0e6)).collect();
    Scheduler::new(size, sources, &vec![1; n]).with_stall_timeout(0.3)
}

proptest! {
    /// A random sequence of inserts and removes leaves the set sorted,
    /// coalesced, and with a total matching an independent bitmap.
    #[test]
    fn interval_set_matches_bitmap(
        ops in prop::collection::vec((0u64..256, 0u64..256, any::<bool>()), 1..60)
    ) {
        const N: usize = 256;
        let mut set = IntervalSet::new();
        let mut bitmap = [false; N];
        for (a, b, is_insert) in ops {
            let (lo, hi) = if a <= b { (a, b) } else { (b, a) };
            if is_insert {
                set.insert(Range::new(lo, hi));
                for i in lo..hi { bitmap[i as usize] = true; }
            } else {
                set.remove(lo, hi);
                for i in lo..hi { bitmap[i as usize] = false; }
            }
            prop_assert!(set.invariant_holds(), "coalescing invariant broken: {:?}", set);
            let expect = bitmap.iter().filter(|b| **b).count() as u64;
            prop_assert_eq!(set.total(), expect, "total diverged from bitmap");
        }
    }

    /// take_front never returns more than requested and never loses bytes.
    #[test]
    fn take_front_conserves(size in 1u64..100_000, takes in prop::collection::vec(1u64..5000, 1..40)) {
        let mut set = IntervalSet::full(size);
        let mut taken = 0u64;
        for n in takes {
            if let Some(r) = set.take_front(n) {
                prop_assert!(r.len() <= n);
                taken += r.len();
            }
            prop_assert_eq!(taken + set.total(), size);
            prop_assert!(set.invariant_holds());
        }
    }

    /// Both invariants hold and the transfer terminates under random rates,
    /// including connections that deliver nothing at all.
    #[test]
    fn scheduler_terminates_under_random_rates(
        size in 50_000u64..1_000_000,
        rates in prop::collection::vec(0u64..40_000, 2..7),
    ) {
        // At least one connection must be able to deliver, else (R4) is violated
        // and no algorithm terminates -- a precondition, not a bug.
        let mut rates = rates;
        if rates.iter().all(|r| *r == 0) { rates[0] = 10_000; }

        let n = rates.len();
        let sources: Vec<Source> = rates.iter().map(|r| src(*r as f64 * 100.0)).collect();
        let mut s = Scheduler::new(size, sources, &vec![1; n]).with_stall_timeout(0.5);

        let mut now = 0.0f64;
        let dt = 0.01;
        let mut steps = 0u32;
        while !s.is_complete() && steps < 200_000 {
            s.tick(now);
            for (j, r) in rates.iter().enumerate().take(n) {
                if *r > 0 {
                    s.on_bytes(j, *r, now, dt);
                }
            }
            prop_assert!(s.coverage_holds(), "coverage broke at t={}", now);
            prop_assert!(s.liveness_holds(), "livelocked at t={}", now);
            now += dt;
            steps += 1;
        }
        prop_assert!(s.is_complete(), "did not finish: {} of {} after {} steps", s.bytes_held(), size, steps);
    }

    /// Mid-transfer collapse of an arbitrary connection: the reclaim path must
    /// return the stranded bytes so the transfer still finishes.
    #[test]
    fn scheduler_survives_mid_transfer_collapse(
        size in 100_000u64..800_000,
        victim in 0usize..4,
        collapse_at in 5u32..200,
    ) {
        let n = 4usize;
        let mut s = uniform_sched(n, size);
        let mut now = 0.0f64;
        let dt = 0.01;
        let mut steps = 0u32;
        while !s.is_complete() && steps < 200_000 {
            s.tick(now);
            for j in 0..n {
                let dead = j == victim % n && steps >= collapse_at;
                if !dead { s.on_bytes(j, 10_000, now, dt); }
            }
            prop_assert!(s.coverage_holds());
            prop_assert!(s.liveness_holds(), "livelocked after collapse at t={}", now);
            now += dt;
            steps += 1;
        }
        prop_assert!(s.is_complete(), "stalled at {} of {}", s.bytes_held(), size);
    }

    /// Suspending a source at an arbitrary time loses no bytes and does not
    /// prevent completion, provided another source survives.
    #[test]
    fn suspension_preserves_coverage_and_completion(
        size in 100_000u64..600_000,
        suspend_at in 1u32..80,
    ) {
        let n = 3usize;
        let mut s = uniform_sched(n, size);
        let mut now = 0.0f64;
        let dt = 0.01;
        let mut steps = 0u32;
        while !s.is_complete() && steps < 200_000 {
            if steps == suspend_at { s.suspend_source(0, now + 5.0); }
            s.tick(now);
            for j in 1..n { s.on_bytes(j, 10_000, now, dt); }
            prop_assert!(s.coverage_holds());
            prop_assert!(s.liveness_holds());
            now += dt;
            steps += 1;
        }
        prop_assert!(s.is_complete());
    }

    /// Greedy concurrency is optimal: checked against exhaustive
    /// search over the feasible integer set.
    #[test]
    fn greedy_concurrency_is_exactly_optimal(
        rho_in in prop::collection::vec(1u64..40, 1..4),
        gamma_in in prop::collection::vec(1u64..20, 1..4),
        cap in 1u64..120,
        budget in 1usize..7,
    ) {
        let m = rho_in.len().min(gamma_in.len());
        let rho: Vec<f64> = rho_in[..m].iter().map(|v| *v as f64).collect();
        let gamma: Vec<f64> = gamma_in[..m].iter().map(|v| *v as f64).collect();
        let cap = cap as f64;

        let g = |n: &[usize]| -> f64 {
            let s: f64 = (0..m).map(|i| rho[i].min(n[i] as f64 * gamma[i])).sum();
            s.min(cap)
        };
        let got = g(&greedy_concurrency(&rho, &gamma, cap, budget));

        let mut best = 0.0f64;
        let mut idx = vec![0usize; m];
        loop {
            if idx.iter().sum::<usize>() <= budget {
                best = best.max(g(&idx));
            }
            let mut k = 0usize;
            loop {
                if k == m { break; }
                idx[k] += 1;
                if idx[k] <= budget { break; }
                idx[k] = 0;
                k += 1;
            }
            if k == m { break; }
        }
        prop_assert!((got - best).abs() < 1e-9,
            "greedy {} vs optimum {} (rho={:?} gamma={:?} cap={} budget={})",
            got, best, rho, gamma, cap, budget);
    }
}

proptest! {
    /// Every combination of the steal switches keeps both invariants at every
    /// tick and still finishes, through a rate change that makes steals fire and
    /// leaves victims holding queued work.
    #[test]
    fn every_steal_configuration_keeps_both_invariants(
        size in 2_000_000u64..40_000_000,
        rates in prop::collection::vec(100_000u64..4_000_000, 2..6),
        change_at in 20u32..400,
        slow_by in 2u64..20,
        idle in 0usize..3,
        divergence in any::<bool>(),
        pair in any::<bool>(),
        alpha in prop::sample::select(vec![0.0f64, 0.1, 0.5]),
        quantum in prop::sample::select(vec![StealQuantum::SHIPPED, StealQuantum::Fixed(4096), StealQuantum::Adaptive]),
        gate in prop::sample::select(vec![StealGate::Off, StealGate::Rem(10.0), StealGate::Rem(200.0), StealGate::Floor]),
        min_reduction in prop::sample::select(vec![None, Some(0.0f64), Some(0.1), Some(0.5)]),
    ) {
        let n = rates.len();
        let sources: Vec<Source> = rates.iter().map(|r| src(*r as f64)).collect();
        let config = StealConfig {
            idle: [StealPolicy::Bytes, StealPolicy::Eta, StealPolicy::Off][idle],
            divergence,
            profit: if pair { ProfitTest::Pair } else { ProfitTest::Global },
            deadband_alpha: alpha,
            gate,
            quantum,
            min_reduction,
        };
        let mut s = Scheduler::new(size, sources, &vec![1; n])
            .with_stall_timeout(5.0)
            .with_steal_config(config);
        let dt = 0.02;
        let (mut now, mut steps) = (0.0f64, 0u32);
        while !s.is_complete() && steps < 400_000 {
            s.tick(now);
            for (j, r) in rates.iter().enumerate() {
                let r = if j == 0 && steps >= change_at { r / slow_by } else { *r };
                s.on_bytes(j, (r as f64 * dt) as u64, now, dt);
            }
            prop_assert!(s.coverage_holds(), "{:?} coverage broke at t={}", config, now);
            prop_assert!(s.liveness_holds(), "{:?} livelocked at t={}", config, now);
            now += dt;
            steps += 1;
        }
        prop_assert!(s.is_complete(), "{:?} stopped at {} of {}", config, s.bytes_held(), size);
        let st = s.stats;
        prop_assert!(st.repairs >= st.idle_steals && st.idle_steals >= st.queue_steals);
        prop_assert!(st.queue_steals >= st.queue_only_steals);
        prop_assert_eq!(
            st.idle_ticks,
            st.idle_steals
                + st.idle_ticks_no_victim
                + st.idle_ticks_taker_blocked
                + st.idle_ticks_declined
                + st.idle_ticks_gated
        );
        if gate == StealGate::Off {
            prop_assert_eq!(st.idle_ticks_gated + st.gated_repair_ticks, 0);
        }
        if min_reduction.is_none() {
            prop_assert_eq!(st.min_reduction_refusals, 0);
        }
        if config.idle == StealPolicy::Off {
            prop_assert_eq!(st.idle_steals, 0);
        }
        if !config.divergence {
            prop_assert_eq!(st.repairs, st.idle_steals);
        }
    }
}

proptest! {
    #![proptest_config(ProptestConfig::with_cases(512))]

    /// The switches of the late-bound rule (wall-clocked estimation, the rate
    /// used to size a steal, probes, rate-scaled quantum, the idle victim rule,
    /// late binding, minimum reduction), in every combination, keep both
    /// invariants at every tick and still finish, with bytes that arrive in
    /// bursts, through a rate collapse on one connection and its recovery.
    #[test]
    fn every_late_bound_configuration_keeps_both_invariants(
        size in 8_000_000u64..64_000_000,
        rates in prop::collection::vec(100_000u64..2_000_000, 2..6),
        change_at in 10u32..200,
        slow_by in prop_oneof![4u64..60, Just(5_000u64)],
        recover_after in prop::sample::select(vec![0u32, 150, 600]),
        burst in prop::sample::select(vec![1u64, 16_384, 65_536]),
        clocked in any::<bool>(),
        victim_rate in 0usize..4,
        probe in 0usize..3,
        rate_quantum in any::<bool>(),
        idle_victim in 0usize..4,
        topup in any::<bool>(),
        min_reduction in prop::sample::select(vec![None, Some(0.1f64)]),
        divergence in any::<bool>(),
    ) {
        let n = rates.len();
        let sources: Vec<Source> = rates.iter().map(|r| src(*r as f64)).collect();
        let label = format!(
            "clocked={clocked} victim_rate={victim_rate} probe={probe} rate_quantum={rate_quantum} \
             idle_victim={idle_victim} topup={topup} min_reduction={min_reduction:?} divergence={divergence} burst={burst}"
        );
        let mut s = Scheduler::new(size, sources, &vec![1; n])
            .with_stall_timeout(5.0)
            .with_divergence(divergence)
            .with_steal_quantum(if rate_quantum { StealQuantum::Rate } else { StealQuantum::SHIPPED })
            .with_min_reduction(min_reduction)
            .with_topup(topup)
            .with_clocked_rates(clocked)
            .with_low_victim_rate(victim_rate == 1)
            .with_recent_victim_rate(victim_rate == 2)
            .with_sure_victim_rate(victim_rate == 3)
            .with_idle_probe(probe >= 1)
            .with_blind_probe(probe == 2)
            .with_idle_latest(idle_victim == 1)
            .with_idle_equal(idle_victim == 2)
            .with_idle_share(idle_victim == 3);
        let dt = 0.02;
        let (mut now, mut steps) = (0.0f64, 0u32);
        let mut credit = vec![0u64; n];
        while !s.is_complete() && steps < 400_000 {
            s.tick(now);
            for (j, r) in rates.iter().enumerate() {
                let slow = j == 0
                    && steps >= change_at
                    && (recover_after == 0 || steps < change_at + recover_after);
                let r = if slow { r / slow_by } else { *r };
                credit[j] += (r as f64 * dt) as u64;
                if credit[j] >= burst {
                    s.on_bytes(j, credit[j], now, dt);
                    credit[j] = 0;
                }
            }
            prop_assert!(s.coverage_holds(), "{} coverage broke at t={}", label, now);
            prop_assert!(s.liveness_holds(), "{} livelocked at t={}", label, now);
            now += dt;
            steps += 1;
        }
        prop_assert!(s.is_complete(), "{} stopped at {} of {}", label, s.bytes_held(), size);
        let st = s.stats;
        prop_assert!(st.repairs >= st.idle_steals, "{}", label);
        if !topup {
            prop_assert_eq!(st.topups + st.rebinds, 0, "{}", label);
        }
        if probe == 0 {
            prop_assert_eq!(st.probes, 0, "{}", label);
        }
    }
}

/// Verify invariants when all connections stall:
/// `coverage_holds` stays true and `liveness_holds` stays true.
/// The higher-level transport loop enforces wall-clock timeouts when no sources make progress.
#[test]
fn total_collapse_keeps_both_invariants_while_never_completing() {
    let n = 3usize;
    let sources: Vec<Source> = (0..n).map(|_| src(1.0e6)).collect();
    let mut s = Scheduler::new(400_000, sources, &vec![1; n]).with_stall_timeout(0.3);
    let mut now = 0.0f64;
    for _ in 0..5_000 {
        s.tick(now);
        // Nobody ever delivers a byte.
        assert!(
            s.coverage_holds(),
            "safety must survive total collapse: the bytes are unobtainable, not lost"
        );
        assert!(
            s.liveness_holds(),
            "a reclaimable stall IS an enabled transition, so liveness holds vacuously"
        );
        now += 0.01;
    }
    assert!(
        !s.is_complete(),
        "nothing was delivered, so the transfer cannot be complete"
    );
    assert_eq!(s.bytes_held(), 0, "no progress was ever made");
}

/// A rate sample must never be taken over a microsecond interval.
///
/// Reported directly from a real 8-connection transfer: per-connection rates read
/// 70.6 and 128.6 MiB/s while the aggregate was 2.78 MiB/s, and every connection
/// was graded `bad`. One cause. An arrival is one `read()` return, and a read
/// served from the socket's already-buffered data completes in microseconds, so
/// `bytes/dt` for that arrival measures memcpy speed. Those inflated samples then
/// raised the detector's reference so every honest sample looked like a collapse.
#[test]
fn buffered_reads_do_not_inflate_the_rate_estimate() {
    let n = 1usize;
    let sources: Vec<Source> = (0..n).map(|_| src(1.0e6)).collect();
    let mut s = Scheduler::new(8 << 20, sources, &vec![1; n]).with_stall_timeout(5.0);
    let mut now = 0.0f64;
    s.tick(now);

    // A link genuinely doing 1 MB/s, delivered the way a socket actually delivers:
    // a 64 KiB window arrives, then four reads drain it back-to-back in ~20 us
    // each. Per-arrival, those four imply ~3 GB/s.
    // `dt` in the transport is the gap between consecutive arrivals, so the wait
    // for a window belongs to the FIRST read of that window; the three that drain
    // it behind that read carry microsecond gaps.
    let window = 64.0 * 1024.0;
    let wait = window / 1.0e6 - 60e-6; // 64 KiB at 1 MB/s, minus the drain time
    for _ in 0..40 {
        s.on_bytes(0, 16 << 10, now, wait);
        now += wait;
        for _ in 0..3 {
            s.on_bytes(0, 16 << 10, now, 20e-6);
            now += 20e-6;
        }
        s.tick(now);
    }

    let est = s.conn_rate(0);
    assert!(
        est < 3.0e6,
        "rate estimate {est:.0} B/s reflects buffer drain, not the ~1 MB/s link"
    );
    assert!(
        est > 0.3e6,
        "rate estimate {est:.0} B/s is implausibly low for a ~1 MB/s link"
    );
    assert!(
        !s.conn_health(0).is_suspect_or_worse(),
        "a healthy steady link must not be graded {:?}",
        s.conn_health(0)
    );
}

proptest! {
    #![proptest_config(ProptestConfig::with_cases(256))]

    /// sched13: with early issue (always, and gated), two connections per
    /// source that share the source's rate, a rate collapse on one source and
    /// its recovery: both invariants hold at every tick, the transfer finishes,
    /// and no source has more than two requests running.
    #[test]
    fn early_issue_keeps_both_invariants(
        size in 8_000_000u64..64_000_000,
        rates in prop::collection::vec(100_000u64..2_000_000, 2..5),
        change_at in 10u32..200,
        slow_by in prop_oneof![4u64..60, Just(5_000u64)],
        recover_after in prop::sample::select(vec![0u32, 150, 600]),
        burst in prop::sample::select(vec![1u64, 16_384, 65_536]),
        mode in 1u8..4,
        victim_rate in 0usize..4,
        probe in 0usize..3,
        delta in prop::sample::select(vec![0.05f64, 0.2]),
    ) {
        let n = rates.len();
        let sources: Vec<Source> = rates
            .iter()
            .map(|r| Source { gamma_est: *r as f64, delta_est: delta, ..Default::default() })
            .collect();
        let label = format!("mode={mode} victim_rate={victim_rate} probe={probe} burst={burst} delta={delta}");
        let mut s = Scheduler::new(size, sources, &vec![2; n])
            .with_stall_timeout(5.0)
            .with_divergence(false)
            .with_steal_quantum(StealQuantum::Rate)
            .with_clocked_rates(true)
            .with_low_victim_rate(victim_rate == 1)
            .with_recent_victim_rate(victim_rate == 2)
            .with_sure_victim_rate(victim_rate == 3)
            .with_idle_probe(probe >= 1)
            .with_blind_probe(probe == 2)
            .with_idle_equal(true)
            .with_idle_share(true)
            .with_early_issue(mode);
        let dt = 0.02;
        let (mut now, mut steps) = (0.0f64, 0u32);
        let mut credit = vec![0u64; 2 * n];
        while !s.is_complete() && steps < 400_000 {
            s.tick(now);
            for (i, r) in rates.iter().enumerate() {
                let slow = i == 0
                    && steps >= change_at
                    && (recover_after == 0 || steps < change_at + recover_after);
                let r = if slow { r / slow_by } else { *r };
                let running: Vec<usize> = (2 * i..2 * i + 2)
                    .filter(|&c| s.conn_range(c).is_some_and(|(_, pos, hi)| pos < hi))
                    .collect();
                for &c in &running {
                    credit[c] += (r as f64 * dt / running.len() as f64) as u64;
                    if credit[c] >= burst {
                        s.on_bytes(c, credit[c], now, dt);
                        credit[c] = 0;
                    }
                }
            }
            prop_assert!(s.coverage_holds(), "{} coverage broke at t={}", label, now);
            prop_assert!(s.liveness_holds(), "{} livelocked at t={}", label, now);
            now += dt;
            steps += 1;
        }
        prop_assert!(s.is_complete(), "{} stopped at {} of {}", label, s.bytes_held(), size);
        let st = s.stats;
        prop_assert!(st.idle_steals >= st.early_issues, "{}", label);
        if mode == 1 {
            prop_assert_eq!(st.early_waits, 0, "{}", label);
        }
    }
}
