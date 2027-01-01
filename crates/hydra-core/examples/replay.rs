//! Replay a recorded or synthetic trace through the scheduler and print what it
//! did, tick by tick.
//!
//! `replay trace.json` writes one JSON object per line: the actions of the tick,
//! the scheduler's state after it, and the state the next tick starts from once the
//! tick's bytes have arrived. The record format is shared with the simulator's
//! replay mode (`replay_sim.py`), so the two can be compared line by line.
//!
//! The trace holds the world, not the decisions: per-connection rates or byte
//! counts, request set-up delays, failures, limit changes, source retirements. The
//! driver below turns the scheduler's actions into a transport that obeys them.
//!
//! Trace fields: `size`, `tick_s`, `max_ticks`, `stall_timeout_s`, `config`
//! (`"shipped"`, `"v2"` or an object of switches: `idle`, `divergence`,
//! `profit`, `alpha`, `gate`, `quantum`, `min_reduction`), `active_limit`, `sources` (each
//! with `conns`, `gamma`, `delta_s`, `setup_ticks`) and `events`, each with a
//! `tick` and any of `rate` (conn to bytes/s, persists), `deliver` (conn to bytes,
//! this tick only), `error` (`[conn, retry_after_s]`), `active_limit`, `retire`
//! (source indices) and `suspend` (`[source, seconds]`).

use hya_core::sched::{ProfitTest, StealConfig, StealGate, StealPolicy, StealQuantum};
use hya_core::{Action, Scheduler, Snapshot, Source};
use serde_json::{json, Value};
use std::io::Write;

struct Request {
    pos: u64,
    hi: u64,
    first_byte_tick: u64,
}

fn number(v: &Value, key: &str, default: f64) -> f64 {
    v.get(key).and_then(Value::as_f64).unwrap_or(default)
}

fn config_from(v: Option<&Value>) -> StealConfig {
    let Some(v) = v else {
        return StealConfig::shipped();
    };
    if let Some(name) = v.as_str() {
        return match name {
            "v2" => StealConfig::v2(),
            _ => StealConfig::shipped(),
        };
    }
    let text = |k: &str| v.get(k).and_then(Value::as_str);
    StealConfig {
        idle: text("idle")
            .and_then(StealPolicy::from_name)
            .unwrap_or_default(),
        divergence: v.get("divergence").and_then(Value::as_bool).unwrap_or(true),
        profit: text("profit")
            .and_then(ProfitTest::from_name)
            .unwrap_or_default(),
        deadband_alpha: number(v, "alpha", 0.0),
        gate: text("gate")
            .and_then(StealGate::from_name)
            .unwrap_or_default(),
        quantum: v
            .get("quantum")
            .and_then(|q| match q.as_u64() {
                Some(b) => Some(StealQuantum::Fixed(b)),
                None => q.as_str().and_then(StealQuantum::from_name),
            })
            .unwrap_or(StealQuantum::SHIPPED),
        min_reduction: v
            .get("min_reduction")
            .and_then(Value::as_f64)
            .filter(|a| a.is_finite() && *a >= 0.0),
    }
}

fn pair(v: &Value) -> (usize, f64) {
    (
        v[0].as_u64().unwrap_or(0) as usize,
        v[1].as_f64().unwrap_or(0.0),
    )
}

fn ranges(r: &[(u64, u64)]) -> Value {
    Value::Array(r.iter().map(|&(lo, hi)| json!([lo, hi])).collect())
}

fn action_json(a: &Action) -> Value {
    match a {
        Action::Request { conn, range } => json!(["request", conn, range.lo, range.hi]),
        Action::Cancel { conn } => json!(["cancel", conn]),
        Action::Shrink { conn, hi } => json!(["shrink", conn, hi]),
    }
}

