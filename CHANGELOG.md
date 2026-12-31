# Changelog

Fortis Wallet (Android). Versions are `versionName (versionCode)`.

## 0.10.0 (53) — 2026-12-31

- New: "Claim on XBT" and "Claim on BTC". A confirmed payment you received can sometimes be sent again on the other
  chain, where it pays you the other coin at the same address. When it can, a button shows under it in History. It
  needs no signature, so it works for hardware and watch-only wallets too, and there is no fee.
- When it can't, a short line says why: it is already on the other chain, or the sender's coins aren't available
  there. Every payment in History since the two chains split is checked.
- The claim button is not offered while your own server is switched on for BTC or XBT (the check would tell the
  Fortis server which payments are yours), nor for a payment that came from another of your own wallets.
- A scan through your own server or a public explorer now always reaches the newest address the wallet has given out.

## 0.9.0 (52) — 2026-12-25

- BTC replay protection now stays on when you send all (Max) or choose the coins yourself. Before, those sends
  had none.
- BitBox02: connect it with a USB cable and send BTC, signing on the device. A hardware wallet added earlier by QR
  code or pasted key can sign too, when the BitBox holds the same account.
- XBT sends can be signed on a BitBox too. Only coins that cannot be copied to BTC are sent.
- Web wallet 0.4.0: the same BitBox02 sending, for BTC and XBT, and replay protection on send-all.
- BTC replay protection is now described as temporary: it stops working on 1 September 2027.

## 0.8.2 (51) — 2026-12-22

- Numbers and text now use a slashed zero, so a 0 is no longer mistaken for an 8. It applies to balances, amounts,
  History, addresses and the text boxes.

## 0.8.1 (50) — 2026-12-22

- Split: the card on a BTC or XBT wallet now shows only when the wallet holds coins that also exist on the same
  seed's wallet on the other chain (the same transaction output on both). Before, it showed for any wallet with a
  same-seed sibling, even one with no balance or with coins that exist on one chain only.

## 0.8.0 (49) — 2026-12-22

- Swaps are removed from the app: the Swaps tab and the swap, refund and recovery screens are gone, along with the
  background swap service and its boot receiver. If you have a swap still running from an earlier version, finish
  or refund it with 0.7.22 first. Everything else in the app works as before.
- New: Quantum key check. A wallet card now warns when coins sit on an address whose public key is already on the
  chain (the address has been spent from before). It works for watch-only wallets too, and Settings → Quantum key
  check scans every on-chain wallet at once.
- New: when the same seed also exists as a BTC or XBT wallet on the other chain, the check includes keys spent on
  the other chain, because the same key is public on both.
- New: "Move to a fresh address" sends just the exposed coins to a new address of the same wallet, with no Fortis
  fee. A watch-only wallet is told to move them from the wallet or device that holds the keys.
- New: Split. For a BTC and an XBT wallet from one seed, one transaction sends everything to a fresh address that
  is unused on both chains, so the two chains can no longer be mixed up by replaying a transaction. No Fortis fee.
- BTC sends now carry replay protection by default (the checkbox on Send starts ticked). XBT sends already use
  SIGHASH_UNIFIED.
- Screen lock on the wallet cards is now a padlock icon instead of a text button.
- Lightning: updated the Lightning library (LDK) to 0.2.9 with the XBT patches. The XBT regtest suite against an
  LND node passes (14 of 14 scenarios).

## 0.7.22 (48) — 2026-12-05

- Paying from your Fortis balance: Review now asks the server for the route first and shows the real routing fee
  before you confirm. Only the fee the route actually costs is charged. Before, the fee was limited to 1 sat on
  small payments, and a payment whose route cost more failed with "http 502".
- If your balance cannot cover the amount plus the fee, the app says how many sats you are short.
- A payment that finds no route, or cannot be started, now says so instead of "http 502". Nothing is taken from
  your balance.

## 0.7.21 (47) — 2026-12-01

- Move to Lightning: adding to a channel that is already open no longer sends your deposit back to your on-chain
  wallet while the channel is being enlarged. Before (0.7.19 and 0.7.20), the leftover-return that was added in
  0.7.19 could send the deposit back a moment after the top-up started, so the top-up never completed and the
  channel stayed stuck waiting for it ("splice failed"; the app said it was retrying). The deposit now waits until
  the top-up has used it. If it has not been used after 10 minutes, what is left is returned to your wallet.
- If your channel is already stuck this way, this update does not repair it yet. Your money is not lost: write to
  support from Settings.

## 0.7.20 (46) — 2026-11-30

- History: after you close a channel or move everything out of Lightning, the sweep that follows is no longer
  taken out of the history a second time. Before, History showed the closed amount as "Not accounted for … tell
  support" although nothing was missing.
- Settings: the Close channel button now says "Closing…" and stays off for as long as the close waits for its
  confirmation. Before, it went back to normal after a few seconds as if nothing had happened.
- History: a channel's funding transaction is now called "Channel funding transaction". It used to say "Channel
  opened" after its first confirmation, while the wallet still said the channel was opening.

## 0.7.19 (45) — 2026-11-30

