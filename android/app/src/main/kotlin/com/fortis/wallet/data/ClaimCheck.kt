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
        /** Whether it spends a coin of the user's wallets, whose scripts (lower-case hex) are [own]: sending
         *  it on the other chain would spend their coins there too, so it is not a plain receipt. */
        fun spendsFrom(own: Set<String>): Boolean = spentScripts.any { it.lowercase() in own }
    }

    /** The other chain already has it. */
    object AlreadyThere : Claim

    /** It can't: [reason] is why, or null when there is none to show (it spends the user's own coins, or
     *  its bytes were not found). */
    data class Impossible(val reason: Reason? = null) : Claim

    enum class Reason {
        /** A coin it spends is not on the other chain, or is spent there. */
        CoinsMissing,

        /** The other chain does not accept its signatures or its OP_RETURN. */
        InvalidThere,
    }
}

/** A claim can't be made right now, and nothing was sent: it may work later. */
class ClaimUnavailable(message: String) : IllegalStateException(message)

/** Whether payments may be checked and claimed at all. Both go through the hosted server and name the
 *  payment to it, so not when the user's own server is switched on for either chain. */
fun claimsAllowed(ownServers: Map<String, OwnServerPrefs>): Boolean = ownServers.values.none { it.on }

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
    val hex = watch.txHex(from, txid) ?: return Claim.Impossible()
    val tx = spends(hex)
    // BTC can't verify a unified signature; XBT refuses a long OP_RETURN.
    if (if (to == "btc") tx.unified else tx.oversizeOpReturn) return Claim.Impossible(Claim.Reason.InvalidThere)
    val spent = tx.inputs.map {
        watch.txoutOrThrow(to, it.txid, it.vout.toInt()) ?: return Claim.Impossible(Claim.Reason.CoinsMissing)
    }
    return Claim.Ready(hex, tx.outputs, spent.map { it.scriptPubkeyHex })
}

/** 1 August 2026 UTC, just before BTC and XBT split: an earlier payment is on both chains already. */
const val SPLIT_TIME = 1_785_542_400L

/** Whether [row], in a wallet on [chain], is a payment worth checking: received on-chain and confirmed,
 *  since the split. */
fun claimOffered(row: HistoryRow, chain: String, network: String): Boolean =
    (chain == "btc" || chain == "xbt") && network == "mainnet" &&
        !row.lightning && !row.send && !row.internal && row.amountSat > 0 &&
        !row.pending && !row.failed && row.confirmations >= 1 && row.time >= SPLIT_TIME

/** The addresses of a branch to look for the wallet's own coins on, given its counter [next]: at least
 *  as many as a scan covers. The counter alone falls short: the change one only moves with sends made
 *  in this app, so a restored or hardware wallet's can be 0 with coins far past it. */
fun ownIndices(next: Int): IntRange = 0..maxOf(next + 20, PREWARM_DEPTH - 1)

/**
 * The scripts (lower-case hex) of every on-chain wallet in [wallets], on either chain. [scripts] derives
 * one wallet's at the given receive and change indices (see [ownIndices]), or null when it can't.
 * Throws [ClaimUnavailable] if any can't be: a payment could then be from that wallet unnoticed.
 */
suspend fun ownScripts(
    wallets: List<WalletConfig>, scripts: suspend (WalletConfig, receive: IntRange, change: IntRange) -> Set<String>?,
): Set<String> {
    val own = HashSet<String>()
    for (w in wallets) {
        if (w.isLightning) continue
        val its = try {
            scripts(w, ownIndices(w.nextReceive), ownIndices(w.nextChange))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } ?: throw ClaimUnavailable("a ${w.chain} wallet's addresses can't be derived")
        its.mapTo(own) { it.lowercase() }
    }
    return own
}

/** What a claim pays this wallet, to which of its addresses, and the highest index among them. */
data class ClaimPays(val amountSat: Long, val addresses: List<String>, val lastIndex: Int)

/** This wallet, holding the claimed [pays]: its receive counter past the addresses paid, so that every
 *  scan covers them and none is handed out again. */
fun WalletConfig.coveringClaim(pays: ClaimPays): WalletConfig =
    copy(nextReceive = maxOf(nextReceive, pays.lastIndex + 1))

/** The part of [outputs] paying the wallet whose script and address at each of [indices] is [at];
 *  null when none does. */
fun claimPays(outputs: List<TxPays>, indices: IntRange, at: (Int) -> Pair<String, String>): ClaimPays? {
    val own = indices.associate { i -> at(i).let { (script, address) -> script to (i to address) } }
    val mine = outputs.filter { it.scriptPubkeyHex in own }
    if (mine.isEmpty()) return null
    val to = mine.map { own.getValue(it.scriptPubkeyHex) }.distinct()
    return ClaimPays(mine.sumOf { it.valueSat.toLong() }, to.map { it.second }, to.maxOf { it.first })
}

/**
 * Check `txid` again and, only if it is still [Claim.Ready] and spends none of the user's own
 * coins ([own], see [ownScripts]), broadcast it on the other chain.
 * [Claim.Ready] means it was sent, [Claim.AlreadyThere] that the other chain has it anyway, and
 * [Claim.Impossible] that nothing was sent. Throws [BroadcastRefused] when the node turns it down,
 * [ClaimUnavailable] when the server would not pass it on (it could not see the payment on the first chain),
 * and anything else when a lookup failed or no answer came back.
 */
suspend fun broadcastClaim(
    from: String, txid: String, watch: ChainWatch, own: Set<String>, spends: (String) -> TxSpends,
): Claim {
    val claim = checkClaim(from, txid, watch, spends)
    if (claim !is Claim.Ready) return claim
    if (claim.spendsFrom(own)) return Claim.Impossible()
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
        throw if (e is BroadcastUnpaid) ClaimUnavailable(e.message.orEmpty()) else e
    }
    return claim
}
