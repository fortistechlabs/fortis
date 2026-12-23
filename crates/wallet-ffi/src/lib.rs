//! UniFFI bindings for the fortis wallet core — Kotlin (Android) and Swift (iOS).
//!
//! Mirrors `wallet-wasm`: key handling, address derivation, coin selection,
//! P2WPKH / `SIGHASH_UNIFIED` signing, and seed sealing. The native shell adds
//! secure storage (Keychain / Secure Enclave, Keystore / StrongBox), biometrics,
//! the chain backend (Esplora / fortisd), and the UI.

uniffi::setup_scaffolding!();

mod bitbox;
pub use bitbox::*;

mod swap;
pub use swap::*;

mod timelock;
pub use timelock::*;

#[cfg(feature = "lightning")]
pub mod lightning;
#[cfg(feature = "lightning")]
pub use lightning::*;

use std::str::FromStr;
use std::sync::Mutex;

use wallet_core::bitcoin::address::NetworkUnchecked;
use wallet_core::bitcoin::bip32::Fingerprint;
use wallet_core::bitcoin::{consensus, Address, Amount, OutPoint, ScriptBuf, Transaction, TxOut, Txid};
use wallet_core::crypto::{self, KdfParams};
use wallet_core::{ChainParams, MasterKey};

/// Every wallet in this app uses account 0 — `WalletView` has no account
/// parameter of its own (unlike `Wallet`, which signs for an explicitly-chosen
/// account), so this is the account any PSBT it builds is always relative to.
const ACCOUNT: u32 = 0;

// `flat_error`: the binding carries just the `Display` string, so Kotlin/Swift
// `exception.message` is the message itself — not uniffi's `v1=…` field dump.
#[derive(Debug, thiserror::Error, uniffi::Error)]
#[uniffi(flat_error)]
pub enum FfiError {
    #[error("{0}")]
    Wallet(String),
}

impl From<wallet_core::WalletError> for FfiError {
    fn from(err: wallet_core::WalletError) -> Self {
        FfiError::Wallet(err.to_string())
    }
}
fn err(msg: impl std::fmt::Display) -> FfiError {
    FfiError::Wallet(msg.to_string())
}
type Result<T> = std::result::Result<T, FfiError>;

fn params(chain: &str, network: &str) -> Result<ChainParams> {
    let c = match chain {
        "btc" => wallet_core::Chain::Btc,
        "xbt" => wallet_core::Chain::Xbt,
        _ => return Err(err("chain must be \"btc\" or \"xbt\"")),
    };
    ChainParams::resolve(c, network)
        .ok_or_else(|| err(format!("unknown chain/network {chain}/{network}")))
}

// ---------------------------------------------------------------------------
// records
// ---------------------------------------------------------------------------

#[derive(uniffi::Record)]
pub struct AddressInfo {
    pub address: String,
    pub script_pubkey_hex: String,
}

#[derive(uniffi::Record)]
pub struct Indices {
    pub next_receive: u32,
    pub next_change: u32,
}

/// A coin the shell reports from its chain backend (Esplora / fortisd).
#[derive(uniffi::Record, Clone)]
pub struct WalletUtxo {
    pub txid: String,
    pub vout: u32,
    pub value_sat: u64,
    pub script_pubkey_hex: String,
    pub confirmations: u32,
    pub derivation_index: u32,
    pub is_change: bool,
}

impl WalletUtxo {
    fn to_core(&self) -> Result<wallet_core::Utxo> {
        Ok(wallet_core::Utxo {
            outpoint: OutPoint::new(
                Txid::from_str(&self.txid).map_err(|_| err(format!("bad txid {}", self.txid)))?,
                self.vout,
            ),
            value: Amount::from_sat(self.value_sat),
            script_pubkey: spk(&self.script_pubkey_hex)?,
            confirmations: self.confirmations,
            derivation_index: self.derivation_index,
            is_change: self.is_change,
        })
    }
}

#[derive(uniffi::Record)]
pub struct PayTo {
    pub address: String,
    pub amount_sat: u64,
}

