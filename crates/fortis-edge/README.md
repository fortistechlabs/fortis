# fortis-edge

The public front for the fortis wallet backends. It sits in front of a
[`fortis-index`](../fortis-index) instance (XBT) and an Esplora upstream (BTC — a
public explorer, or a [`fortisd --esplora-proxy`](../fortisd)) and adds what a
backend exposed to many wallets needs.

```
wallet ──HTTPS──▶ reverse proxy (TLS) ──▶ fortis-edge ─┬─▶ /xbt/*  fortis-index
                                                       └─▶ /btc/*  Esplora upstream
```

- **Per-install tokens** — `POST /register` mints an anonymous
  `<id>.<hmac>` token. Verified statelessly with the shared secret (no DB
  lookup), so instances scale out horizontally. `--require-token` enforces it on
  `/{xbt,btc}/*`.
- **Rate limiting** — token-bucket per token (or per client IP when untokened);
  a stricter bucket on `/register` per IP. **Outbound**, `--btc-upstream-rate`
  (default 5/s, `0` off) paces `/btc/address/*` so a wallet's ~40-address gap
  scan doesn't get 429'd by mempool.space — requests queue rather than fail.
- **Batch prewarm** — `POST /btc/prewarm` (a JSON array of the wallet's
  addresses) pulls the whole set from a Haskoin Store (`--btc-haskoin-url`,
  default `https://api.haskoin.com/btc`) in two calls, reshapes it to the
  Esplora `/address/{a}/{utxo,txs}` bodies, and fills the cache — so the client's
  per-address scan is entirely local and `--btc-upstream` is only a fallback.
- **Response caching** — short TTLs (tip 5 s, fees 30 s, prices 60 s; address
  5 s for XBT, 60 s for the paced BTC path) collapse a burst of wallet polls
  into one upstream hit. `POST /tx` is never cached.
- **CORS** (`--allow-origin`) and **`/metrics`** (Prometheus counters:
  requests, registrations, cache hits, rate-limit / auth rejections, upstream
  errors).

TLS is expected from a reverse proxy (Caddy / nginx) in front — the edge speaks
plain HTTP.

## Run

```sh
cargo run -p fortis-edge -- \
  --bind 0.0.0.0:8098 \
  --xbt-upstream http://127.0.0.1:8094 \
  --btc-upstream https://mempool.space/api \
  --require-token --trust-forwarded-for \
  --crash-log /var/log/fortis/crashes.ndjson
```

`--crash-log <file>` enables `POST /crash`, which appends one JSON object per
line (`{ts, ip, report}`) — the app's uncaught-exception reporter posts there.
Without the flag `/crash` is 404. The file is created owner-only (`0600`: lines
carry client IPs) and rotates itself: past 10 MiB it moves to `<file>.1`
(replacing an older one), so it never takes much more than 20 MiB. Lines are
written whole, never interleaved. `/crash` takes no install token (the released
app sends none); it is limited per IP.

The disk caches are bounded too: the response cache's RocksDB holds what its
memory map holds (`--cache-entries`, default 4096; opening drops expired and
extra entries), the confirmed-BTC-history store at most 1,000,000 transactions
and the BTC scan cache at most 1,000,000 addresses. At those ceilings new
entries are served but not stored. The rate limiters forget only buckets that
have refilled, so a flood of new keys never frees a limited one.

`--btc-rpc-url <url>` (+ `--btc-rpc-auth user:pass` or `--btc-rpc-cookie <file>`)
broadcasts `POST /btc/tx` through a local Bitcoin Core / Knots node's
`sendrawtransaction` instead of `--btc-upstream`. A pruned node is fine. Use it
so replay-protected sends (an oversized `OP_RETURN`) reach the network even when
the public Esplora won't relay them — the node itself still has to accept them
(Core 30+, or `-datacarriersize` raised). Address / history / fee reads stay on
`--btc-upstream`.

