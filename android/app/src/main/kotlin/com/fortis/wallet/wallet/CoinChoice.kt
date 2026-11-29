package com.fortis.wallet.wallet

import uniffi.wallet_ffi.WalletUtxo

/** One coin's identity: its transaction and output number. */
fun coinKey(u: WalletUtxo): String = "${u.txid}:${u.vout}"

/**
 * Coin control. [chosen] is the set of [coinKey]s the user ticked, or `null` for "let the wallet pick".
 * A chosen coin that is no longer in [all] (spent, or not confirmed any more) is dropped, never invented;
 * choosing nothing leaves nothing to spend.
 */
fun chooseCoins(all: List<WalletUtxo>, chosen: Set<String>?): List<WalletUtxo> =
    if (chosen == null) all else all.filter { coinKey(it) in chosen }

/** What the chosen coins add up to, in sat ([chosen] `null`: everything in [all]). */
fun chosenTotalSat(all: List<WalletUtxo>, chosen: Set<String>?): Long =
    chooseCoins(all, chosen).sumOf { it.valueSat.toLong() }

/**
 * The coins a swap funds from, when it funds (later, in the background). [chosen] is what the user ticked when
 * they started the swap, or null for "the wallet picks". Chosen coins that are gone, or nothing chosen, are an
 * error: the swap never silently spends coins the user did not pick.
 */
fun coinsForSwapFunding(all: List<WalletUtxo>, chosen: List<String>?): List<WalletUtxo> {
    if (chosen == null) return all
    val coins = chooseCoins(all, chosen.toSet())
    check(coins.isNotEmpty()) { "the coins chosen for this swap are no longer available" }
    return coins
}