/// A hosted backend's pricing (from its status endpoint). Self-hosted backends
/// don't report one, and no fee is charged.
#[derive(uniffi::Record)]
pub struct ServiceFee {
    pub address: String,
    pub bps: u32,
    pub floor_sat: u64,
    pub cap_sat: u64,
}

#[derive(uniffi::Record)]
pub struct SpentInput {
    pub value_sat: u64,
    pub script_pubkey_hex: String,
    pub derivation_index: u32,
    pub is_change: bool,
}

#[derive(uniffi::Record)]
pub struct SelectedInput {
    pub txid: String,
    pub vout: u32,
    pub value_sat: u64,
    pub script_pubkey_hex: String,
    pub derivation_index: u32,
    pub is_change: bool,
}

/// Coin-selection result. Sign `tx_hex`'s inputs with `Wallet::sign_funding_tx`,
/// mapping `selected` to `SpentInput`s.
#[derive(uniffi::Record)]
pub struct FundingPlan {
    pub tx_hex: String,
    pub fee_sat: u64,
    pub change_sat: Option<u64>,
    pub service_fee_sat: Option<u64>,
    pub selected: Vec<SelectedInput>,
    /// This plan as a PSBT, base64 — set only when this session recorded a
    /// master fingerprint (`WalletView::set_master_fingerprint`); a build
    /// failure is swallowed into `None` rather than failing the whole plan —
    /// a watch-only wallet's only path to sending must never be blocked by it.
    pub psbt_base64: Option<String>,
}

impl FundingPlan {
    fn from_core(p: &wallet_core::FundingPlan) -> Self {
        FundingPlan {
            tx_hex: hex::encode(consensus::serialize(&p.tx)),
            fee_sat: p.fee.to_sat(),
            change_sat: p.change.map(|c| c.to_sat()),
            service_fee_sat: p.service_fee.map(|c| c.to_sat()),
            selected: p
                .selected
                .iter()
                .map(|u| SelectedInput {
                    txid: u.outpoint.txid.to_string(),
                    vout: u.outpoint.vout,
                    value_sat: u.value.to_sat(),
                    script_pubkey_hex: hex::encode(u.script_pubkey.as_bytes()),
                    derivation_index: u.derivation_index,
                    is_change: u.is_change,
                })
                .collect(),
            psbt_base64: None,
        }
    }
}

#[derive(uniffi::Record)]
pub struct PsbtDestination {
    pub script_pubkey_hex: String,
    /// `None` only for a script this wallet doesn't know how to render as an
    /// address — never expected in practice (this wallet only ever builds
    /// standard P2WPKH/OP_RETURN outputs).
    pub address: Option<String>,
    pub amount_sat: u64,
}

/// Everything an offline signer's confirm screen needs, reviewing an imported
/// unsigned PSBT — deliberately the same shape as `FundingPlan`.
#[derive(uniffi::Record)]
pub struct PsbtReview {
    pub fee_sat: u64,
    pub change_sat: Option<u64>,
    pub destinations: Vec<PsbtDestination>,
    pub op_return_hex: Option<String>,
    pub selected: Vec<SelectedInput>,
}

impl PsbtReview {
    fn from_core(r: &wallet_core::PsbtReview, network: wallet_core::bitcoin::Network) -> Self {
        PsbtReview {
            fee_sat: r.fee.to_sat(),
            change_sat: r.change.map(|c| c.to_sat()),
            destinations: r
                .destinations
                .iter()
                .map(|d| PsbtDestination {
                    script_pubkey_hex: hex::encode(d.script_pubkey.as_bytes()),
                    address: Address::from_script(&d.script_pubkey, network).ok().map(|a| a.to_string()),
                    amount_sat: d.value.to_sat(),
                })
                .collect(),
            op_return_hex: r.op_return.as_ref().map(hex::encode),
            selected: r
                .selected
                .iter()
                .map(|u| SelectedInput {
                    txid: u.outpoint.txid.to_string(),
                    vout: u.outpoint.vout,
                    value_sat: u.value.to_sat(),
                    script_pubkey_hex: hex::encode(u.script_pubkey.as_bytes()),
                    derivation_index: u.derivation_index,
                    is_change: u.is_change,
                })
                .collect(),
        }
    }
}