`--service-fee-address <addr>` turns on the service fee: `GET /pricing`
advertises `{address, bps, floor_sat, cap_sat}` (the client reads it and adds the
percentage output) and `POST /<chain>/tx` is rejected `402` unless the
transaction pays at least `--service-fee-floor-sat` (default 400 — keep it above
the fee address's dust limit, 294 for bech32 P2WPKH) to that address.
`--service-fee-bps` (default 100 = 1%) and `--service-fee-cap-sat` (default 0 =
uncapped) are advertised only: the percentage is advisory, by decision. Our
clients pay it; a modified client paying only the floor isn't refused (any
transaction can be broadcast elsewhere anyway, so only the floor is enforced
here). `--network` (default `bitcoin`) validates the address. Unset → no fee,
`/pricing` 404s.

**Lightning transactions are exempt** (`src/ln_fee.rs`). The wallet's
embedded Lightning node broadcasts through `POST /btc/tx` but builds its own
transactions and can't add a fee output. A BTC transaction that pays no fee is
let through when every input either spends a BOLT 3 Lightning script (funding
2-of-2, `to_local`/HTLC-output, anchors `to_remote`, keyed anchor, offered or
received HTLC: closes, force closes, anchor bumps, HTLC claims, sweeps), or
spends a coin whose creating transaction has such an input, paid the fee
itself (a "Move to Lightning" deposit, which paid 1 %), or — up to two hops —
qualifies the same way (change of a channel open). Parents are looked up on
the BTC upstream (`GET /tx/<txid>/hex`, txid checked; at most 60 lookups, 25
inputs). Counted as `fortis_edge_fee_exempt_lightning_total`. The trade-off:
a coin within two hops of a fee-paying transaction (its change, say) can be
spent without paying again. Our clients add the fee to ordinary sends
regardless, so as with the percentage above only a modified client gains.

**Replays are exempt.** A transaction already confirmed on one chain may be
broadcast on the other without paying the fee. When a broadcast would otherwise
be refused (it pays none and is not a Lightning, swap or timelock one), the
edge computes its txid from the posted bytes and asks the other chain's upstream
(`GET /tx/<txid>/status`; for BTC, the fallbacks too). Only a `200` answer with
`"confirmed": true` exempts it: a failed lookup or anything else does not.
Counted as `fortis_edge_fee_exempt_replay_total`.

Failures behind the edge (an upstream, the node, the chain reader) are answered
`502 {"error": "<what> is unavailable"}`; the detail, which names internal
addresses, goes to the journal only.

`--btc-price-url` / `--xbt-price-url <url>` set the USD price source for
`GET /{chain}/v1/prices`. The edge fetches the URL, pulls a positive USD spot out
of a mempool `{ "USD": … }` body **or** a Kraken-style `Ticker`
(`result.<pair>.c[0]` — last trade), and returns `{ "USD": <n> }`. Cached 60 s.
Examples: `https://api.kraken.com/0/public/Ticker?pair=XBTUSD` for BTC,
`https://mempool.kilombino.com/api/v1/prices` for XBT (a `fortis-index` has no
feed). Unset → `/btc/v1/prices` proxies to `--btc-upstream/v1/prices`;
`/xbt/v1/prices` 404s and the wallet shows no fiat value.

The other currencies (`fx.rs`) turn the USD price into
`{ "USD": 655.0, "EUR": 584.404, "GBP": …, "JPY": … }` for the 29 the wallets offer:

- `--fx-live-url https://api.coinbase.com/v2/exchange-rates?currency=USD` —
  Coinbase's public rates (no key, updated every minute), asked every 10 min.
  Used for a currency whenever it's good for it.
- `--fx-url https://www.ecb.europa.eu/stats/eurofxref/eurofxref-daily.xml` — the
  ECB's daily reference rates, asked hourly. Used for a currency only when the
  live feed fails for it: unreachable or junk, its last good answer over an hour
  old, the currency missing, or its rate more than 10% from the ECB's (a broken
  or tampered feed, not a market move).

An ECB file that doesn't parse, has no USD, quotes EUR/USD outside 0.5–2.0, or is
more than 10 days old counts as down. A currency neither feed is good for is left
out (USD alone when both are down), and a wallet set to it shows no value rather
than a wrong one. Older apps read only `USD`.
`--xbt-price-upstream <base>` is a deprecated alias that appends `/v1/prices`.

### Swaps