fn state_json(s: &Scheduler, snap: &Snapshot) -> Value {
    let conns: Vec<Value> = snap
        .conns
        .iter()
        .map(|c| {
            json!({
                "a": c.active.map(|(lo, pos, hi)| json!([lo, pos, hi])),
                "q": c.queued.map(|(lo, hi)| json!([lo, hi])),
                "rate": c.rate,
                "health": format!("{:?}", c.health),
                "samples": c.samples,
                "stalled": c.stalled,
                "setup_end": c.setup_end,
                "lp": c.last_progress,
            })
        })
        .collect();
    let sources: Vec<Value> = snap
        .sources
        .iter()
        .map(|x| json!({"live": x.live, "susp": x.suspended_until, "stalls": x.consecutive_stalls}))
        .collect();
    let limit = (snap.active_limit != usize::MAX).then_some(snap.active_limit);
    json!({
        "conns": conns,
        "sources": sources,
        "unassigned": ranges(&snap.unassigned),
        "held": snap.held,
        "cov": s.coverage_holds(),
        "live": s.liveness_holds(),
        "requests": s.stats.requests,
        "repairs": s.stats.repairs,
        "reclaims": s.stats.reclaims,
        "limit": limit,
        "cand": snap.repair_candidate.map(|(v, since)| json!([v, since])),
    })
}

