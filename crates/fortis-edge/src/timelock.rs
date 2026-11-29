//! Timelock unlocks and the service fee.
//!
//! A lock's funding pays the service fee like any send (the server refuses a broadcast that does not), so
//! opening it later is exempt: its commission was paid when it was funded. The same rule as a swap's HTLC spend
//! (`swap::is_swap_spend`). A spend counts when it has exactly one input whose witness ends in a timelock
//! script: `<locktime> OP_CHECKLOCKTIMEVERIFY OP_VERIFY <33-byte key> OP_CHECKSIG`.
//!
//! This is only about the fee. Whether the spend is valid (the time reached, the right signature) is the
//! chain's rule, not this check's.

use bitcoin::{Script, Transaction};

const OP_CLTV: u8 = 0xb1;
const OP_VERIFY: u8 = 0x69;
const OP_CHECKSIG: u8 = 0xac;

/// Whether `ws` is the timelock script: a minimal push of the locktime (1 to 5 bytes), then
/// `OP_CHECKLOCKTIMEVERIFY OP_VERIFY`, a 33-byte key push, `OP_CHECKSIG`, and nothing else.
pub fn is_lock_script(ws: &Script) -> bool {
    let b = ws.as_bytes();
    let Some(&n) = b.first() else { return false };
    let n = n as usize;
    if !(1..=5).contains(&n) {
        return false;
    }
    // push(n bytes) CLTV VERIFY push33 key CHECKSIG
    b.len() == 1 + n + 2 + 1 + 33 + 1
        && b[1 + n] == OP_CLTV
        && b[2 + n] == OP_VERIFY
        && b[3 + n] == 0x21
        && b[b.len() - 1] == OP_CHECKSIG
}

/// True when `raw_tx_hex` decodes, has exactly one input, and that input's witness is `[signature, lock script]`.
pub fn is_lock_spend(raw_tx_hex: &str) -> bool {
    let Ok(bytes) = hex::decode(raw_tx_hex.trim()) else { return false };
    let Ok(tx) = bitcoin::consensus::deserialize::<Transaction>(&bytes) else { return false };
    let [i] = tx.input.as_slice() else { return false };
    i.witness.len() == 2 && i.witness.last().is_some_and(|ws| is_lock_script(Script::from_bytes(ws)))
}

#[cfg(test)]
mod tests {
    use super::*;
    use bitcoin::{absolute::LockTime, transaction::Version, Amount, OutPoint, ScriptBuf, Sequence, TxIn, TxOut, Txid, Witness};

    fn lock_script(locktime: u32) -> Vec<u8> {
        let mut v = vec![4];
        v.extend_from_slice(&locktime.to_le_bytes());
        v.extend_from_slice(&[OP_CLTV, OP_VERIFY, 0x21]);
        v.extend_from_slice(&[2u8; 33]);
        v.push(OP_CHECKSIG);
        v
    }

    fn spend(inputs: usize, witness: Vec<Vec<u8>>) -> String {
        let tx = Transaction {
            version: Version::TWO,
            lock_time: LockTime::from_consensus(1_795_990_403),
            input: (0..inputs)
                .map(|n| TxIn {
                    previous_output: OutPoint { txid: Txid::from_raw_hash(bitcoin::hashes::Hash::all_zeros()), vout: n as u32 },
                    script_sig: ScriptBuf::new(),
                    sequence: Sequence::ENABLE_LOCKTIME_NO_RBF,
                    witness: Witness::from_slice(&witness),
                })
                .collect(),
            output: vec![TxOut { value: Amount::from_sat(19_000), script_pubkey: ScriptBuf::new() }],
        };
        hex::encode(bitcoin::consensus::serialize(&tx))
    }

    #[test]
    fn opening_a_lock_is_exempt() {
        assert!(is_lock_spend(&spend(1, vec![vec![0u8; 71], lock_script(1_795_990_403)])));
        // a 5-byte locktime (a date past 2038) is still a lock script
        let mut five = vec![5u8, 1, 2, 3, 4, 0];
        five.extend_from_slice(&[OP_CLTV, OP_VERIFY, 0x21]);
        five.extend_from_slice(&[2u8; 33]);
        five.push(OP_CHECKSIG);
        assert!(is_lock_script(Script::from_bytes(&five)));
    }

    #[test]
    fn anything_else_pays_the_fee() {
        let good = lock_script(1_795_990_403);
        // two inputs: not an unlock
        assert!(!is_lock_spend(&spend(2, vec![vec![0u8; 71], good.clone()])));
        // a witness of the wrong shape
        assert!(!is_lock_spend(&spend(1, vec![good.clone()])));
        assert!(!is_lock_spend(&spend(1, vec![vec![0u8; 71], vec![1u8; 33], good.clone()])));
        // other scripts: a plain key, the lock script with an extra opcode, with OP_DROP, a short key
        assert!(!is_lock_spend(&spend(1, vec![vec![0u8; 71], vec![0x21, 0xac]])));
        let mut extra = good.clone();
        extra.push(0x75);
        assert!(!is_lock_script(Script::from_bytes(&extra)));
        let mut drop = good.clone();
        drop[6] = 0x75; // OP_DROP instead of OP_VERIFY
        assert!(!is_lock_script(Script::from_bytes(&drop)));
        let mut csv = good.clone();
        csv[5] = 0xb2; // OP_CHECKSEQUENCEVERIFY
        assert!(!is_lock_script(Script::from_bytes(&csv)));
        assert!(!is_lock_script(Script::from_bytes(&good[..good.len() - 1])));
        assert!(!is_lock_script(Script::from_bytes(&[])));
        // not a transaction at all
        assert!(!is_lock_spend("not hex"));
        assert!(!is_lock_spend("00"));
    }
}