// ---------------------------------------------------------------------------
// free functions
// ---------------------------------------------------------------------------

/// A `words`-word mnemonic (12 or 24). `csprng` is ≥ 32 bytes from
/// `SecureRandom`. `extra` (optional) is additional entropy the shell collected —
/// device-motion sensor noise, touch jitter, timing jitter — folded into the
/// CSPRNG bytes (see `wallet_core::entropy`); it can only strengthen the seed.
#[uniffi::export]
pub fn generate_mnemonic(csprng: Vec<u8>, extra: Option<Vec<u8>>, words: u8) -> Result<String> {
    let mut sources: Vec<&[u8]> = Vec::new();
    if let Some(e) = extra.as_deref() {
        if !e.is_empty() {
            sources.push(e);
        }
    }
    let (mnemonic, _key) = MasterKey::generate_mixed(&csprng, &sources, words)?;
    Ok(mnemonic.to_string())
}

/// The 2048-word BIP-39 English wordlist, standard order — for a recovery-phrase
/// autocomplete in the shell.
#[uniffi::export]
pub fn bip39_wordlist() -> Vec<String> {
    wallet_core::bip39_wordlist().iter().map(|w| w.to_string()).collect()
}

// ---------------------------------------------------------------------------
// hardware-wallet account import
// ---------------------------------------------------------------------------

/// A hardware wallet's account key, checked as a BIP-84 account.
#[derive(uniffi::Record, Debug)]
pub struct ImportedAccount {
    /// Canonical `xpub…` (any `zpub`/origin wrapping removed) — what
    /// `WalletView::new` takes.
    pub xpub: String,
    /// Device master fingerprint (8 hex chars), when the export carried it.
    pub master_fingerprint: Option<String>,
    /// e.g. `m/84'/0'/0'`, when the export carried it.
    pub path: Option<String>,
}

fn checked_import(a: wallet_core::account_import::AccountImport, chain: &str, network: &str) -> Result<ImportedAccount> {
    wallet_core::account_import::check_bip84_account(&a, &params(chain, network)?)?;
    Ok(ImportedAccount {
        xpub: a.xpub.to_string(),
        master_fingerprint: a.master_fingerprint.map(|f| f.to_string()),
        path: a.path.map(|p| format!("m/{p}")),
    })
}

/// Parse pasted / single-frame-scanned account export text — `zpub…`,
/// `[fp/84h/0h/0h]xpub…`, or a single-part `ur:crypto-account` /
/// `ur:crypto-hdkey` — and check it's a BIP-84 account for `chain`.
#[uniffi::export]
pub fn import_account(text: String, chain: String, network: String) -> Result<ImportedAccount> {
    checked_import(wallet_core::account_import::parse_account_import(&text)?, &chain, &network)
}

/// Collects the frames of an animated UR QR code as the camera sees them.
#[derive(uniffi::Object)]
pub struct UrAccountScanner {
    inner: Mutex<wallet_core::account_import::UrAccountDecoder>,
}

#[uniffi::export]
impl UrAccountScanner {
    #[uniffi::constructor]
    pub fn new() -> std::sync::Arc<Self> {
        std::sync::Arc::new(Self { inner: Mutex::new(Default::default()) })
    }

    /// Feed one scanned frame; repeats and any order are fine.
    pub fn receive(&self, frame: String) -> Result<()> {
        Ok(self.inner.lock().unwrap().receive(&frame)?)
    }

    pub fn progress_percent(&self) -> u8 {
        self.inner.lock().unwrap().progress_percent()
    }

    pub fn is_complete(&self) -> bool {
        self.inner.lock().unwrap().is_complete()
    }

    /// The account, checked as BIP-84 for `chain`, once complete.
    pub fn result(&self, chain: String, network: String) -> Result<ImportedAccount> {
        let a = self.inner.lock().unwrap().result()?;
        checked_import(a, &chain, &network)
    }
}

