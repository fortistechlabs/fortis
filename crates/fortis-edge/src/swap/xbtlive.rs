//! xbt.live reference price for the P2P swap: sat of BTC per 1 XBT. Swaps trade
//! at the users' own limit prices; this is only shown next to them
//! (`GET /swap/quote`), with `ok` saying whether the rule below passes.
//!
//! The Android app re-implements this exact rule against the same fixtures
//! (`tests/fixtures/xbtlive/`), so keep it simple.
//!
//! Wire shape (public, no auth): `GET {base}/api/price` ->
//! `{"updated":ms,"price":<USD per XBT>,"btcUsd":<USD per BTC>,"priceSource":"..",..}`.
//!
//! Rule:
//! 1. `price` and `btcUsd` must be finite and positive, and `updated` a whole
//!    number of milliseconds; anything else is an `Upstream` error (no reference).
//! 2. The reference is `round(price / btcUsd * 1e8)`.
//! 3. It is `ok` only when `now - updated/1000 <= MAX_AGE_SECS` (the feed's own
//!    clock, never our fetch time; re-checked on every call, also for cached
//!    data) and `priceSource` does not name Neoxa (its exchange reported a
//!    breach on 2026-11-29; a price from it is shown but never trusted).

use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Mutex;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use serde_json::Value;

pub const MAX_AGE_SECS: u64 = 120;
const CACHE_SECS: u64 = 10;

#[derive(Debug, Clone, PartialEq)]
pub enum QuoteError {
    Stale,
    Untrusted,
    Upstream(String),
}

/// What the feed said: BTC per XBT in sat, when it was computed (unix s), and its source.
#[derive(Debug, Clone, PartialEq)]
pub struct Quote {
    pub price_sat_per_xbt: u64,
    pub updated: u64,
    pub source: String,
}

fn up<E: std::fmt::Display>(e: E) -> QuoteError {
    QuoteError::Upstream(e.to_string())
}

pub fn parse_quote(body: &str) -> Result<Quote, QuoteError> {
    let v: Value = serde_json::from_str(body).map_err(up)?;
    let pos = |k: &str| {
        v.get(k)
            .and_then(Value::as_f64)
            .filter(|n| n.is_finite() && *n > 0.0)
            .ok_or_else(|| up(format!("no {k}")))
    };
    let (usd, btc) = (pos("price")?, pos("btcUsd")?);
    let updated_ms = v.get("updated").and_then(Value::as_u64).ok_or_else(|| up("no updated"))?;
    let sat = (usd / btc * 1e8).round();
    if !(sat >= 1.0) || !sat.is_finite() {
        return Err(up("price out of range"));
    }
    Ok(Quote {
        price_sat_per_xbt: sat as u64,
        updated: updated_ms / 1000,
        source: v.get("priceSource").and_then(Value::as_str).unwrap_or("").to_string(),
    })
}

/// The reference: the price whatever the checks say, and whether [`price_from`] accepts it.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Reference {
    pub price_sat_per_xbt: u64,
    pub ok: bool,
}

pub fn reference_from(q: &Quote, now: u64) -> Reference {
    Reference { price_sat_per_xbt: q.price_sat_per_xbt, ok: price_from(q, now).is_ok() }
}

/// sat of BTC per 1 XBT. See the module doc for the rule.
pub fn price_from(q: &Quote, now: u64) -> Result<u64, QuoteError> {
    if now.saturating_sub(q.updated) > MAX_AGE_SECS {
        return Err(QuoteError::Stale);
    }
    if q.source.to_lowercase().contains("neoxa") {
        return Err(QuoteError::Untrusted);
    }
    Ok(q.price_sat_per_xbt)
}

fn unix_now() -> u64 {
    SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_secs()).unwrap_or(0)
}

struct Snapshot {
    at: Instant,
    quote: Quote,
}

pub struct XbtLive {
    base: String,
    agent: ureq::Agent,
    /// The last good snapshot. Only ever locked briefly: never across a fetch.
    cache: Mutex<Option<Snapshot>>,
    /// When the last fetch failed; no refetch until `CACHE_SECS` after it, so
    /// an outage doesn't make every request wait out the agent timeout.
    failed_at: Mutex<Option<Instant>>,
    /// Set while one caller fetches; everyone else answers from `cache`.
    refreshing: AtomicBool,
    #[cfg(test)]
    fetches: std::sync::atomic::AtomicUsize,
}

