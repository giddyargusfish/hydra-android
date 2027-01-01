//! What a transfer makes of a range response that is not the plain answer it
//! asked for: shorter than requested, a `200`, or another version of the object.

use hya_core::{Scheduler, Source};
use hya_net::origin::{byte_at, OriginControl, OriginSet};
use hya_net::{
    probe, run_transfer_tick, run_transfer_with_reserves, Bench, RangeFault, SparseSink, Target,
};
use std::sync::atomic::Ordering;
use std::sync::Arc;
use std::time::{Duration, Instant};

const SIZE: u64 = 2 * 1024 * 1024;
const FAST: u64 = 64 * 1024 * 1024;

struct Output(std::path::PathBuf);

impl Output {
    fn new(name: &str) -> Self {
        Self(std::env::temp_dir().join(format!("hydra_ranges_{name}_{}", std::process::id())))
    }

    fn path(&self) -> String {
        self.0.to_string_lossy().into_owned()
    }

    fn assert_exact(&self) {
        let data = std::fs::read(&self.0).unwrap();
        assert_eq!(data.len() as u64, SIZE);
        let wrong = data
            .iter()
            .enumerate()
            .position(|(i, b)| *b != byte_at(i as u64));
        assert_eq!(wrong, None, "first wrong byte");
    }
}

impl Drop for Output {
    fn drop(&mut self) {
        let _ = std::fs::remove_file(&self.0);
    }
}

fn at(port: u16) -> Target {
    Target::direct("127.0.0.1", port, "/obj")
}

fn scheduler(per: &[usize]) -> Scheduler {
    let source = Source {
        gamma_est: 8e6,
        delta_est: 0.01,
        ..Default::default()
    };
    Scheduler::new(SIZE, vec![source; per.len()], per).with_stall_timeout(3.0)
}

async fn fetch(
    net: &Arc<OriginSet>,
    targets: Vec<Target>,
    per: &[usize],
    out: &Output,
) -> std::io::Result<(f64, u64)> {
    let sched = scheduler(per);
    run_transfer_tick(net.clone(), targets, per, SIZE, &out.path(), sched, 5).await
}

fn requests(ctl: &OriginControl) -> u64 {
    ctl.requests.load(Ordering::Relaxed)
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn a_server_that_answers_in_small_pieces_is_asked_for_the_rest_at_once() {
    for (name, chunked) in [("short_plain", 0), ("short_chunked", 4096)] {
        let net = Arc::new(OriginSet::new());
        let (port, ctl) = net.spawn(SIZE, FAST);
        ctl.keep_alive.store(true, Ordering::Relaxed);
        ctl.largest_range.store(64 * 1024, Ordering::Relaxed);
        ctl.chunked.store(chunked, Ordering::Relaxed);
        let out = Output::new(name);
        let began = Instant::now();
        // One connection, so no steal can cut a range the origin is already
        // sending and make the count below about something else.
        fetch(&net, vec![at(port)], &[1], &out).await.unwrap();
        out.assert_exact();
        assert!(
            began.elapsed() < Duration::from_secs(3),
            "{name}: short answers were waited out: {:?}",
            began.elapsed()
        );
        assert_eq!(
            ctl.served.load(Ordering::Relaxed),
            SIZE,
            "{name}: a byte that had arrived was asked for again"
        );
    }
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn short_answers_do_not_cost_a_mirror_its_seat() {
    let net = Arc::new(OriginSet::new());
    let (port, ctl) = net.spawn(SIZE, FAST);
    let (spare, spare_ctl) = net.spawn(SIZE, FAST);
    ctl.largest_range.store(64 * 1024, Ordering::Relaxed);
    let out = Output::new("short_bench");
    let sink = Arc::new(SparseSink::create(&out.path(), SIZE).unwrap());
    let bench = Bench::fixed(vec![hya_net::Reserve {
        target: at(spare),
        plan: hya_core::SourcePlan::default(),
        host: "spare".into(),
    }]);
    run_transfer_with_reserves(
        net.clone(),
        vec![at(port)],
        &[2],
        SIZE,
        sink,
        scheduler(&[2]),
        5,
        &mut |_, _| {},
        hya_net::polite::Pace::unlimited(),
        None,
        bench,
        None,
    )
    .await
    .unwrap();
    out.assert_exact();
    assert_eq!(requests(&spare_ctl), 0, "the reserve was called in");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn a_lone_source_that_starts_ignoring_ranges_is_reported_as_that() {
    let net = Arc::new(OriginSet::new());
    let (port, ctl) = net.spawn(SIZE, FAST);
    ctl.ignore_ranges_after.store(1, Ordering::Relaxed);
    let out = Output::new("ignored");
    let e = fetch(&net, vec![at(port)], &[4], &out).await.unwrap_err();
    assert!(
        matches!(RangeFault::of(&e), Some(RangeFault::Ignored { from }) if from > 0),
        "{e}"
    );
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn an_object_replaced_mid_transfer_is_never_spliced() {
    let net = Arc::new(OriginSet::new());
    let (port, ctl) = net.spawn(SIZE, FAST);
    let seen = probe(net.as_ref(), &at(port)).await.unwrap();
    ctl.replaced_after.store(2, Ordering::Relaxed);
    let out = Output::new("replaced");
    let e = fetch(&net, vec![at(port).expecting(&seen)], &[4], &out)
        .await
        .unwrap_err();
    assert_eq!(RangeFault::of(&e), Some(RangeFault::ObjectChanged), "{e}");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn the_other_mirrors_finish_without_the_one_that_changed() {
    type Break = fn(&OriginControl);
    let breaks: [(&str, Break); 2] = [
        ("mirror_replaced", |c| {
            c.replaced_after.store(1, Ordering::Relaxed)
        }),
        ("mirror_ignores", |c| {
            c.ignore_ranges_after.store(1, Ordering::Relaxed)
        }),
    ];
    for (name, break_it) in breaks {
        let net = Arc::new(OriginSet::new());
        let (good, _) = net.spawn(SIZE, 4 * 1024 * 1024);
        let (bad, bad_ctl) = net.spawn(SIZE, FAST);
        let seen = probe(net.as_ref(), &at(good)).await.unwrap();
        let other = probe(net.as_ref(), &at(bad)).await.unwrap();
        break_it(&bad_ctl);
        let out = Output::new(name);
        let targets = vec![at(good).expecting(&seen), at(bad).expecting(&other)];
        fetch(&net, targets, &[2, 2], &out).await.unwrap();
        out.assert_exact();
        assert!(
            requests(&bad_ctl) <= 6,
            "{name}: asked {} times",
            requests(&bad_ctl)
        );
    }
}
