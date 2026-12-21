package com.fortis.wallet.lock

import com.fortis.wallet.data.JsonBlob

/** An in-memory [JsonBlob] for the lock store's JVM tests. */
class MemoryBlob : JsonBlob {
    private var v: String? = null
    override suspend fun read(): String? = synchronized(this) { v }
    override suspend fun update(f: (String?) -> String) = synchronized(this) { v = f(v) }
}
