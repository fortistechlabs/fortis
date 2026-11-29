package com.fortis.wallet.lock

import com.fortis.wallet.swap.MemoryBlob
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Lock feature's rules: how long, how much, what state a lock is in, and what the phone keeps. */
class LockLogicTest {
    private val now = 1_900_000_000L

    private fun rec(
        id: String = "a", locktime: Long = now + 7200, index: Int = 0, funded: Boolean = true,
        unlockTxid: String? = null, unlocked: Boolean = false, chain: String = "btc", seed: String = "s",
    ) = LockRecord(
        id = id, walletId = "w", chain = chain, seed = seed, index = index, locktimeSec = locktime,
        amountSat = 50_000, txid = "ab".repeat(32), vout = 1, funded = funded, unlockTxid = unlockTxid,
        unlocked = unlocked, createdAt = now,
    )

    @Test
    fun durationBounds() {
        assertEquals(LockProblem.TOO_SHORT, lockProblem(LockUnit.HOURS, 0, 50_000, 100_000))
        assertEquals(LockProblem.TOO_SHORT, lockProblem(LockUnit.HOURS, -3, 50_000, 100_000))
        assertNull(lockProblem(LockUnit.HOURS, 1, 50_000, 100_000))
        assertNull(lockProblem(LockUnit.DAYS, 3650, 50_000, 100_000))
        assertEquals(LockProblem.TOO_LONG, lockProblem(LockUnit.DAYS, 3651, 50_000, 100_000))
        assertEquals(LockProblem.TOO_LONG, lockProblem(LockUnit.HOURS, 87_601, 50_000, 100_000))
        assertNull(lockProblem(LockUnit.HOURS, 87_600, 50_000, 100_000))
        // A number big enough to overflow a Long when multiplied is simply too long.
        assertEquals(LockProblem.TOO_LONG, lockProblem(LockUnit.DAYS, Long.MAX_VALUE, 50_000, 100_000))
    }

    @Test
    fun calendarUnitsAreWholeDaysAndKeepTheTenYearLimit() {
        assertEquals(7 * 86_400L, LockUnit.WEEKS.secs)
        assertEquals(30 * 86_400L, LockUnit.MONTHS.secs)
        assertEquals(365 * 86_400L, LockUnit.YEARS.secs)
        assertNull(lockProblem(LockUnit.WEEKS, 1, 50_000, 100_000))
        assertNull(lockProblem(LockUnit.MONTHS, 121, 50_000, 100_000))
        assertEquals(LockProblem.TOO_LONG, lockProblem(LockUnit.MONTHS, 122, 50_000, 100_000))
        assertNull(lockProblem(LockUnit.YEARS, 10, 50_000, 100_000))
        assertEquals(LockProblem.TOO_LONG, lockProblem(LockUnit.YEARS, 11, 50_000, 100_000))
        assertEquals(LockProblem.TOO_SHORT, lockProblem(LockUnit.YEARS, 0, 50_000, 100_000))
        assertEquals(now + 2 * 30 * 86_400L, lockTimeFor(now, LockUnit.MONTHS, 2))
    }

    @Test
    fun aChosenDateIsCheckedLikeADuration() {
        assertEquals(LockProblem.TOO_SHORT, lockProblemAt(now + 3_599, now, 50_000, 100_000))
        assertEquals("a date in the past", LockProblem.TOO_SHORT, lockProblemAt(now - 86_400, now, 50_000, 100_000))
        assertNull(lockProblemAt(now + 3_600, now, 50_000, 100_000))
        assertNull(lockProblemAt(now + MAX_LOCK_SECS, now, 50_000, 100_000))
        assertEquals(LockProblem.TOO_LONG, lockProblemAt(now + MAX_LOCK_SECS + 1, now, 50_000, 100_000))
        assertEquals(LockProblem.AMOUNT_TOO_SMALL, lockProblemAt(now + 7_200, now, 19_999, 100_000))
        assertEquals(LockProblem.NOT_ENOUGH, lockProblemAt(now + 7_200, now, 100_001, 100_000))
    }