/// Seal a mnemonic under a password (Argon2id → XChaCha20-Poly1305). `salt` ≥ 8
/// bytes, `nonce` exactly 24 fresh random bytes — both stored beside the blob.
#[uniffi::export]
pub fn seal_mnemonic_with_password(
    mnemonic: String,
    password: String,
    salt: Vec<u8>,
    nonce: Vec<u8>,
) -> Result<String> {
    let nonce: [u8; 24] = nonce.try_into().map_err(|_| err("nonce must be 24 bytes"))?;
    let kek = crypto::kek_from_password(password.as_bytes(), &salt, &KdfParams::default())?;
    Ok(hex::encode(crypto::seal(mnemonic.as_bytes(), &kek, &nonce)?))
}

#[uniffi::export]
pub fn unseal_mnemonic_with_password(
    blob_hex: String,
    password: String,
    salt: Vec<u8>,
) -> Result<String> {
    let kek = crypto::kek_from_password(password.as_bytes(), &salt, &KdfParams::default())?;
    let pt = crypto::unseal(&hex::decode(&blob_hex).map_err(err)?, &kek)?;
    String::from_utf8(pt.to_vec()).map_err(|_| err("wrong password or corrupt data"))
}

// ---------------------------------------------------------------------------
// Wallet — holds the master key
// ---------------------------------------------------------------------------

#[derive(uniffi::Object)]
pub struct Wallet {
    key: MasterKey,
    network: String,
}

#[uniffi::export]
impl Wallet {
    /// Restore from a BIP-39 phrase. `network` is `"mainnet"` or `"regtest"`.
    #[uniffi::constructor]
    pub fn from_mnemonic(
        mnemonic: String,
        passphrase: String,
        network: String,
    ) -> Result<std::sync::Arc<Self>> {
        Ok(std::sync::Arc::new(Wallet {
            key: MasterKey::from_phrase(&mnemonic, &passphrase)?,
            network,
        }))
    }

    pub fn account_xpub(&self, chain: String, account: u32) -> Result<String> {
        Ok(self
            .key
            .account_xpub(&params(&chain, &self.network)?, account)?
            .to_string())
    }

    /// Master key fingerprint (8 hex chars) — descriptor key-origin for a
    /// watch-only import.
    pub fn master_fingerprint(&self) -> String {
        self.key.master_fingerprint().to_string()
    }

    pub fn swap_pubkey(&self, chain: String, account: u32, swap_index: u32) -> Result<String> {
        let pk = self
            .key
            .swap_pubkey(&params(&chain, &self.network)?, account, swap_index)?;
        Ok(hex::encode(pk.serialize()))
    }

    /// The recovery tag of swap `swap_index` (lowercase hex), sent with the
    /// swap's offer so a restored phone can find the swap again.
    pub fn swap_recovery_tag(&self, account: u32, swap_index: u32) -> Result<String> {
        Ok(hex::encode(self.key.swap_recovery_tag(account, swap_index)?))
    }

    /// The raw 32-byte swap secret for one swap leg, for a `SwapSession` that
    /// must keep signing after the wallet locks. Store it wrapped; delete it
    /// when the swap ends.
    pub fn swap_secret(&self, chain: String, account: u32, swap_index: u32) -> Result<Vec<u8>> {
        let secret = self
            .key
            .swap_secret(&params(&chain, &self.network)?, account, swap_index)?;
        Ok(secret.to_vec())
    }

    /// DER signature + sighash-flag byte (hex) for an HTLC leg.
    pub fn sign_swap(
        &self,
        chain: String,
        account: u32,
        swap_index: u32,
        sighash_hex: String,
    ) -> Result<String> {
        let msg: [u8; 32] = hex::decode(&sighash_hex)
            .map_err(err)?
            .try_into()
            .map_err(|_| err("sighash must be 32 bytes"))?;
        let sig = self
            .key
            .sign_swap(&params(&chain, &self.network)?, account, swap_index, &msg)?;
        Ok(hex::encode(sig))
    }

