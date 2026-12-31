package com.fortis.wallet.data

import com.fortis.wallet.ui.screens.HistoryRow
import kotlinx.coroutines.CancellationException
import uniffi.wallet_ffi.TxPays
import uniffi.wallet_ffi.TxSpends

/** Whether a received payment's transaction can be broadcast on the other chain. */
sealed interface Claim {
    /** It can: [rawHex] is what to broadcast and [outputs] what it pays. */
    data class Ready(val rawHex: String, val outputs: List<TxPays>) : Claim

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
    if (tx.inputs.any { watch.txout(to, it.txid, it.vout.toInt()) == null }) return Claim.Impossible
    return Claim.Ready(hex, tx.outputs)
}

/** Whether [row], in a wallet on [chain], is a payment worth checking: received on-chain and confirmed. */
fun claimOffered(row: HistoryRow, chain: String, network: String): Boolean =
    (chain == "btc" || chain == "xbt") && network == "mainnet" &&
        !row.lightning && !row.send && !row.internal && row.amountSat > 0 &&
        !row.pending && !row.failed && row.confirmations >= 1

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

/** The other chain's node refused a claim; [message] is its reason. */
class ClaimRefused(message: String) : Exception(message)

/**
 * Check `txid` again and, only if it is still [Claim.Ready], broadcast it on the other chain.
 * [Claim.Ready] means it was sent, [Claim.AlreadyThere] that the other chain has it anyway, and
 * [Claim.Impossible] that nothing was sent. Throws [ClaimRefused] when the
 * node turns it down, and as [checkClaim] does when a lookup fails.
 */
suspend fun broadcastClaim(from: String, txid: String, watch: ChainWatch, spends: (String) -> TxSpends): Claim {
    val claim = checkClaim(from, txid, watch, spends)
    if (claim !is Claim.Ready) return claim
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
        throw if (e is IllegalStateException) ClaimRefused(e.message.orEmpty()) else e
    }
    return claim
}
