package com.fortis.wallet.data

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