- Move to Lightning: what a channel open leaves over (the change from the deposit) now goes back to your
  on-chain wallet by itself once the channel is open. Money is either in the channel or back in your wallet;
  it no longer waits in the Lightning node. Found live: a 500,000 sat channel opened and 29,350,644 sat stayed
  behind in the node, with no button that could return it.
- History: a move into Lightning no longer shows a false "channel closed, moved to on-chain" entry in the first
  minutes, while its deposit is still waiting to confirm. The entry made the move look cancelled and the ledger
  wrong by the amount moved.
  A false entry already stored by an earlier version is removed the next time the wallet opens.
- History: after the channel opens, the move in is settled against the real opening fee even when the leftover
  coins have already gone back to your on-chain wallet, so the history adds up with nothing "not accounted for".

## 0.7.17 (43) — 2026-11-29

- Move to Lightning: an amount above the LSP's channel maximum is refused up front ("Too much for one move"),
  and the automatic channel open is capped at that maximum. Before, a large deposit (found live: 0.2985 XBT
  against a 500,000 sat maximum) was taken, then the open failed and was retried for ever.
- Timelock: lock part of an on-chain BTC or XBT wallet until a time you choose
  (hours or days, 1 hour to 10 years). The lock is a Bitcoin Script on the chain
  itself (`OP_CHECKLOCKTIMEVERIFY`), so until the time passes nobody can spend
  those coins, not you, not the app, not Fortis, and there is no early exit. New
  "Timelock" tab on a software on-chain wallet; when the chain's own clock
  reaches the time, "Unlock now" pays the coins back to the wallet. The time is
  accurate to about an hour. A wallet restored from its seed phrase finds its
  locks again from its history. A lock can be backed up as text and a descriptor
  that other Bitcoin software can read, and "Unlock automatically when ready"
  (on by default) opens it for you while the wallet is open.
- Your own change counts in your balance at once: change from a payment you sent
  shows in the balance while that payment waits for its first block. It is not
  spent until then: every transaction (Send, a lock, a swap, a move to Lightning)
  uses only coins that are in a block. Money other people sent you also waits for
  a block before it counts.
- Irish (Gaeilge) is now a language of the app, with every string translated, and the new Timelock and coin
  control texts are translated in German, Spanish, French, Portuguese and Chinese.
- Locks: the lock's funding pays the same service fee as a Send (shown when you review it), and opening a lock
  needs no fee. Your locks sit at the top of the Timelock tab; finished ones move to "Your lock history" at the
  bottom with their transactions. Errors show under the button that caused them, in plain words.
- The top-right "Lock" button now reads "Screen lock", so it can't be mistaken for a timelock.
- Coin control: tick "Choose coins" on Send, Move to Lightning, a lock or a swap (on-chain BTC and
  XBT) and a popup lists your coins that are in a block, each with a checkbox, a running total in the coin and in
  your currency, and Confirm or Cancel. The transaction spends only the coins you pick; the rest comes back as
  change.
- History: the line that read "Left this wallet" now reads "Total sent", and a
  lock reads "Locked", not "Sent".
- Lock backup window: a visible X beside the title, and Copy descriptor, Copy all
  and Share are proper buttons.
- Fixed: a lock still waiting for its first block was shown as already opened.
- Lightning History no longer reports a missing satoshi when amounts are fractions
  of a satoshi, rounded for display.

## 0.7.16 (42) — 2026-11-29

- Swap reference price now comes from xbt.live instead of the Neoxa exchange
  (which reported a breach and closed deposits). It is only a guide next to the
  price you set; it is shown as "not reliable" when xbt.live's data is over two
  minutes old. Swaps still trade at your own price.

## 0.7.15 (41) — 2026-11-28

- Add wallet now has two Lightning buttons of their own, "⚡ Create XBT Lightning
  wallet" and "⚡ Create BTC Lightning wallet", each opening the create screen on
  that chain. A button goes away once you have that wallet.
- Lightning Send: "Paste from clipboard" fills the To field from a copied
  invoice, offer, LNURL or Lightning address, or from a copied picture of its QR
  code. "Read QR from an image" does the same from a picture you choose (a
  screenshot, a file in Downloads). Nothing is paid by pasting: the usual checks
  and the review step still come first.
- Send all is now a tick box above the amount instead of a button. Ticked, the
  amount follows what one payment can carry; typing an amount unticks it.

## 0.7.14 (40) — 2026-11-26

- Lightning addresses: claim a short address like `name@fortis.cash` and anyone
  can pay it from any Lightning wallet. Claim it on the Receive tab (or in
  Settings): the card shows its QR, with Copy and Share. Each Lightning wallet
  (BTC and XBT) has its own address, and a name is unique across both. Release
  it in Settings and anyone can take the name.
- Smaller routing fees to reserve: a payment may now cost at most 1% in routing
  fees, at least 1 sat (it was 1% plus 50 sat). Small balances can be spent: 2
  sats can pay 1 sat. The confirm screen says "up to" because it is a ceiling,
  not the price. What the route does not use stays in your balance.