fn main() {
    let path = std::env::args().nth(1).unwrap_or_else(|| {
        eprintln!("usage: replay <trace.json>");
        std::process::exit(2);
    });
    let text = std::fs::read_to_string(&path).unwrap_or_else(|e| {
        eprintln!("replay: {path}: {e}");
        std::process::exit(2);
    });
    let trace: Value = serde_json::from_str(&text).unwrap_or_else(|e| {
        eprintln!("replay: {path}: {e}");
        std::process::exit(2);
    });

    let size = trace["size"].as_u64().expect("trace needs a size");
    let tick_s = number(&trace, "tick_s", 0.02);
    let max_ticks = number(&trace, "max_ticks", 50_000.0) as u64;
    let stall = number(&trace, "stall_timeout_s", 1.0);
    let mut sources = Vec::new();
    let mut per = Vec::new();
    let mut setup_ticks = Vec::new();
    let mut owner = Vec::new();
    for (i, s) in trace["sources"]
        .as_array()
        .expect("sources")
        .iter()
        .enumerate()
    {
        let conns = s["conns"].as_u64().unwrap_or(1) as usize;
        sources.push(Source {
            gamma_est: number(s, "gamma", 1e6),
            delta_est: number(s, "delta_s", 0.05),
            ..Default::default()
        });
        per.push(conns);
        for _ in 0..conns {
            setup_ticks.push(number(s, "setup_ticks", 3.0) as u64);
            owner.push(i);
        }
    }
    let n = owner.len();
    let mut sched = Scheduler::new(size, sources, &per)
        .with_stall_timeout(stall)
        .with_steal_config(config_from(trace.get("config")));
    if let Some(limit) = trace["active_limit"].as_u64() {
        sched.set_active_limit(limit as usize);
    }
    let events = trace["events"].as_array().cloned().unwrap_or_default();
    let mut next_event = 0usize;
    let mut rates = vec![0.0f64; n];
    let mut transport: Vec<Option<Request>> = (0..n).map(|_| None).collect();

    let out = std::io::stdout();
    let mut out = std::io::BufWriter::new(out.lock());
    let mut k = 0u64;
    while k < max_ticks {
        let now = k as f64 * tick_s;
        let mut explicit: Vec<Option<u64>> = vec![None; n];
        let mut applied = Vec::new();
        while next_event < events.len() && events[next_event]["tick"].as_u64() == Some(k) {
            let e = &events[next_event];
            next_event += 1;
            if let Some(limit) = e["active_limit"].as_u64() {
                sched.set_active_limit(limit as usize);
                applied.push(json!(["active_limit", limit]));
            }
            for src in e["retire"].as_array().into_iter().flatten() {
                let src = src.as_u64().unwrap_or(0) as usize;
                for j in sched.retire_source(src) {
                    transport[j] = None;
                }
                applied.push(json!(["retire", src]));
            }
            for sp in e["suspend"].as_array().into_iter().flatten() {
                let (src, secs) = pair(sp);
                sched.suspend_source(src, now + secs);
                for j in (0..n).filter(|&j| owner[j] == src) {
                    transport[j] = None;
                }
                applied.push(json!(["suspend", src, secs]));
            }
            for er in e["error"].as_array().into_iter().flatten() {
                let (conn, retry) = pair(er);
                sched.on_conn_error(conn, now, retry);
                transport[conn] = None;
                applied.push(json!(["error", conn, retry]));
            }
            for (key, r) in e["rate"].as_object().into_iter().flatten() {
                if let (Ok(j), Some(r)) = (key.parse::<usize>(), r.as_f64()) {
                    rates[j] = r;
                }
            }
            for (key, b) in e["deliver"].as_object().into_iter().flatten() {
                if let (Ok(j), Some(b)) = (key.parse::<usize>(), b.as_u64()) {
                    explicit[j] = Some(b);
                }
            }
        }

        let acts = sched.tick(now);
        for a in &acts {
            match *a {
                Action::Request { conn, range } => {
                    transport[conn] = Some(Request {
                        pos: range.lo,
                        hi: range.hi,
                        first_byte_tick: k + setup_ticks[conn],
                    });
                }
                Action::Cancel { conn } => transport[conn] = None,
                Action::Shrink { conn, hi } => {
                    if let Some(r) = transport[conn].as_mut() {
                        r.hi = r.hi.min(hi);
                    }
                }
            }
        }
        let after = state_json(&sched, &sched.snapshot());

        let mut first_bytes = Vec::new();
        let mut delivered = Vec::new();
        for j in 0..n {
            let Some(r) = transport[j].as_mut() else {
                continue;
            };
            if k < r.first_byte_tick {
                continue;
            }
            if k == r.first_byte_tick {
                first_bytes.push(j);
            }
            let want = explicit[j].unwrap_or((rates[j] * tick_s) as u64);
            let bytes = want.min(r.hi.saturating_sub(r.pos));
            if bytes == 0 {
                continue;
            }
            sched.on_bytes_at(j, r.pos, bytes, now, tick_s);
            delivered.push(json!([j, bytes]));
            r.pos += bytes;
            if r.pos >= r.hi {
                transport[j] = None;
            }
        }
        let snap = sched.snapshot();
        let tr: Vec<Value> = transport
            .iter()
            .map(|r| match r {
                Some(r) => json!([r.pos, r.hi, r.first_byte_tick]),
                None => Value::Null,
            })
            .collect();
        let record = json!({
            "k": k,
            "t": now,
            "ev": applied,
            "acts": acts.iter().map(action_json).collect::<Vec<_>>(),
            "state": after,
            "fb": first_bytes,
            "dl": delivered,
            "post": {
                "conns": snap.conns.iter().map(|c| json!({
                    "a": c.active.map(|(lo, pos, hi)| json!([lo, pos, hi])),
                    "q": c.queued.map(|(lo, hi)| json!([lo, hi])),
                    "setup_end": c.setup_end,
                    "lp": c.last_progress,
                    "rate": c.rate,
                })).collect::<Vec<_>>(),
                "unassigned": ranges(&snap.unassigned),
                "held": snap.held,
                "stalls": snap.sources.iter().map(|x| x.consecutive_stalls).collect::<Vec<_>>(),
                "tr": tr,
            },
        });
        writeln!(out, "{record}").expect("stdout");
        k += 1;
        if sched.is_complete() {
            break;
        }
    }
    writeln!(
        out,
        "{}",
        json!({"done": true, "ticks": k, "complete": sched.is_complete(), "held": sched.bytes_held()})
    )
    .expect("stdout");
    // Steal counters on stderr, on request only: stdout stays the record the
    // differential test hashes.
    if std::env::var_os("REPLAY_STATS").is_some() {
        let st = sched.stats;
        eprintln!(
            "{}",
            json!({
                "ticks": k, "complete": sched.is_complete(), "requests": st.requests,
                "repairs": st.repairs, "idle_steals": st.idle_steals,
                "divergence_steals": st.repairs.saturating_sub(st.idle_steals),
                "shrinks": st.shrinks, "reclaims": st.reclaims,
                "min_reduction_refusals": st.min_reduction_refusals,
                "topups": st.topups, "rebinds": st.rebinds, "probes": st.probes, "blind_probes": st.blind_probes,
                "early_issues": st.early_issues, "early_waits": st.early_waits,
            })
        );
    }
}
