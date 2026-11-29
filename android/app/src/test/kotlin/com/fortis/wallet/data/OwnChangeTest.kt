package com.fortis.wallet.data

import org.junit.Assert.assertEquals
import org.junit.Test
import uniffi.wallet_ffi.WalletUtxo

/** Your own change from a send you made is yours at once: it counts in the balance and can be spent
 *  before the send confirms. Money other people sent you does not, until it is in a block. */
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
    fun ownPendingChangeCanBeSpentButIncomingCannot() {
        assertEquals(listOf("a", "b"), spendableCoins(all, 1u).map { it.txid })
        assertEquals("a wallet asking for more confirmations still gets only those", listOf("a"), spendableCoins(all, 2u).map { it.txid })
    }

    @Test
    fun nothingConfirmedAndOnlyChangePendingStillSpends() {
        assertEquals(listOf("b"), spendableCoins(listOf(ownChangePending), 1u).map { it.txid })
        assertEquals(19_656L, balancesOf(listOf(ownChangePending)).confirmedSat)
    }
}
