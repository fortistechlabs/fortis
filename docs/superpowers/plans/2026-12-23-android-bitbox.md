# Android BitBox Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Connect a BitBox02 over USB to the Android app and sign BTC sends on it.

**Architecture:** `wallet-ffi` drives the official `bitbox-api` crate; Kotlin only moves 64-byte HID reports and stores pairing data. Each operation is one blocking call: connect, pair, act, close.

**Tech Stack:** Rust, `bitbox-api` 0.13.0, UniFFI 0.29, Kotlin, `android.hardware.usb`, Compose.

**Spec:** `docs/superpowers/specs/2026-12-23-android-bitbox-design.md`

## Global Constraints

- BTC mainnet only for signing; XBT stays view-only. USB only. QR/paste import stays.
- `bitbox-api = { version = "=0.13.0", default-features = false }`.
- minSdk 26; `android.hardware.usb.host` declared `required="false"`.
- Account path `m/84'/0'/0'`; first address `m/84'/0'/0'/0/0`.
- Commit messages carry no attribution trailer.

## Review Focus

1. USB unplugged or sheet closed while waiting on the device: the call ends with an error, `sending` clears, nothing is broadcast (Task 3).
2. A different BitBox, or same device with another passphrase: refused before anything is shown for signing (Task 2).
3. BTC send with replay protection (100-byte OP_RETURN) and a service-fee output: signs, and change is still recognised (Task 1 test; manual in Task 5).
4. A phone holding only hardware wallets has no app lock: sending must not dead-end at an identity prompt (Task 4).
5. A wallet imported by plain xpub (no fingerprint): signs with the matching device and records its fingerprint (Tasks 2, 4).

---

### Task 1: Prepare a PSBT for a hardware signer

**Files:** Modify `crates/wallet-core/src/psbt.rs` (function and tests).

**Interfaces:** Produces `pub fn prepare_for_hardware(psbt_base64: &str, fingerprint: Fingerprint, prev_txs: &[Transaction]) -> Result<String>`: sets every input's `non_witness_utxo` and rewrites the fingerprint of every input and output `bip32_derivation` to `fingerprint`.

- [ ] **Step 1: Write failing tests** in `mod tests`. Fund the view from a real previous transaction (its txid is the `Utxo` outpoint), build with `ServiceFee` and an `op_return_output(&[7; 100])`, using fingerprint `Fingerprint::default()`:

```rust
#[test] fn prepare_attaches_prev_tx_and_sets_fingerprint() {
    // out: the parsed result
    assert_eq!(out.inputs[0].non_witness_utxo.as_ref().unwrap(), &prev);
    assert!(out.inputs[0].bip32_derivation.values().all(|(f, _)| *f == fp));
    assert!(out.outputs.iter().flat_map(|o| o.bip32_derivation.values()).all(|(f, _)| *f == fp));
    assert_eq!(out.outputs.iter().filter(|o| !o.bip32_derivation.is_empty()).count(), 1); // change only
}
#[test] fn prepare_rejects_a_missing_prev_tx() { assert!(prepare_for_hardware(&b64, fp, &[]).is_err()); }
#[test] fn prepare_rejects_a_prev_tx_that_disagrees_with_witness_utxo() { /* set witness_utxo value +1 */ assert!(r.is_err()); }
```

- [ ] **Step 2:** `cargo test -p wallet-core psbt` fails: `prepare_for_hardware` not found.
- [ ] **Step 3:** Implement. Match each input by `compute_txid()` and require `prev.output[vout] == witness_utxo`.
- [ ] **Step 4:** Same command passes.
- [ ] **Step 5:** Commit `wallet-core: prepare a PSBT for a hardware signer`.

### Task 2: BitBox operations in wallet-ffi

**Files:** Create `crates/wallet-ffi/src/bitbox.rs`; modify `crates/wallet-ffi/src/lib.rs` (`mod bitbox; pub use bitbox::*;`), `crates/wallet-ffi/Cargo.toml` (add `bitbox-api`, `pollster = "0.4"`, `async-trait = "0.1"`).

**Interfaces:** Consumes Task 1. Produces:

