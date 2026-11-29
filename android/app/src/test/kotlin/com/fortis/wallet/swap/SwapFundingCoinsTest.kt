package com.fortis.wallet.swap

import com.fortis.wallet.data.SwapRecord
import com.fortis.wallet.wallet.coinsForSwapFunding
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test
import uniffi.wallet_ffi.WalletUtxo

/** A swap funds later, in the background: the coins the user chose are saved with the swap. */
class SwapFundingCoinsTest {
    private fun rec(coins: List<String>?) = SwapRecord(
        id = "s", fromWalletId = "w", toWalletId = "t", sendChain = "xbt", amountSat = 10_000, limitPrice = 1, ownerSecret = "o",
        swapIndex = 0, wrappedXbt = "x", wrappedBtc = "b", redeemAddress = "r", refundAddress = "f", fundingCoins = coins,
    )

    private fun utxo(id: String, sat: Long) = WalletUtxo(
        txid = id, vout = 0u, valueSat = sat.toULong(), scriptPubkeyHex = "00", confirmations = 2u, derivationIndex = 0u, isChange = false,
    )

    @Test
    fun theChosenCoinsSurviveTheStore() {
        assertEquals(listOf("a:0", "b:1"), SwapRecord.fromJson(rec(listOf("a:0", "b:1")).toJson()).fundingCoins)
        assertNull("no choice stays no choice", SwapRecord.fromJson(rec(null).toJson()).fundingCoins)
        assertEquals("an empty choice is not 'automatic'", emptyList<String>(), SwapRecord.fromJson(rec(emptyList()).toJson()).fundingCoins)
    }

    @Test
    fun noChoiceFundsFromEverything() {
        val all = listOf(utxo("a", 5_000), utxo("b", 9_000))
        assertEquals(all, coinsForSwapFunding(all, null))
    }

    @Test
    fun aChoiceFundsFromOnlyThoseCoins() {
        val all = listOf(utxo("a", 5_000), utxo("b", 9_000))
        assertEquals(listOf(all[1]), coinsForSwapFunding(all, listOf("b:0")))
    }

    @Test
    fun chosenCoinsThatAreGoneAreAnErrorNotASilentSwitch() {
        val all = listOf(utxo("a", 5_000))
        try { coinsForSwapFunding(all, listOf("gone:0")); fail("should refuse") } catch (_: IllegalStateException) {}
        try { coinsForSwapFunding(all, emptyList()); fail("should refuse") } catch (_: IllegalStateException) {}
    }
}