`--swap` turns on peer-to-peer BTC ⇄ XBT atomic swaps under `/swap/*` (off by
default: every `/swap/*` route then 404s). The edge matches offers, relays
messages between the two phones, and runs a **watchtower**. It never holds keys or
coins: each phone funds its own HTLC and signs its own spends.

- **Price.** xbt.live `/api/price`: USD per XBT over USD per BTC, in BTC sats per
  XBT (`price_sat_per_xbt`). It is a reference only: `GET /swap/quote` shows it with
  `reference_ok`, false when the feed is over 120 s old or its source is Neoxa (that
  exchange reported a breach on 2026-11-29). Swaps trade at the users' own prices.
- **Commission.** The larger of 0.5% (50 bps) and 400 sat per side, paid on the chain each user sends. It is an
  extra output to the `--service-fee-address` in the HTLC funding transaction.
  HTLC redeems and refunds are exempt from the `/tx` fee check. To qualify,
  every input must spend a recorded swap funding outpoint on that chain, with
  that leg's exact HTLC witness script. The edge rebuilds that script from the
  keys and hashlock relayed for the match.
- **Watchtower.** Each pass (every 60 s), it:
  - enforces the accept and funding deadlines; three missed deadlines in 24 h bar
    an install token from new offers for 24 h;
  - starts the participant's funding clock once the XBT HTLC has 6
    confirmations;
  - broadcasts the refunds and redeems that phones hand it with
    `POST /swap/watch`. A presigned XBT redeem is finished with the preimage taken
    from the initiator's BTC redeem.
- **A funding mined in time keeps the swap.** The participant's deadline is
  about funding, not about the edge hearing of it. A match cancelled only for
  the participant's missed deadline is reinstated (status `participant_funded`,
  the participant's strike lifted) when its BTC funding turns up — through the
  participant's late `funded` or its refund watch — if that funding pays this
  leg's exact HTLC script and amount and its block time is at or before
  `participant_fund_by`. A funding mined later (or not mined yet) is refused
  with `409`; its refund watch still works. Offers stay cancelled (off the book):
  the match carries the swap.
- **Journal.** Every swap state change is logged as `fortis-edge: swap <id>:
  <event>` — offers posted and cancelled, matches, accepts, keys, hashlock,
  fundings (and refused ones), deadline cancels with their reason, reinstatements,
  watch jobs handed in, watchtower broadcasts and closes. Phones send their own
  swap-step trace to `POST /swap/offers/{id}/log`, logged as `fortis-edge: swap
  phone <offer> (match <id>): <line>`, so `journalctl -u fortis-edge | grep
  <match id>` shows both phones and the edge side by side. Ids, amounts,
  outpoints, statuses and reasons only; never secrets, tokens or keys.
- **Single instance only.** Offers, matches, relay messages and watch jobs live
  in one local RocksDB (`--swap-db`). The watchtower runs in-process. Don't run
  two `--swap` edges against the same users.
- **Rollout order.** The watchtower and the phones read HTLC outputs through
  `fortis-index`'s `GET /txout/{txid}/{vout}` (XBT) and `GET /tx/{txid}`,
  `/tx/{txid}/hex`, `/tx/{txid}/outspend/{vout}` (BTC). A `fortis-index` without
  the `/tx/…` routes leaves every BTC HTLC invisible: a participant can't see its
  own funding, so it never announces it. Deploy a `fortis-index` with
  `/txout` behind the edge's XBT upstream **before** enabling `--swap`: without
  it, every XBT HTLC check fails (the route 404s), so no participant clock
  starts and no XBT refund or redeem is sent.

Flags:

| flag | default | |
|---|---|---|
| `--swap` | off | enable `/swap/*` and the watchtower; needs `--service-fee-address` and `--network bitcoin` or `regtest`; `--service-fee-floor-sat` must then be at most 400, else the edge refuses to start (a swap funding pays the 400 sat minimum commission) |
| `--swap-db <dir>` | `<home>/fortis-edge-swap-rocksdb` | the swap store |
| `--swap-fee-bps` | `50` | commission rate per side; the protocol fixes it at 50 (phones reject other terms). The 400 sat minimum is fixed too |
| `--swap-max-sat` | unset (no maximum) | optional cap on the BTC leg of one swap; the minimum is 2 000 |
| `--xbtlive-url` (alias `--neoxex-url`) | `https://xbt.live` | the swap reference price source (`/api/price`) |