/// Clears `refreshing` when the fetching caller is done, even on a panic.
struct Refreshing<'a>(&'a AtomicBool);

impl Drop for Refreshing<'_> {
    fn drop(&mut self) {
        self.0.store(false, Ordering::Release);
    }
}

impl XbtLive {
    pub fn new(base_url: String) -> Self {
        let mut b = ureq::AgentBuilder::new().timeout(Duration::from_secs(15));
        if let Ok(tls) = native_tls::TlsConnector::new() {
            b = b.tls_connector(std::sync::Arc::new(tls));
        }
        Self {
            base: base_url.trim_end_matches('/').to_string(),
            agent: b.build(),
            cache: Mutex::new(None),
            failed_at: Mutex::new(None),
            refreshing: AtomicBool::new(false),
            #[cfg(test)]
            fetches: std::sync::atomic::AtomicUsize::new(0),
        }
    }

    fn fetch(&self) -> Result<Snapshot, QuoteError> {
        #[cfg(test)]
        self.fetches.fetch_add(1, std::sync::atomic::Ordering::SeqCst);
        let url = format!("{}/api/price", self.base);
        let body = self.agent.get(&url).call().map_err(up)?.into_string().map_err(up)?;
        Ok(Snapshot { at: Instant::now(), quote: parse_quote(&body)? })
    }

    /// Whether the cache is due a refetch: no snapshot or one older than
    /// `CACHE_SECS`, and no failed fetch within the last `CACHE_SECS`.
    fn due(&self) -> bool {
        let stale = self
            .cache
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .as_ref()
            .is_none_or(|s| s.at.elapsed().as_secs() >= CACHE_SECS);
        stale
            && !self
                .failed_at
                .lock()
                .unwrap_or_else(|e| e.into_inner())
                .is_some_and(|t| t.elapsed().as_secs() < CACHE_SECS)
    }

