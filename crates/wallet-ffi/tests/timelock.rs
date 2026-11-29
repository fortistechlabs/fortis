//! Locks through the FFI surface: address + marker, the signed unlock, and recovery from a funding tx.

use wallet_core::bitcoin::consensus::encode::{deserialize_hex, serialize_hex};
use wallet_core::bitcoin::secp256k1::{ecdsa::Signature, Message, PublicKey, Secp256k1};
use wallet_core::bitcoin::{absolute, transaction, Amount, OutPoint, ScriptBuf, Sequence, Transaction, TxOut};
use wallet_core::{ChainParams, LockContract};
use wallet_ffi::{lock_info, min_lock_sat, tx_output_index, Wallet};


const PHRASE: &str = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about";
const T: u32 = 1_900_000_000;
const DEST: &str = "bc1qar0srrr7xfkvy5l643lydnw9re59gtzzwf5mdq";

fn wallet() -> std::sync::Arc<Wallet> {
    Wallet::from_mnemonic(PHRASE.into(), String::new(), "mainnet".into()).unwrap()
}

fn funding(w: &Wallet, chain: &str, index: u32, amount: u64) -> (Transaction, wallet_ffi::LockInfo) {
    let pk = w.lock_pubkey(chain.into(), 0, index).unwrap();
    let info = lock_info(chain.into(), "mainnet".into(), pk, T, amount).unwrap();
    let tx = Transaction {
        version: transaction::Version::TWO,
        lock_time: absolute::LockTime::ZERO,
        input: vec![],
        output: vec![
            TxOut { value: Amount::from_sat(777), script_pubkey: ScriptBuf::from(vec![0u8; 22]) },
            TxOut { value: Amount::from_sat(amount), script_pubkey: ScriptBuf::from(hex::decode(&info.script_pubkey_hex).unwrap()) },
            wallet_core::op_return_output(&hex::decode(&info.marker_hex).unwrap()).unwrap(),
        ],
    };
    (tx, info)
}

#[test]
fn a_lock_is_built_funded_found_and_unlocked_on_both_chains() {
    let w = wallet();
    assert_eq!(min_lock_sat(), 20_000);
    for (chain, params, marker_len) in [("btc", ChainParams::bitcoin(), 100usize), ("xbt", ChainParams::blake2b(), 8)] {
        let (tx, info) = funding(&w, chain, 4, 50_000);
        assert!(info.address.starts_with("bc1q") && info.address.len() > 50, "P2WSH address: {}", info.address);
        assert_eq!(hex::decode(&info.marker_hex).unwrap().len(), marker_len);

        let found = w.find_locks(chain.into(), 0, serialize_hex(&tx), 20).unwrap();
        assert_eq!(found, vec![wallet_ffi::FoundLockInfo { index: 4, vout: 1, locktime: T, amount_sat: 50_000 }]);

        let txid = tx.compute_txid().to_string();
        let hex = w.sign_unlock(chain.into(), 0, 4, T, 50_000, txid, 1, DEST.into(), 400).unwrap();
        let unlock: Transaction = deserialize_hex(&hex).unwrap();
        assert_eq!(unlock.lock_time, absolute::LockTime::from_consensus(T));
        assert_eq!(unlock.input[0].sequence, Sequence(0xFFFF_FFFE));
        assert_eq!(unlock.output[0].value, Amount::from_sat(49_600));
        assert_eq!(unlock.output.len(), if chain == "btc" { 2 } else { 1 });
        // The witness is [signature, witnessScript] and the signature is the lock key's, over this very tx.
        let pk: PublicKey = w.lock_pubkey(chain.into(), 0, 4).unwrap().parse().unwrap();
        let c = LockContract::build(&params, &pk, T, Amount::from_sat(50_000)).unwrap();
        let wit: Vec<&[u8]> = unlock.input[0].witness.iter().collect();
        assert_eq!(wit.len(), 2);
        assert_eq!(wit[1], c.witness_script.as_bytes());
        let (flag, der) = (*wit[0].last().unwrap(), &wit[0][..wit[0].len() - 1]);
        assert_eq!(flag, if chain == "btc" { 0x01 } else { 0x21 });
        let mut unsigned = unlock.clone();
        unsigned.input[0].witness.clear();
        let msg = c.spend_sighash(&unsigned).unwrap();
        Secp256k1::verification_only()
            .verify_ecdsa(&Message::from_digest(msg), &Signature::from_der(der).unwrap(), &pk)
            .expect("signature by the lock key over the unlock tx");
        let _ = OutPoint::null();
    }
}

#[test]
fn bad_input_is_refused() {
    let w = wallet();
    let pk = w.lock_pubkey("btc".into(), 0, 0).unwrap();
    assert!(lock_info("btc".into(), "mainnet".into(), pk.clone(), 1_000, 50_000).is_err(), "a height is not a time");
    assert!(lock_info("btc".into(), "mainnet".into(), pk.clone(), T, 19_999).is_err(), "below the minimum");
    assert!(lock_info("doge".into(), "mainnet".into(), pk, T, 50_000).is_err());
    assert!(w.sign_unlock("btc".into(), 0, 0, T, 50_000, "zz".into(), 0, DEST.into(), 400).is_err());
    assert!(w.sign_unlock("btc".into(), 0, 0, T, 50_000, "00".repeat(32), 0, DEST.into(), 60_000).is_err(), "fee over the lock");
    assert!(w.find_locks("btc".into(), 0, "nothex".into(), 20).is_err());
}

#[test]
fn the_locks_output_is_found_in_a_signed_tx() {
    let w = wallet();
    let (tx, info) = funding(&w, "btc", 0, 50_000);
    let hex = serialize_hex(&tx);
    assert_eq!(tx_output_index(hex.clone(), info.script_pubkey_hex.clone()).unwrap(), Some(1));
    assert_eq!(tx_output_index(hex.clone(), "0014".to_string() + &"11".repeat(20)).unwrap(), None);
    assert!(tx_output_index("nothex".into(), info.script_pubkey_hex).is_err());
}

#[test]
fn the_backup_details_agree_with_the_lock_and_hold_no_secret() {
    let w = wallet();
    for chain in ["btc", "xbt"] {
        let d = w.lock_details(chain.into(), 0, 7, T, 50_000).unwrap();
        let pk = w.lock_pubkey(chain.into(), 0, 7).unwrap();
        let info = lock_info(chain.into(), "mainnet".into(), pk.clone(), T, 50_000).unwrap();
        assert_eq!(d.address, info.address);
        assert_eq!(d.script_pubkey_hex, info.script_pubkey_hex);
        assert_eq!(d.pubkey_hex, pk);
        assert_eq!(d.path, "m/84'/0'/0'/0/7");
        assert_eq!(d.fingerprint, w.master_fingerprint());
        assert!(d.descriptor.starts_with(&format!("wsh(and_v(v:after({T}),pk([{}/84h/0h/0h/0/7]{pk})))#", d.fingerprint)));
        assert_eq!(wallet_core::timelock::descriptor_checksum(d.descriptor.split('#').next().unwrap()).unwrap(), d.descriptor.split('#').nth(1).unwrap());
        // The witness script is the one in the descriptor's miniscript form: <T> CLTV VERIFY <pk> CHECKSIG.
        assert!(d.witness_script_hex.ends_with(&format!("{pk}ac")) && d.witness_script_hex.contains("b169"), "{}", d.witness_script_hex);
    }
}
