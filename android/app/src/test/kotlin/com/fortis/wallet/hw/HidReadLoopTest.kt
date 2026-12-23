package com.fortis.wallet.hw

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import uniffi.wallet_ffi.BitBoxException

class HidReadLoopTest {
    @Test fun keepsReadingUntilAReportArrives() {
        val results = ArrayDeque(listOf(-1, -1, 64))
        val report = readReport(
            transfer = { buf -> results.removeFirst().also { if (it == 64) buf.fill(7) } },
            alive = { true },
        )
        assertArrayEquals(ByteArray(64) { 7 }, report)
    }

    @Test fun stopsWhenTheDeviceIsGone() {
        var connected = true
        assertThrows(BitBoxException.Connection::class.java) {
            readReport(transfer = { connected = false; -1 }, alive = { connected })
        }
    }

    @Test fun refusesAShortReport() {
        assertThrows(BitBoxException.Connection::class.java) { readReport(transfer = { 10 }, alive = { true }) }
    }

    @Test fun picksHwwInterfaceZeroOverOtherHidInterfaces() {
        data class Ifc(val id: Int, val hid: Boolean)
        val multi = listOf(Ifc(id = 1, hid = true), Ifc(id = 0, hid = true))
        assertEquals(0, pickHidInterface(multi, { it.hid }, { it.id })?.id)
        val singleNonZero = listOf(Ifc(id = 2, hid = true), Ifc(id = 0, hid = false))
        assertEquals(2, pickHidInterface(singleNonZero, { it.hid }, { it.id })?.id)
        assertNull(pickHidInterface(listOf(Ifc(id = 0, hid = false)), { it.hid }, { it.id }))
    }
}
