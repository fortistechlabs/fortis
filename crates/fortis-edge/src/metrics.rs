//! A handful of counters, rendered as Prometheus text at `/metrics`.

use std::sync::atomic::{AtomicU64, Ordering};

#[derive(Default)]
pub struct Metrics {
    pub requests: AtomicU64,
    pub registered: AtomicU64,
    pub cache_hits: AtomicU64,
    pub rate_limited: AtomicU64,
    pub unauthorized: AtomicU64,
    pub upstream_errors: AtomicU64,
    pub crash_reports: AtomicU64,
    pub fee_rejected: AtomicU64,
    pub fee_exempt_lightning: AtomicU64,
    pub fee_exempt_replay: AtomicU64,
    pub panics: AtomicU64,
    pub vss_requests: AtomicU64,
    pub vss_upstream_errors: AtomicU64,
    pub vss_too_large: AtomicU64,
    pub vss_rate_limited: AtomicU64,
    pub vss_quota_exceeded: AtomicU64,
    pub vss_busy: AtomicU64,
    pub vss_put_bytes: AtomicU64,
}

impl Metrics {
    pub fn inc(field: &AtomicU64) {
        field.fetch_add(1, Ordering::Relaxed);
    }

    pub fn add(field: &AtomicU64, n: u64) {
        field.fetch_add(n, Ordering::Relaxed);
    }

    pub fn render(&self) -> String {
        let g = |f: &AtomicU64| f.load(Ordering::Relaxed);
        let mut s = String::new();
        for (name, help, val) in [
            ("fortis_edge_requests_total", "requests received", g(&self.requests)),
            ("fortis_edge_registered_total", "tokens issued", g(&self.registered)),
            ("fortis_edge_cache_hits_total", "responses served from cache", g(&self.cache_hits)),
            ("fortis_edge_rate_limited_total", "requests rejected by the limiter", g(&self.rate_limited)),
            ("fortis_edge_unauthorized_total", "requests with a missing/bad token", g(&self.unauthorized)),
            ("fortis_edge_upstream_errors_total", "failed upstream calls", g(&self.upstream_errors)),
            ("fortis_edge_crash_reports_total", "crash reports accepted", g(&self.crash_reports)),
            ("fortis_edge_fee_rejected_total", "broadcasts rejected for not paying the service fee", g(&self.fee_rejected)),
            ("fortis_edge_fee_exempt_lightning_total", "broadcasts let through without the service fee as Lightning transactions", g(&self.fee_exempt_lightning)),
            ("fortis_edge_fee_exempt_replay_total", "broadcasts let through without the service fee as replays of a transaction confirmed on the other chain", g(&self.fee_exempt_replay)),
            ("fortis_edge_panics_total", "request handlers that panicked and were caught", g(&self.panics)),
            ("fortis_edge_vss_requests_total", "/ln/vss requests forwarded to the VSS upstream", g(&self.vss_requests)),
            ("fortis_edge_vss_upstream_errors_total", "/ln/vss upstream failures (timeout, unreachable, oversized answer)", g(&self.vss_upstream_errors)),
            ("fortis_edge_vss_too_large_total", "/ln/vss requests refused for a body over --vss-max-body", g(&self.vss_too_large)),
            ("fortis_edge_vss_quota_exceeded_total", "/ln/vss writes refused for passing --vss-quota-bytes-per-hour", g(&self.vss_quota_exceeded)),
            ("fortis_edge_vss_put_bytes_total", "bytes of /ln/vss putObjects bodies forwarded (watch this to see the VSS disk filling)", g(&self.vss_put_bytes)),
            ("fortis_edge_vss_busy_total", "/ln/vss requests refused because --vss-max-concurrent were already running", g(&self.vss_busy)),
            ("fortis_edge_vss_rate_limited_total", "/ln/vss requests rejected by the VSS limiter", g(&self.vss_rate_limited)),
        ] {
            s.push_str(&format!("# HELP {name} {help}\n# TYPE {name} counter\n{name} {val}\n"));
        }
        s
    }
}
