# Claim on the Other Chain Implementation Plan

**Goal:** A button on a confirmed received transaction that broadcasts the same signed bytes on the other chain.

**Architecture:** `fortis-edge` exempts from its service fee a broadcast it finds confirmed on the other chain. The Rust core reports what a raw transaction spends and pays; a pure Kotlin check decides eligibility over the existing `ChainWatch`; the history list shows the button and a confirmation.

**Tech Stack:** Rust (`fortis-edge`, `wallet-core`, UniFFI via Gobley), Kotlin, Jetpack Compose, JUnit 4.

**Spec:** `docs/superpowers/specs/2026-12-31-claim-on-other-chain-design.md`

## Global Constraints
- Received, confirmed, on-chain `btc`/`xbt` rows only; never sends, internal or Lightning rows. Mainnet only (the edge serves mainnet).
- A failed or unanswered lookup never counts as "unspent" and never earns a fee exemption.
- XBT OP_RETURN limit: an OP_RETURN output script longer than 83 bytes is invalid on XBT.
- Button copy: "Claim on XBT" / "Claim on BTC".
- New strings go in `values/strings.xml` and every locale that already has `bitbox_xbt_cant_check`.
- Android only; the web wallet gets its own plan.
- The edge must be redeployed before the app feature works. Deploying is the user's call.

