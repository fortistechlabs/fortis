package com.fortis.wallet.lock

import com.fortis.wallet.data.ChainWatch

/** What a lock's funding must pay: its P2WSH address and the recovery marker its `OP_RETURN` carries. */
data class LockSpec(val address: String, val scriptPubkeyHex: String, val markerHex: String)

/** A lock found in a transaction of the wallet's history. */
data class FoundLock(val index: Int, val vout: Int, val locktime: Long, val amountSat: Long)

/** The native crypto the engine needs, behind an interface so the flows are testable without the library. */
interface LockCrypto {
    fun spec(chain: String, index: Int, locktime: Long, amountSat: Long): LockSpec
    fun signUnlock(chain: String, index: Int, locktime: Long, amountSat: Long, txid: String, vout: Int, toAddress: String, feeSat: Long): String
    fun txid(hex: String): String
    fun outputIndex(txHex: String, spkHex: String): Int?
    fun findLocks(chain: String, txHex: String): List<FoundLock>
    fun details(chain: String, index: Int, locktime: Long, amountSat: Long): LockDetails
}

/** The wallet a lock is made from. */
interface LockWallet {
    val walletId: String
    val chain: String
    /** The seed's master fingerprint (lock key indices count up per seed). */
    val seed: String
    suspend fun availableSat(): Long
    /** A signed transaction paying [amountSat] to [spec] with its marker, or null while the app is locked. */
    suspend fun signFunding(spec: LockSpec, amountSat: Long): String?
    suspend fun receiveAddress(): String
    /** The funding went out: show it in the history at once, mark its coins spent. */
    suspend fun sent(hex: String)
}

/** The lock can't be made or unlocked as asked ([problem] says why, or null for another reason, see the message). */
class LockRefused(val problem: LockProblem?, message: String) : Exception(message)

/** The chain's clock hasn't reached the unlock time yet. */
class LockNotYet : Exception("not yet")

/** Roughly what an unlock weighs: BTC's carries the 100-byte replay guard output. */
internal fun unlockVsize(chain: String) = if (chain == "btc") 240L else 130L

private const val GIVE_UP_AFTER_SECS = 86_400L

/**
 * Making, following and opening locks. The order matters and is the point: a lock is saved (with its signed
 * funding) before anything is broadcast, so a crash or lost answer can never lose track of coins; the
 * unlock is saved before it is broadcast for the same reason.
 */
