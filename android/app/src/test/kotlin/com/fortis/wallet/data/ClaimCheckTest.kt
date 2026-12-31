package com.fortis.wallet.data

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import uniffi.wallet_ffi.SpentCoin
import uniffi.wallet_ffi.TxPays
import uniffi.wallet_ffi.TxSpends

class ClaimCheckTest {
    private val coins = listOf(SpentCoin("aa", 0u), SpentCoin("bb", 1u))
    private val pays = listOf(TxPays("0014ab", 5_000u))

    /** A chain per name: `hex` holds the transactions it has, `unspent` its unspent outputs. */
    private class FakeChain(
        private val hex: Map<String, String>,
        private val unspent: Set<Pair<String, SpentCoin>>,
        private val txoutFails: Boolean = false,
    ) : ChainWatch {
        override suspend fun txHex(chain: String, txid: String) = hex[chain]
        override suspend fun txout(chain: String, txid: String, vout: Int): TxOutInfo? {
            check(!txoutFails) { "500" }
            return if (chain to SpentCoin(txid, vout.toUInt()) in unspent) TxOutInfo(1, "00", 1) else null
        }
        override suspend fun spendingTxHex(chain: String, txid: String, vout: Int): String? = error("unused")
        override suspend fun spendConfirmed(chain: String, txid: String, vout: Int): Boolean = error("unused")
        override suspend fun findFunding(chain: String, address: String, amountSat: Long): Pair<String, Int>? = error("unused")
        override suspend fun feerates(chain: String): List<Long> = error("unused")
        override suspend fun broadcast(chain: String, hex: String): String = error("unused")
    }

    private fun unspentOn(chain: String) = coins.map { chain to it }.toSet()

    private fun check(
        watch: ChainWatch,
        from: String = "btc",
        unified: Boolean = false,
        oversizeOpReturn: Boolean = false,
    ) = runBlocking {
        checkClaim(from, "cc", watch) { hex ->
            assertEquals("source", hex)
            TxSpends(coins, unified, pays, oversizeOpReturn)
        }
    }

    @Test fun allInputsUnspentThereIsReady() {
        assertEquals(Claim.Ready("source", pays), check(FakeChain(mapOf("btc" to "source"), unspentOn("xbt"))))
    }

    @Test fun alreadyOnTheOtherChain() {
        val watch = FakeChain(mapOf("btc" to "source", "xbt" to "source"), emptySet())
        assertEquals(Claim.AlreadyThere, check(watch))
    }

    @Test fun oneOfTwoInputsMissingIsImpossible() {
        val watch = FakeChain(mapOf("btc" to "source"), setOf("xbt" to coins[0]))
        assertEquals(Claim.Impossible, check(watch))
    }

    @Test fun aUnifiedXbtTransactionCannotGoToBtc() {
        val watch = FakeChain(mapOf("xbt" to "source"), unspentOn("btc"))
        assertEquals(Claim.Impossible, check(watch, from = "xbt", unified = true))
    }

    @Test fun anOversizeOpReturnCannotGoToXbt() {
        val watch = FakeChain(mapOf("btc" to "source"), unspentOn("xbt"))
        assertEquals(Claim.Impossible, check(watch, oversizeOpReturn = true))
    }

    @Test fun anOversizeOpReturnCanGoToBtc() {
        val watch = FakeChain(mapOf("xbt" to "source"), unspentOn("btc"))
        assertEquals(Claim.Ready("source", pays), check(watch, from = "xbt", oversizeOpReturn = true))
    }

    @Test fun noSourceHexIsImpossible() {
        assertEquals(Claim.Impossible, check(FakeChain(emptyMap(), unspentOn("xbt"))))
    }

    @Test fun aFailedLookupThrows() {
        val watch = FakeChain(mapOf("btc" to "source"), unspentOn("xbt"), txoutFails = true)
        assertThrows(IllegalStateException::class.java) { check(watch) }
    }
}
