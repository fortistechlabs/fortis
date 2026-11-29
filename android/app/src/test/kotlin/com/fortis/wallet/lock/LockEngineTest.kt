package com.fortis.wallet.lock

import com.fortis.wallet.data.ChainWatch
import com.fortis.wallet.data.TxOutInfo
import com.fortis.wallet.swap.MemoryBlob
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** The Lock flows against a fake chain and fake keys: what is saved before what is sent, and what is refused. */
class LockEngineTest {
    private val t0 = 1_900_000_000L

    private class FakeCrypto : LockCrypto {
        val signed = mutableListOf<String>()
        override fun spec(chain: String, index: Int, locktime: Long, amountSat: Long) =
            LockSpec("addr-$chain-$index-$locktime", "spk-$index-$locktime", "marker-$locktime")
        override fun signUnlock(chain: String, index: Int, locktime: Long, amountSat: Long, txid: String, vout: Int, toAddress: String, feeSat: Long): String {
            signed += "$index:$txid:$vout:$toAddress:$feeSat"
            return "unlockhex-$index-$feeSat"
        }
        override fun txid(hex: String) = "txid-of-$hex"
        override fun outputIndex(txHex: String, spkHex: String): Int? = if (spkHex in txHex) 1 else null
        override fun details(chain: String, index: Int, locktime: Long, amountSat: Long) =
            LockDetails("a", "b", "c", "d", "e", "f", "g")
        override fun findLocks(chain: String, txHex: String): List<FoundLock> =
            Regex("lock:(\\d+):(\\d+):(\\d+)").findAll(txHex).map {
                FoundLock(it.groupValues[1].toInt(), 1, it.groupValues[2].toLong(), it.groupValues[3].toLong())
            }.toList()
    }

    private class FakeChain : ChainWatch {
        var median: Long? = null
        var feerate = 10L
        val outs = HashMap<String, TxOutInfo>() // txid:vout
        val spent = HashSet<String>()
        val txs = HashMap<String, String>()
        val broadcasts = mutableListOf<String>()
        var broadcastError: String? = null
        var onBroadcast: (String) -> Unit = {}
        override suspend fun txout(chain: String, txid: String, vout: Int) = outs["$txid:$vout"]
        override suspend fun spendingTxHex(chain: String, txid: String, vout: Int): String? = null
        override suspend fun spendConfirmed(chain: String, txid: String, vout: Int) = "$txid:$vout" in spent
        override suspend fun findFunding(chain: String, address: String, amountSat: Long): Pair<String, Int>? = null
        override suspend fun feerates(chain: String) = listOf(feerate, feerate * 2)
        override suspend fun broadcast(chain: String, hex: String): String {
            onBroadcast(hex)
            broadcastError?.let { error(it) }
            broadcasts += hex
            return "txid-of-$hex"
        }
        override suspend fun medianTime(chain: String) = median
        override suspend fun txHex(chain: String, txid: String) = txs[txid]
    }

    private class FakeWallet(var available: Long = 1_000_000, var locked: Boolean = false) : LockWallet {
        override val walletId = "w1"; override val chain = "btc"; override val seed = "seedA"
        val funded = mutableListOf<String>()
        val noted = mutableListOf<String>()
        override suspend fun availableSat() = available
        override suspend fun signFunding(spec: LockSpec, amountSat: Long): String? =
            if (locked) null else "fund-${spec.scriptPubkeyHex}-$amountSat".also { funded += it }
        override suspend fun receiveAddress() = "bc1qreceive"
        override suspend fun sent(hex: String) { noted += hex }
    }

    private val store = LockStore(MemoryBlob())
    private val chain = FakeChain()
    private val crypto = FakeCrypto()
    private var clock = t0
    private val engine = LockEngine(store, chain, crypto) { clock }
    private val w = FakeWallet()

