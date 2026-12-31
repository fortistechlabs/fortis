package com.fortis.wallet.data

import com.fortis.wallet.ui.screens.HistoryRow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.wallet_ffi.SpentCoin
import uniffi.wallet_ffi.TxPays
import uniffi.wallet_ffi.TxSpends

class ClaimCheckTest {
    private val coins = listOf(SpentCoin("aa", 0u), SpentCoin("bb", 1u))
    private val pays = listOf(TxPays("0014ab", 5_000u))
    private val coinsMissing = Claim.Impossible(Claim.Reason.CoinsMissing)
    private val invalidThere = Claim.Impossible(Claim.Reason.InvalidThere)
    private val unexplained = Claim.Impossible()
    private val ready = Claim.Ready("source", pays, listOf("0014AAaa", "0014AAbb"))

    /** A chain per name: `hex` holds the transactions it has, `unspent` its unspent outputs. */
    private class FakeChain(
        hex: Map<String, String>,
        private val unspent: Set<Pair<String, SpentCoin>>,
        private val txoutFails: Boolean = false,
        /** What broadcasting does, given the transactions the chains have. */
        private val onBroadcast: (MutableMap<String, String>) -> String = { error("unused") },
    ) : ChainWatch {
        private val hex = hex.toMutableMap()
        val sent = mutableListOf<Pair<String, String>>()
        override suspend fun txHex(chain: String, txid: String) = hex[chain]
        override suspend fun txout(chain: String, txid: String, vout: Int): TxOutInfo? {
            check(!txoutFails) { "500" }
            return if (chain to SpentCoin(txid, vout.toUInt()) in unspent) TxOutInfo(1, "0014AA$txid", 1) else null
        }
        override suspend fun spendingTxHex(chain: String, txid: String, vout: Int): String? = error("unused")
        override suspend fun spendConfirmed(chain: String, txid: String, vout: Int): Boolean = error("unused")
        override suspend fun findFunding(chain: String, address: String, amountSat: Long): Pair<String, Int>? = error("unused")
        override suspend fun feerates(chain: String): List<Long> = error("unused")
        override suspend fun broadcast(chain: String, hex: String): String {
            sent += chain to hex
            return onBroadcast(this.hex)
        }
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
        assertEquals(ready, check(FakeChain(mapOf("btc" to "source"), unspentOn("xbt"))))
    }

    @Test fun alreadyOnTheOtherChain() {
        val watch = FakeChain(mapOf("btc" to "source", "xbt" to "source"), emptySet())
        assertEquals(Claim.AlreadyThere, check(watch))
    }

    @Test fun oneOfTwoInputsMissingIsImpossible() {
        val watch = FakeChain(mapOf("btc" to "source"), setOf("xbt" to coins[0]))
        assertEquals(coinsMissing, check(watch))
    }

    @Test fun aUnifiedXbtTransactionCannotGoToBtc() {
        val watch = FakeChain(mapOf("xbt" to "source"), unspentOn("btc"))
        assertEquals(invalidThere, check(watch, from = "xbt", unified = true))
    }

    @Test fun anOversizeOpReturnCannotGoToXbt() {
        val watch = FakeChain(mapOf("btc" to "source"), unspentOn("xbt"))
        assertEquals(invalidThere, check(watch, oversizeOpReturn = true))
    }

    @Test fun anOversizeOpReturnCanGoToBtc() {
        val watch = FakeChain(mapOf("xbt" to "source"), unspentOn("btc"))
        assertEquals(ready, check(watch, from = "xbt", oversizeOpReturn = true))
    }

    @Test fun noSourceHexIsImpossibleWithNoReasonGiven() {
        assertEquals(unexplained, check(FakeChain(emptyMap(), unspentOn("xbt"))))
    }

    @Test fun invalidBytesAreTheReasonWhateverTheCoins() {
        val watch = FakeChain(mapOf("btc" to "source"), emptySet())
        assertEquals(invalidThere, check(watch, oversizeOpReturn = true))
    }

    @Test fun aReplyThatDoesNotSayIsNotAMissingCoin() {
        // txout reads such a reply as no coin; only the strict lookup tells the two apart.
        val watch = object : ChainWatch by FakeChain(mapOf("btc" to "source"), emptySet()) {
            override suspend fun txoutOrThrow(chain: String, txid: String, vout: Int): TxOutInfo? = error("no answer")
        }
        assertThrows(IllegalStateException::class.java) { check(watch) }
    }

    @Test fun aFailedLookupThrows() {
        val watch = FakeChain(mapOf("btc" to "source"), unspentOn("xbt"), txoutFails = true)
        assertThrows(IllegalStateException::class.java) { check(watch) }
    }