## Review Focus
1. A lookup times out or returns 500: no button, no error popup (Task 3).
2. Tapped after someone else already replayed it (today's `2010cd30…`): "already on XBT", not a failure (Task 4).
3. One of several inputs spent or missing on the other chain: no button (Task 3).
4. The wallet is switched while the check or broadcast runs: the result must not apply to the other wallet (Task 4).
5. An upstream that answers 200 `{"confirmed":false}` for an unknown txid (mempool.space does): no exemption (Task 1).

---

### Task 1: Edge fee exemption for replays

**Files:** Modify and test `crates/fortis-edge/src/main.rs` (fee gate near line 2030, tests near line 2491).

**Interfaces:** Produces `fn confirmed_on(upstreams: &[&Upstream], txid: &bitcoin::Txid) -> bool` and `fn is_replay(others: &[&Upstream], tx_hex: &str) -> bool`.

- [ ] **Step 1: Failing tests.** Add a `fake_status(body: &'static str, code: u16) -> String` server like `fake_esplora`, then `only_a_transaction_confirmed_elsewhere_is_a_replay`, using a `fee_tx` with no fee output:
  - `{"confirmed":true}`, 200 → `assert!(is_replay(..))`
  - `{"confirmed":false}`, 200 → `false`
  - `not found`, 404 → `false`
  - `oops`, 500 → `false`
  - nothing listening (`http://127.0.0.1:9`) → `false`
  - unparseable tx hex → `false`
  - no upstreams → `false`
- [ ] **Step 2:** `cargo test -p fortis-edge replay` → FAIL (function not found).
- [ ] **Step 3: Implement.** `is_replay` computes the txid from the posted bytes; `confirmed_on` GETs `tx/{txid}/status` and is true only for 200 with JSON `confirmed == true`, trying the next upstream otherwise. In the `POST /{chain}/tx` block, skip `fee_gate` when `is_replay` is true for the other chain (`xbt` → `st.btc` then `st.btc_fallbacks`; `btc` → `st.xbt`). Count it in a new `fee_exempt_replay` metric (`metrics.rs`, beside `fee_exempt_lightning`). Run the check only after `p.check_tx_hex` fails, so paid sends cost no extra lookup.
- [ ] **Step 4:** `cargo test -p fortis-edge` → PASS.
- [ ] **Step 5:** Commit `edge: no service fee on replaying a transaction confirmed on the other chain`.

### Task 2: What a transaction pays, and whether XBT can take it

**Files:** Modify `crates/wallet-core/src/hw.rs`, `crates/wallet-ffi/src/lib.rs` (near line 711), `android/app/src/test/kotlin/com/fortis/wallet/hw/XbtReplayCheckTest.kt`.

**Interfaces:** Produces on `TxSpends` (Rust and Kotlin): `outputs: Vec<TxPays>` with `TxPays { script_pubkey_hex: String, value_sat: u64 }`, and `oversize_op_return: bool`.

- [ ] **Step 1: Failing tests** in `hw.rs`: `an_op_return_over_83_bytes_is_flagged` (build with `crate::wallet::op_return_output`: 80 data bytes → script 83 → `false`; 81 → `true`; 100 → `true`) and `outputs_are_reported_in_order` (asserts script hex and value of each).
- [ ] **Step 2:** `cargo test -p wallet-core hw` → FAIL.
- [ ] **Step 3:** Add the fields to core and FFI records; `outputs` in transaction order. Update the Kotlin test helper `tx(..)` to `TxSpends(inputs.toList(), unified, emptyList(), false)`.
- [ ] **Step 4:** `cargo test -p wallet-core -p wallet-ffi` → PASS; `cd android && ./gradlew testDevDebugUnitTest` → PASS (use `./gradlew tasks` if the variant name differs).
- [ ] **Step 5:** Commit `core: report a transaction's outputs and oversized OP_RETURN`.

### Task 3: Eligibility check

**Files:** Create `android/app/src/main/kotlin/com/fortis/wallet/data/ClaimCheck.kt`; test `android/app/src/test/kotlin/com/fortis/wallet/data/ClaimCheckTest.kt`.

**Interfaces:** Consumes `ChainWatch.txHex/txout`, `TxSpends`. Produces:
```kotlin
sealed interface Claim {
    data class Ready(val rawHex: String, val outputs: List<TxPays>) : Claim
    object AlreadyThere : Claim
    object Impossible : Claim
}
suspend fun checkClaim(from: String, txid: String, watch: ChainWatch, spends: (String) -> TxSpends): Claim
```
It throws when a lookup fails; the caller treats a throw as "no button".

- [ ] **Step 1: Failing tests** with a fake `ChainWatch`, `from = "btc"` unless said:
  - `allInputsUnspentThereIsReady` → `Ready` carrying the source chain's hex
  - `alreadyOnTheOtherChain` (`txHex("xbt")` non-null) → `AlreadyThere`
  - `oneOfTwoInputsMissingIsImpossible` → `Impossible`
  - `aUnifiedXbtTransactionCannotGoToBtc` (`from = "xbt"`) → `Impossible`
  - `anOversizeOpReturnCannotGoToXbt` → `Impossible`; the same flag with `from = "xbt"` → `Ready`
  - `noSourceHexIsImpossible` → `Impossible`
  - `aFailedLookupThrows` (`txout` throws) → `assertThrows`
- [ ] **Step 2:** `./gradlew testDevDebugUnitTest --tests '*ClaimCheckTest'` → FAIL.
- [ ] **Step 3: Implement** in this order: other chain's `txHex` (present → `AlreadyThere`), source hex, byte rules, then `txout(other, ..)` for every input (any null → `Impossible`).
- [ ] **Step 4:** Same command → PASS.
- [ ] **Step 5:** Commit `android: check whether a received payment can be claimed on the other chain`.

### Task 4: Button, confirmation, broadcast

**Files:** Modify `WalletViewModel.kt`, `ui/screens/Screens.kt` (`HistoryList`, line ~1589), `res/values*/strings.xml`; extend `ClaimCheckTest.kt`.

**Interfaces:** Consumes `checkClaim`, `fortis.chainWatch`, `twinWallet`, `openOtherChain`, `cloneToOtherChain`. Produces:
- `fun claimOffered(row: HistoryRow, chain: String, network: String): Boolean` in `ClaimCheck.kt`
- VM: `var claims: Map<String, Claim>` (keyed by txid, cleared on wallet switch), `fun checkClaimFor(txid: String)`, `fun claim(txid: String)`

- [ ] **Step 1: Failing test** `claimIsOfferedOnlyForConfirmedOnChainReceives`: true for a `btc` mainnet receive with 1 confirmation; false for a send, internal, lightning, pending, 0 confirmations, chain `btc-ln`, network `testnet`.
- [ ] **Step 2:** Run → FAIL. **Step 3:** Implement `claimOffered`. Run → PASS.
- [ ] **Step 4: VM.** `checkClaimFor` stores a result only if the selected wallet is still the one it started for; a throw stores nothing and logs under `FortisError`, with no on-screen error. `claim` re-runs `checkClaim` just before `chainWatch.broadcast(other, rawHex)`; `AlreadyThere` is reported as success ("already on XBT"); a refused broadcast shows the node's reason. After success, open the other chain's wallet: `twinWallet`, else a software wallet whose first address matches (as in `planSplit`), else `openOtherChain` (hardware or watch-only) / `cloneToOtherChain` then select it.
- [ ] **Step 5: UI.** For offered rows, check the newest 10 when the history shows (`LaunchedEffect`); older rows are not offered. Show a `TextButton` under the row's ledger lines only when the result is `Ready`. It opens an `AlertDialog` with the amount in the other unit, the receiving address (the output whose script matches one of this wallet's addresses, indices `0..nextReceive+20`; if none matches, no button), and a line saying a wallet will be added when there is none. Confirm is disabled while broadcasting.
- [ ] **Step 6:** `./gradlew testDevDebugUnitTest` → PASS; `./gradlew assembleDevDebug` → BUILD SUCCESSFUL.
- [ ] **Step 7: On the phone** (after the edge is deployed): install the dev build. Today's `2010cd30…` shows no button (already on XBT); `f61bc93e…` and `67ed641b…` show none (coins missing). A live claim waits for the next replayable receipt.
- [ ] **Step 8:** Commit `android: claim a received payment on the other chain`.
