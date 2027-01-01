//! A client refused in its opening burst must ask for a second connection again
//! while the transfer is still running.

use hya_core::{Scheduler, Source};
use hya_net::{run_transfer, Target, TlsCapableConnector};
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream};

const SIZE: u64 = 16 * 1024 * 1024;
const SLICE: u64 = 16 * 1024;
/// How long the origin serves one connection before it allows two, as one does
/// whose count still holds a slot for a connection that has just closed.
const NARROW: Duration = Duration::from_secs(2);

fn byte_at(off: u64) -> u8 {
    (off % 251) as u8
}

#[derive(Default)]
struct Origin {
    serving: AtomicUsize,
    peak: AtomicUsize,
    refused: AtomicUsize,
}

impl Origin {
    async fn answer(&self, mut s: TcpStream, allowed: usize) {
        let mut head = Vec::new();
        let mut buf = [0u8; 1024];
        while !head.windows(4).any(|w| w == b"\r\n\r\n") {
            match s.read(&mut buf).await {
                Ok(0) | Err(_) => return,
                Ok(n) => head.extend_from_slice(&buf[..n]),
            }
        }
        let head = String::from_utf8_lossy(&head).to_ascii_lowercase();
        let (lo, hi) = head
            .split_once("range: bytes=")
            .and_then(|(_, r)| r.lines().next()?.split_once('-'))
            .expect("every request names a range");
        let lo: u64 = lo.parse().expect("range start");
        let hi: u64 = hi.trim().parse().unwrap_or(SIZE - 1);

        let serving = self.serving.fetch_add(1, Ordering::SeqCst) + 1;
        if serving > allowed {
            self.serving.fetch_sub(1, Ordering::SeqCst);
            self.refused.fetch_add(1, Ordering::SeqCst);
            let _ = s
                .write_all(
                    b"HTTP/1.1 429 Too Many Requests\r\nRetry-After: 1\r\n\
                      Content-Length: 0\r\nConnection: close\r\n\r\n",
                )
                .await;
            return;
        }
        self.peak.fetch_max(serving, Ordering::SeqCst);
        let head = format!(
            "HTTP/1.1 206 Partial Content\r\nContent-Length: {}\r\nETag: \"one\"\r\n\
             Content-Range: bytes {lo}-{hi}/{SIZE}\r\nConnection: close\r\n\r\n",
            hi - lo + 1
        );
        let mut alive = s.write_all(head.as_bytes()).await.is_ok();
        let mut off = lo;
        while alive && off <= hi {
            let end = (off + SLICE).min(hi + 1);
            let body: Vec<u8> = (off..end).map(byte_at).collect();
            alive = s.write_all(&body).await.is_ok();
            off = end;
            tokio::time::sleep(Duration::from_millis(12)).await;
        }
        self.serving.fetch_sub(1, Ordering::SeqCst);
    }
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn a_refused_opening_burst_does_not_cap_the_whole_transfer() {
    let origin = Arc::new(Origin::default());
    let listener = TcpListener::bind("127.0.0.1:0").await.expect("bind");
    let port = listener.local_addr().expect("addr").port();
    let serving = origin.clone();
    tokio::spawn(async move {
        let opened = Instant::now();
        while let Ok((s, _)) = listener.accept().await {
            let origin = serving.clone();
            let allowed = if opened.elapsed() < NARROW { 1 } else { 2 };
            tokio::spawn(async move { origin.answer(s, allowed).await });
        }
    });

    let out = std::env::temp_dir().join(format!("hydra_recovery_{}.bin", std::process::id()));
    let sched = Scheduler::new(SIZE, vec![Source::default()], &[4]).with_stall_timeout(3.0);
    let run = run_transfer(
        Arc::new(TlsCapableConnector::new().expect("client")),
        vec![Target::direct("127.0.0.1", port, "/obj")],
        &[4],
        SIZE,
        out.to_str().expect("utf-8 path"),
        sched,
    );
    tokio::time::timeout(Duration::from_secs(60), run)
        .await
        .expect("no livelock")
        .expect("the object arrives");

    let data = std::fs::read(&out).expect("output");
    let _ = std::fs::remove_file(&out);
    assert_eq!(data.len() as u64, SIZE);
    assert!(data.iter().zip(0..).all(|(b, off)| *b == byte_at(off)));
    let refused = origin.refused.load(Ordering::SeqCst);
    assert!(
        refused >= 3,
        "only {refused} refusals: nothing to recover from"
    );
    assert!(refused <= 12, "{refused} refusals: the client kept asking");
    assert_eq!(
        origin.peak.load(Ordering::SeqCst),
        2,
        "the second connection was never asked for again"
    );
}
