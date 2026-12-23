# BitBox support on Android

Status: approach and design approved 2026-12-23.

## Intent
BitBox02 owners can sign BTC sends from the Android app with keys that stay on
the device, as the web wallet offers. (The reason is our reading of the request.)

## Goals
- "Connect BitBox": read the BIP-84 account over a USB cable, show the pairing
  code, confirm the first receive address on the device.
- Send: the usual send screen, then "Sign on BitBox"; approve on the device; the
  app broadcasts.
- A hardware wallet already added by QR or paste can sign too, if the connected
  device holds the same account.

## Non-goals
- XBT signing with SIGHASH_UNIFIED (the BitBox cannot produce it). Superseded 2026-12-23: XBT
  accepts an ordinary signature, so XBT sends are signed on the BitBox, refused unless they can never
  be copied to BTC (`hw/XbtReplayCheck.kt`).
- Bluetooth.
- Removing the QR / paste import.

## Approaches
1. **Official `bitbox-api` Rust crate in `wallet-ffi`, with Kotlin doing the USB
   I/O (picked).** Reuses the vendor's pairing, encryption and signing; fits the
   existing Rust/UniFFI split. Needs a small transport bridge.
2. The web wallet's JS bundle in a WebView. Android WebView has no WebHID.
3. The protocol written in Kotlin. A large amount of security-critical code to
   own.

## Design
- `bitbox-api` 0.13.0: `BitBox::from_transport` takes an app-supplied
  `ReadWrite` (64-byte HID reports; the crate does the U2F framing).
- Kotlin implements the transport with `android.hardware.usb`: device filter,
  permission prompt, interrupt endpoints. `uses-feature` usb.host, not required.
- Pairing data is persisted on the phone so the code is not re-asked each time.
- Connect, pair, act, close for each operation, as `web/src/bitbox.js` does.
- Signing needs each input's full previous transaction in the PSBT
  (`non_witness_utxo`). The current PSBT builder sets only `witness_utxo`, so
  the app must fetch the raw transactions from its backend (there is no such
  call in `Backend` yet) and attach them.
- The signed PSBT goes through the existing
  `finalize_externally_signed_psbt`, exposed over UniFFI, and the result must
  spend and pay exactly what the confirm screen showed.
- Before signing, the device's root fingerprint and account xpub must match the
  wallet; otherwise refuse with a clear message. A wallet imported without a
  fingerprint gets it from the matching device.
- Errors: no device, permission denied, declined on device, wrong device,
  unplugged mid-operation.

## Testing
Rust unit tests for the previous-transaction attach and the signed-PSBT checks;
Kotlin unit tests for wallet matching; a manual run on a real BitBox.

## Left to the builder
Screen layout and wording, the module layout, and whether to use the crate's
simulator in tests.
