//! HD key management (BIP-32/39/84). Holds secrets; nothing leaves the core except
//! xpubs and per-swap public keys.

use bip39::Mnemonic;
use bitcoin::bip32::{DerivationPath, Xpriv, Xpub};
use bitcoin::hashes::{hmac, sha256, sha512, Hash, HashEngine};
use bitcoin::secp256k1::{Message, PublicKey, Secp256k1, SecretKey};
use bitcoin::{CompressedPublicKey, NetworkKind, ScriptBuf, Transaction, TxOut, Witness};
use zeroize::Zeroizing;

use crate::chain::ChainParams;
use crate::error::{Result, WalletError};
use crate::sighash::sighash_all;
use crate::types::Preimage;

/// The wallet's master secret, derived from a BIP-39 mnemonic.
pub struct MasterKey {
    xpriv: Xpriv,
}

impl MasterKey {
    /// The BIP-32 master key (for sibling modules that derive further, e.g. Lightning).
    pub(crate) fn master_xpriv(&self) -> &Xpriv {
        &self.xpriv
    }
}

impl Drop for MasterKey {
    fn drop(&mut self) {
        self.xpriv.private_key.non_secure_erase();
    }
}

/// The 2048-word BIP-39 English wordlist, in standard order. Frontends use it to
/// offer word completions while the user types a recovery phrase.
pub fn bip39_wordlist() -> &'static [&'static str; 2048] {
    bip39::Language::English.word_list()
}

/// SLIP-132 version-byte prefixes wallets/hardware devices use in place of the
/// plain BIP-32 `xpub`/`tpub` to hint the intended script type. Same key
/// material either way — only these 4 bytes differ — so rewriting them before
/// `Xpub::decode` is an exact translation, not a guess.
const SLIP132_MAINNET: [[u8; 4]; 5] = [
    [0x04, 0x88, 0xB2, 0x1E], // xpub — BIP-44 (P2PKH)
    [0x04, 0x9D, 0x7C, 0xB2], // ypub — BIP-49 (P2SH-P2WPKH)
    [0x04, 0xB2, 0x47, 0x46], // zpub — BIP-84 (P2WPKH) — what most wallets show for this derivation
    [0x02, 0x95, 0xB4, 0x3F], // Ypub — BIP-49 multisig
    [0x02, 0xAA, 0x7E, 0xD3], // Zpub — BIP-84 multisig
];
const SLIP132_TESTNET: [[u8; 4]; 5] = [
    [0x04, 0x35, 0x87, 0xCF], // tpub
    [0x04, 0x4A, 0x52, 0x62], // upub
    [0x04, 0x5F, 0x1C, 0xF6], // vpub
    [0x02, 0x42, 0x89, 0xEF], // Upub
    [0x02, 0x57, 0x54, 0x83], // Vpub
];
const XPUB_MAINNET: [u8; 4] = [0x04, 0x88, 0xB2, 0x1E];
const XPUB_TESTNET: [u8; 4] = [0x04, 0x35, 0x87, 0xCF];

/// Parse an account-level extended public key for watch-only import.
///
/// `bitcoin::bip32::Xpub`'s own parser only recognises the canonical
/// `xpub`/`tpub` prefix — it rejects `zpub`/`ypub`/`vpub`/`upub` outright with
/// "unknown version", even though they decode to the exact same key. Those are
/// what most wallets and hardware devices actually print for a BIP-84 account
/// (Electrum, Sparrow, Ledger, Trezor, …), so a watch-only import needs to
/// accept them. This decodes the base58check payload once, rewrites a
/// recognised SLIP-132 prefix to the plain `xpub`/`tpub` one, and decodes that.
pub fn parse_account_xpub(input: &str) -> Result<Xpub> {
    let input = input.trim();
    // Every error branch below keeps the literal "invalid account xpub" —
    // wallet-ffi and wallet-wasm previously always produced exactly that
    // string (discarding the real reason), and both Kotlin and JS pattern-match
    // it to show a friendly localized message instead of a raw Rust error.
    let mut data = bitcoin::base58::decode_check(input)
        .map_err(|e| WalletError::InvalidInput(format!("invalid account xpub: {e}")))?;
    if data.len() != 78 {
        return Err(WalletError::InvalidInput("invalid account xpub: wrong length".into()));
    }
    let version: [u8; 4] = data[0..4].try_into().expect("checked len == 78 above");
    if SLIP132_MAINNET.contains(&version) {
        data[0..4].copy_from_slice(&XPUB_MAINNET);
    } else if SLIP132_TESTNET.contains(&version) {
        data[0..4].copy_from_slice(&XPUB_TESTNET);
    }
    // else: already xpub/tpub, or an unrecognised prefix — let Xpub::decode below
    // reject the latter with its own clear error rather than silently mangling it.
    Xpub::decode(&data)
        .map_err(|e| WalletError::InvalidInput(format!("invalid account xpub: {e}")))
}

