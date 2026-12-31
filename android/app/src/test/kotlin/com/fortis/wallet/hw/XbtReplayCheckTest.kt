package com.fortis.wallet.hw

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.wallet_ffi.SpentCoin
import uniffi.wallet_ffi.TxSpends

class XbtReplayCheckTest {
    /** [btcSpends]: coin → the BTC transaction that spent it. [xbt]: the XBT transactions. */
    private fun safe(
        vararg coins: SpentCoin,
        btcSpends: Map<SpentCoin, String> = emptyMap(),
        xbt: Map<String, TxSpends> = emptyMap(),
    ) = runBlocking {
        cannotReachBtc(coins.toList(), btcSpender = { btcSpends[it] }, xbtTx = { xbt.getValue(it) })
    }

    private fun coin(txid: String) = SpentCoin(txid, 0u)
    private fun tx(vararg inputs: SpentCoin, unified: Boolean = false) = TxSpends(inputs.toList(), unified, emptyList(), false)

    @Test fun aCoinAlreadySpentOnBtcCannotBeCopiedThere() {
        assertTrue(safe(coin("a"), btcSpends = mapOf(coin("a") to "split")))
    }

    @Test fun aCoinStillOnBothChainsIsRefused() {
        // "a" was made before the fork from "old": on BTC, "old" was spent by "a" itself.
        assertFalse(safe(coin("a"), btcSpends = mapOf(coin("old") to "a"), xbt = mapOf("a" to tx(coin("old")))))
    }

    @Test fun aCoinMadeByAUnifiedTransactionCannotBeCopied() {
        assertTrue(safe(coin("a"), xbt = mapOf("a" to tx(coin("old"), unified = true))))
    }

    @Test fun aCoinWhoseParentBtcSpentDifferentlyCannotBeCopied() {
        assertTrue(safe(coin("a"), btcSpends = mapOf(coin("old") to "other"), xbt = mapOf("a" to tx(coin("old")))))
    }

    @Test fun changeFromAnEarlierSafeSendIsSafe() {
        val xbt = mapOf("change" to tx(coin("mine")), "mine" to tx(coin("old")))
        assertTrue(safe(coin("change"), btcSpends = mapOf(coin("old") to "other"), xbt = xbt))
    }

    @Test fun aServerThatKnowsNothingNeverMakesACoinSafe() {
        val chain = (0..99).associate { "t$it" to tx(coin("t${it + 1}")) }
        assertFalse(safe(coin("t0"), xbt = chain))
    }

    @Test fun oneUncopyableCoinProtectsTheWholeSend() {
        val spends = mapOf(coin("a") to "split", coin("old") to "b")
        assertTrue(safe(coin("b"), coin("a"), btcSpends = spends, xbt = mapOf("b" to tx(coin("old")))))
    }

    @Test fun nothingToSpendIsNotSafe() {
        assertFalse(safe())
    }

    @Test fun onlyAConfirmedSpendCounts() {
        assertEquals("s", parseBtcSpender(200, """{"spent":true,"txid":"s","status":{"confirmed":true}}"""))
        assertNull(parseBtcSpender(200, """{"spent":true,"txid":"s","status":{"confirmed":false}}"""))
        assertNull(parseBtcSpender(200, """{"spent":false}"""))
        assertNull(parseBtcSpender(404, "unknown output"))
        assertNull(parseBtcSpender(422, "below the indexed height"))
    }

    @Test fun aServerFailureIsNotAnAnswer() {
        assertThrows(Exception::class.java) { parseBtcSpender(502, "bad gateway") }
        assertThrows(Exception::class.java) { parseBtcSpender(200, "<html>") }
    }

    @Test fun onlyBitBoxWalletsOnXbtNeedTheCheck() {
        assertTrue(needsBtcCopyCheck("xbt"))
        assertFalse(needsBtcCopyCheck("btc"))
    }
}
