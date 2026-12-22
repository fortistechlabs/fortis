# fortis

A non-custodial wallet for **Bitcoin XBT** and **Bitcoin BTC**, locked with your
fingerprint. Your recovery phrase is generated on your phone, encrypted there,
and never leaves it.

**Get it (Android):** [fortistechlabs.com](https://fortistechlabs.com) ·
[latest release](https://github.com/fortistechlabs/fortis/releases/latest) ·
Obtainium · Zapstore. Every release APK is signed with one key — certificate
SHA-256 `161ab93fd57121996ae08efdb48275dfd4ae559bcb106412fbc450791b94cd48`.

- **Locked down:** fingerprint (or face, or device PIN) to open; locks itself a
  minute after you leave it; asks again before showing your phrase or sending;
  every screen kept out of screenshots. Phrase encrypted with Argon2id +
  XChaCha20-Poly1305.
- **Quantum key check and Split:** warns about coins on addresses whose public key is
  already on the chain, including through the same seed on the other chain (BTC or XBT),
  and moves them to a fresh address in one tap. Split sends a shared-seed BTC/XBT balance
  to an address unused on both chains so it can't be replayed.
- **No account, no analytics, no ads**, no Google Play Services. MIT licensed.

## For developers

The security-critical logic is one audited Rust crate. It compiles to WebAssembly
for the browser and to a native library (UniFFI) for iOS / Android — no
reimplementation of the crypto per platform.

## Layout

| Crate | |
|---|---|
| [`crates/wallet-core`](crates/wallet-core) | keys (BIP-32/39/84), addresses, coin selection, HTLC swap contracts and the client swap state machine (no longer used by the app), `SIGHASH_UNIFIED` (Knots PR #357), seed sealing. Pure — no I/O. |
| [`crates/wallet-wasm`](crates/wallet-wasm) | `wasm-bindgen` bindings for the web |
| [`crates/wallet-ffi`](crates/wallet-ffi) | UniFFI bindings for mobile — full parity with `wallet-wasm` (keys, `WalletView`, coin selection, `SIGHASH_UNIFIED` signing, seed sealing) |
| [`crates/fortis-node`](crates/fortis-node) | watch-only chain-gateway logic: a Bitcoin Core / Knots JSON-RPC client plus wallet ops (descriptors, UTXOs, fees, broadcast). No keys. |
| [`crates/wallet-cli`](crates/wallet-cli) | `fortis` — desktop shell: watch-only reporting plus send / sweep (coin selection, `SIGHASH_UNIFIED` signing, fee estimation, broadcast). |
| [`crates/fortisd`](crates/fortisd) | token-guarded local HTTP gateway over the node for the web wallet, or an Esplora CORS proxy (`--esplora-proxy`, no node). No keys. |
| [`crates/fortis-index`](crates/fortis-index) | address index over a Knots / BLAKE2b node, served as the Esplora REST subset the wallet already speaks — stateless, so one instance serves many wallets. No keys. |
| [`crates/fortis-edge`](crates/fortis-edge) | public front for the backends: per-install tokens, rate limiting, response caching, CORS, `/metrics` — in front of `fortis-index` (XBT) and an Esplora upstream (BTC). With `--swap`, it also runs P2P BTC ⇄ XBT HTLC swaps: matching, a message relay and a watchtower, with a commission of 0.5% per side, at least 400 sat. No keys. |
| [`web/`](web) | the browser wallet — a static PWA; keys stay in wasm, encrypted seed in IndexedDB. Reads the chain via a public Esplora explorer or your own node. |
| [`android/`](android) | native Android wallet — Jetpack Compose; keys via `wallet-ffi`, encrypted seed in DataStore. Same design language and backends as `web/`. Swaps were removed from the app in 0.8.0. |
| [`deploy/`](deploy) | running the hosted backend (`fortis-index` + `fortis-edge` + Caddy) — systemd units, a Docker Compose stack, and the Tailscale / public-DNS paths. |

## Tests

```
cargo test                                  # unit + BIP + SIGHASH_UNIFIED vectors
cargo test --features consensus-verify      # + a full swap round-trip, BTC legs
                                            #   validated by libbitcoinconsensus
```

Building the C parts of `secp256k1-sys` needs a C toolchain (MSVC Build Tools on
Windows); the wasm build additionally needs clang + `rustup target add
wasm32-unknown-unknown`.

## Running against a node

Two shells sit on the same [`fortis-node`](crates/fortis-node) gateway logic:

- **CLI** — [`crates/wallet-cli`](crates/wallet-cli) (`fortis`): `init` a wallet,
  `connect` to import watch-only descriptors, then `address` / `balance` / `utxos`,
  and `import-seed` + `send` to spend.
- **Web** — the [`web/`](web) PWA does keys + signing in wasm and reads the chain
  either from a public Esplora explorer (no node — `fortisd --esplora-proxy` works
  around the explorer's missing CORS) or from your own node via a [`fortisd`](crates/fortisd)
  gateway. See `web/README.md` for the build (needs `wasm-pack` + clang).

The full send path — coin selection, `SIGHASH_UNIFIED` signing, fee estimation,
broadcast — is exercised against a real regtest node with BLAKE2b active in
`crates/wallet-cli/tests/regtest_e2e.rs` (the CLI) and
`crates/fortis-edge/tests/regtest_e2e.rs` (the hosted stack:
`fortis-edge` → `fortis-index` → node, including token auth and the mempool
overlay). Both are opt-in via `FORTIS_BITCOIND`.

## Swaps (removed from the app in 0.8.0)

The Android app no longer offers swaps. The swap code in the crates and the `fortis-edge --swap` coordinator remain; this is how they work.

BTC ⇄ XBT swaps between fortis users are a hashed-timelock contract (HTLC) on each
chain. Each phone funds its own HTLC and signs its own spends; the escrow always
has a unilateral refund path after its timelock, so no one holds anyone's coins.
`fortis-edge --swap` is the coordinator: it matches offers, relays messages and
runs a watchtower that broadcasts the refunds and redeems the phones hand it, so a
phone that goes offline mid-swap is still covered. It holds no keys. The
commission is 0.5% per side, at least 400 sat, paid to `--service-fee-address` inside the funding
transaction. Swaps are off unless the edge is started with `--swap`. See
[`crates/fortis-edge`](crates/fortis-edge) for the API.
