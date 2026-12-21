package com.fortis.wallet.data

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import org.json.JSONObject

// The install's edge token. It lives in the DataStore and JSON document the retired swap store
// used, so a token minted before swaps were removed keeps working. Other keys in that document
// (old swap records) are left alone and never read.
private val Context.installData by preferencesDataStore("fortis_swaps")

class InstallToken(private val ctx: Context) {
    private val key = stringPreferencesKey("swaps")
    private val lock = Mutex()

    private fun parse(raw: String?): JSONObject =
        raw?.let { runCatching { JSONObject(it) }.getOrNull() } ?: JSONObject()

    /** The stored token, minted once with `POST {edge}/register` if there is none. */
    suspend fun get(http: OkHttpClient, base: String): String = lock.withLock {
        val app = ctx.applicationContext
        parse(app.installData.data.first()[key]).optString("token").ifBlank { null }
            ?: edgeRegister(http, base).also { fresh ->
                app.installData.edit { it[key] = parse(it[key]).put("token", fresh).toString() }
            }
    }
}