impl MasterKey {
    /// Build a fresh 24-word mnemonic from 256 bits of platform entropy, plus the
    /// derived key. The caller shows the words to the user for backup.
    pub fn generate(entropy: &[u8; 32]) -> Result<(Mnemonic, MasterKey)> {
        let mnemonic = Mnemonic::from_entropy(entropy).map_err(|_| WalletError::InvalidMnemonic)?;
        let key = Self::from_mnemonic(&mnemonic, "")?;
        Ok((mnemonic, key))
    }

    /// Like [`generate`](Self::generate) but for `words` (12 or 24) and folding
    /// shell-collected `extra` entropy (pointer/touch jitter, device-motion
    /// noise, dice, …) into the CSPRNG bytes first — see [`crate::entropy`].
    /// `csprng` must still be ≥ 32 fresh bytes from the OS RNG; `extra`
    /// supplements it, never replaces it.
    pub fn generate_mixed(
        csprng: &[u8],
        extra: &[&[u8]],
        words: u8,
    ) -> Result<(Mnemonic, MasterKey)> {
        let entropy_bytes = match words {
            12 => 16usize,
            24 => 32usize,
            _ => return Err(WalletError::InvalidMnemonic),
        };
        if csprng.len() < 32 {
            return Err(WalletError::InvalidMnemonic);
        }
        let mut sources: Vec<&[u8]> = Vec::with_capacity(extra.len() + 1);
        sources.push(csprng);
        sources.extend_from_slice(extra);
        let mixed = crate::entropy::mix_entropy(&sources);
        let mnemonic = Mnemonic::from_entropy(&mixed[..entropy_bytes])
            .map_err(|_| WalletError::InvalidMnemonic)?;
        let key = Self::from_mnemonic(&mnemonic, "")?;
        Ok((mnemonic, key))
    }

    pub fn from_mnemonic(mnemonic: &Mnemonic, passphrase: &str) -> Result<MasterKey> {
        let seed = Zeroizing::new(mnemonic.to_seed(passphrase));
        let xpriv = Xpriv::new_master(NetworkKind::Main, seed.as_ref())
            .map_err(|e| WalletError::Derivation(e.to_string()))?;
        Ok(MasterKey { xpriv })
    }

    pub fn from_phrase(phrase: &str, passphrase: &str) -> Result<MasterKey> {
        let mnemonic = Mnemonic::parse(phrase).map_err(|_| WalletError::InvalidMnemonic)?;
        Self::from_mnemonic(&mnemonic, passphrase)
    }

    /// BIP-32 fingerprint of the master key — the `[abcd1234/…]` key-origin prefix
    /// a descriptor wallet wants when importing this account's xpub watch-only.
    pub fn master_fingerprint(&self) -> bitcoin::bip32::Fingerprint {
        self.xpriv.fingerprint(&Secp256k1::new())
    }

    /// Account xpub at `m/84'/<coin_type>'/<account>'`, for a [`crate::wallet::WalletView`].
    ///
    /// The serialization version follows `params.network`: `xpub…` on mainnet,
    /// `tpub…` on regtest — a regtest node rejects a mainnet-versioned key in a
    /// descriptor.
    pub fn account_xpub(&self, params: &ChainParams, account: u32) -> Result<Xpub> {
        let secp = Secp256k1::new();
        let mut child = self.xpriv.derive_priv(&secp, &account_path(params.bip44_coin_type, account)?)?;
        let mut xpub = Xpub::from_priv(&secp, &child);
        child.private_key.non_secure_erase();
        xpub.network = NetworkKind::from(params.network);
        Ok(xpub)
    }

    /// Ephemeral keypair for one swap, under a hardened branch so a leaked swap key
    /// can never reach wallet funds: `m/84'/<coin>'/<account>'/2'/<swap_index>'`.
    fn swap_xpriv(&self, params: &ChainParams, account: u32, swap_index: u32) -> Result<Xpriv> {
        let secp = Secp256k1::new();
        let path = swap_path(params.bip44_coin_type, account, swap_index)?;
        Ok(self.xpriv.derive_priv(&secp, &path)?)
    }

