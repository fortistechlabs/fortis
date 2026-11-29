package com.fortis.wallet.lock

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.fortis.wallet.data.SwapBlob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

private val Context.lockData by preferencesDataStore("fortis_locks")

private class LockBlob(private val ctx: Context) : SwapBlob {
    private val key = stringPreferencesKey("locks")
    override suspend fun read(): String? = ctx.lockData.data.first()[key]
    override suspend fun update(f: (String?) -> String) {
        ctx.lockData.edit { it[key] = f(it[key]) }
    }
}

private fun JSONObject.str(k: String): String? = if (has(k) && !isNull(k)) getString(k) else null

private fun LockRecord.toJson() = JSONObject().apply {
    put("id", id); put("wallet_id", walletId); put("chain", chain); put("seed", seed); put("index", index)
    put("locktime", locktimeSec); put("amount_sat", amountSat); put("txid", txid); put("vout", vout)
    put("funded", funded); put("sent", sent); put("unlocked", unlocked); put("created_at", createdAt)
    fundingHex?.let { put("funding_hex", it) }
    unlockTxid?.let { put("unlock_txid", it) }
    unlockHex?.let { put("unlock_hex", it) }
}

private fun lockFromJson(o: JSONObject) = LockRecord(
    id = o.getString("id"), walletId = o.getString("wallet_id"), chain = o.getString("chain"),
    seed = o.getString("seed"), index = o.getInt("index"), locktimeSec = o.getLong("locktime"),
    amountSat = o.getLong("amount_sat"), txid = o.getString("txid"), vout = o.getInt("vout"),
    funded = o.optBoolean("funded", false), sent = o.optBoolean("sent", false), fundingHex = o.str("funding_hex"),
    unlockTxid = o.str("unlock_txid"), unlockHex = o.str("unlock_hex"),
    unlocked = o.optBoolean("unlocked", false), createdAt = o.optLong("created_at", 0),
)

/**
 * The locks on this phone, as one JSON document: `{"records":[…], "lock_next":{"seed|chain": next index}}`.
 * Lock key indices count up per seed and chain and are never handed out twice.
 */
class LockStore(private val blob: SwapBlob) {
    constructor(ctx: Context) : this(LockBlob(ctx.applicationContext))

    private val mutex = Mutex()

    private fun parse(raw: String?): JSONObject = raw?.let { runCatching { JSONObject(it) }.getOrNull() } ?: JSONObject()

    private fun records(doc: JSONObject): List<LockRecord> {
        val arr = doc.optJSONArray("records") ?: return emptyList()
        return (0 until arr.length()).map { lockFromJson(arr.getJSONObject(it)) }
    }

    private suspend fun edit(f: (JSONObject) -> Unit) = mutex.withLock { blob.update { raw -> parse(raw).also(f).toString() } }

    suspend fun all(): List<LockRecord> = records(parse(blob.read()))

    suspend fun get(id: String): LockRecord? = all().firstOrNull { it.id == id }

    /** Insert or replace by id. */
    suspend fun put(r: LockRecord) = edit { doc ->
        val list = records(doc).filter { it.id != r.id } + r
        doc.put("records", JSONArray().apply { list.forEach { put(it.toJson()) } })
    }

    suspend fun delete(id: String) = edit { doc ->
        doc.put("records", JSONArray().apply { records(doc).filter { it.id != id }.forEach { put(it.toJson()) } })
    }

    /** Whether ready locks open by themselves while the wallet is open (on unless the user turned it off). */
    suspend fun autoUnlock(): Boolean = parse(blob.read()).optBoolean("auto_unlock", true)

    suspend fun setAutoUnlock(on: Boolean) = edit { it.put("auto_unlock", on) }

    private fun counterKey(seed: String, chain: String) = "$seed|$chain"

    /** The next unused lock key index for this seed and chain; counts up, skips any a record holds. */
    suspend fun nextIndex(seed: String, chain: String): Int {
        var out = 0
        edit { doc ->
            val next = doc.optJSONObject("lock_next") ?: JSONObject().also { doc.put("lock_next", it) }
            val held = records(doc).filter { it.seed == seed && it.chain == chain }.maxOfOrNull { it.index + 1 } ?: 0
            out = maxOf(next.optInt(counterKey(seed, chain), 0), held)
            next.put(counterKey(seed, chain), out + 1)
        }
        return out
    }

    /** Never hand out an index at or below [index] again (a restore found a lock there). */
    suspend fun bumpIndex(seed: String, chain: String, index: Int) = edit { doc ->
        val next = doc.optJSONObject("lock_next") ?: JSONObject().also { doc.put("lock_next", it) }
        next.put(counterKey(seed, chain), maxOf(next.optInt(counterKey(seed, chain), 0), index + 1))
    }
}
