package com.fortis.wallet.lock

import com.fortis.wallet.data.BroadcastRefused
import com.fortis.wallet.data.BroadcastUnanswered
import com.fortis.wallet.data.BroadcastUnpaid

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
    /** The funding broadcast went out (the server took it). Until then the coins are still in the wallet. */
    val sent: Boolean = false,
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
    // A funding counts once it went out (its coins have left the wallet); one that has not is not locked.
    val held = all.filter {
        when (stateOf(it, medianTime)) {
            LockState.FUNDING -> it.sent
            LockState.LOCKED, LockState.READY -> true
            else -> false
        }
    }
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

/** How many of the chain's last 11 block times a lock needs at or after its unlock time: the chain's clock is the
 *  median of those 11, so it passes the unlock time once the 6th-newest block does. */
const val BLOCKS_TO_OPEN = 6

/**
 * How far a lock is from opening: of the last 11 blocks ([timesNewestFirst], their times), how many are stamped at or
 * after [locktime], at most [BLOCKS_TO_OPEN]. At [BLOCKS_TO_OPEN] the chain's median time has reached the lock's, which
 * is exactly when it opens (a median of 11 is at least [locktime] iff at least 6 of them are).
 */
fun blocksTowardOpen(timesNewestFirst: List<Long>, locktime: Long): Int =
    minOf(BLOCKS_TO_OPEN, timesNewestFirst.take(11).count { it >= locktime })

/** The service fee a Send adds as an extra output (the hosted server refuses a broadcast without it): the
 *  percentage ([bps], at most 10%) of [amount], at least [floorSat], at most [capSat] (0 = no cap). */
fun serviceFeeSat(amount: Long, bps: Int, floorSat: Long, capSat: Long): Long {
    val pct = amount * minOf(bps, 1_000).toLong() / 10_000
    val fee = maxOf(pct, floorSat)
    return if (capSat > 0) minOf(fee, capSat) else fee
}

/** A fee reserve for funding a lock from [coins] inputs (the lock, its marker, a change output and, with
 *  [serviceOutput], the service-fee output): what is held back from the chosen coins for the network fee. A little
 *  over the real fee; whatever is not spent comes back as change. */
fun lockFeeReserve(coins: Int, feerateSatVb: Long, chain: String, serviceOutput: Boolean = false): Long =
    (11L + 68L * coins + 43 + (if (chain == "btc") 111 else 19) + 31 + (if (serviceOutput) 31 else 0)) * feerateSatVb

/** What a lock holds when it takes [coins] chosen coins worth [totalSat]: the most that, with the service fee
 *  and the network fee reserve, the coins can pay (never below 0). */
fun lockAmountFromCoins(totalSat: Long, coins: Int, feerateSatVb: Long, chain: String, bps: Int = 0, floorSat: Long = 0, capSat: Long = 0): Long {
    val priced = bps > 0 || floorSat > 0
    val avail = totalSat - lockFeeReserve(coins, feerateSatVb, chain, priced)
    if (avail <= 0) return 0L
    var lo = 0L; var hi = avail
    while (lo < hi) { // the largest amount whose service fee still fits beside it
        val mid = (lo + hi + 1) / 2
        if (mid + serviceFeeSat(mid, bps, floorSat, capSat) <= avail) lo = mid else hi = mid - 1
    }
    return lo
}

/** How a lock error is shown: never as a server's raw reply. */
enum class LockErrorKind { SERVICE_FEE, GENERIC, AS_IS }

/** What kind of message [raw] is: the service-fee refusal, any other server reply (JSON or empty: shown generically),
 *  or a short message of our own (shown as it is). */
fun lockErrorKind(raw: String?): LockErrorKind {
    val m = raw?.trim().orEmpty()
    return when {
        m.contains("service fee", ignoreCase = true) -> LockErrorKind.SERVICE_FEE
        m.isEmpty() || m.startsWith("{") || m.startsWith("[") || m.contains("\"error\"") -> LockErrorKind.GENERIC
        else -> LockErrorKind.AS_IS
    }
}

/** [lockErrorKind] of a failure. What a failed broadcast says is the server's text, no longer in its JSON. */
fun lockErrorKind(e: Throwable): LockErrorKind {
    val kind = lockErrorKind(e.message)
    val broadcast = e is BroadcastRefused || e is BroadcastUnpaid || e is BroadcastUnanswered
    return if (broadcast && kind != LockErrorKind.SERVICE_FEE) LockErrorKind.GENERIC else kind
}