```rust
#[uniffi::export(with_foreign)]
pub trait BitBoxUsb: Send + Sync {
    fn write(&self, report: Vec<u8>) -> Result<(), BitBoxError>;
    fn read(&self) -> Result<Vec<u8>, BitBoxError>;   // blocks for one 64-byte report
    fn load_pairing(&self) -> Option<String>;          // NoiseConfigData as JSON
    fn store_pairing(&self, json: String);
    fn show_pairing_code(&self, code: String);
}
pub enum BitBoxError { Connection(String), Declined, WrongDevice, Failed(String) } // uniffi::Error
pub struct BitBoxAccount { pub xpub: String, pub fingerprint: String }             // uniffi::Record
pub fn bitbox_read_account(usb: Arc<dyn BitBoxUsb>) -> Result<BitBoxAccount, BitBoxError>;
pub fn bitbox_sign(usb: Arc<dyn BitBoxUsb>, account_xpub: String, fingerprint: Option<String>,
                   plan_tx_hex: String, psbt_base64: String, prev_tx_hex: Vec<String>)
                   -> Result<BitBoxSigned, BitBoxError>;
pub struct BitBoxSigned { pub tx_hex: String, pub fingerprint: String }
```

`BitBoxError` implements `From<uniffi::UnexpectedUniFFICallbackError>` (to `Failed`).

- [ ] **Step 1: Write failing tests** for the two pure helpers in `bitbox.rs`:
  `check_device(wallet_xpub: &str, wallet_fp: Option<&str>, device_xpub: &str, device_fp: &str)`:
  same xpub + same fp is `Ok`; same xpub + `None` is `Ok`; fp compare ignores case; other xpub is `WrongDevice`; same xpub + other fp is `WrongDevice`.
  `check_same_tx(plan_tx_hex: &str, signed: &Transaction)`: adding a witness is `Ok`; changing an output value is `Failed`.
  `map_error(bitbox_api::error::Error)`: `BitBox(UserAbort)` and `NoisePairingRejected` are `Declined`; `Communication(_)` is `Connection`.
- [ ] **Step 2:** `cargo test -p wallet-ffi bitbox` fails to compile (names missing).
- [ ] **Step 3:** Implement. `BitBox::<DefaultRuntime>::from_transport` → `unlock_and_pair` → `get_pairing_code` (call `show_pairing_code` if `Some`) → `wait_confirm`, run under `pollster::block_on`. `read_account`: `root_fingerprint`, `btc_xpub(Btc, path, Xpub, false)`, then `btc_address(.., path/0/0, p2wpkh, true)`. `sign`: same two reads → `check_device` → `prepare_for_hardware` with the device fingerprint → `btc_sign_psbt(Btc, &mut psbt, None, Default)` → `finalize_externally_signed_psbt` (btc mainnet) → `check_same_tx`. Compare xpubs after `parse_account_xpub`.
- [ ] **Step 4:** `cargo test -p wallet-ffi bitbox` passes, and `cd android && ./gradlew :app:assembleDebug` succeeds (proves the NDK cross-build).
- [ ] **Step 5:** Commit `wallet-ffi: BitBox02 account read and signing`.

### Task 3: USB transport

**Files:** Create `android/app/src/main/kotlin/com/fortis/wallet/hw/BitBoxUsbLink.kt`; modify `android/app/src/main/AndroidManifest.xml`; test `android/app/src/test/kotlin/com/fortis/wallet/hw/HidReadLoopTest.kt`.

**Interfaces:** Consumes `uniffi.wallet_ffi.BitBoxUsb`. Produces:
`suspend fun openBitBox(context: Context, onCode: (String) -> Unit): BitBoxUsbLink` (throws `BitBoxException.Connection` if no device or permission denied) and `class BitBoxUsbLink : BitBoxUsb, Closeable`.
`internal fun readReport(transfer: (ByteArray) -> Int, alive: () -> Boolean): ByteArray`.

- [ ] **Step 1: Failing tests:** `transfer` returning -1, -1, then 64 yields the report; `alive()` false after -1 throws `BitBoxException.Connection`.
- [ ] **Step 2:** `./gradlew :app:testDebugUnitTest --tests '*HidReadLoopTest'` fails (unresolved reference).
- [ ] **Step 3:** Implement. Device: vendor `0x03eb`, product `0x2403`, the HID-class interface, `claimInterface(force = true)`, `bulkTransfer` on the interrupt endpoints (500 ms read slice, 2 s write). `alive` = not closed and device still in `usbManager.deviceList`; there is no overall read timeout because the user is confirming. Permission via `requestPermission` with an explicit, package-restricted `PendingIntent` and a not-exported receiver. Pairing JSON in private `SharedPreferences("bitbox")`. Manifest: `<uses-feature android:name="android.hardware.usb.host" android:required="false" />`.
- [ ] **Step 4:** Test passes.
- [ ] **Step 5:** Commit `android: USB transport for BitBox02`.