    @Test
    fun theLockIsSavedBeforeItIsBroadcast() = runBlocking {
        var seenInStore: LockRecord? = null
        chain.onBroadcast = { hex -> seenInStore = runBlocking { store.all().firstOrNull() }; assertTrue(hex.startsWith("fund-")) }
        val r = engine.create(w, LockUnit.DAYS, 2, 50_000)
        assertNotNull("the record existed (with its signed tx) when the broadcast went out", seenInStore)
        assertEquals(r.fundingHex, seenInStore!!.fundingHex)
        assertEquals(t0 + 2 * 86_400, r.locktimeSec)
        assertEquals(0, r.index)
        assertEquals(1, r.vout)
        assertEquals("txid-of-" + r.fundingHex, r.txid)
        assertFalse(r.funded)
        assertEquals(listOf(r.fundingHex), w.noted)
        assertEquals("the second lock gets the next key", 1, engine.create(w, LockUnit.HOURS, 5, 30_000).index)
    }

    @Test
    fun aLockUntilAChosenDateKeepsThatExactTime() = runBlocking {
        val at = t0 + 40 * 86_400 + 12_345
        val r = engine.createAt(w, at, 50_000)
        assertEquals(at, r.locktimeSec)
        assertEquals(listOf(r.fundingHex), chain.broadcasts)
        for (bad in listOf(t0 - 5, t0 + 3_599, t0 + MAX_LOCK_SECS + 1)) {
            try { engine.createAt(w, bad, 50_000); fail("should refuse $bad") } catch (e: LockRefused) { assertNotNull(e.problem) }
        }
        assertEquals("only the good one went out", 1, chain.broadcasts.size)
    }

    @Test
    fun aRefusedLockTouchesNothing() = runBlocking {
        for ((unit, n, amount) in listOf(Triple(LockUnit.HOURS, 0L, 50_000L), Triple(LockUnit.DAYS, 4000L, 50_000L), Triple(LockUnit.DAYS, 1L, 100L), Triple(LockUnit.DAYS, 1L, 2_000_000L))) {
            try { engine.create(w, unit, n, amount); fail("should refuse $unit $n $amount") } catch (e: LockRefused) { assertNotNull(e.problem) }
        }
        assertTrue(w.funded.isEmpty()); assertTrue(chain.broadcasts.isEmpty()); assertTrue(store.all().isEmpty())
        // The app is locked: nothing is signed, nothing saved.
        w.locked = true
        try { engine.create(w, LockUnit.DAYS, 1, 50_000); fail() } catch (e: LockRefused) { assertNull(e.problem) }
        assertTrue(store.all().isEmpty()); assertTrue(chain.broadcasts.isEmpty())
    }

    private suspend fun fundedLock(): LockRecord {
        val r = engine.create(w, LockUnit.HOURS, 2, 50_000)
        chain.outs["${r.txid}:${r.vout}"] = TxOutInfo(50_000, "spk-0-${r.locktimeSec}", 1)
        return engine.refresh(r)
    }

    @Test
    fun seenOnTheChainItIsFundedAndTheSignedTxIsDropped() = runBlocking {
        val r = fundedLock()
        assertTrue(r.funded); assertNull(r.fundingHex)
        assertEquals(LockState.LOCKED, stateOf(r, chain.median))
    }

    @Test
    fun anUnseenFundingIsResentThenGivenUpAfterADay() = runBlocking {
        val r = engine.create(w, LockUnit.HOURS, 2, 50_000)
        chain.broadcasts.clear()
        assertFalse(engine.refresh(r).funded)
        assertEquals("re-sent as it was", listOf(r.fundingHex), chain.broadcasts)
        // A day on, the node still refuses it: the funding can't land, the record goes.
        clock = t0 + 86_401; chain.broadcastError = "missing inputs"
        engine.refresh(r)
        assertNull(store.get(r.id))
    }

    @Test
    fun aFundingTheNodeAlreadyKnowsIsKept() = runBlocking {
        val r = engine.create(w, LockUnit.HOURS, 2, 50_000)
        clock = t0 + 86_401; chain.broadcastError = "txn-already-in-mempool"
        engine.refresh(r)
        assertNotNull(store.get(r.id))
    }

