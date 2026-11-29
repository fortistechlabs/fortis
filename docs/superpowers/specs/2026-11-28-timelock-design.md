# Timelock ("Lock") for on-chain BTC and XBT, Android

Status: approved in conversation 2026-11-28 ("This sounds good, can you implement it").

## Intent

A user can lock part of an on-chain balance until a chosen time (hours or days away). The lock is enforced by Bitcoin
Script on the chain itself: until the time passes nobody can spend the coins, not the user, not Fortis, not a thief
holding the phone. When the time has passed the user unlocks, and the coins go back to a normal receive address of the
same wallet.

Why: the owner asked for it ("USING BITCOIN SCRIPT"), so the guarantee must come from consensus, not from the app.

## Goals

- Works on BTC and XBT (the BLAKE2b fork) from one wallet's seed.
- No server, no custody, nothing held by Fortis. The seed phrase alone is enough to find and unlock every lock.
- Safe by default: a clear, unmissable "this cannot be undone before the time" confirmation.

## Non-goals / anti-goals

- No early exit, no emergency key. A lock that can be broken is not a lock.
- No web wallet support in this change (Android only, as asked). The core crate is shared, so web can follow.
- No Taproot, no multi-party or inheritance scripts.
- Never lock coins by accident: the confirm step names the amount, the exact unlock date and the chain.

## Approaches considered

- **A. P2WSH + `OP_CHECKLOCKTIMEVERIFY`** (chosen). Script `<locktime> OP_CLTV OP_VERIFY <pubkey> OP_CHECKSIG`.
  Reuses the swap HTLC's CLTV, P2WSH, sighash (incl. `SIGHASH_UNIFIED` on XBT) and replay-guard code.
- B. Taproot script path: slightly cheaper, but the wallet has no Schnorr script-path signing; more work, more risk.
- C. Pre-signed `nLockTime` transaction: not enforced, the coins stay spendable. Rejected.

## Design

### Script and time

- Absolute **time** lock (unix timestamp, `>= 500_000_000`), not block height: XBT blocks are slow and irregular, so a
  height means different durations on the two chains; a timestamp means the same on both. Accuracy is about an hour
  (consensus compares median-time-past).
- Script: `<locktime> OP_CHECKLOCKTIMEVERIFY OP_VERIFY <33-byte pubkey> OP_CHECKSIG`, wrapped in P2WSH.
- Unlock witness: `[sig, witnessScript]`. The spending tx has `nLockTime = locktime` and input sequence `0xFFFFFFFE`
  (final-with-locktime, RBF off is fine; locktime must be honoured, so sequence must not be `0xFFFFFFFF`).
- Limits: duration at least 1 hour and at most 10 years; amount at least 20 000 sat (so the unlock fee is always
  payable); one lock = one output, one key.

### Keys

- Lock key is the wallet's own **receive key** `m/84'/<coin>'/<account>'/0/<index>`: a normal BIP84 key, nothing
  Fortis-specific to remember (decided with the owner, 2026-11-28, replacing an earlier hardened branch `4'`).
  Trade-off accepted: the same public key can also be a P2WPKH receive address, and a non-hardened key shares the
  usual xpub-plus-child-key exposure every receive key has. A lock's signature commits to its script, so it can't be
  replayed as a P2WPKH spend.
  The script `<T> OP_CLTV OP_VERIFY <K> OP_CHECKSIG` is exactly what miniscript compiles `and_v(v:after(T),pk(K))` to
  (checked in a test against the `miniscript` crate; an earlier `OP_DROP` form was not the same script and was dropped),
  so the descriptor `wsh(and_v(v:after(T),pk([fp/84h/<coin>h/0h/0/<index>]KEY)))` describes it for other software.
- `index` is a per-wallet counter, never reused.
- Both chains use coin type 0 on mainnet, so the same seed gives the same lock key on BTC and XBT. That is safe, because:
  XBT spends sign with `SIGHASH_UNIFIED` (invalid on BTC) and BTC spends carry a >82-byte `OP_RETURN` (invalid on XBT),
  exactly as the swap spends already do.

### Funding transaction

- Ordinary send path (`plan_payment`) to the lock's P2WSH address, change back to the wallet.
- Carries one `OP_RETURN` **marker**: magic `FLK1` + locktime (u32 big-endian). On BTC the marker is padded to 100
  bytes so it is also the replay guard (a plain funding tx would otherwise also lock the user's XBT, same outpoints).
  On XBT it is the bare 8 bytes (the fork caps `OP_RETURN` at 82 bytes).
- Why the marker: the lock script depends on the locktime, so a restore from seed can't guess the address. The funding
  tx spends the wallet's own coins, so wallet history already contains it. A restore reads each history tx, finds a
  marker, and for each key index 0.. up to a gap limit (20) rebuilds the script and checks it against the tx's outputs.

### Unlock

- Available when the chain's median-time-past is `>= locktime`; the backend's tip median time is read, never the phone clock.
  (A broadcast too early is rejected `non-final` and shown as "not yet", not as an error.)
- Spend: one input (the lock output) to a fresh receive address, fee from the lock (feerate chosen at unlock time,
  capped like swap spends), signed with the lock key, RBF-bumpable by re-signing.
- The lock list shows: amount, chain, unlock date/time, state (Locked / Ready to unlock / Unlocking / Unlocked).

### Storage

- Android keeps a small local record per lock (chain, wallet id, index, locktime, amount, funding txid:vout, state) so the
  list works offline. It is a cache: it can always be rebuilt from history by the restore scan above.

### UI (Android)

- A "Lock" entry on an on-chain wallet's screen. Flow: amount (with Max-minus-fee), duration (hours or days), review
  with the warning and the unlock date, then confirm. Lock list with Unlock buttons.

## Verification

- Rust: script/witness unit tests; every spend checked against **libbitcoinconsensus** (`consensus-verify` feature),
  including: spend before the time fails, after succeeds, wrong key fails; BTC spend carries the guard and XBT does not;
  marker round trip; recovery scan finds a lock from the funding tx alone.
- Kotlin: unit tests for duration to locktime, limits, state machine, list ordering.
- Device (owner): a small real lock on BTC and XBT with a short duration before any release.
