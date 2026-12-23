//! BitBox02 over USB. The platform moves 64-byte HID reports ([`BitBoxUsb`]); the official
//! `bitbox-api` crate does framing, pairing, encryption and signing. Bitcoin mainnet only: no
//! hardware wallet can sign for XBT (see `wallet_core::psbt`).
//!
//! Each export is one blocking call (connect, pair, act, drop), so call it off the main thread.

use std::sync::Arc;

use bitbox_api::error::{BitBoxError as DeviceError, Error as ApiError};
use bitbox_api::runtime::DefaultRuntime;
use bitbox_api::{pb, CommunicationError, Keypath, NoiseConfigData};
use wallet_core::bitcoin::consensus::{self, encode::deserialize_hex};
use wallet_core::bitcoin::psbt::Psbt;
use wallet_core::bitcoin::Transaction;
use wallet_core::{parse_account_xpub, ChainParams};

const ACCOUNT_PATH: &str = "m/84'/0'/0'";
const FIRST_ADDRESS_PATH: &str = "m/84'/0'/0'/0/0";

#[derive(Debug, thiserror::Error, uniffi::Error)]
pub enum BitBoxError {
    #[error("can't talk to the BitBox: {reason}")]
    Connection { reason: String },
    #[error("declined on the BitBox")]
    Declined,
    #[error("this BitBox holds a different account")]
    WrongDevice,
    #[error("the BitBox firmware is too old")]
    FirmwareTooOld,
    #[error("{reason}")]
    Failed { reason: String },
}

impl From<uniffi::UnexpectedUniFFICallbackError> for BitBoxError {
    fn from(e: uniffi::UnexpectedUniFFICallbackError) -> Self {
        failed(e)
    }
}

fn failed(msg: impl std::fmt::Display) -> BitBoxError {
    BitBoxError::Failed { reason: msg.to_string() }
}

/// Implemented by the app over its USB stack.
#[uniffi::export(with_foreign)]
pub trait BitBoxUsb: Send + Sync {
    fn write(&self, report: Vec<u8>) -> Result<(), BitBoxError>;
    /// Blocks for one 64-byte report.
    fn read(&self) -> Result<Vec<u8>, BitBoxError>;
    /// The stored pairing data (JSON), so the pairing code is asked only once per device.
    fn load_pairing(&self) -> Option<String>;
    fn store_pairing(&self, json: String);
    fn show_pairing_code(&self, code: String);
    /// Pairing is over and the device is showing this address for the user to compare.
    fn show_address(&self, address: String);
}

#[derive(uniffi::Record)]
pub struct BitBoxAccount {
    pub xpub: String,
    pub fingerprint: String,
}

#[derive(uniffi::Record)]
pub struct BitBoxSigned {
    pub tx_hex: String,
    pub fingerprint: String,
}

struct Transport(Arc<dyn BitBoxUsb>);

impl bitbox_api::Threading for Transport {}

#[async_trait::async_trait(?Send)]
impl bitbox_api::ReadWrite for Transport {
    fn write(&self, msg: &[u8]) -> Result<usize, CommunicationError> {
        self.0.write(msg.to_vec()).map_err(|_| CommunicationError::Write)?;
        Ok(msg.len())
    }

    async fn read(&self) -> Result<Vec<u8>, CommunicationError> {
        self.0.read().map_err(|_| CommunicationError::Read)
    }
}

struct Pairing(Arc<dyn BitBoxUsb>);

impl bitbox_api::Threading for Pairing {}

impl bitbox_api::NoiseConfig for Pairing {
    fn read_config(&self) -> Result<NoiseConfigData, bitbox_api::ConfigError> {
        // Unreadable data only means pairing again.
        Ok(self.0.load_pairing().and_then(|j| serde_json::from_str(&j).ok()).unwrap_or_default())
    }

    fn store_config(&self, conf: &NoiseConfigData) -> Result<(), bitbox_api::ConfigError> {
        let json = serde_json::to_string(conf).map_err(|e| bitbox_api::ConfigError(e.to_string()))?;
        self.0.store_pairing(json);
        Ok(())
    }
}

type Device = bitbox_api::PairedBitBox<DefaultRuntime>;

async fn connect(usb: Arc<dyn BitBoxUsb>) -> Result<Device, ApiError> {
    let bitbox = bitbox_api::BitBox::<DefaultRuntime>::from_transport(
        Box::new(Transport(usb.clone())),
        Box::new(Pairing(usb.clone())),
    )
    .await?;
    let pairing = bitbox.unlock_and_pair().await?;
    if let Some(code) = pairing.get_pairing_code() {
        usb.show_pairing_code(code);
    }
    pairing.wait_confirm().await
}