    @Test
    fun noUnlockBeforeTheChainsTime() = runBlocking {
        val r = fundedLock()
        chain.median = r.locktimeSec - 1
        try { engine.unlock(r, w); fail() } catch (_: LockNotYet) {}
        assertTrue(crypto.signed.isEmpty()); assertEquals(1, chain.broadcasts.size) // only the funding
        chain.median = null // the chain's time unknown: not ready either
        try { engine.unlock(r, w); fail() } catch (_: LockNotYet) {}
        assertTrue(crypto.signed.isEmpty())
    }

    @Test
    fun unlockSignsSavesThenBroadcasts() = runBlocking {
        val r = fundedLock()
        chain.median = r.locktimeSec
        var saved: LockRecord? = null
        chain.onBroadcast = { saved = runBlocking { store.get(r.id) } }
        val u = engine.unlock(r, w)
        // BTC unlock ~240 vB at 10 sat/vB.
        assertEquals("0:${r.txid}:${r.vout}:bc1qreceive:2400", crypto.signed.single())
        assertEquals("unlockhex-0-2400", saved!!.unlockHex)
        assertEquals(u.unlockTxid, saved!!.unlockTxid)
        assertEquals(LockState.UNLOCKING, stateOf(u, chain.median))
        assertEquals(listOf("unlockhex-0-2400"), chain.broadcasts.takeLast(1))
        // Confirmed later: the chain no longer lists the coins as unspent, and says they were spent.
        chain.outs.remove("${r.txid}:${r.vout}")
        chain.spent += "${r.txid}:${r.vout}"
        assertTrue(engine.refresh(u).unlocked)
    }

    @Test
    fun aNonFinalRejectionIsJustNotYetAndNothingStaysPending() = runBlocking {
        val r = fundedLock()
        chain.median = r.locktimeSec // our view says ready, the node's own clock disagrees
        chain.broadcastError = "non-final"
        try { engine.unlock(r, w); fail() } catch (_: LockNotYet) {}
        val after = store.get(r.id)!!
        assertNull(after.unlockTxid); assertNull(after.unlockHex)
        chain.broadcastError = "bad-txns-something"
        try { engine.unlock(r, w); fail() } catch (e: LockNotYet) { fail("a different error is not 'not yet'") } catch (_: Exception) {}
        assertNull(store.get(r.id)!!.unlockTxid)
    }

    @Test
    fun anAbsurdFeerateCantEatTheLock() = runBlocking {
        val r = fundedLock()
        chain.median = r.locktimeSec
        chain.feerate = 500 // 240 vB x 500 = 120,000 sat > the lock
        try { engine.unlock(r, w); fail() } catch (e: LockRefused) { assertNull(e.problem) }
        assertTrue(crypto.signed.isEmpty())
    }

    @Test
    fun restoreRebuildsLocksFromHistoryAndIsRepeatable() = runBlocking {
        chain.txs["h1"] = "xx lock:3:1950000000:50000 yy"
        chain.txs["h2"] = "an ordinary send"
        chain.outs["h1:1"] = TxOutInfo(50_000, "spk", 5) // still unspent
        assertEquals(1, engine.restore(w, listOf("h1", "h2")))
        val r = store.all().single()
        assertEquals(3, r.index); assertEquals(1_950_000_000L, r.locktimeSec); assertEquals(50_000L, r.amountSat)
        assertTrue(r.funded); assertFalse(r.unlocked)
        assertEquals("never hands out an index a lock already uses", 4, store.nextIndex("seedA", "btc"))
        assertEquals("a second restore adds nothing", 0, engine.restore(w, listOf("h1", "h2")))
        assertEquals(1, store.all().size)
    }

    @Test
    fun restoreMarksASpentLockUnlocked() = runBlocking {
        chain.txs["h1"] = "lock:0:1950000000:50000"
        chain.spent += "h1:1"
        engine.restore(w, listOf("h1"))
        assertTrue(store.all().single().unlocked)
    }

