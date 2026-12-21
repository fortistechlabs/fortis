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
        assertEquals(KeyExposure(1, 500L, setOf("A:0")), e)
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
        assertEquals(KeyExposure(2, 3L, setOf("A:0", "B:0")), e)
    }
}