Two hidden flags exist **for tests only**:
- `--swap-tick-secs` (default 60) sets the watchtower interval.
- `--swap-clock-offset-secs` (default 0) runs the watchtower's clock ahead of the
  wall clock.

Both are used by `tests/swap_e2e.rs`. Never set them in production.

### Lightning (`/ln/*`)

Two flags, each turning on one route group; both routes need a valid install
token (`Authorization: Bearer`, as for `/swap/*`).

- `--ln-info-file <FILE>` serves `GET /ln/info` from a JSON file the operator
  writes (unset → `404`). It is validated at startup (an invalid file stops
  the edge with `error: --ln-info-file <path>: <reason>`) and re-read within
  about a second of any change (mtime, size or inode), no restart. An invalid
  change is ignored and logged (`ln info: ignoring invalid … keeping the last
  good one`); the last good file stays served. Answers carry
  `Cache-Control: no-store`.
- `--vss-upstream <URL>` turns on `POST /ln/vss/<call>`, a reverse proxy to
  vss-server, e.g. `--vss-upstream http://127.0.0.1:8080/vss` (unset →
  `404`). Optional `--vss-max-body <bytes>` (default 4194304, 4 MiB) and `--vss-quota-bytes-per-hour <bytes>` (default 268435456, 256 MiB; `0` = unlimited): the most `putObjects` body bytes one install token may send per hour, `429` over (`fortis_edge_vss_quota_exceeded_total`). Because install tokens are free (`POST /register` is open, rate-limited per IP), the per-token quota alone does not bound disk use, so there is also `--vss-global-quota-bytes-per-hour <bytes>` (default `0` = off; a shared budget can be used up by a few free tokens, which would lock every real user out of VSS, so it is for operators who set it far above real traffic) over all installs together (`429` over), and watch `fortis_edge_vss_put_bytes_total` to see the disk filling, and `--vss-max-concurrent <n>` (default a quarter of `--workers`; `503` over, `fortis_edge_vss_busy_total`) so slow uploads cannot take every worker.

The info file (at most 64 KiB; unknown fields are ignored and not served;
every field is required except `lsps2_token` and `message`):

```json
{
  "node_id": "0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798",
  "host": "lsp.example.org",
  "port": 9735,
  "lsps2_token": null,
  "fee": { "ppm": 10000, "min_sat": 2000 },
  "min_payment_sat": 51000,
  "max_payment_sat": 250000,
  "channel_min_sat": 100000,
  "channel_max_sat": 1000000,
  "enabled": true,
  "message": null,
  "network": "bitcoin"
}
```

Rules: `node_id` a compressed public key (66 hex digits; served lower-case);
`host` a bare hostname or IP (letters, digits, `.`, `-`, `:`, `[`, `]`; no
scheme, path or whitespace); `port` 1–65535; `fee.ppm` ≤ 100000;
`min_payment_sat` ≤ `max_payment_sat`; `channel_min_sat` ≤ `channel_max_sat`;
`network` one of `bitcoin`, `testnet`, `signet`, `regtest`; `message` at most
1000 characters; `lsps2_token`, when set, 1–512 printable characters.

`enabled: false` (with a `message` saying why) is the kill switch: clients
stop starting new Lightning use. It never affects `/ln/vss/*`: backups must
keep working so users can still close out.

Filling it from fortis-lsp's `GET /info` (on its localhost metrics listener),
which publishes the **effective** payment bounds (the ones that keep every
JIT channel within `channel_min_sat`..`channel_max_sat`, not the raw config):

| info file | fortis-lsp `/info` |
|---|---|
| `node_id` | `node_id` |
| `network` | `network` |
| `fee.ppm` / `fee.min_sat` | `open_fee_ppm` / `open_fee_min_sat` |
| `min_payment_sat` | `min_payment_size_msat` ÷ 1000, **rounded up** |
| `max_payment_sat` | `max_payment_size_msat` ÷ 1000, **rounded down** |
| `channel_min_sat` / `channel_max_sat` | `channel_min_sat` / `channel_max_sat` |
| `lsps2_token` | the LSP config's `token` when `token_required` is `true`, else `null` |
| `host` / `port` | the public address phones reach the LSP at (the port of `listen`; never `0.0.0.0`) |

