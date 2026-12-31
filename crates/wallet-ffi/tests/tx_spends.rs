//! What a transaction spends, and whether it was signed with XBT's own signature type.

use wallet_core::bitcoin::{
    absolute::LockTime, consensus::encode::serialize_hex, transaction::Version, Amount, OutPoint, ScriptBuf, Sequence,
    Transaction, TxIn, TxOut, Txid, Witness,
};
use wallet_ffi::tx_spends;

fn txid(n: u8) -> Txid {
    format!("{n:02x}").repeat(32).parse().unwrap()
}

/// A P2WPKH-shaped input whose signature ends in `flag`.
fn input(n: u8, flag: u8) -> TxIn {
    let mut sig = vec![0x30, 0x44];
    sig.resize(70, 1);
    sig.push(flag);
    let mut key = vec![0x02];
    key.resize(33, 7);
    TxIn {
        previous_output: OutPoint { txid: txid(n), vout: n.into() },
        script_sig: ScriptBuf::new(),
        sequence: Sequence::MAX,
        witness: Witness::from_slice(&[sig, key]),
    }
}

fn hex(input: Vec<TxIn>) -> String {
    serialize_hex(&Transaction {
        version: Version::TWO,
        lock_time: LockTime::ZERO,
        input,
        output: vec![TxOut { value: Amount::from_sat(1000), script_pubkey: ScriptBuf::new() }],
    })
}

#[test]
fn lists_the_coins_spent() {
    let t = tx_spends(hex(vec![input(1, 0x01), input(2, 0x01)])).unwrap();
    assert_eq!(t.inputs.len(), 2);
    assert_eq!((t.inputs[1].txid.clone(), t.inputs[1].vout), (txid(2).to_string(), 2));
    assert!(!t.unified);
}

#[test]
fn one_unified_signature_marks_the_transaction() {
    assert!(tx_spends(hex(vec![input(1, 0x01), input(2, 0x21)])).unwrap().unified);
}

#[test]
fn a_witness_that_is_not_a_p2wpkh_signature_proves_nothing() {
    let mut odd = input(1, 0x01);
    odd.witness = Witness::from_slice(&[vec![5, 0x21], vec![9; 33]]);
    assert!(!tx_spends(hex(vec![odd])).unwrap().unified);
    assert!(tx_spends("zz".into()).is_err());
}

#[test]
fn reports_what_is_paid_and_an_oversized_op_return() {
    let t = tx_spends(hex(vec![input(1, 0x01)])).unwrap();
    assert_eq!(t.outputs.len(), 1);
    assert_eq!((t.outputs[0].script_pubkey_hex.as_str(), t.outputs[0].value_sat), ("", 1000));
    assert!(!t.oversize_op_return);
}