    // An XBT index answers "spent or unknown" for an output it has not seen in a block, which
    // spendConfirmed reads as spent: a lock still in the mempool must never be shown as opened.
    @Test
    fun aFundingStillInTheMempoolIsNotReadAsOpened() = runBlocking {
        val r = engine.create(w, LockUnit.HOURS, 2, 50_000)
        chain.outs["${r.txid}:${r.vout}"] = TxOutInfo(50_000, "spk", 0) // seen, 0 confirmations
        chain.spent += "${r.txid}:${r.vout}" // what the index says for an unconfirmed output
        val now = engine.refresh(engine.refresh(r)) // the second refresh is the one that asks about a spend
        assertTrue(now.funded)
        assertFalse(now.unlocked)
        assertEquals(LockState.LOCKED, stateOf(now, chain.median))
    }

    @Test
    fun aLockWronglyMarkedOpenWhileItsCoinsAreStillThereIsPutRight() = runBlocking {
        val r = fundedLock()
        val wrong = store.put(r.copy(unlocked = true)).let { r.copy(unlocked = true) }
        chain.spent += "${r.txid}:${r.vout}"
        val now = engine.refresh(wrong)
        assertFalse(now.unlocked)
        assertFalse(store.all().single().unlocked)
    }

    @Test
    fun aRestoredLockWhoseCoinsAreStillThereIsNotOpen() = runBlocking {
        chain.txs["h2"] = "lock:0:1900007200:50000"
        chain.outs["h2:1"] = TxOutInfo(50_000, "spk", 0)
        chain.spent += "h2:1"
        engine.restore(w, listOf("h2"))
        assertFalse(store.all().single().unlocked)
    }

    // The server refuses a funding that pays no service fee: that is final, so the lock is dropped at once and the
    // user is told, instead of the funding being re-sent in silence for a day.
    @Test
    fun aFundingTheServerRefusesForTheServiceFeeIsDroppedAndReported() = runBlocking {
        chain.broadcastError = """{"error":"transaction must pay the service fee: at least 400 sat to bc1q"}"""
        try { engine.create(w, LockUnit.HOURS, 2, 50_000); fail("should report it") } catch (e: Exception) {
            assertTrue(e.message!!.contains("service fee"))
        }
        assertTrue("nothing is kept", store.all().isEmpty())
        assertTrue("and the wallet is not told a payment went out", w.noted.isEmpty())
    }

    @Test
    fun aTimeoutOnTheFundingStillKeepsTheLockToRetry() = runBlocking {
        chain.broadcastError = "timeout"
        val r = engine.create(w, LockUnit.HOURS, 2, 50_000)
        assertEquals(1, store.all().size)
        assertFalse(r.funded)
    }

    @Test
    fun aResentFundingTheServerRefusesForTheServiceFeeIsDropped() = runBlocking {
        val r = engine.create(w, LockUnit.HOURS, 2, 50_000)
        chain.broadcastError = "HTTP 402: transaction must pay the service fee"
        engine.refresh(r)
        assertTrue(store.all().isEmpty())
    }

    @Test
    fun aFundingIsMarkedSentOnlyOnceTheBroadcastWentOut() = runBlocking {
        val ok = engine.create(w, LockUnit.HOURS, 2, 50_000)
        assertTrue(ok.sent)
        assertTrue(store.get(ok.id)!!.sent)
        chain.broadcastError = "timeout"
        val late = engine.create(w, LockUnit.HOURS, 3, 40_000)
        assertFalse("a timeout is not known to have gone out", late.sent)
        assertFalse(store.get(late.id)!!.sent)
        // Re-sent and accepted by a later refresh: now it is.
        chain.broadcastError = null
        engine.refresh(late)
        assertTrue(store.get(late.id)!!.sent)
    }

    @Test
    fun aFundingTheNetworkAlreadyHasCountsAsSent() = runBlocking {
        chain.broadcastError = "timeout"
        val r = engine.create(w, LockUnit.HOURS, 2, 50_000)
        chain.broadcastError = "txn-already-in-mempool"
        assertTrue(engine.refresh(r).sent)
    }
}