```sh
curl -s http://127.0.0.1:<lsp-metrics-port>/info | jq '{node_id, network,
  fee: {ppm: .open_fee_ppm, min_sat: .open_fee_min_sat},
  min_payment_sat: ((.min_payment_size_msat + 999) / 1000 | floor),
  max_payment_sat: (.max_payment_size_msat / 1000 | floor),
  channel_min_sat, channel_max_sat}'
```

With the LSP's defaults that gives 51 000–250 000 sat. Write the file
somewhere only the operator can edit, then add `host`, `port`,
`lsps2_token`, `enabled`, `message`; a write-then-rename is picked up too.

The VSS proxy forwards exactly `getObject`, `putObjects`, `deleteObject` and
`listKeyVersions`, POST only (any other path `404`, another method `405`; dot
segments, double slashes and percent-encodings never match). vss-server runs
with its no-op authorizer: a user's namespace is the 256-bit store id their
seed derives, inside the client-encrypted body, so seed-only restore works on
a new device (a per-install credential would not). The edge's part is abuse
control:
- the install token and a rate-limit bucket of VSS's own (the
  `--rate-per-min` / `--rate-burst` settings, separate buckets from swaps and
  chain reads);
- the body cap (`413`, nothing sent upstream); only `Content-Type` and the
  body go upstream (no `Authorization`, cookies, `X-Forwarded-*`, query);
- upstream timeouts (connect 5 s, read 30 s → `504`), an unreachable upstream
  → `502`, an answer over 8 MiB → `502`;
- the upstream's status and body relayed unchanged, `409` included.
Nothing logs a body, token or store id. Metrics:
`fortis_edge_vss_{requests,upstream_errors,too_large,rate_limited}_total`.
`--vss-read-timeout-secs` is a hidden test-only flag.

The wallet points its XBT explorer URL at `https://<host>/xbt` and its BTC one at
`https://<host>/btc`, sending `Authorization: Bearer <token>` (only there: a token in the URL is refused, since URLs end up in logs).

## Routes

| | |
|---|---|
| `POST /register` | `{ "token": "<id>.<hmac>" }` |
| `GET \| POST /xbt/<esplora path>` | → XBT upstream |
| `GET \| POST /btc/<esplora path>` | → BTC upstream |
| `GET /{btc,xbt}/v1/prices` | `{ "USD": <n>, ... }` from `--{chain}-price-url`, plus the `--fx-live-url` / `--fx-url` currencies (60 s cache); BTC falls back to the Esplora upstream, XBT 404s |
| `POST /btc/prewarm` | `["addr",…]` → batch-load from Haskoin, fill the address cache, `{ "warmed": <n> }` (404 if `--btc-haskoin-url` empty) |
| `POST /crash` | `204`; appends the body to `--crash-log` (else `404`) |
| `GET /pricing` | `{address, bps, floor_sat, cap_sat}` when a service fee is set (else `404`) |
| `GET /metrics` | Prometheus text |
| `GET /ln/info` | the `--ln-info-file` document (token required; else `404`) — see Lightning above |
| `POST /ln/vss/{getObject,putObjects,deleteObject,listKeyVersions}` | → `--vss-upstream` (token required; else `404`) |
| `GET /` | health + which chains are served |

Swap routes (with `--swap`). Every `/swap/*` request needs a valid install
token. Every call about an offer or a match also needs its owner secret, sent
as `X-Swap-Secret`; the secret decides the caller's role.

