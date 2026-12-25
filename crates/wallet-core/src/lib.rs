//! # wallet-core
//!
//! Shared client-side wallet logic for BTC2Blake, compiled to WASM for the web app
//! and to a native library (via UniFFI) for the iOS / Android apps. The
//! security-critical code lives here once and is audited once.
//!
//! **Non-custodial.** This crate derives keys, builds and signs transactions, and
//! runs the client half of the HTLC atomic-swap protocol. It performs **no I/O** —
//! the platform shell supplies data (UTXOs, confirmations, the counterparty's
//! contract) and carries out storage, networking, and biometrics through the traits
//! in [`storage`].
//!
//! ## Status
//!
//! `keys`, `htlc`, `sighash` (BIP-143 + `SIGHASH_UNIFIED`, Knots PR #357), `swap`,
//! `crypto` seed sealing, and `wallet` (address derivation, coin selection, sweeps)
//! are implemented and tested. Remaining: the mobile (`wallet-ffi`) bindings.

#![forbid(unsafe_code)]

pub mod account_import;
pub mod chain;
pub mod crypto;
pub mod entropy;
pub mod error;
pub mod hw;
pub mod htlc;
pub mod keys;
pub mod ln_account;
pub mod psbt;
pub mod sighash;
pub mod storage;
pub mod swap;
pub mod swap_terms;
pub mod timelock;
pub mod types;
pub mod wallet;

pub use bitcoin;

pub use chain::{Chain, ChainParams};
pub use entropy::mix_entropy;
pub use error::{Result, WalletError};
pub use htlc::{htlc_spend_fee, HtlcContract};
pub use keys::{bip39_wordlist, bip85_hex, parse_account_xpub, MasterKey, SwapKey};
pub use psbt::{PsbtDestination, PsbtReview};
pub use swap::{
    finish_presigned_redeem, params_from_terms, swap_timelocks, PresignedRedeem, SwapEvent,
    SwapMachine, SwapParams, SwapRole, SwapState, SwapTimelocks,
};
pub use swap_terms::{
    btc_for_xbt, network_params, swap_commission_sat, validate_terms, SwapTerms,
    MAX_PRICE_SAT_PER_XBT, MIN_BTC_LEG_SAT, SWAP_FEE_FLOOR_SAT,
};
pub use timelock::{descriptor_checksum, find_locks, parse_marker, FoundLock, LockContract, MIN_LOCK_SAT, MIN_LOCK_TIME};
pub use wallet::{op_return_output, FundingPlan, ServiceFee, Utxo, WalletView};