    /// The reference now; refetches at most every 10 s, and never within
    /// 10 s of a failed fetch. Single-flight: one caller fetches (without
    /// holding the cache lock) while every concurrent caller answers at once
    /// from the last good snapshot, whose age makes `ok` false once stale.
    /// `None` when there has never been a good snapshot.
    pub fn reference(&self) -> Option<Reference> {
        if self.due()
            && self
                .refreshing
                .compare_exchange(false, true, Ordering::Acquire, Ordering::Relaxed)
                .is_ok()
        {
            let _done = Refreshing(&self.refreshing);
            // Another caller may have refreshed between `due` and winning the flag.
            if self.due() {
                match self.fetch() {
                    Ok(snap) => {
                        *self.cache.lock().unwrap_or_else(|e| e.into_inner()) = Some(snap);
                        *self.failed_at.lock().unwrap_or_else(|e| e.into_inner()) = None;
                    }
                    Err(_) => {
                        *self.failed_at.lock().unwrap_or_else(|e| e.into_inner()) = Some(Instant::now());
                    }
                }
            }
        }
        let c = self.cache.lock().unwrap_or_else(|e| e.into_inner());
        let s = c.as_ref()?;
        Some(reference_from(&s.quote, unix_now()))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const OK: &str = include_str!("../../tests/fixtures/xbtlive/price_ok.json");
    const NEOXA: &str = include_str!("../../tests/fixtures/xbtlive/price_neoxa.json");
    /// `updated` (ms) of the fixtures, in seconds.
    const UPDATED: u64 = 1_795_982_323;

    fn quote(s: &str) -> Quote {
        parse_quote(s).unwrap()
    }

    #[test]
    fn price_is_xbt_usd_over_btc_usd() {
        // 605.388 USD per XBT / 60000 USD per BTC = 0.01008980 BTC.
        assert_eq!(price_from(&quote(OK), UPDATED + 10), Ok(1_008_980));
    }

    #[test]
    fn stale_refused_by_the_feeds_own_clock() {
        assert_eq!(price_from(&quote(OK), UPDATED + 121), Err(QuoteError::Stale));
        assert!(price_from(&quote(OK), UPDATED + 120).is_ok());
    }

    #[test]
    fn a_neoxa_sourced_price_is_shown_but_never_ok() {
        assert_eq!(price_from(&quote(NEOXA), UPDATED + 10), Err(QuoteError::Untrusted));
        assert_eq!(
            reference_from(&quote(NEOXA), UPDATED + 10),
            Reference { price_sat_per_xbt: 345_310, ok: false }
        );
    }

    #[test]
    fn reference_of_fixture_is_ok_and_not_ok_when_stale() {
        assert_eq!(reference_from(&quote(OK), UPDATED + 10), Reference { price_sat_per_xbt: 1_008_980, ok: true });
        assert!(!reference_from(&quote(OK), UPDATED + 500).ok);
    }

    #[test]
    fn bad_bodies_are_upstream_errors() {
        for bad in [
            "junk",
            "{}",
            r#"{"price":0,"btcUsd":60000,"updated":1}"#,
            r#"{"price":-1,"btcUsd":60000,"updated":1}"#,
            r#"{"price":225,"btcUsd":0,"updated":1}"#,
            r#"{"price":225,"btcUsd":60000}"#,
            r#"{"price":225,"btcUsd":60000,"updated":"soon"}"#,
            r#"{"price":"225","btcUsd":60000,"updated":1}"#,
        ] {
            assert!(matches!(parse_quote(bad), Err(QuoteError::Upstream(_))), "{bad}");
        }
    }

    #[test]
    fn failed_fetch_is_not_retried_within_cache_window() {
        use std::sync::atomic::Ordering::SeqCst;
        // A port nothing listens on: connections are refused.
        let port = std::net::TcpListener::bind("127.0.0.1:0").unwrap().local_addr().unwrap().port();
        let n = XbtLive::new(format!("http://127.0.0.1:{port}"));
        assert_eq!(n.reference(), None);
        assert_eq!(n.fetches.load(SeqCst), 1);
        assert_eq!(n.reference(), None);
        assert_eq!(n.fetches.load(SeqCst), 1, "second call must not refetch");
        *n.failed_at.lock().unwrap() = Some(Instant::now() - Duration::from_secs(CACHE_SECS + 1));
        assert_eq!(n.reference(), None);
        assert_eq!(n.fetches.load(SeqCst), 2);
    }

    fn ok_snapshot(age_secs: u64) -> Snapshot {
        let mut q = quote(OK);
        q.updated = unix_now();
        Snapshot { at: Instant::now() - Duration::from_secs(age_secs), quote: q }
    }

    /// A feed that accepts connections and holds each for `secs` before hanging up without an answer.
    fn slow_stub(secs: u64) -> String {
        let l = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = l.local_addr().unwrap();
        std::thread::spawn(move || {
            for c in l.incoming().flatten() {
                std::thread::spawn(move || {
                    std::thread::sleep(Duration::from_secs(secs));
                    drop(c);
                });
            }
        });
        format!("http://{addr}")
    }

    #[test]
    fn concurrent_reference_does_not_wait_for_a_fetch_in_flight() {
        use std::sync::atomic::Ordering::SeqCst;
        let n = std::sync::Arc::new(XbtLive::new(slow_stub(2)));
        *n.cache.lock().unwrap() = Some(ok_snapshot(CACHE_SECS + 1));
        let bg = {
            let n = n.clone();
            std::thread::spawn(move || n.reference())
        };
        let t0 = Instant::now();
        while n.fetches.load(SeqCst) == 0 {
            assert!(t0.elapsed() < Duration::from_secs(5), "fetch never started");
            std::thread::yield_now();
        }
        let t = Instant::now();
        let r = n.reference();
        assert!(t.elapsed() < Duration::from_millis(500), "waited {:?} for the fetch in flight", t.elapsed());
        assert_eq!(r, Some(Reference { price_sat_per_xbt: 1_008_980, ok: true }));
        assert_eq!(n.fetches.load(SeqCst), 1, "only one caller fetches");
        assert_eq!(bg.join().unwrap(), r);
    }

    #[test]
    fn failed_refetch_keeps_last_good_snapshot() {
        use std::sync::atomic::Ordering::SeqCst;
        let port = std::net::TcpListener::bind("127.0.0.1:0").unwrap().local_addr().unwrap().port();
        let n = XbtLive::new(format!("http://127.0.0.1:{port}"));
        *n.cache.lock().unwrap() = Some(ok_snapshot(CACHE_SECS + 1));
        let good = Some(Reference { price_sat_per_xbt: 1_008_980, ok: true });
        assert_eq!(n.reference(), good);
        assert_eq!(n.fetches.load(SeqCst), 1);
        assert_eq!(n.reference(), good);
        assert_eq!(n.fetches.load(SeqCst), 1, "no refetch within the window after a failure");
    }
}