### Task 4: Connect and send in the view model

**Files:** Modify `WalletViewModel.kt`, `data/Backend.kt`, `data/EsploraBackend.kt`; test `android/app/src/test/kotlin/com/fortis/wallet/HardwareSendTest.kt`.

**Interfaces:** Consumes Tasks 2, 3. Produces:
`Backend.rawTx(txid: String): String` (default throws; Esplora: `GET $base/tx/{txid}/hex`);
`fun canSignWithBitBox(c: WalletConfig): Boolean`; `fun sendNeedsAuth(c: WalletConfig, noLock: Boolean): Boolean`;
`vm.connectBitBox(name: String)`, `vm.bitboxBusy: Boolean`, `vm.bitboxCode: String?`, `vm.cancelBitBox()`.

- [ ] **Step 1: Failing tests:**

```kotlin
assertTrue(canSignWithBitBox(btcHardware)); assertFalse(canSignWithBitBox(xbtHardware))
assertFalse(canSignWithBitBox(btcWatchOnly)); assertFalse(canSignWithBitBox(btcSoftware))
assertFalse(sendNeedsAuth(btcHardware, noLock = true))
assertTrue(sendNeedsAuth(btcHardware, noLock = false)); assertTrue(sendNeedsAuth(btcSoftware, noLock = false))
```

- [ ] **Step 2:** `./gradlew :app:testDebugUnitTest --tests '*HardwareSendTest'` fails.
- [ ] **Step 3:** Implement.
  - `session()`: for `canSignWithBitBox(c)` call `view.setMasterFingerprint(c.masterFingerprint ?: "00000000")` so plans carry a PSBT.
  - `signAndSend()`: skip `reauth.consume()` only when `!sendNeedsAuth(c, settingUp)`. For hardware: fetch `rawTx` for each distinct `selected.txid`, open the link, `bitboxSign` on `Dispatchers.IO`, close in `finally`, save the returned fingerprint if the wallet had none, then the existing broadcast code. A missing `psbtBase64` is an error, not a fallback.
  - `connectBitBox`: read the account, pass the xpub through `importAccountText`, then add as `connectHardware` does with the device fingerprint.
  - Error text: one string each for Connection, Declined, WrongDevice.
  - `cancelBitBox` closes the link.
- [ ] **Step 4:** Both `HardwareSendTest` and the whole `:app:testDebugUnitTest` pass.
- [ ] **Step 5:** Commit `android: connect a BitBox and sign sends on it`.

### Task 5: Screens and copy

**Files:** Modify `ui/screens/HwConnectScreen.kt`, `ui/screens/Screens.kt`, `res/values*/strings.xml`, `android/README.md`, `CHANGELOG.md`.

**Interfaces:** Consumes Task 4.

- [ ] **Step 1:** Connect screen: "Connect BitBox" button above the scanner.
- [ ] **Step 2:** Wallet screen: tabs `receive, send, history` when `canSignWithBitBox`; confirm button reads "Sign on BitBox"; call `confirmSend()` directly when `!sendNeedsAuth`; hide "move exposed coins" for hardware wallets that cannot sign.
- [ ] **Step 3:** A dialog for `vm.bitboxCode` / `bitboxBusy` with the pairing code and Cancel.
- [ ] **Step 4:** Replace `hw_btc_view_only` with a new key saying sends are signed on the BitBox (other hardware wallets stay view-only). Add all new strings to every `values*` folder that has `hw_title`, and remove the old key everywhere.
- [ ] **Step 5:** `./gradlew :app:testDebugUnitTest :app:assembleDebug` passes.
- [ ] **Step 6:** On a real BitBox02: connect; check the address; send with replay protection on; decline once; unplug once mid-sign; connect a second passphrase wallet and confirm refusal. Report each result.
- [ ] **Step 7:** Commit `android: BitBox connect and send screens`.