    pub fn swap_pubkey(&self, params: &ChainParams, account: u32, swap_index: u32) -> Result<PublicKey> {
        let secp = Secp256k1::new();
        let mut child = self.swap_xpriv(params, account, swap_index)?;
        let pk = child.private_key.public_key(&secp);
        child.private_key.non_secure_erase();
        Ok(pk)
    }

    /// A timelock's key: the wallet's own receive key at `m/84'/<coin>'/<account>'/0/<index>`, a normal BIP84
    /// key, so nothing Fortis-specific has to be remembered to find it again.
    fn lock_xpriv(&self, params: &ChainParams, account: u32, index: u32) -> Result<Xpriv> {
        self.wallet_xpriv(params, account, false, index)
    }

    pub fn lock_pubkey(&self, params: &ChainParams, account: u32, index: u32) -> Result<PublicKey> {
        let mut child = self.lock_xpriv(params, account, index)?;
        let pk = child.private_key.public_key(&Secp256k1::new());
        child.private_key.non_secure_erase();
        Ok(pk)
    }

    /// ECDSA-sign a 32-byte sighash message with lock key `index`; DER + the chain's sighash flag byte.
    pub fn sign_lock(&self, params: &ChainParams, account: u32, index: u32, msg: &[u8; 32]) -> Result<Vec<u8>> {
        let mut child = self.lock_xpriv(params, account, index)?;
        let secret = Zeroizing::new(child.private_key.secret_bytes());
        child.private_key.non_secure_erase();
        Ok(SwapKey::from_secret(params, *secret)?.sign(msg))
    }

    /// A swap's recovery tag: `HMAC-SHA256(k_rec, index as 4 bytes big-endian)`,
    /// `k_rec` the private key at `m/84'/0'/<account>'/3'` — a hardened branch
    /// of its own, used for nothing else. The edge stores it with the swap's
    /// offer; a restored phone derives tags 0, 1, 2, … again to find its swaps.
    /// Reveals nothing: unlinkable to the wallet, its keys or other tags.
    pub fn swap_recovery_tag(&self, account: u32, index: u32) -> Result<[u8; 32]> {
        let secp = Secp256k1::new();
        let path = parse_path(&format!("m/84h/0h/{account}h/3h"))?;
        let mut child = self.xpriv.derive_priv(&secp, &path)?;
        let key = Zeroizing::new(child.private_key.secret_bytes());
        child.private_key.non_secure_erase();
        let mut e = hmac::HmacEngine::<sha256::Hash>::new(&key[..]);
        e.input(&index.to_be_bytes());
        Ok(hmac::Hmac::<sha256::Hash>::from_engine(e).to_byte_array())
    }

    /// The raw swap secret at `m/84'/<coin>'/<account>'/2'/<swap_index>'`, for a
    /// [`SwapKey`] the swap engine can hold without the seed.
    pub fn swap_secret(&self, params: &ChainParams, account: u32, swap_index: u32) -> Result<[u8; 32]> {
        let mut child = self.swap_xpriv(params, account, swap_index)?;
        let out = child.private_key.secret_bytes();
        child.private_key.non_secure_erase();
        Ok(out)
    }

    /// ECDSA-sign a 32-byte sighash message with the swap key. Returns the DER
    /// signature (low-s) with the sighash flag byte appended — `0x01` on Bitcoin,
    /// `0x21` (`ALL | UNIFIED`) on the BLAKE2b chain — ready for `Htlc::finalize_*`.
    pub fn sign_swap(
        &self,
        params: &ChainParams,
        account: u32,
        swap_index: u32,
        msg: &[u8; 32],
    ) -> Result<Vec<u8>> {
        let secret = Zeroizing::new(self.swap_secret(params, account, swap_index)?);
        Ok(SwapKey::from_secret(params, *secret)?.sign(msg))
    }

    /// Public key for a wallet (P2WPKH) address at `m/84'/<coin>'/<account>'/<branch>/<index>`,
    /// where `branch` is 1 for change, 0 for receive.
    pub fn wallet_pubkey(
        &self,
        params: &ChainParams,
        account: u32,
        is_change: bool,
        index: u32,
    ) -> Result<PublicKey> {
        let secp = Secp256k1::new();
        let mut child = self.wallet_xpriv(params, account, is_change, index)?;
        let pk = child.private_key.public_key(&secp);
        child.private_key.non_secure_erase();
        Ok(pk)
    }