| | |
|---|---|
| `GET /swap/quote` | `{reference_price, reference_ok, best:{xbt_to_btc, btc_to_xbt}, fee_bps, min_btc_sat, max_btc_sat, open:{xbt_to_btc, btc_to_xbt}}`. `max_btc_sat` is `null` without `--swap-max-sat`. `reference_price` is the xbt.live price (sat of BTC per XBT), `null` when xbt.live is down; `reference_ok` says whether it passes the freshness and source checks. It is shown for reference only and never refuses anything. `best` is the lowest open public XBT → BTC price and the highest open public BTC → XBT price (`null` when none) |
| `POST /swap/offers` | `{direction: "xbt_to_btc"\|"btc_to_xbt", amount_sat, price_sat_per_xbt, expires_in?, private?, client_id?}` → the offer view plus `owner_secret` (and a `share_code` if private). At most 10 open offers per install token (`429` past that; a repeat of an existing `client_id` is still answered). `price_sat_per_xbt` (1..=2100000000000000, sat of BTC per 1 XBT; else `400`) is a limit: the least an XBT seller accepts, the most a BTC buyer pays; the amount must be worth at least `min_btc_sat` (and at most `max_btc_sat`, when set) at it. A public offer is matched by limit price at once, with partial fills: it pairs with offers it crosses (seller's price ≤ buyer's), best price first, then oldest, at the resting offer's price; a remainder keeps its price. The watchtower also pairs crossing offers left open together, except two that already cancelled a match together. `429` after three missed deadlines. `client_id` (≤ 64 hex digits) makes the POST idempotent: a repeat with the same token and `client_id` returns the same offer and owner secret, without re-matching |
| `recovery_tag` | optional on `POST /swap/offers`, `POST /swap/offers/{id}/take` and (in an optional JSON body) `POST /swap/take/{code}`: 64 hex digits, `HMAC(k_rec, swap index)` from the owner's seed. Unique for ever, even after the offer is purged: a tag used before is `409 "this swap index was used before"` (an idempotent replay of the same offer is not a reuse) |
| `POST /swap/recover` | `{tags: [≤100], claim: bool}` → `{found: [{tag, offer_id, offer_status, direction, match: null \| {id, role, status, terms, xbt_funding, btc_funding}, owner_secret}]}`; unknown tags are left out, and a tag whose offer was purged is answered `offer_status: "purged"` (still used). Of an offer in several matches, the one whose own leg is funded is reported. Only with `claim: true`, when the tag owner's own leg is funded, is its owner secret (offer and match) replaced and the new one returned (the old stops working): a phone restored from its seed takes the swap over. Otherwise `owner_secret` is `null` and nothing changes. The edge keeps only SHA-256 of each tag, never the tag |
| `GET /swap/offers/{id}` | the offer view: `{offer_id, direction, amount_sat, price_sat_per_xbt, status, match_id, matches, share_code, …}` |
| `DELETE /swap/offers/{id}` | cancel; `409` unless still `open` |
| `POST /swap/take/{code}` | take a private offer whole, at the maker's price → `{match_id, owner_secret, offer_id}`. The body is ignored |
| `GET /swap/matches/{id}` | `{terms, role, status, participant_fund_by, xbt_funding, btc_funding}` |
| `POST /swap/matches/{id}/messages` | relay `{type: "accept"\|"decline"\|"keys"\|"hashlock"\|"funded", …}` → `{seq}`. Two of these are set once: `keys` (`{xbt, btc}` compressed pubkeys, per role) and `hashlock` (`{hex, nonce?}`, initiator only; `nonce` is the 16-byte hex preimage nonce a restored phone reads back); an identical repeat is a no-op and a different one is a `409`. `release_request` (`{txs: [1–4 unsigned release transactions]}`, initiator only) and `release` (`{sigs: [one per tx]}`, participant only) are the cooperative release of a v2 contract: only while the match is `cancelled` with the XBT funded and no BTC funding; each is set once (an identical repeat is a no-op, a different one `409`); every tx must spend exactly the match's XBT HTLC (`400` otherwise). Once released, the participant can no longer post `funded` (`409`). `funded` is `{chain, txid, vout}` and is accepted only on the sender's own chain, in turn, and only once the chain shows that output (spent or not) paying exactly this leg's HTLC script and amount: both keys and the hashlock must be relayed first (else `409`); not seen yet → `503` (retry); wrong script or amount → `409`; chain unreadable → `502`. `accept` is relayed once per side; a repeat is answered `{seq: null}`. What is relayed is the edge's canonical form of the message (lowercase hex, no extra fields), never the raw body. Bodies over 4 KiB are `413`; a match relays at most 200 messages (`429`). `decline` works only before both accepted (else `409`): it cancels the match and the decliner's offer for good, and puts the other side's offer back on the book; no strike |
| `GET /swap/matches/{id}/messages?after=N` | long-poll (25 s) → `{messages:[{seq, from, body}]}`; `from` is `initiator`, `participant` or `edge` (a `deadline` message) |
| `GET /swap/book` | the open public offers a caller could take: `{xbt_to_btc: [Entry], btc_to_xbt: [Entry]}`, `Entry = {id, direction, amount_sat, price_sat_per_xbt, btc_sat, xbt_sat, expires_at}`. Best price first (lowest ask, highest bid), then oldest; at most 50 per side. Leaves out private, expired, below-minimum, struck-out and the caller's own offers; never carries tokens, secrets, share codes or client ids |
| `POST /swap/offers/{id}/take` | take all or part of a listed offer at its own price: `{amount_sat (on the taker's send chain), price_sat_per_xbt (as listed), client_id}` → `{match_id, owner_secret, offer_id}`. The taker's side is an unlisted offer paired with exactly this one; the edge keeps the maker's remainder open, but the fortis app follows one match per offer and withdraws it once matched. A repeat with the same `client_id` returns the same match. `404` unknown offer; `409` gone, private (use its code), own offer or price changed; `400` amount below the minimum, above what the offer holds or the cap, or a bad `client_id`; `429` struck out |
| `POST /swap/offers/{id}/log` | the offer owner's phone trace, `{lines: [≤50 strings]}` → `{ok: true}`; each line is cut to 300 characters with control characters made spaces, and written to the journal. At most 300 lines per offer per minute (else `429`) |
| `POST /swap/watch` | hand the watchtower spends of the match's recorded HTLC: `{match_id, chain, kind: "refund"\|"redeem", htlc_outpoint:{txid, vout}, not_before, variants:[hex]}`. For a redeem that waits on the preimage, also send `sigs` (one per variant), `pubkey` and `witness_script`. Refund your own HTLC; redeem the counterparty's |

