package com.fortis.wallet.lightning

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AccountQuoteTest {
    private val signer = object : AccountSigner {
        override fun nodeId() = "02aa"
        override fun sign(body: String) = "sig"
    }

    private class Fake(val status: Int, val text: String) : AccountTransport {
        val bodies = mutableListOf<JSONObject>()
        override suspend fun post(body: String, sig: String): Pair<Int, String> {
            bodies += JSONObject(body)
            return status to text
        }
    }

    private fun acct(t: AccountTransport) = FortisAccount(t) { 1_000L }

    private fun failure(block: suspend () -> Unit): Throwable? = runBlocking { runCatching { block() }.exceptionOrNull() }

    @Test
    fun aQuoteSendsTheInvoiceAndReadsTheFeeAndLimit() = runBlocking {
        val t = Fake(200, """{"internal":false,"fee_msat":2000,"max_fee_msat":3000}""")
        assertEquals(AccountQuote(false, 2_000uL, 3_000uL), acct(t).quote(signer, "lnbc1", null))
        val b = t.bodies.single()
        assertEquals("quote", b.getString("op"))
        assertEquals("lnbc1", b.getJSONObject("params").getString("invoice"))
        assertFalse(b.getJSONObject("params").has("amount_msat"))
    }

    @Test
    fun aServerWithoutQuotesGivesNone() = runBlocking {
        assertNull(acct(Fake(400, """{"error":"unknown_op"}""")).quote(signer, "lnbc1", 5_000uL))
    }

    @Test
    fun payCarriesTheQuotedLimitOnlyWhenThereIsOne() = runBlocking {
        val t = Fake(200, """{"internal":false,"payment_hash":"ab"}""")
        acct(t).pay(signer, "lnbc1", null, 3_000uL)
        acct(t).pay(signer, "lnbc1", null)
        assertEquals(3_000L, t.bodies[0].getJSONObject("params").getLong("max_fee_msat"))
        assertFalse(t.bodies[1].getJSONObject("params").has("max_fee_msat"))
    }

    @Test
    fun noRouteAndAFailedSendAreToldApartFromAServerFault() {
        assertTrue(failure { acct(Fake(422, """{"error":"no_route"}""")).quote(signer, "lnbc1", null) } is AccountError.NoRoute)
        assertTrue(failure { acct(Fake(502, """{"error":"send_failed"}""")).pay(signer, "lnbc1", null) } is AccountError.SendFailed)
        assertTrue(failure { acct(Fake(502, """{"error":"node"}""")).pay(signer, "lnbc1", null) } is AccountError.Network)
    }

    @Test
    fun theAccountIsQuotedWheneverItHoldsTheAmountAndTheChannelCannotPay() {
        assertTrue(shouldQuoteAccount(PayRoute.Account, 100_000uL, 200_000uL, isOffer = false))
        // 100 sat of a 100 sat balance: only the real fee can say whether it fits.
        assertTrue(shouldQuoteAccount(PayRoute.Insufficient, 100_000uL, 100_000uL, isOffer = false))
        assertFalse(shouldQuoteAccount(PayRoute.Insufficient, 100_001uL, 100_000uL, isOffer = false))
        assertFalse(shouldQuoteAccount(PayRoute.Channel, 100_000uL, 200_000uL, isOffer = false))
        // An offer has no invoice to quote.
        assertFalse(shouldQuoteAccount(PayRoute.Account, 100_000uL, 200_000uL, isOffer = true))
    }

    @Test
    fun aQuotedFeeMustFitBesideTheAmount() {
        assertEquals(0uL, quoteShortfallMsat(100_000uL, AccountQuote(true, 0uL, 0uL), 100_000uL))
        assertEquals(2_000uL, quoteShortfallMsat(100_000uL, AccountQuote(false, 2_000uL, 3_000uL), 100_000uL))
        assertEquals(0uL, quoteShortfallMsat(98_000uL, AccountQuote(false, 2_000uL, 2_000uL), 100_000uL))
    }
}
