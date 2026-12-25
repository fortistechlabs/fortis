// The rule for signing XBT on a BitBox, which signs it exactly as it signs BTC: the payment must
// never be valid on BTC too. Mirrors the Android app's hw/XbtReplayCheck.kt.

/** How far back a coin's history is followed, and how many BTC lookups one send may take. */
const MAX_DEPTH = 25;
const MAX_LOOKUPS = 200;

/**
 * Whether an XBT send of `coins` ({txid, vout}) can never be copied to BTC. One coin that can never
 * exist there is enough: the signed transaction needs all of them.
 *
 * Only positive proof counts, so a server that knows nothing refuses the send: the coin is spent on
 * BTC already, or the transaction that made it can never be there (it is signed `SIGHASH_UNIFIED`,
 * or BTC spent one of its inputs differently, or one of its inputs can never exist there).
 *
 * `btcSpender(coin)`: the confirmed BTC transaction spending it, null if none is known.
 * `xbtTx(txid)`: what that XBT transaction spends, {inputs, unified}.
 */
export async function cannotReachBtc(coins, { btcSpender, xbtTx }) {
  let lookups = 0;
  const spenders = new Map();
  const parents = new Map();
  const spender = async (c) => {
    const key = `${c.txid}:${c.vout}`;
    if (!spenders.has(key)) spenders.set(key, ++lookups > MAX_LOOKUPS ? null : await btcSpender(c));
    return spenders.get(key);
  };
  const dead = async (c, depth) => {
    if ((await spender(c)) != null) return true;
    if (depth === 0 || lookups > MAX_LOOKUPS) return false;
    if (!parents.has(c.txid)) parents.set(c.txid, await xbtTx(c.txid));
    const parent = parents.get(c.txid);
    if (parent.unified) return true;
    const by = [];
    for (const input of parent.inputs) by.push(await spender(input));
    if (by.includes(c.txid)) return false; // the parent is on BTC, the coin unspent
    if (by.some((s) => s != null)) return true;
    for (const input of parent.inputs) if (await dead(input, depth - 1)) return true;
    return false;
  };
  for (const c of coins) if (await dead(c, MAX_DEPTH)) return true;
  return false;
}

/** The confirmed spender in an Esplora `outspend` answer. 404 and 422 (an output the server does not
 *  index) are no evidence; any other failure throws. */
export function parseBtcSpender(status, body) {
  if (status === 404 || status === 422) return null;
  if (status < 200 || status > 299) throw new Error(`BTC lookup failed (${status})`);
  const o = JSON.parse(body);
  return o.spent === true && o.status?.confirmed === true ? o.txid : null;
}