    private val received = HistoryRow(
        id = "cc", lightning = false, send = false, amountSat = 5_000, feeSat = 0,
        description = "", time = SPLIT_TIME, confirmations = 1,
    )

    @Test fun claimIsOfferedOnlyForConfirmedOnChainReceives() {
        assertTrue(claimOffered(received, "btc", "mainnet"))
        assertTrue(claimOffered(received, "xbt", "mainnet"))
        assertFalse("send", claimOffered(received.copy(send = true, amountSat = -5_000), "btc", "mainnet"))
        assertFalse("internal", claimOffered(received.copy(internal = true), "btc", "mainnet"))
        assertFalse("lightning", claimOffered(received.copy(lightning = true), "btc", "mainnet"))
        assertFalse("pending", claimOffered(received.copy(pending = true), "btc", "mainnet"))
        assertFalse("failed", claimOffered(received.copy(failed = true), "btc", "mainnet"))
        assertFalse("unconfirmed", claimOffered(received.copy(confirmations = 0), "btc", "mainnet"))
        assertFalse("nothing received", claimOffered(received.copy(amountSat = 0), "btc", "mainnet"))
        assertFalse("lightning chain", claimOffered(received, "btc-ln", "mainnet"))
        assertFalse("testnet", claimOffered(received, "btc", "testnet"))
        assertFalse("before the split", claimOffered(received.copy(time = SPLIT_TIME - 1), "btc", "mainnet"))
    }

    private val address: (Int) -> Pair<String, String> = { "0014%02x".format(it) to "bc1q$it" }

    @Test fun onlyOutputsToThisWalletAreClaimed() {
        val outputs = listOf(TxPays("0014ff", 90_000u), TxPays("001407", 5_000u))
        assertEquals(ClaimPays(5_000, listOf("bc1q7"), lastIndex = 7), claimPays(outputs, 0..20, address))
    }

    @Test fun severalOutputsToThisWalletAddUp() {
        val outputs = listOf(TxPays("001408", 5_000u), TxPays("001407", 1_000u), TxPays("001408", 500u))
        assertEquals(ClaimPays(6_500, listOf("bc1q8", "bc1q7"), lastIndex = 8), claimPays(outputs, 0..20, address))
    }

    @Test fun nothingPaidToThisWalletIsNoClaim() {
        assertNull(claimPays(listOf(TxPays("001415", 5_000u)), 0..20, address)) // index 21
    }

    @Test fun spendingOneOfThisWalletsCoinsIsNotAClaim() {
        assertFalse(ready.spendsFrom(setOf("0014ab")))
        assertTrue("whatever the case of the hex", ready.spendsFrom(setOf("0014aabb")))
    }

    @Test fun ownCoinsAreLookedForPastACounterThatNeverMoved() {
        assertEquals(0..499, ownIndices(0))
        assertEquals(0..620, ownIndices(600))
    }

    @Test fun nothingIsBroadcastWhenItSpendsThisWalletsCoins() {
        val watch = FakeChain(mapOf("btc" to "source"), unspentOn("xbt"))
        assertEquals(unexplained, send(watch, own = setOf("0014aabb")))
        assertTrue(watch.sent.isEmpty())
    }

    private fun send(watch: ChainWatch, own: Set<String> = emptySet()) = runBlocking {
        broadcastClaim("btc", "cc", watch, own) { TxSpends(coins, false, pays, false) }
    }

    @Test fun aClaimIsBroadcastOnTheOtherChain() {
        val watch = FakeChain(mapOf("btc" to "source"), unspentOn("xbt")) { "cc" }
        assertEquals(ready, send(watch))
        assertEquals(listOf("xbt" to "source"), watch.sent)
    }

    @Test fun nothingIsBroadcastWhenItIsAlreadyThere() {
        val watch = FakeChain(mapOf("btc" to "source", "xbt" to "source"), unspentOn("xbt"))
        assertEquals(Claim.AlreadyThere, send(watch))
        assertTrue(watch.sent.isEmpty())
    }

    @Test fun nothingIsBroadcastWhenACoinHasGone() {
        val watch = FakeChain(mapOf("btc" to "source"), setOf("xbt" to coins[0]))
        assertEquals(coinsMissing, send(watch))
        assertTrue(watch.sent.isEmpty())
    }

    @Test fun nothingIsBroadcastWhenALookupFails() {
        val watch = FakeChain(mapOf("btc" to "source"), unspentOn("xbt"), txoutFails = true)
        assertThrows(IllegalStateException::class.java) { send(watch) }
        assertTrue(watch.sent.isEmpty())
    }

