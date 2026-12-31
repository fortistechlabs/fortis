package com.fortis.wallet.data

import com.fortis.wallet.ui.screens.HistoryRow
import kotlinx.coroutines.CancellationException
import uniffi.wallet_ffi.TxPays
import uniffi.wallet_ffi.TxSpends

/** Whether a received payment's transaction can be broadcast on the other chain. */
sealed interface Claim {
    /** It can: [rawHex] is what to broadcast, [outputs] what it pays and [spentScripts] the scripts
     *  (hex) of the coins it spends. */
    data class Ready(val rawHex: String, val outputs: List<TxPays>, val spentScripts: List<String>) : Claim {
        /** Whether it spends a coin of the wallet whose scripts (lower-case hex) are [own]: sending it on
         *  the other chain would spend that wallet's coins there too, so it is not a plain receipt. */
        fun spendsFrom(own: Set<String>): Boolean = spentScripts.any { it.lowercase() in own }
    }

    /** The other chain already has it. */
    object AlreadyThere : Claim

    object Impossible : Claim
}

/**
 * Check `txid`, confirmed on `from` ("btc" or "xbt"), against the other chain. Throws when a lookup
 * fails: that says nothing about the coins, so it must not be read as either answer.
 */
suspend fun checkClaim(from: String, txid: String, watch: ChainWatch, spends: (String) -> TxSpends): Claim {
    val to = when (from) {
        "btc" -> "xbt"
        "xbt" -> "btc"
        else -> error("unknown chain $from")
    }
    if (watch.txHex(to, txid) != null) return Claim.AlreadyThere
    val hex = watch.txHex(from, txid) ?: return Claim.Impossible
    val tx = spends(hex)
    // BTC can't verify a unified signature; XBT refuses a long OP_RETURN.
    if (if (to == "btc") tx.unified else tx.oversizeOpReturn) return Claim.Impossible
    val spent = tx.inputs.map { watch.txout(to, it.txid, it.vout.toInt()) ?: return Claim.Impossible }
    return Claim.Ready(hex, tx.outputs, spent.map { it.scriptPubkeyHex })
}

/** Whether [row], in a wallet on [chain], is a payment worth checking: received on-chain and confirmed. */
fun claimOffered(row: HistoryRow, chain: String, network: String): Boolean =
    (chain == "btc" || chain == "xbt") && network == "mainnet" &&
        !row.lightning && !row.send && !row.internal && row.amountSat > 0 &&
        !row.pending && !row.failed && row.confirmations >= 1

/** The addresses of a branch to look for the wallet's own coins on, given its counter [next]: at least
 *  as many as a scan covers. The counter alone falls short: the change one only moves with sends made
 *  in this app, so a restored or hardware wallet's can be 0 with coins far past it. */
fun ownIndices(next: Int): IntRange = 0..maxOf(next + 20, PREWARM_DEPTH - 1)

/** What a claim pays this wallet, and to which of its addresses. */
data class ClaimPays(val amountSat: Long, val addresses: List<String>)

/** The part of [outputs] paying the wallet whose script and address at each of [indices] is [at];
 *  null when none does. */
fun claimPays(outputs: List<TxPays>, indices: IntRange, at: (Int) -> Pair<String, String>): ClaimPays? {
    val own = indices.associate(at)
    val mine = outputs.filter { it.scriptPubkeyHex in own }
    if (mine.isEmpty()) return null
    return ClaimPays(mine.sumOf { it.valueSat.toLong() }, mine.map { own.getValue(it.scriptPubkeyHex) }.distinct())
}

/**
 * Check `txid` again and, only if it is still [Claim.Ready] and spends none of the claiming wallet's
 * coins ([own], see [Claim.Ready.spendsFrom]), broadcast it on the other chain.
 * [Claim.Ready] means it was sent, [Claim.AlreadyThere] that the other chain has it anyway, and
 * [Claim.Impossible] that nothing was sent. Throws [BroadcastRefused] when the node turns it down,
 * and anything else when a lookup failed or no answer came back.
 */
suspend fun broadcastClaim(
    from: String, txid: String, watch: ChainWatch, own: Set<String>, spends: (String) -> TxSpends,
): Claim {
    val claim = checkClaim(from, txid, watch, spends)
    if (claim !is Claim.Ready) return claim
    if (claim.spendsFrom(own)) return Claim.Impossible
    val to = if (from == "btc") "xbt" else "btc"
    try {
        watch.broadcast(to, claim.rawHex)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // Someone else may have sent it a moment ago, or our own arrived and only the answer was lost.
        val there = try {
            watch.txHex(to, txid) != null
        } catch (c: CancellationException) {
            throw c
        } catch (_: Exception) {
            false
        }
        if (there) return Claim.AlreadyThere
        throw e
    }
    return claim
}
