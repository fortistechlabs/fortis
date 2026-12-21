package com.fortis.wallet.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyExposureTest {
    private fun tx(id: String, vararg vin: String?) =
        TxSummary(id, 0, true, 1, 1, vin.map { it to 1000L }, emptyList())

    private fun coins(vararg c: Pair<String, Long>) = c.map { FundedCoin(it.first, "${it.first}:0", it.second) }

    @Test fun fundedAddressThatSpentIsExposed() {
        val e = keyExposure(listOf(tx("a", "A")), coins("A" to 500L, "B" to 700L))
        assertEquals(1, e.addresses); assertEquals(500L, e.sat); assertEquals(setOf("A:0"), e.coinKeys)
        assertTrue(e.any)
    }

    @Test fun neverSpentIsNotExposed() {
        assertFalse(keyExposure(listOf(tx("a", "X")), coins("A" to 500L)).any)
    }

    @Test fun emptyOrNullInputsAreIgnored() {
        assertFalse(keyExposure(listOf(tx("a", null, "")), coins("A" to 500L)).any)
        assertFalse(keyExposure(listOf(tx("a", "A")), emptyList()).any)
    }

    @Test fun sumsAcrossAddresses() {
        val e = keyExposure(listOf(tx("a", "A"), tx("b", "B")), coins("A" to 1L, "B" to 2L, "C" to 4L))
        assertEquals(2, e.addresses); assertEquals(3L, e.sat); assertEquals(setOf("A:0", "B:0"), e.coinKeys)
    }

    @Test fun aKeySpentOnTheOtherChainExposesCoinsHere() {
        val btc = keyExposure(listOf(tx("a", "A")), coins("B" to 5L)) // A spent on BTC, nothing funded on it
        val xbt = keyExposure(emptyList(), coins("A" to 700L, "C" to 9L))
        assertEquals(KeyExposure(1, 700L), crossExposure(xbt, btc))
        assertFalse(crossExposure(btc, xbt).any)
    }

    @Test fun crossExposureLeavesOutWhatIsAlreadyExposedHere() {
        val xbt = keyExposure(listOf(tx("a", "A")), coins("A" to 700L))
        val btc = keyExposure(listOf(tx("b", "A")), emptyList())
        assertTrue(xbt.any)
        assertFalse(crossExposure(xbt, btc).any)
    }
}