/// `(account xpub, master fingerprint)` as the device reports them.
async fn read_identity(device: &Device) -> Result<(String, String), ApiError> {
    let fingerprint = device.root_fingerprint().await?;
    let path = Keypath::try_from(ACCOUNT_PATH)?;
    let xpub = device
        .btc_xpub(pb::BtcCoin::Btc, &path, pb::btc_pub_request::XPubType::Xpub, false)
        .await?;
    Ok((xpub, fingerprint))
}

/// Read the account to add as a wallet, then have the user check its first address on the device.
#[uniffi::export]
pub fn bitbox_read_account(usb: Arc<dyn BitBoxUsb>) -> Result<BitBoxAccount, BitBoxError> {
    pollster::block_on(async {
        let device = connect(usb.clone()).await.map_err(map_error)?;
        let (xpub, fingerprint) = read_identity(&device).await.map_err(map_error)?;
        let address = first_address(&xpub)?;
        usb.show_address(address.clone());
        let path = Keypath::try_from(FIRST_ADDRESS_PATH).map_err(map_error)?;
        let p2wpkh = bitbox_api::btc::make_script_config_simple(pb::btc_script_config::SimpleType::P2wpkh);
        let shown = device.btc_address(pb::BtcCoin::Btc, &path, &p2wpkh, true).await.map_err(map_error)?;
        if shown != address {
            return Err(failed("the BitBox showed a different address from its account"));
        }
        Ok(BitBoxAccount { xpub, fingerprint })
    })
}

/// Sign a planned BTC payment on the device and return the broadcast-ready transaction.
/// `prev_tx_hex`: the transaction behind each coin being spent.
#[uniffi::export]
pub fn bitbox_sign(
    usb: Arc<dyn BitBoxUsb>,
    account_xpub: String,
    fingerprint: Option<String>,
    plan_tx_hex: String,
    psbt_base64: String,
    prev_tx_hex: Vec<String>,
) -> Result<BitBoxSigned, BitBoxError> {
    let prev_txs = prev_tx_hex
        .iter()
        .map(|h| deserialize_hex::<Transaction>(h.trim()).map_err(failed))
        .collect::<Result<Vec<_>, _>>()?;
    pollster::block_on(async {
        let device = connect(usb).await.map_err(map_error)?;
        let (xpub, device_fp) = read_identity(&device).await.map_err(map_error)?;
        check_device(&account_xpub, fingerprint.as_deref(), &xpub, &device_fp)?;
        let fp = device_fp.parse().map_err(failed)?;
        let prepared = wallet_core::psbt::prepare_for_hardware(&psbt_base64, fp, &prev_txs).map_err(failed)?;
        let mut psbt: Psbt = prepared.parse().map_err(failed)?;
        device
            .btc_sign_psbt(pb::BtcCoin::Btc, &mut psbt, None, pb::btc_sign_init_request::FormatUnit::Default)
            .await
            .map_err(map_error)?;
        let tx = wallet_core::psbt::finalize_externally_signed_psbt(&ChainParams::bitcoin(), &psbt.to_string())
            .map_err(failed)?;
        check_same_tx(&plan_tx_hex, &tx)?;
        Ok(BitBoxSigned { tx_hex: hex::encode(consensus::serialize(&tx)), fingerprint: device_fp })
    })
}

/// The account's first receive address, as this wallet derives it.
fn first_address(account_xpub: &str) -> Result<String, BitBoxError> {
    let xpub = parse_account_xpub(account_xpub).map_err(failed)?;
    let view = wallet_core::WalletView::new(ChainParams::bitcoin(), xpub);
    Ok(view.address_at(0, 0).map_err(failed)?.to_string())
}

/// The connected device must hold the wallet's account. A wallet imported without a
/// fingerprint is matched by its account key alone.
fn check_device(
    wallet_xpub: &str,
    wallet_fp: Option<&str>,
    device_xpub: &str,
    device_fp: &str,
) -> Result<(), BitBoxError> {
    let wallet = parse_account_xpub(wallet_xpub).map_err(failed)?;
    let device = parse_account_xpub(device_xpub).map_err(failed)?;
    // Key and chain code decide every address; exports may leave the other xpub fields zeroed.
    let same_key = wallet.public_key == device.public_key && wallet.chain_code == device.chain_code;
    let wallet_fp = wallet_fp.filter(|fp| *fp != "00000000");
    if !same_key || wallet_fp.is_some_and(|fp| !fp.eq_ignore_ascii_case(device_fp)) {
        return Err(BitBoxError::WrongDevice);
    }
    Ok(())
}