- Send all: on the Send tab, a button fills in the most one payment can carry
  (your balance less the routing-fee ceiling) for an address, LNURL or an
  invoice without an amount.
- History: a move to the Fortis balance that ends with nothing paid now has its
  own row, so both sides of it add up.
- Settings no longer says "Lightning (beta)".
- Fixed a red "rememberCoroutineScope left the composition" message that could
  appear after leaving the app open and coming back to the lock screen.
- Fortis server (not in the app): Lightning addresses on fortis.cash, and the
  server holds back and enforces the same 1% (at least 1 sat) routing-fee limit
  for payments from your Fortis balance.

## 0.7.12 (39) — 2026-11-18

- Fixed the "Lightning error (already_running)" that kept coming back after you
  left the app and returned: a Lightning node left running by the screen that
  was closed kept the wallet claimed, so the new start was refused until the app
  was force-stopped. The app now stops that node when the screen is closed, and a
  new start stops any node left behind, then carries on by itself.
- The message for an offer that was not paid now says your sats are back in
  your balance.
- Fortis server (not in the app): a balance that has just been credited is no
  longer moved back to your channel for 30 seconds, so an offer payment from the
  channel could not be paid when the move back came first.

## 0.7.11 (38) — 2026-11-18

- A BOLT12 offer whose recipient never answers is given up after about 45
  seconds (the Fortis server's Tor connection to a recipient gives up after 30),
  instead of waiting about two and a half minutes. Your money is released at
  once.
- While an offer is being paid, the screen says what is being waited for.
- The failure messages for offers no longer say that Fortis does not support
  Tor: the Fortis server does try Tor recipients; it is this phone that cannot.

## 0.7.10 (37) — 2026-11-18

- An offer paid from the Lightning balance (through the Fortis balance) is now
  ONE record in the History: the payment, with what moving the money to the
  Fortis balance cost added to its fee. The move is no longer shown as separate
  "sent" and "received" rows.
- No "received" message appears for the move to the Fortis balance that an
  offer payment needs. Real receipts from anyone else are still announced, also
  while you are sending.
- If the Fortis server cannot take the move (for example when its balance
  limit is full), an offer is paid over your channel as before.

## 0.7.9 (36) — 2026-11-18

- A BOLT12 offer paid from the Lightning (channel) balance now goes through the
  Fortis balance: the amount plus a routing-fee reserve moves there first, then
  the Fortis server asks the recipient for the invoice and pays it. This reaches
  recipients the phone cannot (for example Tor-only nodes). The confirmation
  screen says so; what the payment does not use stays in the Fortis balance.
- The Fortis server can reach Tor-only nodes (server side, no update needed).

## 0.7.8 (35) — 2026-11-18

- A BOLT12 offer is now paid from the Fortis balance when it covers the amount:
  the Fortis server asks the recipient for the invoice and pays it, which works
  for recipients your phone cannot reach by itself (for example a node that is
  connected to the Fortis server but not routable from the phone). New server
  operations `pay_offer` and `pay_status` (BTC and XBT).
- Paying a BOLT12 offer whose recipient can only be reached over Tor (which
  Fortis cannot use yet) is refused at once with a clear message and nothing is
  sent, instead of waiting two minutes for an answer that cannot come.
- A BOLT12 offer payment is now waited for about two and a half minutes, so the
  real result is shown instead of "still waiting" just before it arrives.

## 0.7.7 (34) — 2026-11-17

- When the website behind a Lightning address cannot be reached (the domain does
  not exist, is down, or refuses the connection), Send now says so by name
  ("Could not reach example.com, so nothing was sent") instead of a cut-off
  technical string and "try again shortly", and it offers the report link again.
  Messages about what you typed still have no report link.

## 0.7.6 (33) — 2026-11-17

- Fees: moving funds into Lightning from an on-chain wallet costs 0.5% (at least
  1,000 sat, or the network fee if higher), was 1%. The Fortis LSP charges 0.5%
  (at least 1,000 sat) to move a Fortis balance into your channel, was 1%, and
  XBT channel opening is 0.5%, was 1%.
- Withdrawing a Fortis balance on-chain costs the network fee plus 0.5% (at least
  150 sat), the same as moving out of a channel, was 1% (at least 1,000 sat).

## 0.7.5 (32) — 2026-11-17

- Move to on-chain has two buttons: "Move" for an amount you choose (the rest
  stays in the channel) and "Move everything and close channel". Both ask
  "Are you sure?" first, with a ledger of where your sats are, what happens to
  them, the fees and what arrives. The close fee estimate uses the node's own
  close feerate, so it is close to what is really paid.
- Moving out costs the network fee plus a small Fortis share (0.5%, at least 150
  sat), not a fixed 1,000 sat. If the channel cannot pay the share it is
  waived, and History says so.
- After a close, the change from opening the channel and the close output are
  sent on-chain together in one transaction, so the network fee is paid once.
- History shows every value on its own row, in both the Lightning and the
  on-chain wallet: what was sent, the network or routing fee by name, what left
  the wallet, the balance after, the time and the transaction. On-chain sends
  show the total that left, fee included. A move out shows what left, each fee
  and what arrives, and the sweep of leftover coins has its own entry.
- The line shown while a channel closes says what will arrive, not the amount
  before fees.
- Messages about what you typed ("too small", "more than your balance", a wrong
  address or network) no longer offer to send a report to support.
- Paying a BOLT12 offer waits long enough for the recipient to answer (up to
  two minutes). When a payment's result comes after the app stopped waiting, a
  note under Send says how it ended. A failed offer payment says that nothing
  was sent and why that can happen (the recipient is offline, or only reachable
  over Tor, which Fortis does not support yet).
- A Lightning address whose service returns an invoice that does not match its
  own details is refused with a clear message that nothing was sent.

## 0.7.4 (31) — 2026-11-16

- Lightning starts faster: the node's saved state is fetched from the backup
  in one parallel batch instead of one item at a time (about 9 s down to about
  3.5 s on a phone in testing), and larger backup items are compressed before
  they are encrypted. Backups made by earlier versions are read as before. A
  compressed item cannot be read by 0.7.3 or older, so do not go back to an
  older version on a wallet that has been backed up by this one.
- Send: "Amount (up to X sat)" in the unit of the amount field, and the limit
  is rounded down so the largest amount offered can actually be sent. When a
  payment is more than can be sent, the screen says what it is for and shows
  the sum from the balance: the channel's reserve and fee buffer held back, the
  change from opening the channel (not spendable over Lightning), and what can
  be sent now. It no longer says "not enough funds" while the node is still
  starting, and it updates when the channel becomes usable.
- Send: pasting an invoice puts the keyboard away.
- Receive: Create invoice can be tapped while the node starts; the invoice is
  made as soon as it is ready. The balance shows "Last known balance" in place
  of "Updating…" while it connects.

## 0.7.3 (30) — 2026-11-16

- A payment no longer fails with "Lightning backup unavailable" because of one
  failed round trip to the backup store (for example just after the app
  restarted or the network changed): the check is tried up to three times
  before it refuses. A payment is still refused when the backup really cannot
  be reached, and nothing is sent in that case.
- Wallets are named "BTC Lightning" and "XBT Lightning" throughout.
- Send: the "unrecognized" message waits until you stop typing instead of
  appearing at every keystroke.
- Send: a long payment description is shown under its "Description" label
  instead of squeezing the label into a narrow column.

## 0.7.2 (29) — 2026-11-16

- Add wallet offers Lightning (XBT) when you already have a BTC Lightning
  wallet. Before, the Lightning option disappeared as soon as the BTC one was
  made, so XBT Lightning could not be added. You can have one of each.

## 0.7.1 (28) — 2026-11-16

- Removed the "Backup not verified" message from the wallet tiles on Home.
  0.7.0 showed it on every wallet that had not been through the backup check,
  which meant every existing wallet after the update. The recovery phrase screen
  and its "Check your backup" step are still in Settings, and the warnings that
  removing the phone's screen lock permanently locks the app stay.

## 0.7.0 (27) — 2026-11-16

- **Lightning (XBT).** XBT now has a Lightning wallet beside the BTC one: add it
  from Add wallet, move XBT from an on-chain wallet into it and back, send and
  receive over Lightning, and keep small receives held by Fortis until they
  are worth a channel. It has its own key and backup, separate from BTC
  Lightning. Opening a channel takes a few block confirmations, which on XBT
  can be an hour or more; the wallet says what it is waiting for ("Channel
  opening: waiting for confirmation 2 of 6").
- Moving your whole on-chain balance to Lightning no longer fails with
  "insufficient funds" when the wallet holds several coins.
- A channel whose opening transaction never reaches the network is noticed
  within 20 seconds, cancelled, and its funds are returned to your on-chain
  wallet. The wallet no longer shows such a channel as a second balance.
- The Lightning wallet no longer counts a channel's funds twice while it opens.
  A bare "Moving…" is gone: every state says what is happening and what it
  waits for, or says nothing.
- History: a channel's funding transaction is listed (tap it to open it in the
  explorer), with "Channel opening" / "Channel opened", closes and moves out say
  "waiting for confirmation" until they confirm, and the move's fee is settled
  so the entries add up.
- Settings → Connection: Refresh and Reconnect show what they are doing and the
  result. For a Lightning wallet the card shows the node's status instead of a
  chain height. "LSP connected" now reads "Lightning node running", because it
  never proved a connection.
- Add wallet and Restore ask clearly whether the wallet is BTC or XBT, on-chain
  or Lightning.
- Unlock errors after a screen-lock change are reported for diagnosis (issue #2).

## 0.6.3 (26) — 2026-11-05

- After a move to on-chain, the Move tab confirms it: how much left
  Lightning, which wallet it goes to, what arrives once the transaction
  confirms, and the fees. Moving everything says the channel is closing.
  Before, it showed only "Nothing to move yet", which looked like an error.
- "Nothing to move yet" on an empty Lightning wallet is shown as a note, not a
  warning.

## 0.6.2 (25) — 2026-11-05

- Receive on a Lightning wallet with no channel says how much opens one
  (currently 11,000 sat; the provider sets it) and that smaller payments are
  held by Fortis. When the amount you enter will be held by Fortis, the
  screen says so under the invoice.
- The Fortis balance explanation is corrected: it moves into a channel of your
  own once it adds up to more than 50,000 sat (for a fee of 1%, at least
  1,000 sat). The 0.6.0 notes said it moved as soon as you had a channel;
  that was wrong.
- Minimum amounts show in sat ("11,000 sat") instead of as BTC.
- The hint under a QR code says "tap", now that a tap copies it.
- The Lightning provider no longer tries to reconnect to phones every second
  (no update needed).

## 0.6.1 (24) — 2026-11-05

- Every QR code copies its image when you tap it, including the reusable
  Lightning address (BOLT12).
- The app no longer contacts Google's Firebase at start-up. A push token is
  only fetched when you have a Lightning wallet, for payment notifications.
- Lower Lightning limits (set by the fortis Lightning provider, no update
  needed): a payment from 11,000 sat can open your channel (was 51,000),
  the opening fee is 0.5% (minimum 1,000 sat), and channels you fund yourself
  can be up to 1,000,000 sat.

## 0.6.0 (23) — 2026-11-05

- Lightning is its own wallet: Add wallet → Lightning. It has its own recovery
  phrase, separate from your BTC wallets, and BTC wallets show no Lightning.
  Only one device can run a Lightning wallet at a time; another device can take
  over from the wallet's settings.
- Your Lightning keys stay on your phone, derived from the wallet's phrase, and
  the wallet is backed up so it can be restored from that phrase alone.
- Receive: show a Lightning invoice. The first one opens a channel with the
  fortis Lightning provider and takes a fee, shown before you share it; later
  ones inside the channel's capacity are free.
- Send: pay Lightning invoices, offers, Lightning addresses and LNURL, or a
  `bitcoin:` link that carries an invoice. You see the fee cap before you
  confirm, and a payment is never sent twice. Amounts are checked against what
  the channel can actually send now, which is a little less than its balance.
  Scanning a Lightning invoice in a BTC wallet offers Pay with your Lightning
  wallet.
- Move between on-chain and Lightning: a BTC wallet's Move tab puts funds into
  your Lightning wallet (opening its channel, or adding to it), and the
  Lightning wallet's Move tab sends funds back to an on-chain wallet. Amounts
  can be typed in sat or BTC.
- Receive any amount into an existing channel; only a payment that needs a new
  channel has a minimum. Enter the amount and tap Create invoice.
- You don't need Fortis open to be paid: the fortis Lightning provider holds an
  incoming payment for you and sends a notification ("Incoming Lightning
  payment"); open Fortis and it arrives. If Fortis isn't opened within a few
  hours, the payment is kept on your Fortis balance (up to a limit) and moved
  into your channel the next time you open it. Allow notifications when asked.
- A reusable Lightning address (BOLT12) you can share and be paid to again and
  again, even while your phone is off; payments to it reach your channel when
  you next open Fortis. Paying it needs a wallet that supports BOLT12.
- Small payments before you have a channel are kept on your Fortis balance,
  shown separately in the Lightning wallet, and moved into your channel once
  you have one.
- A lightning bolt marks the Lightning wallet on Home and plays when a
  Lightning payment arrives or leaves.
- The Lightning wallet opens faster and shows its last balance straight away
  while it reconnects, and retries by itself if it can't start.
- Scanning a QR code opens a small portrait window instead of a full-screen
  camera.
- Move to on-chain lets you choose which BTC wallet receives the funds. Moving
  all (or leaving only a few thousand sat) closes the channel and sends
  everything on-chain.
- The Lightning wallet's history is a ledger: every payment, every move in or
  out and every fee, in time order, with the balance after each entry. Fees
  are itemised — network fee (to miners), transfer fee, routing fee — and a
  move shows what left Lightning and what arrived on-chain. Incoming
  transfers in a BTC wallet are marked as coming from your Lightning wallet.
  If the entries ever don't add up to the balance, the history says so.
- History rows show the date and time, in your phone's time zone.
- Money on its way out of Lightning (a channel closing) is shown separately
  ("on its way to …") instead of in the balance.
- Help & support in Settings: send us a message, with the app's logs if you
  allow it, and get a ticket number. Every error message has a "Send to
  support" button, and errors are reported to us so we can fix them.
- Clearer error messages (for example "Couldn't reach the blockchain server")
  instead of a general Lightning error.
- Lightning reconnects to the provider within a second after the network
  drops, so payments don't wait.
- Close channel and move to on-chain, from the Lightning wallet. It asks the
  provider to close cooperatively. If the provider can't be reached you are
  offered a force close, which works without it but locks your funds for a
  while and costs a higher network fee; it is never done for you. The funds go
  to your first software mainnet BTC wallet.
- `lightning:` and `bitcoin:` links open the wallet's Send screen, and no longer
  start a second copy of the app.
- Payment history shows a Lightning wallet's payments in that wallet.

## 0.5.4 (22) — 2026-10-22

- Use your own server: Settings → Your server. BTC and XBT can each read the
  chain from your own Esplora / mempool server instead of fortis servers, so
  your addresses, balances and history don't reach us. Type its address
  (`node.example/api` is enough; HTTPS is required) and tap Test & save: it's
  checked first, and refused if it's on the other chain or not synced. You can
  switch back to fortis servers at any time and the address is kept. While
  your server is on, the wallet never falls back to anyone else's, and sends
  through it pay no service fee. Swaps still go through fortis.
- If fortis servers can't be reached, BTC wallets now fall back to
  mempool.space (mempool.emzy.de stopped accepting IPv4 connections), and
  "View" opens BTC transactions there too.

## 0.5.3 (21) — 2026-10-16

- Settings → Currency: each currency now shows its symbol (€, $, £, kr, ¥…)
  next to its code and name, and the rows are taller, so they're easier to tap.
- A currency shown by its code is spaced from the number ("SEK 12.50", not
  "SEK12.50").

## 0.5.2 (20) — 2026-10-16

- Balances can be shown in your own currency: Settings → Currency. Choose from
  30 (USD, EUR, GBP, CHF, JPY, CAD, AUD and more); by default it's your phone
  region's, or USD if that one isn't offered. Values are approximate: the coin
  prices are in US dollars and the other currencies use the European Central
  Bank's daily reference rates. If a rate isn't available, the value is left
  out rather than shown in another currency.

## 0.5.1 (19) — 2026-10-15

- Send: after you tap Review, and again after Sign & send, the button is
  disabled and reads "Working..." with animated dots until it's done, so you can
  see it's busy (and can't tap it twice).
- Send: a payment shows at once — in your balance and as a pending line in
  history — instead of only once the server catches up. Until it does, the next
  payment won't try to spend the same coins again.
- Send: after a payment, the form clears (so Review can't resend it) and a
  "Payment sent" message stays up until you tap OK, with View to open it in the
  explorer.
- Send: the payment review opens full height, with the address shown in full,
  and the address field no longer keeps the keyboard up after Review.
- Back (the button or a swipe from the edge) now goes back to the screen you
  were on, instead of closing the app. On Home, with nowhere left to go back
  to, it asks "Exit fortis?" first.
- The Swaps tab now shows even when every wallet on the phone is watch-only or
  hardware. It explains that a swap needs a wallet from your recovery phrase,
  with a button to add one (it used to be hidden, so you couldn't tell swaps
  existed).
- History: a long dollar value no longer runs into "confirmed" — there's always
  a gap, and the dollar value moves to its own line when it doesn't fit.

## 0.5.0 (18) — 2026-10-13

- A swap the other side never locks its coins into no longer ties yours up for
  two days: once the match is cancelled, their app signs your coins straight
  back and they return within minutes — automatically, on both sides. (New
  swaps only. If their phone is gone for good, the refund at the 48-hour mark
  still happens on its own.)
- Clearer cancelled swaps: you see when your coins come back, or that nothing
  left your wallet; a running swap's status pulses green.
- Swaps survive losing the phone: restore your recovery phrase (with both its
  XBT and BTC wallets) and the app finds the swaps that still have your coins
  locked, then refunds or completes them — also from Settings → Find my swaps.
- Swap BTC ⇄ XBT with other fortis users — atomic, non-custodial, 0.5% per side.
  Post an offer or take a private one by
  code; each side funds its own escrow and either side can always get its coins
  back after the timelock. Swaps keep going in the background (and after a
  reboot), with notifications as they progress. Offers carry your own limit
  price; NeoxEX is shown as a reference. Commission is 0.5% per side with a
  400 sat minimum; swaps start at 2 000 sat.
- Pick a swap from the list: the Swaps page shows the offers waiting for a
  match, says for each whether you have enough to take it (all of it, or up to
  how much), and lets you take all or part of one at its price.
- Safer when you put the phone down: the app locks itself after a minute in
  the background, asks for your fingerprint or password again before showing a
  recovery phrase or sending, and keeps every screen out of screenshots and the
  recent-apps preview. Swaps carry on while it's locked.
- Swaps are tougher: a swap whose coins were locked in time is no longer lost
  because the server didn't hear about it in time (it carries on, and nobody is
  penalised); a stuck step is abandoned and retried instead of blocking the
  swap; a cancelled match explains itself on screen; and the swap screen tells
  you to keep your phone on and connected until it's done.
- Every swap transaction is replay-protected: BTC fundings, claims and refunds
  carry an OP_RETURN the XBT chain can't accept, and XBT ones are signed with
  `SIGHASH_UNIFIED`, which Bitcoin rejects.
- Swaps no longer rely on the fortis server alone for what is on chain: before
  you fund or reveal the swap secret, the app checks the other side's coins with
  an independent block explorer, and sends its claim through one as well.
- The app and the web wallet are now fully translated into German, French,
  Spanish, Portuguese (Brazil and Portugal) and Chinese (Simplified and
  Traditional), swaps included.
- A wallet someone floods with tiny "dust" payments still shows its whole
  balance (it used to fail to load).
- Swaps lock XBT for at most 2 days, not 6: if the other side never funds,
  your XBT comes back after 48 hours.
- Safer swaps and sends:
  - a swap only counts as refunded or finished once an independent explorer
    confirms it;
  - a refund waiting to confirm follows the live network fee;
  - the app refuses a service fee above 1% (or a minimum above 2,000 sat), and
    swap terms for any network other than Bitcoin mainnet.
- Your data stays on your phone: Android's device-to-device transfer no longer
  copies it, copied addresses and keys are marked sensitive, and release builds
  write nothing about your swaps to the system log.
- Backend hardening: the swap server checks on chain that a side's escrow
  really holds the agreed coins before it moves a swap on, relays each message
  once and only in its checked form, limits each install to 10 open offers,
  and keeps its crash log and caches to a fixed size on disk.
- New look: a darker graphite design with much higher-contrast text, a
  terminal-style typeface throughout, Matrix-green highlights, real tabs, and
  buttons — including each wallet on the home screen — that look pressable and
  press down when tapped. Larger amounts and dollar values, and a new app icon.
- Connect a hardware wallet: scan the device's Bitcoin account key as a QR code
  (plain or animated — Keystone, Passport, SeedSigner, Jade and others) or
  paste it, and the app adds it as a view-only BTC wallet. It then offers to
  open the same addresses on XBT. Only Native SegWit (BIP-84) accounts are
  accepted. Your device can't sign XBT transactions, so the XBT wallet is
  labelled view-only.
- Backend build: minimum supported Rust version raised from 1.82 to 1.88
  (required by rocksdb 0.25).
- Backend: the address index (`fortis-index`) is rewritten. A full sync from
  SegWit activation now takes hours instead of ~11 days, the API serves many
  wallets at once, and the index survives crashes, reorgs and node restarts
  without manual repair. It also serves BTC over a local Bitcoin Core node.
  Existing indexes must be rebuilt into a new directory (the old format is
  refused).
- Backend: pending transactions now report their fee when every input is a
  known P2WPKH output (previously 0 until confirmed).

## 0.4.3 (17) — 2026-09-28

- Fixed a BTC watch-only wallet briefly showing 0 BTC before showing its
  real balance, whenever the backend's batch data source had a momentary
  hiccup. It now keeps showing the last known balance through a hiccup like
  that instead of flashing to zero.
- Fixed the "view on block explorer" link for BTC transactions, which had
  stopped working (the explorer it pointed at became unreachable from some
  networks).

## 0.4.2 (16) — 2026-09-28

- Fixed a case where a BTC wallet could get stuck showing "Connecting…"
  indefinitely, or briefly show an incorrect balance, when the backend's
  batch data source was temporarily unavailable. It now shows a safe,
  clearly-labeled balance in that situation instead of a wrong or stuck one.
- Reopening a wallet now shows its last-known balance immediately instead of
  a blank screen while it checks for updates.
- Tapping "Reconnect" (Settings) now visibly does something — it shows
  "Refreshing…" and either updates or reports that it couldn't, instead of
  appearing to do nothing.

## 0.4.1 (15) — 2026-09-28

- A Bitcoin (BTC) wallet with a lot of history could still take several
  requests to fully load, even after 0.4.0's single-request scan: the app
  would send a small guess first and grow it in several follow-up round
  trips whenever a wallet's real usage went deeper than the guess. It now
  sends one properly-sized request every time, so opening or refreshing a
  BTC wallet is a single round trip regardless of how much history it has.
- The backend no longer re-fetches an address's full transaction history on
  every single refresh — it now remembers what it already knows and only
  asks upstream about addresses that could actually have something new,
  which is most of why repeat loads of the same wallet are now fast.
- Fixed a bug where a BTC wallet could show a "pending" transaction that
  wasn't real — a stale entry from an upstream data source that had never
  actually reached the Bitcoin network. Pending transactions are now
  double-checked against the real network before being shown.

## 0.4.0 (14) — 2026-09-19

- Wallets with a lot of history now load in about a second instead of tens of
  seconds. The app used to ask the backend about each address one at a time
  (hundreds of requests per refresh, which the backend then rate-limited); it
  now sends the wallet's addresses in a single request and gets the balance,
  coins and recent history back together. Older backends and public explorers
  still work — the app falls back to the old address-by-address scan.
- A scan that couldn't check every address now reports an error instead of
  quietly showing a smaller balance. Previously an address the backend rate-
  limited mid-scan was skipped without any sign, which could understate a
  wallet's balance.

## 0.3.8 (13) — 2026-09-18

- A deep watch-only wallet (100+ used addresses) could feel slow to open,
  even after the balance had already loaded once. History now shows as
  soon as it's ready instead of waiting on the balance check that follows
  it, and network requests during a scan now actually run at the
  concurrency the app intends instead of being silently throttled.

## 0.3.7 (12) — 2026-09-18

- Fixed a watch-only wallet (BTC and XBT) undercounting its balance and
  missing transactions: a backend caching bug could remember an address as
  having no history when it actually did, and the on-device cache had no
  way to know that answer was wrong. The backend bug is already fixed;
  this release also clears any previously-cached incorrect data on-device
  so it can't keep showing stale results after updating.

## 0.3.6 (11) — 2026-09-16

- Fixed a bug where switching wallets while a slow scan was still finishing
  could briefly show the *previous* wallet's balance and history under the
  new one, before correcting itself a few seconds later. Switching wallets
  now always shows the new wallet's own state.

## 0.3.5 (10) — 2026-09-15

- Reopening a wallet (or switching between them) now shows your last-known
  balance and history immediately instead of waiting on a fresh scan every
  time — confirmed transactions are remembered on-device, since they never
  change. The app still quietly checks for anything new right after.

## 0.3.4 (9) — 2026-09-15

- Fixed a watch-only wallet showing as fully connected (green dot, current
  block height) while its balance and history were still loading in the
  background — most noticeable on a deep BTC wallet, which can take a while
  to scan. Now stays on "connecting…" until the balance actually arrives.

## 0.3.3 (8) — 2026-09-15

- Fixed a crash: a watch-only wallet with hundreds of used addresses could
  run out of memory partway through scanning and close the app.
- Fixed a bug where a wallet with a lot of history could get stuck showing
  "connecting…" indefinitely, or show a wrong (too low) balance, especially
  after leaving the wallet screen open for a while. Refreshing no longer
  piles up overlapping scans on top of each other, and a single address
  that's slow to answer no longer cuts the rest of the scan short.
- Address scans are noticeably faster: requests within a scan now go out
  several at a time instead of strictly one after another.
- Backend reliability: the hosted service now tries more than one data
  provider and keeps the useful parts of its cache across restarts, so a
  hiccup with one provider is less likely to be visible in the app.

## 0.3.2 (7) — 2026-09-15

- Fixed a bug where a watch-only wallet with a lot of history could show
  **no** balance or history at all, instead of just an incomplete one. The
  deeper address scan added in 0.3.1 sends a lot more requests to check a
  wallet's history, and a single rate-limited or slow reply partway through
  used to abort the whole scan and leave the screen blank. It now keeps
  whatever it already found and retries a couple of times before giving up
  on any one address, so a transient hiccup no longer wipes out an
  otherwise-good result.

## 0.3.1 (6) — 2026-09-15

- Fixed a watch-only wallet bug: importing an xpub with a lot of prior history
  could show the wrong balance and be missing transactions. The address scan
  now keeps looking as far as real activity goes, instead of stopping after a
  fixed 20 addresses per branch. If you imported a watch-only wallet before
  this update, reopen it (or pull to refresh) to pick up anything that was
  missed.
- Accepts `zpub`/`ypub` (and testnet `vpub`/`upub`) when importing a watch-only
  xpub, not just the plain `xpub` form — what most wallets and hardware
  devices actually show for a native SegWit account.

## 0.3.0 (5) — 2026-09-14

- Watch-only wallets: import an account-level extended public key (xpub) to
  watch a wallet's addresses, balance, and history — with no seed and no
  ability to ever spend from it. Useful for watching a hardware wallet or
  another device's wallet from your phone.

## 0.2.0 (4) — 2026-09-10

- Changes for fortistechlabs.com domain. Android treats this as a new app: it
  installs alongside the old one and does **not** carry your wallets over.
  **Install 0.2.0, restore each wallet from its recovery phrase, then uninstall
  the old app.** Same signing key as before, so the certificate fingerprint is
  unchanged.
- No feature changes.

## Backend — 2026-09-10

- Payments through the hosted backend carry a 1% service fee (minimum 400 sat)
  that funds it. The app adds it as a transaction output and shows the exact
  amount on the confirmation screen before you sign. No app update needed — the
  app reads this from the backend.

## 0.1.2 (3) — 2026-09-09

- Backend moved to `api.fortistechlabs.com` (was `api.fortis.rest`). The old
  host keeps working through the transition. If your device can't reach the
  backend it still falls back to public block explorers.
- Website is now [fortistechlabs.com](https://fortistechlabs.com/).

## 0.1.1 (2) — 2026-09-09

First public release. Direct download + [Obtainium](https://obtainium.imranr.dev/).

- Non-custodial wallet for Bitcoin XBT and Bitcoin BTC. Keys and the recovery
  phrase are generated on-device and never leave it.
- Create or restore a wallet (12/24 words + optional BIP-39 passphrase).
- Up to 10 named wallets on either chain.
- One app lock — fingerprint / face / device PIN — opens every wallet. Key held
  in the device's secure hardware (StrongBox where available); Settings warns if
  only software-backed.
- Receive (QR + share), Send (QR scan or paste, fee tiers or custom sat/vB,
  "take the fee from the amount"), History, approximate USD value.
- Opt-in XBT replay protection on BTC sends.
- "Receive" auto-advances past addresses already used.
- Balance count-up animation.
- 75 languages.
- Recovery-phrase and password screens blocked from screenshots / screen
  recording / the app switcher.
- No analytics, no ads, no third-party trackers. The backend only ever sees
  public addresses and finished signed transactions — no account, no sign-up.
- You set the Bitcoin network fee (fast / normal / slow, or a custom sat/vB rate).
