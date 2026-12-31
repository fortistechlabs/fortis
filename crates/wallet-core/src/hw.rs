//! Rules for signing on a hardware wallet (BitBox), shared by the Android and web apps.

use bitcoin::consensus::encode::deserialize_hex;
use bitcoin::Transaction;

use crate::error::{Result, WalletError};
use crate::{parse_account_xpub, ChainParams, WalletView};

/// Whether the device holds the account this wallet watches. "00000000" is the fingerprint an
/// account key exported without one carries, so it counts as none.
pub fn same_account(account_xpub: &str, fingerprint: Option<&str>, device_xpub: &str, device_fp: &str) -> Result<bool> {
    let wallet = parse_account_xpub(account_xpub)?;
    let device = parse_account_xpub(device_xpub)?;
    // Depth and parent are not compared: imports of the same key disagree on them.
    let same_key = wallet.public_key == device.public_key && wallet.chain_code == device.chain_code;
    let other_fp = fingerprint.is_some_and(|f| f != "00000000" && !f.eq_ignore_ascii_case(device_fp));
    Ok(same_key && !other_fp)
}

/// The first receive address of an account.
pub fn first_address(account_xpub: &str) -> Result<String> {
    let view = WalletView::new(ChainParams::bitcoin(), parse_account_xpub(account_xpub)?);
    Ok(view.address_at(0, 0)?.to_string())
}

fn tx(raw_hex: &str) -> Result<Transaction> {
    deserialize_hex(raw_hex.trim()).map_err(|e| WalletError::InvalidInput(format!("bad transaction: {e}")))
}

/// The signed transaction must be the one the user confirmed: witnesses do not change the txid.
pub fn check_same_tx(plan_tx_hex: &str, signed_tx_hex: &str) -> Result<()> {
    if tx(plan_tx_hex)?.compute_txid() != tx(signed_tx_hex)?.compute_txid() {
        return Err(WalletError::InvalidInput("the signed transaction differs from the confirmed payment".into()));
    }
    Ok(())
}

/// What a transaction spends. `unified`: it carries a `SIGHASH_UNIFIED` signature, which Bitcoin
/// cannot verify, so the transaction can never exist on BTC.
pub struct TxSpends {
    /// `(txid, vout)` of each coin spent.
    pub inputs: Vec<(String, u32)>,
    pub unified: bool,
    /// What it pays, in transaction order.
    pub outputs: Vec<TxPays>,
    /// An `OP_RETURN` output script is longer than XBT allows, so XBT rejects the transaction.
    pub oversize_op_return: bool,
}

/// One output of a transaction.
pub struct TxPays {
    pub script_pubkey_hex: String,
    pub value_sat: u64,
}

/// The longest `OP_RETURN` output script XBT accepts, in bytes.
const XBT_MAX_OP_RETURN_SCRIPT: usize = 83;

pub fn tx_spends(raw_hex: &str) -> Result<TxSpends> {
    let tx = tx(raw_hex)?;
    let unified = tx.input.iter().any(|i| {
        // Only the P2WPKH shape (DER signature, compressed key) is read: anything else proves nothing.
        let mut w = i.witness.iter();
        matches!((w.next(), w.next(), w.next()), (Some(sig), Some(key), None)
            if sig.first() == Some(&0x30) && sig.last() == Some(&0x21)
                && key.len() == 33 && matches!(key[0], 2 | 3))
    });
    let inputs = tx.input.iter().map(|i| (i.previous_output.txid.to_string(), i.previous_output.vout)).collect();
    let outputs = tx
        .output
        .iter()
        .map(|o| TxPays { script_pubkey_hex: o.script_pubkey.to_hex_string(), value_sat: o.value.to_sat() })
        .collect();
    let oversize_op_return = tx
        .output
        .iter()
        .any(|o| o.script_pubkey.is_op_return() && o.script_pubkey.len() > XBT_MAX_OP_RETURN_SCRIPT);
    Ok(TxSpends { inputs, unified, outputs, oversize_op_return })
}

#[cfg(test)]
mod tests {
    use bitcoin::absolute::LockTime;
    use bitcoin::consensus::encode::serialize_hex;
    use bitcoin::transaction::Version;
    use bitcoin::{Amount, ScriptBuf, Transaction, TxOut};

    use super::tx_spends;
    use crate::wallet::op_return_output;

    fn hex(output: Vec<TxOut>) -> String {
        serialize_hex(&Transaction { version: Version::TWO, lock_time: LockTime::ZERO, input: vec![], output })
    }

    fn pays(value: u64, script: Vec<u8>) -> TxOut {
        TxOut { value: Amount::from_sat(value), script_pubkey: ScriptBuf::from(script) }
    }

    #[test]
    fn an_op_return_over_83_bytes_is_flagged() {
        for (data, script_len, oversize) in [(80, 83, false), (81, 84, true), (100, 103, true)] {
            let out = op_return_output(&vec![7u8; data]).unwrap();
            assert_eq!(out.script_pubkey.len(), script_len);
            // Behind a payment, so every output has to be looked at.
            let t = tx_spends(&hex(vec![pays(1000, vec![0x51]), out])).unwrap();
            assert_eq!(t.oversize_op_return, oversize, "{data} data bytes");
        }
        // The limit is on OP_RETURN only.
        assert!(!tx_spends(&hex(vec![pays(1000, vec![0x51; 100])])).unwrap().oversize_op_return);
    }

    #[test]
    fn outputs_are_reported_in_order() {
        let t = tx_spends(&hex(vec![pays(2000, vec![0x00, 0x14, 0xab]), pays(1000, vec![0x51])])).unwrap();
        let got: Vec<_> = t.outputs.iter().map(|o| (o.script_pubkey_hex.as_str(), o.value_sat)).collect();
        assert_eq!(got, [("0014ab", 2000), ("51", 1000)]);
    }
}