class LockEngine(
    private val store: LockStore,
    private val chain: ChainWatch,
    private val crypto: LockCrypto,
    private val now: () -> Long,
) {
    suspend fun medianTime(chainName: String): Long? = chain.medianTime(chainName)

    /** The chain's last 11 block times, newest first, or null. */
    suspend fun blockTimes(chainName: String): List<Long>? = chain.blockTimes(chainName)

    /** Locks [amountSat] for [n] [unit]s from now. */
    suspend fun create(w: LockWallet, unit: LockUnit, n: Long, amountSat: Long): LockRecord {
        lockProblem(unit, n, amountSat, w.availableSat())?.let { throw LockRefused(it, it.name) }
        return createAt(w, lockTimeFor(now(), unit, n), amountSat)
    }

    /** Locks [amountSat] until the unix time [locktime] (a date the user chose). */
    suspend fun createAt(w: LockWallet, locktime: Long, amountSat: Long): LockRecord {
        lockProblemAt(locktime, now(), amountSat, w.availableSat())?.let { throw LockRefused(it, it.name) }
        val index = store.nextIndex(w.seed, w.chain)
        val spec = crypto.spec(w.chain, index, locktime, amountSat)
        val hex = w.signFunding(spec, amountSat) ?: throw LockRefused(null, "locked")
        val txid = crypto.txid(hex)
        val vout = crypto.outputIndex(hex, spec.scriptPubkeyHex) ?: error("the funding does not pay the lock")
        val rec = LockRecord(
            id = "$txid:$vout", walletId = w.walletId, chain = w.chain, seed = w.seed, index = index,
            locktimeSec = locktime, amountSat = amountSat, txid = txid, vout = vout, fundingHex = hex, createdAt = now(),
        )
        store.put(rec) // before the broadcast
        try {
            chain.broadcast(w.chain, hex)
        } catch (e: Exception) {
            // The server refusing it for the service fee is final: nothing went out, so the lock is dropped now and
            // the user told. Anything else is not necessarily lost (a timeout may hide a success): [refresh]
            // re-sends it and decides.
            if (refusedForServiceFee(e)) {
                store.delete(rec.id)
                throw e
            }
            return rec
        }
        w.sent(hex)
        return save(rec.copy(sent = true))
    }

    /** Brings [r] up to date with the chain; returns the new record (or [r] unchanged). */
    suspend fun refresh(r: LockRecord): LockRecord {
        // Coins that are still there (unspent, even if unconfirmed) are not opened. A chain server can answer
        // "spent or unknown" for an output it has not seen in a block, which must never read as opened.
        val stillThere = chain.txout(r.chain, r.txid, r.vout) != null
        if (r.unlocked) return if (stillThere) save(r.copy(unlocked = false)) else r
        if (!r.funded) {
            val out = chain.txout(r.chain, r.txid, r.vout)
            if (out != null) return save(r.copy(funded = true, fundingHex = null))
            val hex = r.fundingHex ?: return r
            try {
                chain.broadcast(r.chain, hex)
                return save(r.copy(sent = true))
            } catch (e: Exception) {
                val known = e.message.orEmpty().contains("already", ignoreCase = true) || e.message.orEmpty().contains("known", ignoreCase = true)
                if (known) return save(r.copy(sent = true)) // the network already has it
                if (refusedForServiceFee(e) || (!known && now() - r.createdAt > GIVE_UP_AFTER_SECS)) store.delete(r.id)
            }
            return r
        }
        if (!stillThere && chain.spendConfirmed(r.chain, r.txid, r.vout)) return save(r.copy(unlocked = true, unlockHex = null))
        return r
    }

    /** Opens [r] to a fresh receive address of [w]. [LockNotYet] when the chain's time is short of it. */
    suspend fun unlock(r: LockRecord, w: LockWallet): LockRecord {
        val median = chain.medianTime(r.chain)
        if (stateOf(r, median) != LockState.READY) throw LockNotYet()
        val rate = chain.feerates(r.chain).firstOrNull() ?: throw LockRefused(null, "no fee estimate")
        val fee = rate * unlockVsize(r.chain)
        if (fee * 2 > r.amountSat) throw LockRefused(null, "fee too high")
        val hex = crypto.signUnlock(r.chain, r.index, r.locktimeSec, r.amountSat, r.txid, r.vout, w.receiveAddress(), fee)
        val pending = save(r.copy(unlockTxid = crypto.txid(hex), unlockHex = hex)) // before the broadcast
        try {
            chain.broadcast(r.chain, hex)
        } catch (e: Exception) {
            val msg = e.message.orEmpty()
            if (msg.contains("already", ignoreCase = true)) return pending // it is out
            save(r.copy(unlockTxid = null, unlockHex = null)) // nothing went out
            if (msg.contains("non-final", ignoreCase = true) || msg.contains("nonfinal", ignoreCase = true)) throw LockNotYet()
            throw e
        }
        w.sent(hex)
        return pending
    }

    /** Rebuilds the locks funded by the wallet's history transactions [txids] (a restore, or a second phone).
     *  Returns how many were new. */
    suspend fun restore(w: LockWallet, txids: List<String>): Int {
        var added = 0
        for (txid in txids) {
            val hex = chain.txHex(w.chain, txid) ?: continue
            for (f in crypto.findLocks(w.chain, hex)) {
                val id = "$txid:${f.vout}"
                store.bumpIndex(w.seed, w.chain, f.index)
                if (store.get(id) != null) continue
                val spent = chain.txout(w.chain, txid, f.vout) == null && chain.spendConfirmed(w.chain, txid, f.vout)
                store.put(
                    LockRecord(
                        id = id, walletId = w.walletId, chain = w.chain, seed = w.seed, index = f.index, locktimeSec = f.locktime,
                        amountSat = f.amountSat, txid = txid, vout = f.vout, funded = true, unlocked = spent, createdAt = now(),
                    ),
                )
                added++
            }
        }
        return added
    }

    /** The hosted server refuses a funding that pays no service fee: no retry will change that. */
    private fun refusedForServiceFee(e: Exception): Boolean = e.message.orEmpty().contains("service fee", ignoreCase = true)

    private suspend fun save(r: LockRecord): LockRecord = r.also { store.put(it) }
}
