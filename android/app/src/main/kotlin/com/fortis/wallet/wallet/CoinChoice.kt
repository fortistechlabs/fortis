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
