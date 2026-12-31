//! A transaction already confirmed on one chain may be broadcast on the other without the
//! service fee. The edge finds that out itself, on the OTHER chain's upstream.
//!
//! A real `fortis-edge` process over HTTP; the two chain upstreams are stubs that answer
//! `GET /tx/<id>/status` and record what was broadcast. No bitcoind.

mod common;

use std::sync::{Arc, Mutex};

use bitcoin::hashes::Hash;
use bitcoin::secp256k1::{PublicKey, Secp256k1, SecretKey};
use bitcoin::{absolute::LockTime, transaction::Version, Amount, OutPoint, ScriptBuf, Sequence, Transaction, TxIn, TxOut, Txid, Witness};
use common::{agent, bin, free_port, req, spawn, wait_up, TempDir};
use lightning::ln::chan_utils::make_funding_redeemscript;
use serde_json::Value;

/// A mainnet P2WPKH address: the service-fee address.
const FEE_ADDRESS: &str = "bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4";

fn hex(t: &Transaction) -> String {
    ::hex::encode(bitcoin::consensus::serialize(t))
}

fn pk(n: u8) -> PublicKey {
    PublicKey::from_secret_key(&Secp256k1::new(), &SecretKey::from_slice(&[n; 32]).unwrap())
}

/// A send that pays no service fee; `n` makes each one distinct.
fn send(n: u8) -> Transaction {
    Transaction {
        version: Version::TWO,
        lock_time: LockTime::ZERO,
        input: vec![TxIn {
            previous_output: OutPoint { txid: Txid::from_byte_array([n; 32]), vout: 0 },
            script_sig: ScriptBuf::new(),
            sequence: Sequence::MAX,
            witness: Witness::from_slice(&[vec![0x30; 72], vec![0x02; 33]]),
        }],
        output: vec![TxOut { value: Amount::from_sat(150_000), script_pubkey: ScriptBuf::new() }],
    }
}

/// A chain upstream on which `confirmed` are mined: `GET /tx/<id>/status`, and `POST /tx`
/// records the body. `asked` is every status path it was queried for.
struct Upstream {
    url: String,
    broadcast: Arc<Mutex<Vec<String>>>,
    asked: Arc<Mutex<Vec<String>>>,
}

fn upstream(confirmed: Vec<Transaction>) -> Upstream {
    let server = tiny_http::Server::http("127.0.0.1:0").unwrap();
    let url = format!("http://{}", server.server_addr().to_ip().unwrap());
    let broadcast = Arc::new(Mutex::new(Vec::new()));
    let seen = broadcast.clone();
    let asked = Arc::new(Mutex::new(Vec::new()));
    let queries = asked.clone();
    std::thread::spawn(move || {
        for mut r in server.incoming_requests() {
            let path = r.url().to_string();
            if r.method() == &tiny_http::Method::Post && path == "/tx" {
                let mut body = String::new();
                std::io::Read::read_to_string(r.as_reader(), &mut body).unwrap();
                seen.lock().unwrap().push(body);
                let _ = r.respond(tiny_http::Response::from_string("sent"));
                continue;
            }
            if path.ends_with("/status") {
                queries.lock().unwrap().push(path.clone());
            }
            let hit = confirmed.iter().any(|t| path == format!("/tx/{}/status", t.compute_txid()));
            let _ = match hit {
                true => r.respond(tiny_http::Response::from_string(r#"{"confirmed":true}"#)),
                false => r.respond(tiny_http::Response::from_string("not found").with_status_code(404)),
            };
        }
    });
    Upstream { url, broadcast, asked }
}

#[test]
fn only_a_transaction_confirmed_on_the_other_chain_is_broadcast_without_the_fee() {
    let (on_btc, on_xbt, on_neither) = (send(1), send(2), send(3));
    let btc = upstream(vec![on_btc.clone()]);
    let xbt = upstream(vec![on_xbt.clone()]);
    let dir = TempDir::new("replay-fee");
    let port = free_port();
    let p = |n: &str| dir.path(n).to_string_lossy().into_owned();
    let args: Vec<String> = [
        "--bind", &format!("127.0.0.1:{port}"),
        "--xbt-upstream", &xbt.url,
        "--btc-upstream", &btc.url,
        "--btc-upstream-fallback=",
        "--secret-file", &p("edge.secret"),
        "--cache-dir", &p("edge-cache"),
        "--btc-history-dir", &p("edge-btc-history"),
        "--btc-scan-cache-dir", &p("edge-btc-scan-cache"),
        "--register-per-hour", "1000",
        "--workers", "8",
        "--service-fee-address", FEE_ADDRESS,
        "--service-fee-floor-sat", "400",
    ]
    .iter()
    .map(|s| s.to_string())
    .collect();
    let argv: Vec<&str> = args.iter().map(String::as_str).collect();
    let _svc = spawn(&bin("fortis-edge"), &argv, Some(dir.path("edge.log")));
    let base = format!("http://127.0.0.1:{port}");
    wait_up(&agent(), &format!("{base}/"));
    let a = agent();
    let (s, body) = req(&a, "POST", &format!("{base}/register"), &[], Some(""));
    assert_eq!(s, 200, "register: {body}");
    let token = serde_json::from_str::<Value>(&body).unwrap()["token"].as_str().unwrap().to_string();
    let auth = format!("Bearer {token}");
    let post = |chain: &str, t: &Transaction| {
        req(&a, "POST", &format!("{base}/{chain}/tx"), &[("Authorization", &auth)], Some(&hex(t)))
    };

    // A channel close is exempt as Lightning: the other chain must not be waited on.
    let mut close = send(4);
    let funding = make_funding_redeemscript(&pk(2), &pk(3)).into_bytes();
    close.input[0].witness = Witness::from_slice(&[vec![], vec![0x30; 72], vec![0x30; 72], funding]);
    for (chain, other) in [("btc", &xbt), ("xbt", &btc)] {
        let (s, b) = post(chain, &close);
        assert_eq!(s, 200, "{chain}: a close passes: {b}");
        assert!(other.asked.lock().unwrap().is_empty(), "{chain}: the other chain was asked about a close");
    }
    btc.broadcast.lock().unwrap().clear();
    xbt.broadcast.lock().unwrap().clear();

    let (s, b) = post("xbt", &on_btc);
    assert_eq!(s, 200, "confirmed on BTC, replayed on XBT: {b}");
    let (s, b) = post("btc", &on_xbt);
    assert_eq!(s, 200, "confirmed on XBT, replayed on BTC: {b}");
    for (chain, t, why) in [
        ("btc", &on_btc, "confirmed only on the chain it is sent to"),
        ("xbt", &on_xbt, "confirmed only on the chain it is sent to"),
        ("btc", &on_neither, "confirmed nowhere"),
        ("xbt", &on_neither, "confirmed nowhere"),
    ] {
        let (s, b) = post(chain, t);
        assert_eq!(s, 402, "{chain}: {why}: {b}");
    }
    assert_eq!(*xbt.broadcast.lock().unwrap(), vec![hex(&on_btc)]);
    assert_eq!(*btc.broadcast.lock().unwrap(), vec![hex(&on_xbt)]);

    let (s, metrics) = req(&a, "GET", &format!("{base}/metrics"), &[], None);
    assert_eq!(s, 200);
    assert!(metrics.contains("\nfortis_edge_fee_exempt_replay_total 2\n"), "{metrics}");
}