    @Test
    fun amountBounds() {
        assertEquals(LockProblem.AMOUNT_TOO_SMALL, lockProblem(LockUnit.DAYS, 1, 19_999, 100_000))
        assertNull(lockProblem(LockUnit.DAYS, 1, 20_000, 100_000))
        assertEquals(LockProblem.NOT_ENOUGH, lockProblem(LockUnit.DAYS, 1, 100_001, 100_000))
        assertNull(lockProblem(LockUnit.DAYS, 1, 100_000, 100_000))
    }

    @Test
    fun theUnlockTimeIsNowPlusTheDuration() {
        assertEquals(now + 3 * 3600, lockTimeFor(now, LockUnit.HOURS, 3))
        assertEquals(now + 2 * 86_400, lockTimeFor(now, LockUnit.DAYS, 2))
    }

    @Test
    fun stateFollowsTheChainsClockNotThePhones() {
        val r = rec(locktime = now + 7200)
        assertEquals(LockState.LOCKED, stateOf(r, medianTime = now))
        assertEquals(LockState.LOCKED, stateOf(r, medianTime = now + 7199))
        assertEquals("the same second counts", LockState.READY, stateOf(r, medianTime = now + 7200))
        assertEquals(LockState.READY, stateOf(r, medianTime = now + 9999))
        // Never ready without the chain's own time.
        assertEquals(LockState.LOCKED, stateOf(r, medianTime = null))
    }

    @Test
    fun fundingUnlockingAndUnlockedComeFirst() {
        assertEquals(LockState.FUNDING, stateOf(rec(funded = false), medianTime = now + 99_999))
        assertEquals(LockState.UNLOCKING, stateOf(rec(unlockTxid = "t"), medianTime = now + 99_999))
        assertEquals(LockState.UNLOCKED, stateOf(rec(unlockTxid = "t", unlocked = true), medianTime = null))
    }

    @Test
    fun theListShowsTheSoonestUnlockFirstAndFinishedLast() {
        val list = listOf(
            rec("done", locktime = now - 10, unlockTxid = "t", unlocked = true),
            rec("late", locktime = now + 9000), rec("soon", locktime = now + 100),
        )
        assertEquals(listOf("soon", "late", "done"), sortedForList(list).map { it.id })
    }

    @Test
    fun recordSurvivesTheStoreAndNeverShowsItsSecrets() = runBlocking {
        val store = LockStore(MemoryBlob())
        val r = rec(id = "x", unlockTxid = "u").copy(fundingHex = "0200ff")
        store.put(r)
        assertEquals(r, store.get("x"))
        store.put(r.copy(unlocked = true))
        assertEquals(1, store.all().size)
        assertTrue(store.get("x")!!.unlocked)
        assertTrue("a signed tx is not for logs", "0200ff" !in r.toString())
        store.delete("x")
        assertNull(store.get("x"))
    }

    @Test
    fun lockKeyIndicesCountUpPerSeedAndChainAndAreNeverReused() = runBlocking {
        val s = LockStore(MemoryBlob())
        assertEquals(listOf(0, 1, 2), List(3) { s.nextIndex("seedA", "btc") })
        assertEquals(0, s.nextIndex("seedA", "xbt"))
        assertEquals(0, s.nextIndex("seedB", "btc"))
        s.bumpIndex("seedA", "btc", 7)
        assertEquals(8, s.nextIndex("seedA", "btc"))
        s.bumpIndex("seedA", "btc", 2) // never back
        assertEquals(9, s.nextIndex("seedA", "btc"))
        s.put(rec("r", index = 20, seed = "seedA"))
        assertEquals("an index a record holds is skipped", 21, s.nextIndex("seedA", "btc"))
    }

