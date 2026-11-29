package com.fortis.wallet.data

import org.junit.Assert.assertEquals
import org.junit.Test
import uniffi.wallet_ffi.WalletUtxo

/** Your own change from a send you made is yours at once and counts in the balance, but nothing spends it
 *  until it is in a block. Money other people sent you does not count until then. */
class OwnChangeTest {
    private fun utxo(id: String, sat: Long, conf: UInt, change: Boolean) = WalletUtxo(
        txid = id, vout = 0u, valueSat = sat.toULong(), scriptPubkeyHex = "00", confirmations = conf,
        derivationIndex = 0u, isChange = change,
    )

    private val confirmed = utxo("a", 5_000, 3u, false)
    private val ownChangePending = utxo("b", 19_656, 0u, true)
    private val incomingPending = utxo("c", 7_000, 0u, false)
    private val all = listOf(confirmed, ownChangePending, incomingPending)

    @Test
    fun ownPendingChangeIsPartOfTheBalanceNotPending() {
        val b = balancesOf(all)
        assertEquals(5_000 + 19_656L, b.confirmedSat)
        assertEquals("only money from others is still pending", 7_000L, b.pendingSat)
    }

    @Test
    fun theWholeBalanceAddsUp() {
        val b = balancesOf(all, unlistedSat = 100)
        assertEquals(5_000 + 19_656 + 7_000 + 100L, b.confirmedSat + b.pendingSat)
    }

    @Test
    fun nothingSpendsAnUnconfirmedCoin() {
        // Send, a lock's funding, swaps, the swap fee reserve and a move to Lightning all ask for confirmed
        // coins: own pending change and money from others are both left out.
        assertEquals(listOf("a"), confirmedCoins(all, 1u).map { it.txid })
        assertEquals(listOf("a"), confirmedCoins(all, 3u).map { it.txid })
        assertEquals(emptyList<String>(), confirmedCoins(listOf(ownChangePending, incomingPending), 1u).map { it.txid })
    }

    @Test
    fun theBalanceKnowsHowMuchOfItIsOwnPendingChange() {
        val b = balancesOf(all)
        assertEquals(19_656L, b.ownPendingSat)
        assertEquals("what swaps and a move to Lightning can build on", 5_000L, b.settledSat)
        assertEquals(0L, balancesOf(listOf(confirmed)).ownPendingSat)
    }

    @Test
    fun theOverviewKeepsASettledFigureForSwaps() {
        val o = com.fortis.wallet.OverviewBalances().with("w", balancesOf(all))
        assertEquals(5_000L + 19_656L, o.confirmed["w"])
        assertEquals(5_000L, o.settled["w"])
    }
}