    /// Sign every P2WPKH input of `tx_hex` (a `FundingPlan` transaction). `spent`
    /// is the plan's `selected` list. Returns the fully-signed transaction hex.
    pub fn sign_funding_tx(
        &self,
        chain: String,
        account: u32,
        tx_hex: String,
        spent: Vec<SpentInput>,
    ) -> Result<String> {
        let p = params(&chain, &self.network)?;
        let mut tx: Transaction =
            consensus::deserialize(&hex::decode(&tx_hex).map_err(err)?).map_err(err)?;
        let prevouts: Vec<TxOut> = spent
            .iter()
            .map(|s| {
                Ok(TxOut {
                    value: Amount::from_sat(s.value_sat),
                    script_pubkey: spk(&s.script_pubkey_hex)?,
                })
            })
            .collect::<Result<_>>()?;
        let paths: Vec<(bool, u32)> =
            spent.iter().map(|s| (s.is_change, s.derivation_index)).collect();
        self.key.sign_p2wpkh_tx(&p, account, &mut tx, &prevouts, &paths)?;
        Ok(hex::encode(consensus::serialize(&tx)))
    }

    /// Review an unsigned PSBT (base64) imported for offline signing — confirms
    /// every input belongs to this wallet and reports the destinations, fee,
    /// and change exactly as the confirm screen shows a live send. 100% local
    /// — no node/network access, safe to call while genuinely offline.
    pub fn review_psbt(&self, chain: String, account: u32, psbt_base64: String) -> Result<PsbtReview> {
        let p = params(&chain, &self.network)?;
        let review = wallet_core::psbt::review_unsigned_psbt(&p, &self.key, account, &psbt_base64)?;
        Ok(PsbtReview::from_core(&review, p.network))
    }

    /// Sign every input of an imported unsigned PSBT and return the finalized,
    /// broadcast-ready transaction (hex) — for the *online* watch-only wallet
    /// to hand to its backend unchanged, same as `sign_funding_tx`'s output.
    pub fn sign_psbt(&self, chain: String, account: u32, psbt_base64: String) -> Result<String> {
        let p = params(&chain, &self.network)?;
        let tx = wallet_core::psbt::sign_and_finalize_psbt(&p, &self.key, account, &psbt_base64)?;
        Ok(hex::encode(consensus::serialize(&tx)))
    }
}

// ---------------------------------------------------------------------------
// WalletView — watch-only derivation + coin selection
// ---------------------------------------------------------------------------

#[derive(uniffi::Object)]
pub struct WalletView {
    inner: Mutex<wallet_core::WalletView>,
    params: ChainParams,
    net: wallet_core::bitcoin::Network,
    /// Set only when this view's watch-only import recorded the signing
    /// wallet's master fingerprint alongside its xpub — without it there's no
    /// way to populate a PSBT's `bip32_derivation`, so a plan built here just
    /// never gets a `psbt_base64` (never a hard error; see
    /// `FundingPlan::psbt_base64`'s doc).
    fingerprint: Mutex<Option<Fingerprint>>,
}

#[uniffi::export]
impl WalletView {
    #[uniffi::constructor]
    pub fn new(
        chain: String,
        network: String,
        account_xpub: String,
    ) -> Result<std::sync::Arc<Self>> {
        let p = params(&chain, &network)?;
        let xpub = wallet_core::parse_account_xpub(&account_xpub).map_err(err)?;
        Ok(std::sync::Arc::new(WalletView {
            net: p.network,
            inner: Mutex::new(wallet_core::WalletView::new(p.clone(), xpub)),
            params: p,
            fingerprint: Mutex::new(None),
        }))
    }

    /// Record the signing wallet's master fingerprint (hex, from
    /// `Wallet::master_fingerprint`) alongside this view's xpub — lets
    /// `plan_payment`/`plan_sweep` also return a `psbt_base64` a paired
    /// offline signing session can import. `None` clears it.
    pub fn set_master_fingerprint(&self, fingerprint_hex: Option<String>) -> Result<()> {
        let fp = fingerprint_hex.map(|h| h.parse::<Fingerprint>()).transpose().map_err(err)?;
        *self.fingerprint.lock().unwrap() = fp;
        Ok(())
    }

    pub fn set_next_indices(&self, next_receive: u32, next_change: u32) {
        self.inner
            .lock()
            .unwrap()
            .set_next_indices(next_receive, next_change);
    }

    pub fn next_indices(&self) -> Indices {
        let (next_receive, next_change) = self.inner.lock().unwrap().next_indices();
        Indices { next_receive, next_change }
    }