/// What was signed must spend and pay exactly what the confirm screen showed. A segwit txid
/// covers everything but the witnesses.
fn check_same_tx(plan_tx_hex: &str, signed: &Transaction) -> Result<(), BitBoxError> {
    let plan: Transaction = deserialize_hex(plan_tx_hex).map_err(failed)?;
    if plan.compute_txid() != signed.compute_txid() {
        return Err(failed("the signed transaction differs from the one confirmed"));
    }
    Ok(())
}

fn map_error(e: ApiError) -> BitBoxError {
    match e {
        ApiError::BitBox(DeviceError::UserAbort) | ApiError::NoisePairingRejected => BitBoxError::Declined,
        ApiError::Version(_) => BitBoxError::FirmwareTooOld,
        ApiError::Communication(e) => BitBoxError::Connection { reason: e.to_string() },
        e => failed(e),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use bitbox_api::error::{BitBoxError as DeviceError, Error as ApiError};
    use wallet_core::bitcoin::{consensus, Amount, Transaction, TxIn, TxOut, Witness};

    fn xpub(seed: u8) -> String {
        let (_m, key) = wallet_core::MasterKey::generate(&[seed; 32]).unwrap();
        key.account_xpub(&wallet_core::ChainParams::bitcoin(), 0).unwrap().to_string()
    }

    #[test]
    fn check_device_accepts_the_matching_device() {
        let x = xpub(1);
        assert!(check_device(&x, Some("AABBCCDD"), &x, "aabbccdd").is_ok());
        assert!(check_device(&x, None, &x, "aabbccdd").is_ok());
    }

    #[test]
    fn check_device_refuses_another_device_or_passphrase() {
        let x = xpub(1);
        assert!(matches!(check_device(&x, None, &xpub(2), "aabbccdd"), Err(BitBoxError::WrongDevice)));
        assert!(matches!(check_device(&x, Some("11111111"), &x, "aabbccdd"), Err(BitBoxError::WrongDevice)));
    }

    #[test]
    fn check_device_ignores_what_an_export_may_leave_out() {
        let x = xpub(1);
        // A UR export without a parent fingerprint imports with a zero one.
        let mut bare: wallet_core::bitcoin::bip32::Xpub = x.parse().unwrap();
        bare.parent_fingerprint = Default::default();
        assert!(check_device(&bare.to_string(), None, &x, "aabbccdd").is_ok());
        // "[00000000/84h/0h/0h]xpub" is a placeholder origin, not another device.
        assert!(check_device(&x, Some("00000000"), &x, "aabbccdd").is_ok());
    }

    #[test]
    fn first_address_matches_the_bip84_vector() {
        let zpub = "zpub6rFR7y4Q2AijBEqTUquhVz398htDFrtymD9xYYfG1m4wAcvPhXNfE3EfH1r1ADqtfSdVCToUG868RvUUkgDKf31mGDtKsAYz2oz2AGutZYs";
        assert_eq!(first_address(zpub).unwrap(), "bc1qcr8te4kr609gcawutmrza0j4xv80jy8z306fyu");
    }

    #[test]
    fn check_same_tx_allows_only_added_witnesses() {
        let plan = Transaction {
            version: wallet_core::bitcoin::transaction::Version::TWO,
            lock_time: wallet_core::bitcoin::absolute::LockTime::ZERO,
            input: vec![TxIn::default()],
            output: vec![TxOut { value: Amount::from_sat(1000), script_pubkey: Default::default() }],
        };
        let hex = hex::encode(consensus::serialize(&plan));
        let mut signed = plan.clone();
        signed.input[0].witness = Witness::from_slice(&[vec![1u8; 72]]);
        assert!(check_same_tx(&hex, &signed).is_ok());
        signed.output[0].value = Amount::from_sat(999);
        assert!(matches!(check_same_tx(&hex, &signed), Err(BitBoxError::Failed { .. })));
    }

    #[test]
    fn old_firmware_is_its_own_error() {
        assert!(matches!(map_error(ApiError::Version(">=9.24.0")), BitBoxError::FirmwareTooOld));
    }

    #[test]
    fn device_errors_are_classified() {
        assert!(matches!(map_error(ApiError::BitBox(DeviceError::UserAbort)), BitBoxError::Declined));
        assert!(matches!(map_error(ApiError::NoisePairingRejected), BitBoxError::Declined));
        let io = bitbox_api::CommunicationError::Read;
        assert!(matches!(map_error(ApiError::Communication(io)), BitBoxError::Connection { .. }));
    }
}
