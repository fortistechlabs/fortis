package com.fortis.wallet.lightning

import com.fortis.wallet.ui.screens.mergeLightningHistory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.wallet_ffi.LnDirection
import uniffi.wallet_ffi.LnPayment
import uniffi.wallet_ffi.LnPaymentStatus

class LightningHistoryMergeTest {
    private fun rx(id: String, sat: Long, at: Long) = LnPayment(
        id = id, direction = LnDirection.IN, amountMsat = (sat * 1_000).toULong(), feeMsat = 0uL,
        status = LnPaymentStatus.SUCCEEDED, description = "", timestamp = at.toULong(),
    )

    private fun entry(kind: String, sat: Long, at: Long, hash: String? = null, feeSat: Long = 0) =
        AccountEntry(atSecs = at, kind = kind, amountMsat = sat * 1_000, feeMsat = feeSat * 1_000, paymentHash = hash)

    private fun tx(id: String, sat: Long, feeSat: Long, at: Long) = LnPayment(
        id = id, direction = LnDirection.OUT, amountMsat = (sat * 1_000).toULong(), feeMsat = (feeSat * 1_000).toULong(),
        status = LnPaymentStatus.SUCCEEDED, description = "", timestamp = at.toULong(),
    )

    @Test
    fun an_offer_paid_through_the_fortis_balance_is_one_row_with_the_move_fee_included() {
        // 172 sat moved to the Fortis balance (1 sat routing fee), then 121 sat + 2 sat paid from it.
        val rows = mergeLightningHistory(
            ln = listOf(tx("top", 172, 1, 100)),
            account = listOf(entry("received", 172, 101, "top"), entry("sent", -123, 120, "offerhash", feeSat = 2)),
            topUps = setOf("top"),
        )
        assertEquals(1, rows.size)
        // The whole of what left the wallet, the fee of moving it included.
        assertEquals(-124L, rows[0].amountSat)
        assertEquals(-124L, rows[0].netSat)
        assertEquals(3L, rows[0].feeSat)
        assertTrue(rows[0].send && rows[0].viaFortis)
    }

    @Test
    fun a_move_whose_payment_never_followed_shows_its_fee_as_its_own_row() {
        val rows = mergeLightningHistory(
            ln = listOf(tx("top", 172, 1, 100)),
            account = listOf(entry("received", 172, 101, "top")),
            topUps = setOf("top"),
        )
        assertEquals(listOf(-1L), rows.map { it.amountSat })
    }

    @Test
    fun a_top_up_that_the_server_sweeps_back_leaves_only_its_fee_and_the_ledger_reconciles() {
        // Offer failed: 172 sat went to the Fortis balance (1 sat fee), then the server sent it all back
        // into the channel as a keysend (id "ret"), recorded as a conversion with that id.
        val rows = mergeLightningHistory(
            ln = listOf(tx("top", 172, 1, 100), rx("ret", 172, 140)),
            account = listOf(entry("received", 172, 101, "top"), entry("converted", -172, 141, "ret")),
            topUps = setOf("top"),
        )
        assertEquals(listOf(-1L), rows.map { it.amountSat })
        // The wallet is 1 sat down overall, and the rows explain exactly that.
        assertEquals(0L, com.fortis.wallet.ui.screens.ledgerBalances(rows, -1L).second)
    }

    @Test
    fun a_top_up_whose_return_has_not_arrived_yet_still_shows_its_fee_only() {
        val rows = mergeLightningHistory(
            ln = listOf(tx("top", 172, 1, 100)),
            account = listOf(entry("received", 172, 101, "top")),
            topUps = setOf("top"),
        )
        assertEquals(listOf(-1L), rows.map { it.amountSat })
    }

    @Test
    fun a_move_to_the_fortis_balance_without_a_fee_adds_no_row() {
        val rows = mergeLightningHistory(
            ln = listOf(tx("top", 172, 0, 100)),
            account = listOf(entry("received", 172, 101, "top")),
            topUps = setOf("top"),
        )
        assertTrue(rows.isEmpty())
    }

    @Test
    fun account_receipts_show_and_the_move_into_the_channel_does_not() {
        val rows = mergeLightningHistory(
            ln = listOf(rx("aa", 1_000, 100), rx("move", 164, 300)),
            account = listOf(
                entry("received", 160, 200, "h1"),
                entry("received", 4, 250, "h2"),
                entry("converted", -164, 301, "move"),
            ),
        )
        assertEquals(listOf(4L, 160L, 1_000L), rows.map { it.amountSat })
        assertEquals(listOf(true, true, false), rows.map { it.viaFortis })
    }

    @Test
    fun an_old_move_without_its_payment_is_matched_by_amount_and_time() {
        val rows = mergeLightningHistory(
            ln = listOf(rx("move", 164, 300), rx("other", 164, 5_000)),
            account = listOf(entry("received", 164, 200, "h1"), entry("converted", -164, 330)),
        )
        // The receipt on the balance and the unrelated later payment of the same amount stay.
        assertEquals(listOf("other", "h1"), rows.map { it.id })
    }

    @Test
    fun a_move_that_opened_a_channel_shows_only_its_fee() {
        val rows = mergeLightningHistory(
            ln = emptyList(),
            account = listOf(entry("received", 52_267, 10), entry("converted", -52_267, 20, feeSat = 1_000)),
        )
        assertEquals(listOf(-1_000L, 52_267L), rows.map { it.amountSat })
        assertTrue(rows.first().send)
    }

