//! Bytes read off the sockets against bytes the object needs, and the setup
//! timings, as a transfer reports them.
//!
//! The origin's served-byte counter is the audit: a connection that reads past
//! the end it was given, or a span fetched twice, shows as payload read above
//! the object size, and the telemetry must say so.

use hya_core::{Scheduler, Source};
use hya_net::origin::OriginSet;
use hya_net::telemetry::Telemetry;
use hya_net::{run_transfer, Metered, Target};
use std::sync::atomic::Ordering;
use std::sync::Arc;
use std::time::Instant;

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn a_transfer_reports_payload_read_written_and_a_setup_row_per_source() {
    const SIZE: u64 = 6 * 1024 * 1024;
    let net = Arc::new(OriginSet::new());
    let (port, ctl) = net.spawn(SIZE, 6 * 1024 * 1024);
    let telemetry = Arc::new(Telemetry::new(Instant::now()));
    let connector = Arc::new(Metered::new(net.clone(), telemetry.clone()));

    let out = std::env::temp_dir().join("hydra_telemetry_e2e.bin");
    let outs = out.to_string_lossy().to_string();
    let _ = std::fs::remove_file(&out);
    let sched = Scheduler::new(
        SIZE,
        vec![Source {
            gamma_est: 1.5e6,
            delta_est: 0.01,
            ..Default::default()
        }],
        &[6],
    )
    .with_stall_timeout(5.0);
    let target = Target::direct("127.0.0.1", port, "/obj");
    let (_elapsed, requests) = run_transfer(connector, vec![target], &[6], SIZE, &outs, sched)
        .await
        .expect("transfer must complete");

    let report = telemetry.report();
    let served = ctl.served.load(Ordering::Relaxed);
    assert!(
        report.payload_bytes_read >= SIZE,
        "read {} of a {SIZE}-byte object",
        report.payload_bytes_read
    );
    assert!(
        report.payload_bytes_read <= served,
        "read {} but the origin only served {served}",
        report.payload_bytes_read
    );
    let wasted = report.payload_bytes_read - SIZE;
    println!(
        "read {} written {} served {served} wasted {wasted} ({requests} requests)",
        report.payload_bytes_read, report.payload_bytes_written
    );
    assert!(
        wasted <= 96 * 1024,
        "{wasted} bytes read twice or past the range ({requests} requests)"
    );
    assert!(
        report.payload_bytes_written >= SIZE
            && report.payload_bytes_written <= report.payload_bytes_read,
        "written {} read {}",
        report.payload_bytes_written,
        report.payload_bytes_read
    );

    assert_eq!(report.sources.len(), 1);
    let source = &report.sources[0];
    assert_eq!((source.host.as_str(), source.port), ("127.0.0.1", port));
    assert!(source.connect.count >= 1 && source.connect.first_s >= 0.0);
    let issued = source
        .first_get_issued_s
        .expect("a range request was issued");
    assert!(issued >= 0.0 && issued <= telemetry.elapsed());
    let _ = std::fs::remove_file(&out);
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_probe_reports_the_wait_for_its_first_response_byte() {
    const SIZE: u64 = 64 * 1024;
    let net = Arc::new(OriginSet::new());
    let (port, _ctl) = net.spawn(SIZE, 1024 * 1024);
    let telemetry = Arc::new(Telemetry::new(Instant::now()));
    let connector = Metered::new(net.clone(), telemetry.clone());
    let target = Target::direct("127.0.0.1", port, "/obj");

    let probe = hya_net::probe_resilient(&connector, &target)
        .await
        .expect("the probe is answered");
    assert_eq!(probe.size, SIZE);

    let report = telemetry.report();
    let source = &report.sources[0];
    assert_eq!(source.probe_first_byte.count, 1);
    assert!(source.probe_first_byte.first_s >= 0.0);
    assert_eq!(report.payload_bytes_read, 0, "a probe reads no payload");
    assert_eq!(source.first_get_issued_s, None);
}