    @Test fun aRefusalCarriesTheNodesReason() {
        val watch = FakeChain(mapOf("btc" to "source"), unspentOn("xbt")) { throw BroadcastRefused("bad-txns-inputs-missingorspent") }
        val e = assertThrows(BroadcastRefused::class.java) { send(watch) }
        assertEquals("bad-txns-inputs-missingorspent", e.message)
    }

    @Test fun aRefusalBecauseSomeoneElseJustSentItIsAlreadyThere() {
        val watch = FakeChain(mapOf("btc" to "source"), unspentOn("xbt")) { it["xbt"] = "source"; throw BroadcastRefused("txn-already-in-mempool") }
        assertEquals(Claim.AlreadyThere, send(watch))
    }

    @Test fun aLostAnswerIsNotARefusal() {
        val watch = FakeChain(mapOf("btc" to "source"), unspentOn("xbt")) { throw java.io.IOException("timeout") }
        assertThrows(java.io.IOException::class.java) { send(watch) }
    }

    @Test fun anUnpaidServiceFeeIsNotARefusalButNotPossibleNow() {
        val watch = FakeChain(mapOf("btc" to "source"), unspentOn("xbt")) { throw BroadcastUnpaid("transaction must pay the service fee: at least 400 sat to bc1q") }
        assertThrows(ClaimUnavailable::class.java) { send(watch) }
    }

    @Test fun anUnpaidServiceFeeOnATransactionThatIsThereIsAlreadyThere() {
        val watch = FakeChain(mapOf("btc" to "source"), unspentOn("xbt")) { it["xbt"] = "source"; throw BroadcastUnpaid("service fee") }
        assertEquals(Claim.AlreadyThere, send(watch))
    }

    @Test fun anOwnServerForEitherChainRulesClaimsOut() {
        val off = OwnServerPrefs("https://n/api", false)
        val on = OwnServerPrefs("https://n/api", true)
        assertTrue(claimsAllowed(emptyMap()))
        assertTrue("saved but switched off", claimsAllowed(mapOf("btc" to off, "xbt" to off)))
        assertFalse(claimsAllowed(mapOf("btc" to on, "xbt" to off)))
        assertFalse(claimsAllowed(mapOf("btc" to off, "xbt" to on)))
        assertFalse(claimsAllowed(mapOf("btc" to on, "xbt" to on)))
    }

    private fun wallet(id: String, chain: String, nextReceive: Int = 0, nextChange: Int = 0) =
        WalletConfig(id, id, chain, "mainnet", nextReceive = nextReceive, nextChange = nextChange)

    @Test fun coinsOfEveryOnChainWalletAreOwn() = runBlocking {
        val wallets = listOf(wallet("a", "btc", 600, 3), wallet("ln", LN_CHAIN), wallet("b", "xbt"))
        val asked = ArrayList<Triple<String, IntRange, IntRange>>()
        val own = ownScripts(wallets) { w, receive, change ->
            asked += Triple(w.id, receive, change)
            setOf("0014AA${w.id}")
        }
        assertEquals(listOf(Triple("a", 0..620, 0..499), Triple("b", 0..499, 0..499)), asked)
        assertEquals(setOf("0014aaa", "0014aab"), own)
        // A payment from the second wallet, received by the first.
        val watch = FakeChain(mapOf("btc" to "source"), unspentOn("xbt"))
        val fromAnother = ownScripts(wallets) { w, _, _ -> if (w.id == "b") setOf("0014AAbb") else emptySet() }
        assertEquals(unexplained, broadcastClaim("btc", "cc", watch, fromAnother) { TxSpends(coins, false, pays, false) })
        assertTrue(watch.sent.isEmpty())
    }

    @Test fun aWalletWhoseAddressesCannotBeDerivedRulesClaimsOut() {
        val wallets = listOf(wallet("a", "btc"), wallet("b", "xbt"))
        assertThrows(ClaimUnavailable::class.java) {
            runBlocking { ownScripts(wallets) { w, _, _ -> if (w.id == "b") null else setOf("0014aa") } }
        }
        assertThrows(ClaimUnavailable::class.java) {
            runBlocking { ownScripts(wallets) { _, _, _ -> error("closed") } }
        }
    }

    @Test fun theWalletPaidLooksPastTheClaimedAddress() {
        val paid = ClaimPays(5_000, listOf("bc1q40"), lastIndex = 40)
        assertEquals(41, wallet("b", "xbt").coveringClaim(paid).nextReceive)
        assertEquals("never lowered", 90, wallet("b", "xbt", 90).coveringClaim(paid).nextReceive)
    }

    @Test fun aPaymentFarPastAFreshCounterIsStillFound() {
        val paid = claimPays(listOf(TxPays("0014015e", 5_000u)), ownIndices(0)) { "0014%04x".format(it) to "bc1q$it" }
        assertEquals(350, paid?.lastIndex)
    }
}
