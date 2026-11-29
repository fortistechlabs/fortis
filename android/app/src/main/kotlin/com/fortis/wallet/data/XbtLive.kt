package com.fortis.wallet.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException

/**
 * xbt.live reference price: sat of BTC per 1 XBT, the phone's own view, shown next to the
 * price the user sets. It never blocks a swap.
 *
 * A port of fortis-edge's `swap::xbtlive` (same rule, same constants, same test fixtures):
 * `GET {base}/api/price` gives `price` (USD per XBT), `btcUsd` (USD per BTC), `updated` (ms)
 * and `priceSource`. The price is `round(price / btcUsd * 1e8)`. [Reference.ok] is false when
 * the feed is more than [MAX_AGE_SECS] old (by its own `updated`, never our clock of the fetch)
 * or its source is Neoxa (that exchange reported a breach on 2026-11-29). A body that is not
 * usable (a missing, non-positive or non-numeric field) gives `null`: no price.
 */
object XbtLive {
    const val MAX_AGE_SECS = 120L
    const val BASE = "https://xbt.live"

    /** xbt.live's price, sat of BTC per 1 XBT. [ok] is whether the freshness and source
     *  checks pass; the price is shown as a reference either way. */
    data class Reference(val priceSatPerXbt: Long, val ok: Boolean)

    private fun positive(o: JSONObject, key: String): Double? =
        (o.opt(key) as? Number)?.toDouble()?.takeIf { it.isFinite() && it > 0.0 }

    /** The [Reference] from the `/api/price` body, or `null` when there is nothing to price
     *  from. `now` is unix seconds. */
    fun referenceFrom(body: String, now: Long): Reference? {
        val v = runCatching { JSONObject(body) }.getOrNull() ?: return null
        val usd = positive(v, "price") ?: return null
        val btc = positive(v, "btcUsd") ?: return null
        // a whole number of ms, as the edge's `as_u64` demands; a string or fraction fails closed
        val raw = v.opt("updated")
        val updatedMs = ((raw as? Int)?.toLong() ?: (raw as? Long))?.takeIf { it >= 0 } ?: return null
        val sat = Math.round(usd / btc * 1e8)
        if (sat < 1) return null
        val untrusted = v.optString("priceSource", "").lowercase().contains("neoxa")
        val fresh = now - updatedMs / 1000 <= MAX_AGE_SECS
        return Reference(sat, fresh && !untrusted)
    }

    /**
     * Fetch and price. `null` means xbt.live answered with no data to price from;
     * a network or HTTP failure throws instead: "unreachable" is not "no data".
     */
    suspend fun reference(
        http: OkHttpClient,
        base: String = BASE,
        now: Long = System.currentTimeMillis() / 1000,
    ): Reference? = withContext(Dispatchers.IO) {
        val body = http.newCall(Request.Builder().url("${base.trimEnd('/')}/api/price").build()).execute().use { r ->
            if (!r.isSuccessful) throw IOException("xbt.live ${r.code}")
            r.body?.string().orEmpty()
        }
        referenceFrom(body, now)
    }
}