## Test

`tests/regtest_e2e.rs` drives a wallet's whole flow through
`fortis-edge → fortis-index → a regtest Knots BLAKE2b node`: register a token,
derive + fund an address, see the confirmed UTXO through the edge, build and
`SIGHASH_UNIFIED`-sign a payment with `wallet-core`, broadcast via `POST
/xbt/tx`, watch the change output appear unconfirmed (mempool overlay) then
confirm, and check the rate limiter rejects a burst. Opt-in:

```sh
cargo build --workspace
FORTIS_BITCOIND="…/bitcoind.exe" cargo test -p fortis-edge --test regtest_e2e
```

`tests/swap_e2e.rs` runs five swap scenarios end to end over HTTP, with two
`wallet-core` users driving the swap the way the phone's engine does:
1. the happy path, with the commission on both chains;
2. the participant goes offline and the watchtower redeems for them;
3. the participant never funds and the watchtower refunds the initiator;
4. a skewed price, which both users decline;
5. HTLC spends pass the `/tx` fee check, but an unrelated fee-less transaction
   does not.

The setup:
- XBT is a Knots BLAKE2b regtest node behind `fortis-index`.
- BTC is a stock Bitcoin Core regtest node (`-txindex=1`) behind an in-test
  Esplora shim.
- A stub xbt.live serves the price.

Opt-in: the scenarios run only when both variables are set. The `harness_*`
tests check the shim (with only `FORTIS_BTC_BITCOIND` set), the stub and the
driver (with neither set) on their own.

```sh
cargo build --workspace
FORTIS_BITCOIND=…/knots/bitcoind FORTIS_BTC_BITCOIND=…/core/bitcoind \
  cargo test -p fortis-edge --test swap_e2e -- --nocapture
```

`tests/ln_routes.rs` runs `/ln/info` and `/ln/vss/*` against a real edge
and an in-test VSS stub; it needs nothing outside localhost and always runs.

## Not yet

Token revocation (would need a blocklist), distributed rate limiting / cache
(in-memory, per instance), built-in TLS, request-size limits, structured request
logging.
