package com.fortis.wallet.data

/** One JSON string, read and atomically rewritten. DataStore on the phone; an in-memory string in JVM tests. */
interface JsonBlob {
    suspend fun read(): String?
    suspend fun update(f: (String?) -> String)
}
