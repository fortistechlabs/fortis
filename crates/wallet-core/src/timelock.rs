//! A timelock: coins locked on-chain until a time, enforced by Script alone.
//!
//! The output is P2WSH over
//!
//! ```text
//! <locktime> OP_CHECKLOCKTIMEVERIFY OP_VERIFY <pubkey> OP_CHECKSIG
//! ```
//!
//! This is exactly what miniscript compiles `and_v(v:after(T),pk(KEY))` to (`OP_VERIFY`, not `OP_DROP`: the two
//! behave the same for a lock time that is never 0), so other software can be handed a descriptor for it.
//!
//! `locktime` is a unix timestamp (`>= 500_000_000`), compared by consensus with the
//! median time past of the chain, so "7 days" means the same on BTC and on the slower
//! XBT chain (a block height would not). The key is the wallet's own receive key
//! (`m/84'/<coin>'/<account>'/0/<index>`, see [`crate::MasterKey::lock_pubkey`]); the
//! unlock is one signature, `[sig, witnessScript]`, in a transaction whose `nLockTime`
//! is the lock time and whose input sequence is not final.
//!
//! **Recovery marker.** The script depends on the lock time, so a wallet restored from
//! its seed could not guess the address. The funding transaction therefore carries one
//! `OP_RETURN`: `FLK1` + the lock time (u32, big-endian). On BTC it is padded to 100
//! bytes, over the BLAKE2b fork's 82-byte cap, so the funding can't be replayed on XBT
//! (the same outpoints would otherwise lock the user's XBT too); on XBT it is the bare
//! 8 bytes. [`find_locks`] reads it back from a transaction in the wallet's history.
//!
//! **Replay.** The unlock spend does what the swap spends do: on BTC it carries the
//! [`REPLAY_GUARD`] output, on XBT its `SIGHASH_UNIFIED` signature is invalid on BTC.

use bitcoin::opcodes::all as op;
use bitcoin::script::{Builder, Instruction};
use bitcoin::secp256k1::PublicKey;
use bitcoin::{
    absolute, transaction, Amount, OutPoint, Script, ScriptBuf, Sequence, Transaction, TxIn, TxOut,
    Witness,
};

use crate::chain::ChainParams;
use crate::error::{Result, WalletError};
use crate::htlc::REPLAY_GUARD;
use crate::sighash::{sighash_all, SighashVariant};

/// The smallest amount a lock may hold, so the unlock fee is always payable.
pub const MIN_LOCK_SAT: u64 = 20_000;

/// Lock times below this are block heights to consensus; a lock is always a time.
pub const MIN_LOCK_TIME: u32 = 500_000_000;

const MAGIC: &[u8; 4] = b"FLK1";
/// On BTC the marker is padded to this many bytes (over XBT's 82-byte `OP_RETURN` cap).
const BTC_MARKER_LEN: usize = 100;

/// A lock's input sequence: not final (so `nLockTime` is honoured), RBF stays off.
pub const UNLOCK_SEQUENCE: Sequence = Sequence::ENABLE_LOCKTIME_NO_RBF;

#[derive(Debug, Clone)]
pub struct LockContract {
    pub witness_script: ScriptBuf,
    pub script_pubkey: ScriptBuf,
    pub value: Amount,
    /// Unix time (seconds) the coins unlock at.
    pub locktime: u32,
    pub sighash_variant: SighashVariant,
}

impl LockContract {
    pub fn build(params: &ChainParams, pubkey: &PublicKey, locktime: u32, value: Amount) -> Result<Self> {
        if locktime < MIN_LOCK_TIME {
            return Err(WalletError::InvalidInput(format!("a lock time must be a unix time, not {locktime}")));
        }
        if value.to_sat() < MIN_LOCK_SAT {
            return Err(WalletError::InvalidInput(format!("a lock must hold at least {MIN_LOCK_SAT} sat")));
        }
        let witness_script = lock_script(pubkey, locktime);
        let script_pubkey = ScriptBuf::new_p2wsh(&witness_script.wscript_hash());
        Ok(Self { witness_script, script_pubkey, value, locktime, sighash_variant: params.sighash_variant() })
    }

