# Claim a received payment on the other chain

Status: approved 2026-12-31.

## Why
When someone pays you on BTC (or XBT), the same signed transaction is sometimes valid on the
other chain. Broadcasting it there pays you the other coin too. It needs no signature and no key,
so it works for hardware and view-only wallets.

## Goals
- A **Claim on XBT** / **Claim on BTC** button in the details of a confirmed **received** transaction.
- Shown only after checking that the claim can work and has not already happened.
- A confirmation with the amount and the receiving address, then broadcast; the transaction shows
  as pending on the other chain.
- With no wallet for that chain, offer to add one (same keys, so the same address).
- Android first; the web wallet follows.

## Non-goals
- Replaying sends (it would pay the recipient again, from your balance, irreversibly).
- Making an unreplayable payment replayable, or replaying its parents to get there.
- Lightning wallets and Lightning history rows.

## Rules
The button shows only when all hold:
1. The row is a receive, confirmed on this chain.
2. The other chain does not already have this txid.
3. Every input exists and is unspent on the other chain.
4. The bytes are valid there: XBT to BTC, no input signed `SIGHASH_UNIFIED`; BTC to XBT, no
   OP_RETURN over the XBT limit.

A lookup that fails or is unanswered hides the button; it never counts as "unspent".
A checked receipt with no button says why in a short line (already on the other chain, the sender's coins
aren't available there, or the payment is only valid on this chain); a failed lookup, or a payment held
back only because it spends the user's own coins, shows no line.
The node has the last word: a refused broadcast is reported with its reason.

## Server
`fortis-edge` refuses a broadcast that does not pay the service fee. A signed transaction cannot
have a fee output added, so it needs one more exemption: a transaction the edge itself finds
**confirmed on the other chain** (looked up by the txid it computes from the posted bytes).
No client claim is trusted. A failed lookup means no exemption. Needs a redeploy before the app
can use it.

## Approaches
- **Edge exemption (chosen):** keeps broadcasts on Fortis's own server; needs a redeploy.
- **App posts to a public explorer instead:** no server change, but depends on a third party
  (for XBT especially) and shows it which payments are yours.
- **Require the fee:** impossible, the transaction is already signed.

## Left to the builder
Exact wording, where the eligibility check is cached, and whether it runs when the details
open or on refresh.
