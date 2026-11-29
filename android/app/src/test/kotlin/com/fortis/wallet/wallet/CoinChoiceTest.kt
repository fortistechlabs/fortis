package com.fortis.wallet.wallet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.wallet_ffi.WalletUtxo

/** Coin control: which coins a payment may spend when the user picks them. */
class CoinChoiceTest {
    private fun utxo(id: String, vout: UInt, sat: Long) = WalletUtxo(
        txid = id, vout = vout, valueSat = sat.toULong(), scriptPubkeyHex = "00", confirmations = 3u,
        derivationIndex = 0u, isChange = false,
    )

    private val a = utxo("a", 0u, 1_000)
    private val b = utxo("b", 1u, 5_000)
    private val c = utxo("c", 0u, 20_000)
    private val all = listOf(a, b, c)

    @Test
    fun noChoiceMeansTheWalletPicksFromEverything() {
        assertEquals(all, chooseCoins(all, null))
    }

    @Test
    fun aChoiceSpendsOnlyThoseCoins() {
        assertEquals(listOf(b, c), chooseCoins(all, setOf("b:1", "c:0")))
        assertEquals("the same txid with another output is another coin", emptyList<WalletUtxo>(), chooseCoins(all, setOf("b:0")))
    }

    @Test
    fun aCoinThatIsNoLongerThereIsDroppedNotInvented() {
        assertEquals(listOf(a), chooseCoins(all, setOf("a:0", "gone:7")))
    }

    @Test
    fun choosingNothingSpendsNothing() {
        assertTrue(chooseCoins(all, emptySet()).isEmpty())
    }

    @Test
    fun theChosenTotalIsOnlyTheChosenCoins() {
        assertEquals(25_000L, chosenTotalSat(all, setOf("b:1", "c:0")))
        assertEquals(0L, chosenTotalSat(all, emptySet()))
        assertEquals(26_000L, chosenTotalSat(all, null))
    }
}