    fn wallet_xpriv(
        &self,
        params: &ChainParams,
        account: u32,
        is_change: bool,
        index: u32,
    ) -> Result<Xpriv> {
        let branch = u32::from(is_change);
        let path = parse_path(&format!(
            "m/84h/{}h/{account}h/{branch}/{index}",
            params.bip44_coin_type
        ))?;
        Ok(self.xpriv.derive_priv(&Secp256k1::new(), &path)?)
    }

    /// Sign every input of a P2WPKH-funded transaction in place (`SIGHASH_ALL`, or
    /// `ALL | UNIFIED` on the BLAKE2b chain). `prevouts[i]` is the output
    /// `tx.input[i]` spends; `paths[i]` is `(is_change, derivation_index)` for that
    /// input's key.
    pub fn sign_p2wpkh_tx(
        &self,
        params: &ChainParams,
        account: u32,
        tx: &mut Transaction,
        prevouts: &[TxOut],
        paths: &[(bool, u32)],
    ) -> Result<()> {
        if prevouts.len() != tx.input.len() || paths.len() != tx.input.len() {
            return Err(WalletError::InvalidSwapParams(
                "prevouts / paths length must match tx inputs".into(),
            ));
        }
        let secp = Secp256k1::new();
        let variant = params.sighash_variant();
        let mut witnesses = Vec::with_capacity(tx.input.len());
        for (i, &(is_change, index)) in paths.iter().enumerate() {
            let mut child = self.wallet_xpriv(params, account, is_change, index)?;
            let pk = child.private_key.public_key(&secp);
            // The prevout this input spends must be the P2WPKH output of the key we
            // just derived — otherwise `paths` was mispaired with the inputs and
            // the signature would be worthless (a silently un-broadcastable tx).
            let expected_spk =
                ScriptBuf::new_p2wpkh(&CompressedPublicKey(pk).wpubkey_hash());
            if prevouts[i].script_pubkey != expected_spk {
                child.private_key.non_secure_erase();
                return Err(WalletError::InvalidSwapParams(format!(
                    "input {i}: prevout scriptPubKey does not match the key at (change={is_change}, index={index})"
                )));
            }
            // BIP-143 scriptCode for a P2WPKH input is the implied P2PKH script.
            let script_code = ScriptBuf::new_p2pkh(&bitcoin::PublicKey::new(pk).pubkey_hash());
            let sh = match sighash_all(&*tx, prevouts, i, &script_code, variant) {
                Ok(sh) => sh,
                Err(e) => {
                    child.private_key.non_secure_erase();
                    return Err(e);
                }
            };
            let mut sig = secp
                .sign_ecdsa(&Message::from_digest(sh.message), &child.private_key)
                .serialize_der()
                .to_vec();
            child.private_key.non_secure_erase();
            sig.push(sh.flag);
            let mut w = Witness::new();
            w.push(&sig);
            w.push(pk.serialize());
            witnesses.push(w);
        }
        for (input, witness) in tx.input.iter_mut().zip(witnesses) {
            input.witness = witness;
        }
        Ok(())
    }
}

/// One swap's signing key for one chain, held without the seed so a swap engine can
/// keep signing (refunds, redeems) after the wallet is locked. `Debug` never prints
/// the secret.
#[derive(Clone)]
pub struct SwapKey {
    secret: SecretKey,
    flag: u8,
}

impl Drop for SwapKey {
    fn drop(&mut self) {
        self.secret.non_secure_erase();
    }
}

impl std::fmt::Debug for SwapKey {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("SwapKey")
            .field("pubkey", &self.pubkey())
            .field("flag", &self.flag)
            .finish_non_exhaustive()
    }
}

const PREIMAGE_TAG: &[u8] = b"fortis-swap-preimage-v2";

impl SwapKey {
    pub fn from_secret(params: &ChainParams, mut secret: [u8; 32]) -> Result<SwapKey> {
        let sk = SecretKey::from_slice(&secret);
        zeroize::Zeroize::zeroize(&mut secret);
        let secret = sk.map_err(|e| WalletError::InvalidInput(format!("swap secret: {e}")))?;
        Ok(SwapKey { secret, flag: sighash_flag(params) })
    }