    /// The output a funding transaction pays.
    pub fn funding_output(&self) -> TxOut {
        TxOut { value: self.value, script_pubkey: self.script_pubkey.clone() }
    }

    /// An output descriptor for this lock, with its checksum, for other software to import:
    /// `wsh(and_v(v:after(T),pk([fingerprint/path]pubkey)))` (BIP380/miniscript). `path` is the key's path
    /// from the account, in `h` notation, e.g. `84h/0h/0h/0/7`. A wallet that has the key can spend with it.
    pub fn descriptor(&self, fingerprint: &str, path: &str, pubkey: &PublicKey) -> String {
        let body = format!("wsh(and_v(v:after({}),pk([{fingerprint}/{path}]{})))", self.locktime, hex_of(&pubkey.serialize()));
        let sum = descriptor_checksum(&body).expect("a descriptor made of descriptor characters");
        format!("{body}#{sum}")
    }

    /// The `OP_RETURN` payload the funding transaction carries (see the module docs).
    pub fn marker(&self) -> Vec<u8> {
        marker_payload(self.sighash_variant, self.locktime)
    }

    /// The unsigned unlock: the whole lock to `to`, minus `fee`.
    pub fn unlock_tx(&self, prevout: OutPoint, to: ScriptBuf, fee: Amount) -> Result<Transaction> {
        let value = self.value.checked_sub(fee).ok_or(WalletError::InsufficientFunds {
            need: fee.to_sat(),
            have: self.value.to_sat(),
        })?;
        let mut output = vec![TxOut { value, script_pubkey: to }];
        if self.sighash_variant == SighashVariant::SegwitV0 {
            output.push(crate::op_return_output(&REPLAY_GUARD).expect("a 100-byte push"));
        }
        Ok(Transaction {
            version: transaction::Version::TWO,
            lock_time: absolute::LockTime::from_consensus(self.locktime),
            input: vec![TxIn {
                previous_output: prevout,
                script_sig: ScriptBuf::new(),
                sequence: UNLOCK_SEQUENCE,
                witness: Witness::new(),
            }],
            output,
        })
    }

    /// The message to sign for input 0 of an unlock transaction.
    pub fn spend_sighash(&self, tx: &Transaction) -> Result<[u8; 32]> {
        let prevouts = [self.funding_output()];
        Ok(sighash_all(tx, &prevouts, 0, &self.witness_script, self.sighash_variant)?.message)
    }

    /// Attach the witness `[sig, witnessScript]` (`sig` = DER + flag byte) to input 0.
    pub fn finalize_unlock(&self, tx: &mut Transaction, sig: &[u8]) {
        if let Some(inp) = tx.input.get_mut(0) {
            let mut w = Witness::new();
            w.push(sig);
            w.push(self.witness_script.as_bytes());
            inp.witness = w;
        }
    }
}

fn hex_of(bytes: &[u8]) -> String {
    bytes.iter().map(|b| format!("{b:02x}")).collect()
}

