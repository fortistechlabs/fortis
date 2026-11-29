package com.fortis.wallet.lock

/**
 * Timelocks ("Lock"): coins on-chain that nobody can spend until a time, enforced by Script (see
 * `wallet_core::timelock`). This file is the rules the screens and the view model share; nothing here
 * touches the network or a key.
 */

/** The shortest lock: the chain's clock is only good to about an hour, so a shorter one means nothing. */
const val MIN_LOCK_SECS = 3_600L

/** The longest lock, 10 years. */
const val MAX_LOCK_SECS = 3_650L * 86_400

/** Weeks are 7 days, months 30 and years 365: the review screen always shows the exact date they come to. */
enum class LockUnit(val secs: Long) { HOURS(3_600), DAYS(86_400), WEEKS(7 * 86_400L), MONTHS(30 * 86_400L), YEARS(365 * 86_400L) }

/** Why a lock can't be made as asked. */
enum class LockProblem { TOO_SHORT, TOO_LONG, AMOUNT_TOO_SMALL, NOT_ENOUGH }

/** The smallest amount a lock may hold (the core's `MIN_LOCK_SAT`; kept here so screens and tests need no native library). */
const val MIN_LOCK_SAT = 20_000L

/** What is wrong with locking [amountSat] (of [availableSat]) for [n] [unit]s, or null when it is fine. */
fun lockProblem(unit: LockUnit, n: Long, amountSat: Long, availableSat: Long): LockProblem? {
    if (n <= 0) return LockProblem.TOO_SHORT
    if (n > MAX_LOCK_SECS / unit.secs) return LockProblem.TOO_LONG // also keeps the product below from overflowing
    if (unit.secs * n < MIN_LOCK_SECS) return LockProblem.TOO_SHORT
    if (amountSat < MIN_LOCK_SAT) return LockProblem.AMOUNT_TOO_SMALL
    if (amountSat > availableSat) return LockProblem.NOT_ENOUGH
    return null
}

/** What is wrong with locking [amountSat] (of [availableSat]) until the unix time [locktimeSec] (a chosen date), seen from [nowSec]. */
fun lockProblemAt(locktimeSec: Long, nowSec: Long, amountSat: Long, availableSat: Long): LockProblem? {
    val ahead = locktimeSec - nowSec
    if (ahead < MIN_LOCK_SECS) return LockProblem.TOO_SHORT
    if (ahead > MAX_LOCK_SECS) return LockProblem.TOO_LONG
    if (amountSat < MIN_LOCK_SAT) return LockProblem.AMOUNT_TOO_SMALL
    if (amountSat > availableSat) return LockProblem.NOT_ENOUGH
    return null
}

/** The unix time a lock made at [nowSec] for [n] [unit]s opens at. */
fun lockTimeFor(nowSec: Long, unit: LockUnit, n: Long): Long = nowSec + unit.secs * n

enum class LockState {
    /** Paid, not yet seen on the chain. */
    FUNDING,
    LOCKED,
    /** The chain's time has passed the unlock time: it can be unlocked now. */
    READY,
    /** The unlock transaction is out, not yet confirmed. */
    UNLOCKING,
    UNLOCKED,
}

/**
 * One lock on this phone. A cache: it can always be rebuilt from the wallet's history (the funding transaction
 * carries a marker), so losing it loses nothing.
 */
data class LockRecord(
    val id: String,
    val walletId: String,
    val chain: String,
    /** The seed's master fingerprint: lock key indices count up per seed and chain. */
    val seed: String,
    val index: Int,
    val locktimeSec: Long,
    val amountSat: Long,
    val txid: String,
    val vout: Int,
    /** The funding is on the chain (or at least seen). */
    val funded: Boolean = false,
    /** The signed funding tx, saved before it is broadcast so it can be re-sent as it was. */
    val fundingHex: String? = null,
    val unlockTxid: String? = null,
    /** The signed unlock tx, kept so it can be re-sent. */
    val unlockHex: String? = null,
    /** The unlock is confirmed. */
    val unlocked: Boolean = false,
    val createdAt: Long = 0,
) {
    /** Never prints a signed transaction (records end up in logs and crash reports). */
    override fun toString(): String =
        "LockRecord(id=$id, chain=$chain, index=$index, locktime=$locktimeSec, amount=$amountSat, state=${if (unlocked) "unlocked" else "open"})"
}

/** Where [r] is, by the chain's median time [medianTime] (never the phone's clock); null when it is not known. */
fun stateOf(r: LockRecord, medianTime: Long?): LockState = when {
    r.unlocked -> LockState.UNLOCKED
    r.unlockTxid != null -> LockState.UNLOCKING
    !r.funded -> LockState.FUNDING
    medianTime != null && medianTime >= r.locktimeSec -> LockState.READY
    else -> LockState.LOCKED
}

/** Soonest unlock first; finished locks last. */
fun sortedForList(all: List<LockRecord>): List<LockRecord> =
    all.sortedWith(compareBy<LockRecord>({ it.unlocked }, { it.locktimeSec }, { it.createdAt }))

/** What a wallet has locked, for its balance card. */
data class LockSummary(
    /** Coins still locked: seen or not yet seen on the chain, locked or ready to open (not ones on their way back). */
    val lockedSat: Long,
    val count: Int,
    /** The earliest unlock time among those not yet open, or null when every one is. */
    val nextUnlockSec: Long?,
    /** How many can be unlocked now (by the chain's time). */
    val readyCount: Int,
)

/** The summary of [all] (one wallet's locks) by the chain's median time [medianTime]; null when nothing is locked. */
fun lockSummary(all: List<LockRecord>, medianTime: Long?): LockSummary? {
    val held = all.filter { stateOf(it, medianTime) in setOf(LockState.FUNDING, LockState.LOCKED, LockState.READY) }
    if (held.isEmpty()) return null
    val notOpen = held.filter { stateOf(it, medianTime) != LockState.READY }
    return LockSummary(
        lockedSat = held.sumOf { it.amountSat },
        count = held.size,
        nextUnlockSec = notOpen.minOfOrNull { it.locktimeSec },
        readyCount = held.size - notOpen.size,
    )
}

/** The lock whose funding transaction is [txid], for labelling a history row. */
fun lockFundedBy(all: List<LockRecord>, txid: String): LockRecord? = all.firstOrNull { it.txid == txid }

/** The lock whose unlock transaction is [txid]. */
fun lockOpenedBy(all: List<LockRecord>, txid: String): LockRecord? = all.firstOrNull { it.unlockTxid == txid }

/** How long after a failed automatic unlock the next try waits. */
const val AUTO_UNLOCK_RETRY_SECS = 300L

/** Whether [r] should be opened by itself now: ready by the chain's time, not already opened or opening,
 *  and not tried within the last [AUTO_UNLOCK_RETRY_SECS] ([lastTryAt], unix seconds). */
fun shouldAutoUnlock(r: LockRecord, medianTime: Long?, lastTryAt: Long?, nowSec: Long): Boolean =
    stateOf(r, medianTime) == LockState.READY && (lastTryAt == null || nowSec - lastTryAt >= AUTO_UNLOCK_RETRY_SECS)