    pub fn pubkey(&self) -> PublicKey {
        self.secret.public_key(&Secp256k1::new())
    }

    /// The sighash flag byte this key appends (`0x01`, or `0x21` on the BLAKE2b chain).
    pub(crate) fn flag(&self) -> u8 {
        self.flag
    }

    /// DER signature (low-s, RFC6979) over `msg`, with the chain's sighash flag appended.
    pub fn sign(&self, msg: &[u8; 32]) -> Vec<u8> {
        let mut out = Secp256k1::new()
            .sign_ecdsa(&Message::from_digest(*msg), &self.secret)
            .serialize_der()
            .to_vec();
        out.push(self.flag);
        out
    }

    /// The swap preimage the initiator commits to in match `match_id`:
    /// HMAC-SHA256 keyed by this secret (the initiator's **XBT** swap key) over
    /// the tag, the match id (length-prefixed) and `nonce` — random bytes the
    /// phone draws for the swap and relays with the hashlock. Recoverable from
    /// the seed, the match id and the relayed nonce, and never repeated even if
    /// a swap index were used twice: the edge picks match ids, but not the
    /// phone's nonce (a published preimage must never be reused).
    pub fn preimage(&self, match_id: &str, nonce: &[u8]) -> Preimage {
        let key = Zeroizing::new(self.secret.secret_bytes());
        let mut engine = hmac::HmacEngine::<sha256::Hash>::new(key.as_ref());
        engine.input(PREIMAGE_TAG);
        engine.input(&(match_id.len() as u32).to_be_bytes());
        engine.input(match_id.as_bytes());
        engine.input(nonce);
        hmac::Hmac::<sha256::Hash>::from_engine(engine).to_byte_array()
    }
}

fn sighash_flag(params: &ChainParams) -> u8 {
    if params.require_unified_sighash {
        0x21
    } else {
        0x01
    }
}

impl From<bitcoin::bip32::Error> for WalletError {
    fn from(e: bitcoin::bip32::Error) -> Self {
        WalletError::Derivation(e.to_string())
    }
}

/// BIP-85 "HEX" application (128169'): `num_bytes` of deterministic entropy
/// from a BIP-39 seed (the 64 bytes `Mnemonic::to_seed` returns), at
/// `m/83696968'/128169'/{num_bytes}'/{index}'`. The Lightning node seed is
/// `bip85_hex(seed, network, 64, 0)`, used as ldk-node's entropy seed as is.
///
/// `network` only selects the master xprv's version bytes; the entropy is the
/// same for every network (BIP-85 derives from the private key alone).
///
/// # Panics
/// If `num_bytes` is outside BIP-85's `16..=64`.
pub fn bip85_hex(
    bip39_seed: &[u8; 64],
    network: bitcoin::Network,
    num_bytes: u8,
    index: u32,
) -> Zeroizing<Vec<u8>> {
    let mut master = Xpriv::new_master(NetworkKind::from(network), bip39_seed)
        .expect("BIP-32 master from a 64-byte seed cannot fail");
    let out = bip85_hex_from_master(&master, num_bytes, index);
    master.private_key.non_secure_erase();
    out
}

/// [`bip85_hex`] from a BIP-32 master key — the form BIP-85's test vectors use.
pub(crate) fn bip85_hex_from_master(master: &Xpriv, num_bytes: u8, index: u32) -> Zeroizing<Vec<u8>> {
    assert!(
        (16..=64).contains(&num_bytes),
        "BIP-85 HEX num_bytes must be 16..=64, got {num_bytes}"
    );
    assert!(
        index < 0x8000_0000,
        "BIP-85 index must be < 2^31, got {index}"
    );
    let path = parse_path(&format!("m/83696968h/128169h/{num_bytes}h/{index}h"))
        .expect("valid BIP-85 path");
    let mut child = master
        .derive_priv(&Secp256k1::new(), &path)
        .expect("hardened derivation cannot fail");
    let key = Zeroizing::new(child.private_key.secret_bytes());
    child.private_key.non_secure_erase();
    let mut e = hmac::HmacEngine::<sha512::Hash>::new(b"bip-entropy-from-k");
    e.input(&key[..]);
    let full = Zeroizing::new(hmac::Hmac::<sha512::Hash>::from_engine(e).to_byte_array());
    Zeroizing::new(full[..usize::from(num_bytes)].to_vec())
}

