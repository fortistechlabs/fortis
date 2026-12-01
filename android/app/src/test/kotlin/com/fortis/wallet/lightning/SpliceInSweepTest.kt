package com.fortis.wallet.lightning

import com.fortis.wallet.data.WalletConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.wallet_ffi.LnBalances
import uniffi.wallet_ffi.LnChannelState
import uniffi.wallet_ffi.LnFfiException

/**
 * Found live 2026-11-30 (ticket FT-44949C87, XBT): a top-up of an open channel. `spliceIn` returns when the
 * negotiation STARTS, the session cleared the pending transfer at once, and the orphan sweep (allowed for a
 * READY channel since 0.7.19) sent the same deposit back to the wallet seconds before the splice
 * transaction was built from it. The splice could never confirm; the channel stayed stuck.
 */
class SpliceInSweepTest {
    private val seed = ByteArray(64) { (it + 1).toByte() }
    private val addr = "bc1qar0srrr7xfkvy5l643lydnw9re59gtzzwf5mdq"
    private val wallet = WalletConfig(
        id = "w-xbt", name = "LN", chain = "ln-xbt", network = "mainnet",
        sealed = "deadbeef", salt = "cafebabe", backendToken = "tok",
    )
    private val info = LnInfo(
        nodeId = "02" + "11".repeat(32), host = "lsp.test", port = 9835, lsps2Token = null,
        feePpm = 5_000L, feeMinSat = 1_000L, minPaymentSat = 51_000L, maxPaymentSat = 250_000L,
        channelMinSat = 100_000L, channelMaxSat = 10_000_000L, enabled = true, message = null, network = "bitcoin",
    )

    /** A READY channel. [consumes]: the splice uses the deposit (and leaves [change]) once the wallet resyncs. */
    private class Node(var transit: ULong, var channel: LnChannelState = LnChannelState.READY) : LnNodeApi {
        val splices = mutableListOf<ULong>()
        var swept: String? = null
        var sweptSat: ULong = 0uL
        var spliceError: Throwable? = null
        override fun start() {}
        override fun stop() {}
        override fun balances() = LnBalances(0uL, transit, 0uL, 0uL, 0uL, 0uL)
        override fun channelState() = channel
        override fun spliceIn(amountSat: ULong) {
            spliceError?.let { throw it }
            splices += amountSat
        }
        override fun sweepTransit(toAddress: String): String? { swept = toAddress; sweptSat = transit; transit = 0uL; return "txid" }
    }

    private fun session(scope: CoroutineScope, node: Node, clock: LongArray) = LightningSession(
        scope = scope,
        store = InMemoryLightningStore(mapOf(wallet.id to wallet)),
        nodeFactory = { node },
        info = LnInfoApi { info },
        sweepAddressProvider = { addr },
        chain = uniffi.wallet_ffi.LnChain.XBT,
        nowMs = { clock[0] },
        pollIntervalMs = 0,
    )

    private fun <T> withSession(node: Node, body: suspend (LightningSession, LongArray) -> T): T = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val clock = longArrayOf(1_000_000L)
            val s = session(scope, node, clock)
            s.onUnlocked(wallet.id, seed).join()
            body(s, clock)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun a_top_up_whose_splice_has_started_is_not_swept_back_while_the_splice_uses_the_deposit() {
        val node = Node(transit = 0uL)
        withSession(node) { s, _ ->
            node.transit = 1_000_000uL
            s.commitTransfer(2)
            s.refreshBalances()
            assertEquals("the splice is started with the deposit", 1, node.splices.size)
            assertNull("the deposit is not sent back while the splice is being built from it", node.swept)
            s.refreshBalances()
            s.refreshBalances()
            assertNull(node.swept)
            assertEquals("and not spliced a second time", 1, node.splices.size)
            assertTrue("it still counts as a move under way", s.transferPending.value)
        }
    }

    @Test
    fun once_the_splice_has_used_the_deposit_the_transfer_ends() {
        val node = Node(transit = 0uL)
        withSession(node) { s, _ ->
            node.transit = 1_000_000uL
            s.commitTransfer(2)
            s.refreshBalances()
            node.transit = 0uL
            s.refreshBalances()
            assertFalse(s.transferPending.value)
            assertNull(node.swept)
            assertEquals(1, node.splices.size)
        }
    }

    @Test
    fun a_splice_that_never_used_the_deposit_returns_it_after_the_wait_not_never() {
        val node = Node(transit = 0uL)
        withSession(node) { s, clock ->
            node.transit = 1_000_000uL
            s.commitTransfer(2)
            s.refreshBalances()
            clock[0] += SPLICE_SETTLE_MAX_MS - 1
            s.refreshBalances()
            assertNull("still waiting", node.swept)
            clock[0] += 2
            s.refreshBalances()
            assertEquals("the money is either in the channel or returned", addr, node.swept)
            assertEquals(1_000_000uL, node.sweptSat)
            assertFalse(s.transferPending.value)
        }
    }

    @Test
    fun what_a_capped_splice_leaves_over_is_returned_after_the_wait() {
        // The splice takes the channel maximum; the rest of a large deposit comes back as change.
        val node = Node(transit = 0uL)
        withSession(node) { s, clock ->
            node.transit = 29_000_000uL
            s.commitTransfer(2)
            s.refreshBalances()
            assertEquals("capped at the channel maximum the node reports", 1, node.splices.size)
            node.transit = 19_000_000uL
            clock[0] += SPLICE_SETTLE_MAX_MS + 1
            s.refreshBalances()
            assertEquals(addr, node.swept)
            assertEquals(19_000_000uL, node.sweptSat)
        }
    }

    @Test
    fun a_refused_splice_keeps_the_move_pending_and_does_not_sweep() {
        val node = Node(transit = 0uL).also { it.spliceError = LnFfiException.Other("splice_failed") }
        withSession(node) { s, _ ->
            node.transit = 1_000_000uL
            s.commitTransfer(2)
            s.refreshBalances()
            s.refreshBalances()
            assertNull(node.swept)
            assertTrue(s.transferPending.value)
            assertTrue(s.transferError.value != null)
        }
    }

    @Test
    fun a_leftover_in_a_ready_channel_with_no_move_under_way_is_still_returned() {
        // The 0.7.19 fix this must not undo (29,350,644 sat left outside Mike's channel after the open).
        val node = Node(transit = 29_350_000uL)
        withSession(node) { s, _ ->
            s.refreshBalances()
            assertEquals(addr, node.swept)
            assertTrue(node.splices.isEmpty())
        }
    }
}