/// The BIP380 descriptor checksum of `desc` (the text before any `#`), or `None` if it has a character a
/// descriptor can't.
pub fn descriptor_checksum(desc: &str) -> Option<String> {
    const INPUT: &str = "0123456789()[],'/*abcdefgh@:$%{}IJKLMNOPQRSTUVWXYZ&+-.;<=>?!^_|~ijklmnopqrstuvwxyzABCDEFGH`#\"\\ ";
    const OUTPUT: &[u8; 32] = b"qpzry9x8gf2tvdw0s3jn54khce6mua7l";
    fn polymod(c: u64, val: u64) -> u64 {
        let c0 = c >> 35;
        let mut c = ((c & 0x7_ffff_ffff) << 5) ^ val;
        for (bit, gen) in [(1, 0xf5dee51989u64), (2, 0xa9fdca3312), (4, 0x1bab10e32d), (8, 0x3706b1677a), (16, 0x644d626ffd)] {
            if c0 & bit != 0 {
                c ^= gen;
            }
        }
        c
    }
    let (mut c, mut cls, mut clscount) = (1u64, 0u64, 0u32);
    for ch in desc.chars() {
        let pos = INPUT.chars().position(|x| x == ch)? as u64;
        c = polymod(c, pos & 31);
        cls = cls * 3 + (pos >> 5);
        clscount += 1;
        if clscount == 3 {
            c = polymod(c, cls);
            cls = 0;
            clscount = 0;
        }
    }
    if clscount > 0 {
        c = polymod(c, cls);
    }
    for _ in 0..8 {
        c = polymod(c, 0);
    }
    c ^= 1;
    Some((0..8).map(|j| OUTPUT[((c >> (5 * (7 - j))) & 31) as usize] as char).collect())
}

fn lock_script(pubkey: &PublicKey, locktime: u32) -> ScriptBuf {
    Builder::new()
        .push_int(i64::from(locktime))
        .push_opcode(op::OP_CLTV)
        .push_opcode(op::OP_VERIFY)
        .push_slice(pubkey.serialize())
        .push_opcode(op::OP_CHECKSIG)
        .into_script()
}

fn marker_payload(variant: SighashVariant, locktime: u32) -> Vec<u8> {
    let mut m = Vec::with_capacity(BTC_MARKER_LEN);
    m.extend_from_slice(MAGIC);
    m.extend_from_slice(&locktime.to_be_bytes());
    if variant == SighashVariant::SegwitV0 {
        m.resize(BTC_MARKER_LEN, b'.');
    }
    m
}

/// The lock time in a marker `OP_RETURN` script, or `None` if `script` is not one.
pub fn parse_marker(script: &Script) -> Option<u32> {
    let mut it = script.instructions();
    if !matches!(it.next(), Some(Ok(Instruction::Op(o))) if o == op::OP_RETURN) {
        return None;
    }
    let data = match it.next() {
        Some(Ok(Instruction::PushBytes(b))) => b.as_bytes(),
        _ => return None,
    };
    if it.next().is_some() || data.len() < 8 || &data[..4] != MAGIC {
        return None;
    }
    Some(u32::from_be_bytes([data[4], data[5], data[6], data[7]]))
}

/// One lock found in a funding transaction.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct FoundLock {
    pub index: u32,
    pub vout: u32,
    pub locktime: u32,
    pub value: Amount,
}