    pub fn address_at(&self, branch: u32, index: u32) -> Result<AddressInfo> {
        let a = self.inner.lock().unwrap().address_at(branch, index)?;
        Ok(AddressInfo {
            script_pubkey_hex: hex::encode(a.script_pubkey().as_bytes()),
            address: a.to_string(),
        })
    }

    /// Check that `address` parses and is valid on this view's network, returning
    /// its canonical string form. Cheap (no derivation) — call it to validate a
    /// send recipient before doing any network I/O, so a bad address reports a
    /// clear error instead of being masked by a later "no coins" check.
    pub fn check_address(&self, address: String) -> Result<String> {
        Ok(parse_address(&address, self.net)?.to_string())
    }

    /// `op_return` (optional): bytes for a 0-value `OP_RETURN` appended to the tx.
    /// On the Bitcoin chain, ~100 random bytes make the tx consensus-invalid on
    /// the BLAKE2b fork (over its 82-byte datacarrier cap) — replay protection.
    /// `service_fee` (optional, from the backend's status) appends the hosted
    /// backend's fee output. `fee_from_amount`: carve the network + service fee
    /// out of the amount (the recipient gets `amount − fees`) rather than adding
    /// them on top.
    #[allow(clippy::too_many_arguments)]
    pub fn plan_payment(
        &self,
        utxos: Vec<WalletUtxo>,
        outputs: Vec<PayTo>,
        feerate_sat_vb: u64,
        min_confirmations: u32,
        op_return: Option<Vec<u8>>,
        service_fee: Option<ServiceFee>,
        fee_from_amount: bool,
    ) -> Result<FundingPlan> {
        let coins = to_core_utxos(&utxos)?;
        let mut outs: Vec<TxOut> = outputs
            .iter()
            .map(|o| {
                Ok(TxOut {
                    value: Amount::from_sat(o.amount_sat),
                    script_pubkey: address_spk(&o.address, self.net)?,
                })
            })
            .collect::<Result<_>>()?;
        if let Some(data) = op_return.filter(|d| !d.is_empty()) {
            outs.push(wallet_core::op_return_output(&data)?);
        }
        let sf = to_core_service_fee(&service_fee, self.net)?;
        let plan = self.inner.lock().unwrap().plan_payment(
            &coins,
            outs,
            feerate_sat_vb,
            min_confirmations,
            sf.as_ref(),
            fee_from_amount,
        )?;
        let mut fp = FundingPlan::from_core(&plan);
        fp.psbt_base64 = self.try_build_psbt(&plan);
        Ok(fp)
    }

    /// `service_fee` (optional) carves the hosted backend's fee out of the swept amount.
    pub fn plan_sweep(
        &self,
        utxos: Vec<WalletUtxo>,
        dest_address: String,
        feerate_sat_vb: u64,
        min_confirmations: u32,
        service_fee: Option<ServiceFee>,
    ) -> Result<FundingPlan> {
        let coins = to_core_utxos(&utxos)?;
        let dest = address_spk(&dest_address, self.net)?;
        let sf = to_core_service_fee(&service_fee, self.net)?;
        let plan = self.inner.lock().unwrap().plan_sweep(
            &coins,
            dest,
            feerate_sat_vb,
            min_confirmations,
            sf.as_ref(),
        )?;
        let mut fp = FundingPlan::from_core(&plan);
        fp.psbt_base64 = self.try_build_psbt(&plan);
        Ok(fp)
    }

    /// [`Self::plan_sweep`] carrying `op_return` (BTC replay protection): every coin confirmed
    /// `min_confirmations` deep is spent, and the fees come out of what the destination gets.
    pub fn plan_sweep_protected(
        &self,
        utxos: Vec<WalletUtxo>,
        dest_address: String,
        feerate_sat_vb: u64,
        min_confirmations: u32,
        op_return: Vec<u8>,
        service_fee: Option<ServiceFee>,
    ) -> Result<FundingPlan> {
        if op_return.is_empty() {
            return Err(err("replay protection needs its data"));
        }
        let amount_sat = utxos
            .iter()
            .filter(|u| u.confirmations >= min_confirmations)
            .map(|u| u.value_sat)
            .fold(0u64, u64::saturating_add);
        self.plan_payment(
            utxos,
            vec![PayTo { address: dest_address, amount_sat }],
            feerate_sat_vb,
            min_confirmations,
            Some(op_return),
            service_fee,
            true,
        )
    }
}

