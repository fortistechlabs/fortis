package com.fortis.wallet.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The same fixtures and the same numbers as fortis-edge's `swap::xbtlive` tests:
 *  the phone and the edge must agree on the price. */
class XbtLiveTest {
    private fun fixture(name: String): String = javaClass.getResource("/xbtlive/$name.json")!!.readText()

    private val ok = fixture("price_ok")
    private val neoxa = fixture("price_neoxa")

    /** `updated` (ms) of every fixture, in seconds. */
    private val updated = 1_795_982_323L

    @Test
    fun price_is_xbt_usd_over_btc_usd() {
        // 605.388 USD per XBT / 60000 USD per BTC = 0.01008980 BTC.
        assertEquals(XbtLive.Reference(1_008_980L, true), XbtLive.referenceFrom(ok, updated + 10))
    }

    @Test
    fun stale_by_the_feeds_own_clock() {
        assertEquals(true, XbtLive.referenceFrom(ok, updated + 120)?.ok)
        assertEquals(false, XbtLive.referenceFrom(ok, updated + 121)?.ok)
        assertEquals(1_008_980L, XbtLive.referenceFrom(ok, updated + 500)?.priceSatPerXbt)
    }

    @Test
    fun a_neoxa_sourced_price_is_shown_but_never_ok() {
        assertEquals(XbtLive.Reference(345_310L, false), XbtLive.referenceFrom(neoxa, updated + 10))
    }

    @Test
    fun bad_bodies_give_no_price() {
        for (bad in listOf(
            "junk", "{}",
            """{"price":0,"btcUsd":60000,"updated":1}""",
            """{"price":-1,"btcUsd":60000,"updated":1}""",
            """{"price":225,"btcUsd":0,"updated":1}""",
            """{"price":225,"btcUsd":60000}""",
            """{"price":225,"btcUsd":60000,"updated":"soon"}""",
            """{"price":"225","btcUsd":60000,"updated":1}""",
        )) assertNull(bad, XbtLive.referenceFrom(bad, 10))
    }
}