/// The locks a transaction funds: for each marker `OP_RETURN` it holds, try the lock key
/// at each index `0..gap` (`pubkey_for(index)`) and match the rebuilt script against the
/// transaction's outputs. Nothing but the transaction and the seed is needed.
pub fn find_locks(
    params: &ChainParams,
    tx: &Transaction,
    pubkey_for: &dyn Fn(u32) -> Result<PublicKey>,
    gap: u32,
) -> Result<Vec<FoundLock>> {
    let mut found: Vec<FoundLock> = Vec::new();
    for locktime in tx.output.iter().filter_map(|o| parse_marker(&o.script_pubkey)) {
        if locktime < MIN_LOCK_TIME {
            continue;
        }
        for index in 0..gap {
            let pubkey = pubkey_for(index)?;
            let spk = ScriptBuf::new_p2wsh(&lock_script(&pubkey, locktime).wscript_hash());
            for (vout, o) in tx.output.iter().enumerate() {
                let vout = vout as u32;
                let dup = found.iter().any(|f| f.vout == vout);
                if o.script_pubkey == spk && !dup {
                    // A value below the minimum is not something this wallet makes: not a lock of ours.
                    if o.value.to_sat() >= MIN_LOCK_SAT && LockContract::build(params, &pubkey, locktime, o.value).is_ok() {
                        found.push(FoundLock { index, vout, locktime, value: o.value });
                    }
                }
            }
        }
    }
    Ok(found)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::keys::MasterKey;
    use bitcoin::hashes::Hash;
    use bitcoin::Txid;

    const T: u32 = 1_900_000_000;

    fn key() -> MasterKey {
        MasterKey::generate(&[7u8; 32]).unwrap().1
    }

    fn lock(params: &ChainParams, index: u32, locktime: u32, sat: u64) -> LockContract {
        let pk = key().lock_pubkey(params, 0, index).unwrap();
        LockContract::build(params, &pk, locktime, Amount::from_sat(sat)).unwrap()
    }

    fn op0() -> OutPoint {
        OutPoint::new(Txid::from_byte_array([9u8; 32]), 1)
    }

    fn dest() -> ScriptBuf {
        ScriptBuf::from(vec![0u8; 22])
    }

    #[test]
    fn script_has_the_documented_shape() {
        let params = ChainParams::bitcoin();
        let pk = key().lock_pubkey(&params, 0, 0).unwrap();
        let c = lock(&params, 0, T, 50_000);
        let mut it = c.witness_script.instructions();
        assert!(matches!(it.next(), Some(Ok(Instruction::PushBytes(b))) if b.as_bytes() == &T.to_le_bytes()[..4]));
        assert!(matches!(it.next(), Some(Ok(Instruction::Op(o))) if o == op::OP_CLTV));
        assert!(matches!(it.next(), Some(Ok(Instruction::Op(o))) if o == op::OP_VERIFY));
        assert!(matches!(it.next(), Some(Ok(Instruction::PushBytes(b))) if b.as_bytes() == &pk.serialize()[..]));
        assert!(matches!(it.next(), Some(Ok(Instruction::Op(o))) if o == op::OP_CHECKSIG));
        assert!(it.next().is_none());
        assert!(c.script_pubkey.is_p2wsh());
    }

    #[test]
    fn the_lock_key_is_the_wallets_own_receive_key_at_that_index() {
        // A normal BIP84 key, `m/84'/<coin>'/0'/0/<index>`: nothing Fortis-specific to remember, and
        // any wallet that can sign for its own keys can sign the unlock.
        for params in [ChainParams::bitcoin(), ChainParams::blake2b()] {
            let k = key();
            for index in [0u32, 1, 7] {
                assert_eq!(k.lock_pubkey(&params, 0, index).unwrap(), k.wallet_pubkey(&params, 0, false, index).unwrap());
            }
            assert_ne!(k.lock_pubkey(&params, 0, 0).unwrap(), k.wallet_pubkey(&params, 0, true, 0).unwrap(), "not the change branch");
            assert_ne!(k.lock_pubkey(&params, 0, 0).unwrap(), k.swap_pubkey(&params, 0, 0).unwrap(), "not a swap key");
        }
    }

    /// The backup descriptor, read by an independent miniscript implementation, is exactly our lock.
    #[test]
    fn the_backup_descriptor_means_the_same_script_and_address() {
        use miniscript::descriptor::{Descriptor, DescriptorPublicKey};
        use std::str::FromStr;
        for params in [ChainParams::bitcoin(), ChainParams::blake2b()] {
            let k = key();
            let pk = k.lock_pubkey(&params, 0, 7).unwrap();
            let c = LockContract::build(&params, &pk, T, Amount::from_sat(50_000)).unwrap();
            let fp = k.master_fingerprint().to_string();
            let desc = c.descriptor(&fp, "84h/0h/0h/0/7", &pk);
            assert!(desc.starts_with(&format!("wsh(and_v(v:after({T}),pk([{fp}/84h/0h/0h/0/7]")), "{desc}");
            assert_eq!(desc.as_bytes()[desc.len() - 9], b'#');
            // Parsing checks the checksum too.
            let d = Descriptor::<DescriptorPublicKey>::from_str(&desc).expect("a valid descriptor with a right checksum");
            let def = d.at_derivation_index(0).unwrap();
            assert_eq!(def.script_pubkey(), c.script_pubkey, "same address");
            assert_eq!(def.explicit_script().unwrap(), c.witness_script, "same script, byte for byte");
            // A changed character breaks the checksum.
            let bad = desc.replacen("after(", "after(1", 1);
            assert!(Descriptor::<DescriptorPublicKey>::from_str(&bad).is_err());
        }
    }

    #[test]
    fn refuses_a_block_height_and_a_dust_lock() {
        let params = ChainParams::bitcoin();
        let pk = key().lock_pubkey(&params, 0, 0).unwrap();
        assert!(LockContract::build(&params, &pk, MIN_LOCK_TIME - 1, Amount::from_sat(50_000)).is_err());
        assert!(LockContract::build(&params, &pk, MIN_LOCK_TIME, Amount::from_sat(50_000)).is_ok());
        assert!(LockContract::build(&params, &pk, T, Amount::from_sat(MIN_LOCK_SAT - 1)).is_err());
        assert!(LockContract::build(&params, &pk, T, Amount::from_sat(MIN_LOCK_SAT)).is_ok());
    }

    #[test]
    fn marker_is_replay_guard_sized_on_btc_and_bare_on_xbt() {
        let btc = lock(&ChainParams::bitcoin(), 0, T, 50_000).marker();
        let xbt = lock(&ChainParams::blake2b(), 0, T, 50_000).marker();
        assert_eq!(btc.len(), 100);
        assert!(btc.len() > 82, "BTC marker must exceed XBT's OP_RETURN cap");
        assert_eq!(xbt.len(), 8);
        for m in [btc, xbt] {
            let out = crate::op_return_output(&m).unwrap();
            assert_eq!(parse_marker(&out.script_pubkey), Some(T));
        }
        assert_eq!(parse_marker(&dest()), None);
        let other = crate::op_return_output(b"hello world").unwrap();
        assert_eq!(parse_marker(&other.script_pubkey), None);
    }

    #[test]
    fn unlock_tx_honours_locktime_and_guards_btc_only() {
        let b = lock(&ChainParams::bitcoin(), 0, T, 50_000).unlock_tx(op0(), dest(), Amount::from_sat(300)).unwrap();
        assert_eq!(b.lock_time, absolute::LockTime::from_consensus(T));
        assert_eq!(b.input[0].sequence, Sequence(0xFFFF_FFFE));
        assert_eq!(b.output.len(), 2, "payout + replay guard on BTC");
        assert_eq!(b.output[0].value, Amount::from_sat(49_700));
        let x = lock(&ChainParams::blake2b(), 0, T, 50_000).unlock_tx(op0(), dest(), Amount::from_sat(300)).unwrap();
        assert_eq!(x.output.len(), 1, "no guard on XBT");
        assert!(lock(&ChainParams::bitcoin(), 0, T, 50_000).unlock_tx(op0(), dest(), Amount::from_sat(60_000)).is_err());
    }

    fn funding_tx(params: &ChainParams, index: u32, locktime: u32, sat: u64) -> Transaction {
        let c = lock(params, index, locktime, sat);
        Transaction {
            version: transaction::Version::TWO,
            lock_time: absolute::LockTime::ZERO,
            input: vec![],
            output: vec![
                TxOut { value: Amount::from_sat(1_000), script_pubkey: dest() },
                c.funding_output(),
                crate::op_return_output(&c.marker()).unwrap(),
            ],
        }
    }

    #[test]
    fn a_lock_is_found_from_its_funding_tx_alone() {
        for params in [ChainParams::bitcoin(), ChainParams::blake2b()] {
            let k = key();
            let f = |i: u32| k.lock_pubkey(&params, 0, i);
            let tx = funding_tx(&params, 3, T, 50_000);
            let found = find_locks(&params, &tx, &f, 20).unwrap();
            assert_eq!(found, vec![FoundLock { index: 3, vout: 1, locktime: T, value: Amount::from_sat(50_000) }]);
        }
    }

    #[test]
    fn the_gap_limit_bounds_the_scan() {
        let params = ChainParams::bitcoin();
        let k = key();
        let f = |i: u32| k.lock_pubkey(&params, 0, i);
        assert_eq!(find_locks(&params, &funding_tx(&params, 19, T, 50_000), &f, 20).unwrap().len(), 1);
        assert!(find_locks(&params, &funding_tx(&params, 20, T, 50_000), &f, 20).unwrap().is_empty());
    }

    #[test]
    fn a_tx_without_a_marker_or_with_a_foreign_one_has_no_locks() {
        let params = ChainParams::bitcoin();
        let k = key();
        let f = |i: u32| k.lock_pubkey(&params, 0, i);
        let mut tx = funding_tx(&params, 0, T, 50_000);
        tx.output.pop(); // no marker
        assert!(find_locks(&params, &tx, &f, 20).unwrap().is_empty());
        // A marker for a different time matches no script.
        let mut tx = funding_tx(&params, 0, T, 50_000);
        let c = lock(&params, 0, T + 1, 50_000);
        *tx.output.last_mut().unwrap() = crate::op_return_output(&c.marker()).unwrap();
        assert!(find_locks(&params, &tx, &f, 20).unwrap().is_empty());
        // A lock of another wallet's key is not ours.
        let other = MasterKey::generate(&[8u8; 32]).unwrap().1;
        let g = |i: u32| other.lock_pubkey(&params, 0, i);
        assert!(find_locks(&params, &funding_tx(&params, 0, T, 50_000), &g, 20).unwrap().is_empty());
    }

    /// Real Script + CLTV checks, through libbitcoinconsensus (BTC sighash; the BLAKE2b
    /// `SIGHASH_UNIFIED` signature is checked structurally elsewhere, as for swaps).
    #[cfg(feature = "consensus-verify")]
    mod consensus {
        use super::*;
        use bitcoin::consensus::serialize;

        fn signed(c: &LockContract, index: u32, tweak: impl FnOnce(&mut Transaction)) -> Transaction {
            let params = ChainParams::bitcoin();
            let mut tx = c.unlock_tx(op0(), dest(), Amount::from_sat(300)).unwrap();
            tweak(&mut tx);
            let sig = key().sign_lock(&params, 0, index, &c.spend_sighash(&tx).unwrap()).unwrap();
            c.finalize_unlock(&mut tx, &sig);
            tx
        }

        fn check(c: &LockContract, tx: &Transaction) -> bool {
            c.script_pubkey.verify(0, c.value, &serialize(tx)).is_ok()
        }

        #[test]
        fn unlock_passes_consensus_and_every_misuse_fails() {
            let c = lock(&ChainParams::bitcoin(), 2, T, 50_000);
            assert!(check(&c, &signed(&c, 2, |_| {})), "the right key, lock time and sequence");
            // Before the time: nLockTime below the script's.
            let early = signed(&c, 2, |t| t.lock_time = absolute::LockTime::from_consensus(T - 1));
            assert!(!check(&c, &early));
            // A final sequence switches nLockTime off, so CLTV fails.
            let final_seq = signed(&c, 2, |t| t.input[0].sequence = Sequence::MAX);
            assert!(!check(&c, &final_seq));
            // Another key's signature.
            assert!(!check(&c, &signed(&c, 3, |_| {})));
            // Tampered output after signing.
            let mut t = signed(&c, 2, |_| {});
            t.output[0].value = Amount::from_sat(49_999);
            assert!(!check(&c, &t));
        }
    }
}
