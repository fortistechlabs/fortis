package com.fortis.wallet.hw

import org.json.JSONObject
import uniffi.wallet_ffi.SpentCoin
import uniffi.wallet_ffi.TxSpends

/** How far back a coin's history is followed, and how many BTC lookups one send may take. */
private const val MAX_DEPTH = 25
private const val MAX_LOOKUPS = 200

/**
 * Whether an XBT send of [coins] can never be copied to BTC, where an ordinary signature (all a
 * BitBox makes) would be just as valid. One coin that can never exist there is enough: the signed
 * transaction needs all of them.
 *
 * Only positive proof counts, so a server that knows nothing refuses the send: the coin is spent on
 * BTC already, or the transaction that made it can never be there (it is signed `SIGHASH_UNIFIED`,
 * or BTC spent one of its inputs differently, or one of its inputs can never exist there).
 *
 * [btcSpender]: the confirmed BTC transaction spending a coin, null if there is none known.
 */
internal suspend fun cannotReachBtc(
    coins: List<SpentCoin>,
    btcSpender: suspend (SpentCoin) -> String?,
    xbtTx: suspend (txid: String) -> TxSpends,
): Boolean {
    var lookups = 0
    val known = HashMap<SpentCoin, String?>()
    suspend fun spender(c: SpentCoin): String? {
        if (c !in known) known[c] = if (++lookups > MAX_LOOKUPS) null else btcSpender(c)
        return known[c]
    }

    suspend fun dead(c: SpentCoin, depth: Int): Boolean {
        if (spender(c) != null) return true
        if (depth == 0 || lookups > MAX_LOOKUPS) return false
        val parent = xbtTx(c.txid)
        if (parent.unified) return true
        val spenders = parent.inputs.map { it to spender(it) }
        if (spenders.any { (_, by) -> by == c.txid }) return false // the parent is on BTC, the coin unspent
        return spenders.any { (input, by) -> by != null || dead(input, depth - 1) }
    }

    return coins.any { dead(it, MAX_DEPTH) }
}

/** A BitBox signs XBT as it signs BTC, so only XBT sends need the check. */
internal fun needsBtcCopyCheck(chain: String): Boolean = chain == "xbt"

/** The confirmed spender in an Esplora `outspend` answer. 404 and 422 (an output the server does not
 *  index) are no evidence; any other failure throws. */
internal fun parseBtcSpender(code: Int, body: String): String? {
    if (code == 404 || code == 422) return null
    check(code in 200..299) { "BTC lookup failed ($code)" }
    val o = JSONObject(body)
    val confirmed = o.getBoolean("spent") && o.optJSONObject("status")?.optBoolean("confirmed") == true
    return if (confirmed) o.getString("txid") else null
}