impl WalletView {
    /// `Some(base64)` iff a master fingerprint is on file — a build failure is
    /// swallowed into `None` rather than erroring the whole plan: this is a
    /// watch-only wallet's only path to sending, and a PSBT-export bug must
    /// never block that.
    fn try_build_psbt(&self, plan: &wallet_core::FundingPlan) -> Option<String> {
        let fp = (*self.fingerprint.lock().unwrap())?;
        let xpub = *self.inner.lock().unwrap().xpub();
        wallet_core::psbt::build_unsigned_psbt(&self.params, &xpub, ACCOUNT, fp, plan)
            .ok()
            .map(|psbt| psbt.to_string())
    }
}

// ---------------------------------------------------------------------------
// helpers
// ---------------------------------------------------------------------------

fn spk(hex_str: &str) -> Result<ScriptBuf> {
    Ok(ScriptBuf::from(hex::decode(hex_str).map_err(err)?))
}

fn to_core_utxos(utxos: &[WalletUtxo]) -> Result<Vec<wallet_core::Utxo>> {
    utxos.iter().map(|u| u.to_core()).collect()
}

fn parse_address(addr: &str, net: wallet_core::bitcoin::Network) -> Result<Address> {
    // Paste often carries a trailing newline/space; rust-bitcoin then reports a
    // baffling "base58 error" for what is really a valid bech32 address.
    let addr = addr.trim();
    Address::<NetworkUnchecked>::from_str(addr)
        .map_err(|_| err(format!("\"{addr}\" is not a valid address")))?
        .require_network(net)
        .map_err(|_| err(format!("address {addr} is not valid on this network")))
}

fn address_spk(addr: &str, net: wallet_core::bitcoin::Network) -> Result<ScriptBuf> {
    Ok(parse_address(addr, net)?.script_pubkey())
}

fn to_core_service_fee(
    sf: &Option<ServiceFee>,
    net: wallet_core::bitcoin::Network,
) -> Result<Option<wallet_core::ServiceFee>> {
    sf.as_ref()
        .map(|sf| {
            Ok(wallet_core::ServiceFee {
                bps: sf.bps,
                floor_sat: sf.floor_sat,
                cap_sat: sf.cap_sat,
                fee_spk: address_spk(&sf.address, net)?,
            })
        })
        .transpose()
}

/// One coin a transaction spends.
#[derive(uniffi::Record)]
pub struct SpentCoin {
    pub txid: String,
    pub vout: u32,
}

/// What a transaction spends. `unified`: it carries a `SIGHASH_UNIFIED` signature, which Bitcoin
/// cannot verify, so the transaction can never exist on BTC.
#[derive(uniffi::Record)]
pub struct TxSpends {
    pub inputs: Vec<SpentCoin>,
    pub unified: bool,
}

/// Read [`TxSpends`] from a raw transaction.
#[uniffi::export]
pub fn tx_spends(raw_hex: String) -> Result<TxSpends> {
    use wallet_core::bitcoin::{consensus::encode::deserialize_hex, Transaction};
    let tx: Transaction = deserialize_hex(raw_hex.trim()).map_err(err)?;
    let unified = tx.input.iter().any(|i| {
        // Only the P2WPKH shape (DER signature, compressed key) is read: anything else proves nothing.
        let mut w = i.witness.iter();
        matches!((w.next(), w.next(), w.next()), (Some(sig), Some(key), None)
            if sig.first() == Some(&0x30) && sig.last() == Some(&0x21)
                && key.len() == 33 && matches!(key[0], 2 | 3))
    });
    let inputs = tx
        .input
        .iter()
        .map(|i| SpentCoin { txid: i.previous_output.txid.to_string(), vout: i.previous_output.vout })
        .collect();
    Ok(TxSpends { inputs, unified })
}
