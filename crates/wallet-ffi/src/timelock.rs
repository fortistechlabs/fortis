//! Timelocks for the native shells: build a lock's address and recovery marker, sign its unlock, and
//! find a wallet's locks again from a funding transaction (see `wallet_core::timelock`).

use std::str::FromStr;

use wallet_core::bitcoin::consensus::encode::{deserialize_hex, serialize_hex};
use wallet_core::bitcoin::secp256k1::PublicKey;
use wallet_core::bitcoin::{Address, Amount, OutPoint, Txid};
use wallet_core::{find_locks, LockContract, MIN_LOCK_SAT};

use crate::{err, params, parse_address, Result, Wallet};

/// A lock as the funding transaction needs it.
#[derive(uniffi::Record, Debug, Clone, PartialEq, Eq)]
pub struct LockInfo {
    /// The P2WSH address the funding pays.
    pub address: String,
    pub script_pubkey_hex: String,
    /// The `OP_RETURN` payload the funding transaction must carry (its recovery marker; on BTC also
    /// its replay guard). Pass it as the plan's op_return.
    pub marker_hex: String,
    pub locktime: u32,
    pub amount_sat: u64,
}

/// A lock found in a transaction.
#[derive(uniffi::Record, Debug, Clone, PartialEq, Eq)]
pub struct FoundLockInfo {
    pub index: u32,
    pub vout: u32,
    pub locktime: u32,
    pub amount_sat: u64,
}

/// Everything another program needs to find and spend a lock (with the seed's key): for a backup.
#[derive(uniffi::Record, Debug, Clone, PartialEq, Eq)]
pub struct LockDetails {
    pub address: String,
    pub script_pubkey_hex: String,
    pub witness_script_hex: String,
    /// The lock key's public key (compressed, hex).
    pub pubkey_hex: String,
    /// The seed's master fingerprint (8 hex chars).
    pub fingerprint: String,
    /// The key's path from the master key, e.g. `m/84'/0'/0'/0/7`.
    pub path: String,
    /// A BIP380 output descriptor for the lock (public key only), checksum included.
    pub descriptor: String,
}

/// The smallest amount a lock may hold.
#[uniffi::export]
pub fn min_lock_sat() -> u64 {
    MIN_LOCK_SAT
}

/// The lock on `pubkey_hex` (a [`Wallet::lock_pubkey`]) until `locktime` (unix seconds).
#[uniffi::export]
pub fn lock_info(chain: String, network: String, pubkey_hex: String, locktime: u32, amount_sat: u64) -> Result<LockInfo> {
    let p = params(&chain, &network)?;
    let c = LockContract::build(&p, &pubkey(&pubkey_hex)?, locktime, Amount::from_sat(amount_sat))?;
    Ok(LockInfo {
        address: Address::from_script(&c.script_pubkey, p.network).map_err(err)?.to_string(),
        script_pubkey_hex: hex::encode(c.script_pubkey.as_bytes()),
        marker_hex: hex::encode(c.marker()),
        locktime,
        amount_sat,
    })
}

/// The index of the first output of `tx_hex` that pays exactly `script_pubkey_hex`, if any: where a signed
/// funding transaction put the lock.
#[uniffi::export]
pub fn tx_output_index(tx_hex: String, script_pubkey_hex: String) -> Result<Option<u32>> {
    let tx: wallet_core::bitcoin::Transaction = deserialize_hex(&tx_hex).map_err(err)?;
    let spk = crate::spk(&script_pubkey_hex)?;
    Ok(tx.output.iter().position(|o| o.script_pubkey == spk).map(|i| i as u32))
}

fn pubkey(hex_str: &str) -> Result<PublicKey> {
    PublicKey::from_str(hex_str).map_err(err)
}

#[uniffi::export]
impl Wallet {
    /// Lock key `index` (hex, compressed).
    pub fn lock_pubkey(&self, chain: String, account: u32, index: u32) -> Result<String> {
        let pk = self.key.lock_pubkey(&params(&chain, &self.network)?, account, index)?;
        Ok(hex::encode(pk.serialize()))
    }

    /// The details of lock key `index`'s lock until `locktime` holding `amount_sat`, for a backup the user keeps
    /// outside this app. Public data only: nothing in it can spend.
    pub fn lock_details(&self, chain: String, account: u32, index: u32, locktime: u32, amount_sat: u64) -> Result<LockDetails> {
        let p = params(&chain, &self.network)?;
        let pk = self.key.lock_pubkey(&p, account, index)?;
        let c = LockContract::build(&p, &pk, locktime, Amount::from_sat(amount_sat))?;
        let fingerprint = self.key.master_fingerprint().to_string();
        let rel = format!("84h/{}h/{account}h/0/{index}", p.bip44_coin_type);
        Ok(LockDetails {
            address: Address::from_script(&c.script_pubkey, p.network).map_err(err)?.to_string(),
            script_pubkey_hex: hex::encode(c.script_pubkey.as_bytes()),
            witness_script_hex: hex::encode(c.witness_script.as_bytes()),
            pubkey_hex: hex::encode(pk.serialize()),
            descriptor: c.descriptor(&fingerprint, &rel, &pk),
            path: format!("m/84'/{}'/{account}'/0/{index}", p.bip44_coin_type),
            fingerprint,
        })
    }

    /// The signed transaction that unlocks the lock `index` holds `amount_sat` at `txid:vout` until
    /// `locktime`, paying everything but `fee_sat` to `to_address`. Valid only once the chain's median
    /// time has passed `locktime`; broadcast before then is rejected as non-final.
    #[allow(clippy::too_many_arguments)]
    pub fn sign_unlock(
        &self,
        chain: String,
        account: u32,
        index: u32,
        locktime: u32,
        amount_sat: u64,
        txid: String,
        vout: u32,
        to_address: String,
        fee_sat: u64,
    ) -> Result<String> {
        let p = params(&chain, &self.network)?;
        let pk = self.key.lock_pubkey(&p, account, index)?;
        let c = LockContract::build(&p, &pk, locktime, Amount::from_sat(amount_sat))?;
        let prevout = OutPoint::new(Txid::from_str(&txid).map_err(|_| err(format!("bad txid {txid}")))?, vout);
        let to = parse_address(&to_address, p.network)?.script_pubkey();
        let mut tx = c.unlock_tx(prevout, to, Amount::from_sat(fee_sat))?;
        let sig = self.key.sign_lock(&p, account, index, &c.spend_sighash(&tx)?)?;
        c.finalize_unlock(&mut tx, &sig);
        Ok(serialize_hex(&tx))
    }

    /// The locks of this wallet that `tx_hex` funds (usually none): used to rebuild the list of locks
    /// from the wallet's history after a restore. Tries lock keys `0..gap`.
    pub fn find_locks(&self, chain: String, account: u32, tx_hex: String, gap: u32) -> Result<Vec<FoundLockInfo>> {
        let p = params(&chain, &self.network)?;
        let tx: wallet_core::bitcoin::Transaction = deserialize_hex(&tx_hex).map_err(err)?;
        let found = find_locks(&p, &tx, &|i| self.key.lock_pubkey(&p, account, i), gap)?;
        Ok(found
            .into_iter()
            .map(|f| FoundLockInfo { index: f.index, vout: f.vout, locktime: f.locktime, amount_sat: f.value.to_sat() })
            .collect())
    }
}