    @Test
    fun theSummaryCountsWhatIsStillLockedAndSaysWhenTheNextOpens() {
        assertNull("no locks, no line", lockSummary(emptyList(), now))
        assertNull(lockSummary(listOf(rec("done", unlockTxid = "t", unlocked = true)), now))
        val s = lockSummary(
            listOf(
                rec("a", locktime = now + 9_000).copy(amountSat = 30_000),
                rec("b", locktime = now + 100).copy(amountSat = 20_000),
                rec("gone", unlockTxid = "t", unlocked = true).copy(amountSat = 99_999), // not locked any more
                rec("out", unlockTxid = "t").copy(amountSat = 77_777), // on its way back: not locked either
            ),
            medianTime = now,
        )!!
        assertEquals(50_000L, s.lockedSat)
        assertEquals(2, s.count)
        assertEquals(now + 100, s.nextUnlockSec)
        assertEquals(0, s.readyCount)
    }

    @Test
    fun anOpenLockIsReadyNotNext() {
        val s = lockSummary(listOf(rec("a", locktime = now - 5).copy(amountSat = 20_000), rec("b", locktime = now + 500).copy(amountSat = 30_000)), now)!!
        assertEquals(50_000L, s.lockedSat)
        assertEquals(1, s.readyCount)
        assertEquals("the next one still to open", now + 500, s.nextUnlockSec)
        // With the chain's time unknown nothing is ready, and the earliest time is the next.
        val u = lockSummary(listOf(rec("a", locktime = now - 5)), null)!!
        assertEquals(0, u.readyCount); assertEquals(now - 5, u.nextUnlockSec)
        // A funding not yet seen still counts (the coins already left the wallet).
        assertEquals(20_000L, lockSummary(listOf(rec("f", funded = false).copy(amountSat = 20_000)), now)!!.lockedSat)
    }

    @Test
    fun historyRowsFindTheirLock() {
        val a = rec("a").copy(txid = "fund1", unlockTxid = null)
        val b = rec("b").copy(txid = "fund2", unlockTxid = "unl2", unlocked = true)
        assertEquals(a, lockFundedBy(listOf(a, b), "fund1"))
        assertEquals(b, lockFundedBy(listOf(a, b), "fund2"))
        assertNull(lockFundedBy(listOf(a, b), "other"))
        assertEquals(b, lockOpenedBy(listOf(a, b), "unl2"))
        assertNull(lockOpenedBy(listOf(a, b), "fund1"))
    }

    @Test
    fun autoUnlockOnlyFiresForAReadyLockAndNotTwiceInARow() {
        val ready = rec("r", locktime = now - 10)
        assertTrue(shouldAutoUnlock(ready, medianTime = now, lastTryAt = null, nowSec = now))
        assertFalse("chain time not there yet", shouldAutoUnlock(rec("l", locktime = now + 10), now, null, now))
        assertFalse("chain time unknown", shouldAutoUnlock(ready, null, null, now))
        assertFalse("already unlocking", shouldAutoUnlock(ready.copy(unlockTxid = "t"), now, null, now))
        assertFalse("already open", shouldAutoUnlock(ready.copy(unlockTxid = "t", unlocked = true), now, null, now))
        assertFalse("not yet seen on the chain", shouldAutoUnlock(ready.copy(funded = false), now, null, now))
        // A failed try waits five minutes before the next.
        assertFalse(shouldAutoUnlock(ready, now, lastTryAt = now - 299, nowSec = now))
        assertTrue(shouldAutoUnlock(ready, now, lastTryAt = now - 300, nowSec = now))
    }

    @Test
    fun theAutoUnlockSettingIsOnByDefaultAndSticks() = runBlocking {
        val blob = MemoryBlob()
        assertTrue(LockStore(blob).autoUnlock())
        LockStore(blob).setAutoUnlock(false)
        assertFalse(LockStore(blob).autoUnlock())
        LockStore(blob).put(rec("x"))
        assertFalse("saving a lock doesn't reset it", LockStore(blob).autoUnlock())
        LockStore(blob).setAutoUnlock(true)
        assertTrue(LockStore(blob).autoUnlock())
    }
}