fn account_path(coin_type: u32, account: u32) -> Result<DerivationPath> {
    parse_path(&format!("m/84h/{coin_type}h/{account}h"))
}

fn swap_path(coin_type: u32, account: u32, swap_index: u32) -> Result<DerivationPath> {
    parse_path(&format!("m/84h/{coin_type}h/{account}h/2h/{swap_index}h"))
}

pub(crate) fn parse_path(s: &str) -> Result<DerivationPath> {
    s.parse()
        .map_err(|e: bitcoin::bip32::Error| WalletError::Derivation(e.to_string()))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::chain::ChainParams;
    use bitcoin::hashes::Hash;
    use bitcoin::Txid;

    // BIP-39 vector: 16 bytes of zeros -> the canonical 12-word "abandon..." phrase.
    #[test]
    fn bip39_zero_entropy_vector() {
        let m = Mnemonic::from_entropy(&[0u8; 16]).unwrap();
        assert_eq!(
            m.to_string(),
            "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"
        );
    }

    #[test]
    fn generate_mixed_folds_in_extra_and_rejects_short_csprng() {
        let csprng = [3u8; 32];
        let (plain, _) = MasterKey::generate_mixed(&csprng, &[], 24).unwrap();
        let (with_dice, _) = MasterKey::generate_mixed(&csprng, &[b"6 1 4 4 2 5 3 1"], 24).unwrap();
        assert_ne!(plain.to_string(), with_dice.to_string());
        assert_eq!(plain.to_string().split(' ').count(), 24);

        // same inputs -> same phrase
        let (again, _) = MasterKey::generate_mixed(&csprng, &[b"6 1 4 4 2 5 3 1"], 24).unwrap();
        assert_eq!(with_dice.to_string(), again.to_string());

        assert!(MasterKey::generate_mixed(&[0u8; 16], &[], 24).is_err());
    }

    #[test]
    fn generate_mixed_word_count() {
        let csprng = [7u8; 32];
        assert_eq!(MasterKey::generate_mixed(&csprng, &[], 12).unwrap().0.to_string().split(' ').count(), 12);
        assert_eq!(MasterKey::generate_mixed(&csprng, &[], 24).unwrap().0.to_string().split(' ').count(), 24);
        assert!(MasterKey::generate_mixed(&csprng, &[], 18).is_err());
        // 12 and 24 from the same csprng share the first 128 bits but differ as phrases
        assert_ne!(
            MasterKey::generate_mixed(&csprng, &[], 12).unwrap().0.to_string(),
            MasterKey::generate_mixed(&csprng, &[], 24).unwrap().0.to_string(),
        );
    }

    // BIP-32 test vector 1: seed 000102...0f, chain m/0H extended private key.
    #[test]
    fn bip32_vector_1_m_0h() {
        let seed = hex::decode("000102030405060708090a0b0c0d0e0f").unwrap();
        let master = Xpriv::new_master(NetworkKind::Main, &seed).unwrap();
        let secp = Secp256k1::new();
        let child = master
            .derive_priv(&secp, &parse_path("m/0h").unwrap())
            .unwrap();
        assert_eq!(
            child.to_string(),
            "xprv9uHRZZhk6KAJC1avXpDAp4MDc3sQKNxDiPvvkX8Br5ngLNv1TxvUxt4cV1rGL5hj6KCesnDYUhd7oWgT11eZG7XnxHrnYeSvkzY7d2bhkJ7"
        );
    }

    // BIP-85 "HEX" application test vector, verbatim from bip-0085.mediawiki:
    //   MASTER BIP32 ROOT KEY: xprv9s21ZrQH143K2LBWUUQRFXhucrQqBpKdRRxNVq2zBqsx8HVqFk2uYo8kmbaLLHRdqtQpUm98uKfu3vca1LqdGhUtyoFnCNkfmXRyPXLjbKb
    //   PATH: m/83696968'/128169'/64'/0'
    //   DERIVED ENTROPY=492db4698cf3b73a5a24998aa3e9d7fa96275d85724a91e71aa2d645442f878555d078fd1f1f67e368976f04137b1f7a0d19232136ca50c44614af72b5582a5c
    #[test]
    fn bip85_hex_matches_bip_vector() {
        let master: Xpriv = "xprv9s21ZrQH143K2LBWUUQRFXhucrQqBpKdRRxNVq2zBqsx8HVqFk2uYo8kmbaLLHRdqtQpUm98uKfu3vca1LqdGhUtyoFnCNkfmXRyPXLjbKb"
            .parse()
            .unwrap();
        let out = bip85_hex_from_master(&master, 64, 0);
        assert_eq!(
            hex::encode(&*out),
            "492db4698cf3b73a5a24998aa3e9d7fa96275d85724a91e71aa2d645442f878555d078fd1f1f67e368976f04137b1f7a0d19232136ca50c44614af72b5582a5c"
        );
        // num_bytes is part of the path, so 32 bytes are not a prefix of the 64.
        let short = bip85_hex_from_master(&master, 32, 0);
        assert_eq!(short.len(), 32);
        assert_ne!(&short[..], &out[..32]);
    }

    #[test]
    fn bip85_hex_64_bytes_index_0_is_deterministic_and_distinct_from_index_1() {
        let seed = [7u8; 64];
        let a = bip85_hex(&seed, bitcoin::Network::Bitcoin, 64, 0);
        let a2 = bip85_hex(&seed, bitcoin::Network::Bitcoin, 64, 0);
        let b = bip85_hex(&seed, bitcoin::Network::Bitcoin, 64, 1);
        assert_eq!(a.len(), 64);
        assert_eq!(*a, *a2);
        assert_ne!(*a, *b);
        // The seed wrapper is the master-key fn over Xpriv::new_master(seed).
        let master = Xpriv::new_master(NetworkKind::Main, &seed).unwrap();
        assert_eq!(*a, *bip85_hex_from_master(&master, 64, 0));
        // The network only changes the xprv's version bytes, never the entropy.
        assert_eq!(*a, *bip85_hex(&seed, bitcoin::Network::Regtest, 64, 0));
        assert_ne!(*a, *bip85_hex(&[8u8; 64], bitcoin::Network::Bitcoin, 64, 0));
    }

    #[test]
    fn swap_keys_are_deterministic_and_distinct() {
        let (_m, key) = MasterKey::generate(&[7u8; 32]).unwrap();
        let p = ChainParams::bitcoin();
        let a = key.swap_pubkey(&p, 0, 0).unwrap();
        let a2 = key.swap_pubkey(&p, 0, 0).unwrap();
        let b = key.swap_pubkey(&p, 0, 1).unwrap();
        assert_eq!(a, a2);
        assert_ne!(a, b);
    }

    #[test]
    fn swap_key_matches_master_sign_swap() {
        let (_m, mk) = MasterKey::generate(&[7u8; 32]).unwrap();
        for p in [ChainParams::bitcoin(), ChainParams::blake2b()] {
            let k = SwapKey::from_secret(&p, mk.swap_secret(&p, 0, 7).unwrap()).unwrap();
            assert_eq!(k.pubkey(), mk.swap_pubkey(&p, 0, 7).unwrap());
            let msg = [0x5au8; 32];
            assert_eq!(k.sign(&msg), mk.sign_swap(&p, 0, 7, &msg).unwrap());
            assert_eq!(k.sign(&msg), k.sign(&msg)); // RFC6979: deterministic
        }
        // the secret never shows up in Debug output
        let p = ChainParams::bitcoin();
        let secret = mk.swap_secret(&p, 0, 7).unwrap();
        let dbg = format!("{:?}", SwapKey::from_secret(&p, secret).unwrap());
        assert!(!dbg.contains(&hex::encode(secret)));
    }

    #[test]
    fn swap_preimage_is_deterministic_and_per_swap() {
        let (_m, mk) = MasterKey::generate(&[7u8; 32]).unwrap();
        let p = ChainParams::blake2b();
        let k7 = SwapKey::from_secret(&p, mk.swap_secret(&p, 0, 7).unwrap()).unwrap();
        let k7b = SwapKey::from_secret(&p, mk.swap_secret(&p, 0, 7).unwrap()).unwrap();
        let k8 = SwapKey::from_secret(&p, mk.swap_secret(&p, 0, 8).unwrap()).unwrap();
        let n = [9u8; 16];
        assert_eq!(k7.preimage("m1", &n), k7b.preimage("m1", &n));
        assert_ne!(k7.preimage("m1", &n), k8.preimage("m1", &n));
        assert_ne!(k7.preimage("m1", &n), mk.swap_secret(&p, 0, 7).unwrap());
        // One key (a swap index used twice) in two matches: two preimages, so a
        // repeated index can never reuse a preimage an earlier swap published.
        assert_ne!(k7.preimage("m1", &n), k7.preimage("m2", &n));
        // Nor with the same match id (the edge picks it): the phone's own nonce
        // differs, so a reused index never repeats a preimage.
        assert_ne!(k7.preimage("m1", &n), k7.preimage("m1", &[8u8; 16]));
        // The nonce can't be shifted into the match id.
        assert_ne!(k7.preimage("m1", &[]), k7.preimage("m", b"1"));
    }

    #[test]
    fn signs_p2wpkh_funding_input() {
        use bitcoin::{
            absolute, transaction, Amount, CompressedPublicKey, OutPoint, ScriptBuf, Sequence,
            Transaction, TxIn, TxOut, Witness,
        };

        let (_m, key) = MasterKey::generate(&[5u8; 32]).unwrap();
        let p = ChainParams::bitcoin();
        let pk = key.wallet_pubkey(&p, 0, false, 0).unwrap();
        let spk = ScriptBuf::new_p2wpkh(&CompressedPublicKey(pk).wpubkey_hash());

        let mut tx = Transaction {
            version: transaction::Version::TWO,
            lock_time: absolute::LockTime::ZERO,
            input: vec![TxIn {
                previous_output: OutPoint::new(Txid::all_zeros(), 0),
                script_sig: ScriptBuf::new(),
                sequence: Sequence::ENABLE_RBF_NO_LOCKTIME,
                witness: Witness::new(),
            }],
            output: vec![TxOut { value: Amount::from_sat(90_000), script_pubkey: ScriptBuf::new() }],
        };
        let prevout = TxOut { value: Amount::from_sat(100_000), script_pubkey: spk };

        key.sign_p2wpkh_tx(&p, 0, &mut tx, &[prevout], &[(false, 0)]).unwrap();

        let w = &tx.input[0].witness;
        assert_eq!(w.len(), 2);
        assert_eq!(w.nth(1).unwrap().len(), 33); // pubkey
        assert_eq!(w.nth(0).unwrap().last(), Some(&0x01)); // SIGHASH_ALL byte
    }

    #[test]
    fn parse_account_xpub_accepts_slip132_zpub_and_vpub() {
        let (_m, key) = MasterKey::generate(&[9u8; 32]).unwrap();

        // mainnet: a zpub (what wallets actually show for a BIP-84 account)
        // round-trips to the exact same key as the canonical xpub.
        let mainnet = key.account_xpub(&ChainParams::bitcoin(), 0).unwrap();
        let mut bytes = mainnet.encode();
        bytes[0..4].copy_from_slice(&[0x04, 0xB2, 0x47, 0x46]); // zpub
        let zpub = bitcoin::base58::encode_check(&bytes);
        assert!(zpub.starts_with("zpub"));
        assert_eq!(parse_account_xpub(&zpub).unwrap(), mainnet);

        // testnet/regtest: same, via vpub / the canonical tpub.
        let testnet = key.account_xpub(&ChainParams::bitcoin_regtest(), 0).unwrap();
        let mut bytes = testnet.encode();
        bytes[0..4].copy_from_slice(&[0x04, 0x5F, 0x1C, 0xF6]); // vpub
        let vpub = bitcoin::base58::encode_check(&bytes);
        assert!(vpub.starts_with("vpub"));
        assert_eq!(parse_account_xpub(&vpub).unwrap(), testnet);

        // the plain xpub form (the unchanged path) still works.
        assert_eq!(parse_account_xpub(&mainnet.to_string()).unwrap(), mainnet);
        // leading/trailing whitespace (a common paste artifact) is tolerated.
        assert_eq!(parse_account_xpub(&format!("  {zpub}\n")).unwrap(), mainnet);
    }

    #[test]
    fn parse_account_xpub_rejects_bad_input() {
        assert!(parse_account_xpub("not an xpub at all").is_err());

        // valid base58check, valid length, but a version prefix nothing recognises.
        let (_m, key) = MasterKey::generate(&[11u8; 32]).unwrap();
        let mainnet = key.account_xpub(&ChainParams::bitcoin(), 0).unwrap();
        let mut bytes = mainnet.encode();
        bytes[0..4].copy_from_slice(&[0xDE, 0xAD, 0xBE, 0xEF]);
        let bogus = bitcoin::base58::encode_check(&bytes);
        assert!(parse_account_xpub(&bogus).is_err());
    }
}