    @Test
    fun the_ledger_reconciles_to_zero_and_shows_what_it_cannot_explain() {
        val rows = mergeLightningHistory(
            ln = listOf(rx("a", 10_000, 100), rx("fee", 600, 300).copy(direction = LnDirection.OUT)),
            account = listOf(entry("received", 2_000, 150)),
            moves = listOf(LnMove(301, 5_783, 5_000, 783, "BTC", "fee", "splice")),
        )
        // 10,000 in, 2,000 in, 5,783 out (the 600 fee folded into the move): 6,217 left.
        val (after, unaccounted) = com.fortis.wallet.ui.screens.ledgerBalances(rows, 6_217)
        assertEquals(0L, unaccounted)
        assertEquals(6_217L, after["move-301"])
        // A balance the entries don't explain shows as unaccounted, not hidden.
        assertEquals(500L, com.fortis.wallet.ui.screens.ledgerBalances(rows, 6_717).second)
    }

    @Test
    fun a_move_is_matched_to_the_transaction_that_delivered_it_with_its_exact_fee() {
        val moves = listOf(
            LnMove(1_000, 57_107, 56_324, 783, "BTC", "fee", "splice"),
            LnMove(2_000, 924, 924, 0, "BTC", null, "close"),
        )
        val history = listOf(
            com.fortis.wallet.data.HistoryEntry("big", send = false, amountSat = 56_324, confirmations = 3, time = 1_100),
            com.fortis.wallet.data.HistoryEntry("small", send = false, amountSat = 801, confirmations = 1, time = 2_400),
            com.fortis.wallet.data.HistoryEntry("other", send = false, amountSat = 900, confirmations = 1, time = 90_000),
        )
        val settled = settleMoves(moves, history)!!
        assertEquals(listOf("big", "small"), settled.map { it.txid })
        assertEquals(listOf(783L, 123L), settled.map { it.feeSat })
        assertEquals(listOf(56_324L, 801L), settled.map { it.payoutSat })
        // Nothing new the second time.
        assertEquals(null, settleMoves(settled, history))
    }

    @Test
    fun sub_sat_rounding_is_not_reported_as_missing_money() {
        // Received 1.2 sat (shown as 2), sent 1 sat: the wallet holds 0.2 sat, shown as 0.
        val rows = mergeLightningHistory(
            ln = listOf(
                LnPayment(id = "in", direction = LnDirection.IN, amountMsat = 1_200uL, feeMsat = 0uL,
                    status = LnPaymentStatus.SUCCEEDED, description = "", timestamp = 100uL),
                tx("out", 1, 0, 200),
            ),
            account = emptyList(),
        )
        val left = com.fortis.wallet.ui.screens.ledgerBalances(rows, 0L).second
        assertEquals(-1L, left)
        assertEquals(false, com.fortis.wallet.ui.screens.isUnaccounted(rows, left))
        // A whole sat really missing is still reported.
        assertEquals(true, com.fortis.wallet.ui.screens.isUnaccounted(rows, -2L))
        assertEquals(true, com.fortis.wallet.ui.screens.isUnaccounted(rows, 1L))
    }

    @Test
    fun the_sweep_of_a_closed_channels_money_is_not_taken_out_of_the_ledger_a_second_time() {
        // Found live 2026-11-30: a close took the channel's 150,000 out, and the sweep of those coins a block later was
        // taken out again: 149,000 "not accounted for". The balance (0 now) no longer holds money on its way out.
        val moves = listOf(
            LnMove(100, 150_000, 150_000, 0, "w", null, "in"),
            LnMove(200, 150_000, 149_000, 1_000, "w", null, "close"),
            LnMove(300, 149_000, 149_000, 0, "w", null, "sweep"),
        )
        val rows = mergeLightningHistory(ln = emptyList(), account = emptyList(), moves = moves)
        assertEquals(0L, com.fortis.wallet.ui.screens.ledgerBalances(rows, 0L).second)
    }

    @Test
    fun leftover_coins_swept_after_a_move_in_are_still_taken_out_of_the_ledger() {
        // After an open the leftover change is part of the balance until it is swept: that row counts.
        val moves = listOf(
            LnMove(100, 150_000, 150_000, 0, "w", null, "in"),
            LnMove(300, 2_000, 2_000, 0, "w", null, "sweep"),
        )
        val rows = mergeLightningHistory(ln = emptyList(), account = emptyList(), moves = moves)
        assertEquals(0L, com.fortis.wallet.ui.screens.ledgerBalances(rows, 148_000L).second)
    }

    @Test
    fun a_move_in_after_a_close_makes_a_later_sweep_count_again() {
        val moves = listOf(
            LnMove(100, 150_000, 150_000, 0, "w", null, "in"),
            LnMove(200, 150_000, 149_000, 1_000, "w", null, "close"),
            LnMove(300, 149_000, 149_000, 0, "w", null, "sweep"),
            LnMove(400, 800_000, 800_000, 0, "w", null, "in"),
            LnMove(500, 2_000, 2_000, 0, "w", null, "sweep"),
        )
        val rows = mergeLightningHistory(ln = emptyList(), account = emptyList(), moves = moves)
        assertEquals(0L, com.fortis.wallet.ui.screens.ledgerBalances(rows, 798_000L).second)
    }
}
