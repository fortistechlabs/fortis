package com.fortis.wallet.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

private val Context.dataStore by preferencesDataStore("fortis")

const val LOCK_BIOMETRIC = "biometric"
const val LOCK_PASSWORD = "password"

/** The chain id of the (one-per-app) Lightning wallet. */
const val LN_CHAIN = "ln"

/** The chain id of the (one-per-app) XBT Lightning wallet. */
const val LN_XBT_CHAIN = "ln-xbt"

/** A Lightning wallet of either chain. */
fun isLightningChain(chain: String): Boolean = lnChainOf(chain) != null

/** The chain a Lightning wallet's node runs on; null for an on-chain wallet. */
fun lnChainOf(chain: String): uniffi.wallet_ffi.LnChain? = when (chain) {
    LN_CHAIN -> uniffi.wallet_ffi.LnChain.BTC
    LN_XBT_CHAIN -> uniffi.wallet_ffi.LnChain.XBT
    else -> null
}

/** The XBT chain was persisted as "btcb2" before the ticker rename — upgrade any
 *  value read back from storage. */
private fun normalizeChain(chain: String) = if (chain == "btcb2") "xbt" else chain

/** One wallet on this device. `sealed` is the seed, already encrypted under the
 *  app secret — safe at rest. Chain-independent: the same seed can be listed on
 *  both chains (addresses are identical), so a "clone" just copies `sealed`.
 *  A watch-only wallet has no seed at all — `sealed`/`salt` are null, `xpub`
 *  holds its account-level extended public key instead (not secret, stored
 *  plain). */
data class WalletConfig(
    val id: String,
    val name: String,
    val chain: String,
    val network: String,
    val sealed: String? = null,
    val salt: String? = null,
    val nextReceive: Int = 0,
    val nextChange: Int = 0,
    /** The per-install token for the hosted edge. */
    val backendToken: String? = null,
    val watchOnly: Boolean = false,
    val xpub: String? = null,
    /** Confirmed balance (sat) as of the last successful, non-degraded
     *  refresh — shown immediately when this wallet is opened, before the
     *  next live refresh lands, so re-opening the app doesn't always start
     *  from a blank/zero state. Null until the first refresh ever succeeds. */
    val lastKnownBalanceSat: Long? = null,
    /** Watch-only wallet imported from a hardware wallet's account key — it
     *  can't spend here, and (on XBT) not on the device either. */
    val hardware: Boolean = false,
    /** The device's master key fingerprint (8 hex), when its export carried
     *  one — the key origin a PSBT for it needs. */
    val masterFingerprint: String? = null,
    /** The user has proved they hold this wallet's recovery phrase (re-typed words, or
     *  restored from it). Wallets created before this existed read as false. */
    val backupConfirmed: Boolean = false,
) {
    /** e.g. `XBT · Savings` — the label the picker shows. */
    val display: String get() = when (chain) {
        LN_CHAIN -> "BTC Lightning"
        LN_XBT_CHAIN -> "XBT Lightning"
        else -> chain.uppercase()
    } + " · $name" + when {
        hardware -> " · hardware"
        watchOnly -> " · watch-only"
        else -> ""
    }
    /** The other on-chain chain this seed can be added on; null for a Lightning wallet. */
    val otherChain: String? get() = when (chain) {
        "btc" -> "xbt"
        "xbt" -> "btc"
        else -> null
    }
    /** A Lightning wallet of either chain: no on-chain session, addresses or xpub. */
    val isLightning: Boolean get() = isLightningChain(chain)

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id); put("name", name); put("chain", chain); put("network", network)
        sealed?.let { put("sealed", it) }; salt?.let { put("salt", it) }
        put("next_receive", nextReceive); put("next_change", nextChange)
        backendToken?.let { put("token", it) }
        if (watchOnly) put("watch_only", true)
        xpub?.let { put("xpub", it) }
        lastKnownBalanceSat?.let { put("last_known_balance_sat", it) }
        if (hardware) put("hardware", true)
        masterFingerprint?.let { put("master_fingerprint", it) }
        if (backupConfirmed) put("backup_confirmed", true)
    }

    companion object {
        fun fromJson(o: JSONObject) = WalletConfig(
            id = o.getString("id"),
            name = o.optString("name", "Wallet"),
            chain = normalizeChain(o.optString("chain", "xbt")),
            network = o.optString("network", "mainnet"),
            sealed = o.optString("sealed").ifBlank { null },
            salt = o.optString("salt").ifBlank { null },
            nextReceive = o.optInt("next_receive", 0),
            nextChange = o.optInt("next_change", 0),
            backendToken = o.optString("token").ifBlank { null },
            watchOnly = o.optBoolean("watch_only", false),
            xpub = o.optString("xpub").ifBlank { null },
            lastKnownBalanceSat = if (o.has("last_known_balance_sat")) o.getLong("last_known_balance_sat") else null,
            hardware = o.optBoolean("hardware", false),
            masterFingerprint = o.optString("master_fingerprint").ifBlank { null },
            backupConfirmed = o.optBoolean("backup_confirmed", false),
        )
    }
}

/**
 * The whole persisted picture.
 *
 * @param lockMode      [LOCK_BIOMETRIC] or [LOCK_PASSWORD] — how the app is unlocked.
 * @param appWrapped    biometric mode: the app secret wrapped by the Keystore key.
 */
data class WalletState(
    val wallets: List<WalletConfig>,
    val selectedId: String?,
    val lockMode: String?,
    val appWrapped: String?,
)

/** One chain's own-server setting: the saved URL (if any) and whether it's in use. */
data class OwnServerPrefs(val url: String?, val on: Boolean)

class Store(private val ctx: Context) : com.fortis.wallet.lightning.LightningStore {
    private fun lnTransferAtKey(walletId: String) = longPreferencesKey("ln_transfer_at_$walletId")
    private fun lnMovesKey(walletId: String) = stringPreferencesKey("ln_moves_$walletId")

    /** The Lightning wallet's moves on-chain, oldest first. */
    suspend fun lnMoves(walletId: String): List<com.fortis.wallet.lightning.LnMove> {
        val raw = ctx.dataStore.data.first()[lnMovesKey(walletId)] ?: return emptyList()
        val a = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        return (0 until a.length()).mapNotNull { i ->
            runCatching {
                val o = a.getJSONObject(i)
                com.fortis.wallet.lightning.LnMove(
                    atSecs = o.getLong("at"), amountSat = o.getLong("amount"), payoutSat = o.getLong("payout"),
                    feeSat = o.getLong("fee"), toWallet = o.optString("to"),
                    feePaymentId = o.optString("fee_payment").takeIf { it.isNotEmpty() }, kind = o.optString("kind", "splice"),
                    txid = o.optString("txid").takeIf { it.isNotEmpty() },
                )
            }.getOrNull()
        }
    }

    suspend fun addLnMove(walletId: String, m: com.fortis.wallet.lightning.LnMove) {
        ctx.dataStore.edit { p ->
            val a = p[lnMovesKey(walletId)]?.let { runCatching { JSONArray(it) }.getOrNull() } ?: JSONArray()
            a.put(moveJson(m))
            p[lnMovesKey(walletId)] = a.toString()
        }
    }

    suspend fun setLnMoves(walletId: String, moves: List<com.fortis.wallet.lightning.LnMove>) {
        ctx.dataStore.edit { p -> p[lnMovesKey(walletId)] = JSONArray(moves.map { moveJson(it) }).toString() }
    }

    private fun moveJson(m: com.fortis.wallet.lightning.LnMove) = JSONObject().put("at", m.atSecs).put("amount", m.amountSat)
        .put("payout", m.payoutSat).put("fee", m.feeSat).put("to", m.toWallet).put("fee_payment", m.feePaymentId ?: "")
        .put("kind", m.kind).put("txid", m.txid ?: "")
    private fun lnCachedTotalKey(walletId: String) = longPreferencesKey("ln_cached_total_$walletId")

    /** The Lightning wallet's last known total (channel + Fortis account, sat), shown while its node starts. */
    suspend fun lnCachedTotal(walletId: String): Long? = ctx.dataStore.data.first()[lnCachedTotalKey(walletId)]

    suspend fun setLnCachedTotal(walletId: String, sat: Long?) {
        ctx.dataStore.edit { p -> if (sat == null) p.remove(lnCachedTotalKey(walletId)) else p[lnCachedTotalKey(walletId)] = sat }
    }
    private fun lnTransferRateKey(walletId: String) = longPreferencesKey("ln_transfer_rate_$walletId")
    private fun lnTransferSplicedKey(walletId: String) = longPreferencesKey("ln_transfer_spliced_$walletId")

    override suspend fun pendingTransfer(walletId: String): com.fortis.wallet.lightning.PendingTransfer? {
        val p = ctx.dataStore.data.first()
        val at = p[lnTransferAtKey(walletId)] ?: return null
        return com.fortis.wallet.lightning.PendingTransfer(at, p[lnTransferRateKey(walletId)] ?: 2L, p[lnTransferSplicedKey(walletId)])
    }

    override suspend fun setPendingTransfer(walletId: String, t: com.fortis.wallet.lightning.PendingTransfer?) {
        ctx.dataStore.edit { p ->
            if (t == null) {
                p.remove(lnTransferAtKey(walletId))
                p.remove(lnTransferRateKey(walletId))
                p.remove(lnTransferSplicedKey(walletId))
            } else {
                p[lnTransferAtKey(walletId)] = t.atMs
                p[lnTransferRateKey(walletId)] = t.feerateSatVb
                if (t.splicedAtMs == null) p.remove(lnTransferSplicedKey(walletId)) else p[lnTransferSplicedKey(walletId)] = t.splicedAtMs
            }
        }
    }

    private object K {
        val wallets = stringPreferencesKey("wallets")
        val selected = stringPreferencesKey("selected")
        val lockMode = stringPreferencesKey("lock_mode")
        val appWrapped = stringPreferencesKey("app_wrapped")
        // legacy single-wallet keys (pre multi-wallet) — migrated on first load
        val chain = stringPreferencesKey("chain")
        val network = stringPreferencesKey("network")
        val sealed = stringPreferencesKey("sealed")
        val salt = stringPreferencesKey("salt")
        val nextReceive = intPreferencesKey("next_receive")
        val nextChange = intPreferencesKey("next_change")
        val backendToken = stringPreferencesKey("backend_token")
        val backendKind = stringPreferencesKey("backend_kind")
        val backendUrl = stringPreferencesKey("backend_url")
    }

    suspend fun load(): WalletState {
        val p = ctx.dataStore.data.first()

        p[K.wallets]?.let { raw ->
            val list = decode(raw)
            // Persist the btcb2 → xbt rename so the stored JSON stops carrying the old code.
            if (raw.contains("btcb2")) ctx.dataStore.edit { it[K.wallets] = encode(list) }
            val sel = p[K.selected]?.takeIf { id -> list.any { it.id == id } } ?: list.firstOrNull()?.id
            // A device holding only watch-only wallets never actually sets up a
            // lock — defaulting to password here just because the list is
            // non-empty would force one on anyway. Only fall back to password
            // when a lock was genuinely configured before (appWrapped set, or a
            // signing wallet exists — the pre-watch-only-feature signal this
            // default originally covered).
            val lock = p[K.lockMode]
                ?: if (p[K.appWrapped] != null || list.any { !it.watchOnly }) LOCK_PASSWORD else null
            return WalletState(list, sel, lock, p[K.appWrapped])
        }

        // Migrate a legacy single wallet (password-locked) into the list.
        val legacySealed = p[K.sealed]
        val legacySalt = p[K.salt]
        if (legacySealed != null && legacySalt != null) {
            val w = WalletConfig(
                id = UUID.randomUUID().toString(),
                name = "Wallet",
                chain = normalizeChain(p[K.chain] ?: "xbt"),
                network = p[K.network] ?: "mainnet",
                sealed = legacySealed,
                salt = legacySalt,
                nextReceive = p[K.nextReceive] ?: 0,
                nextChange = p[K.nextChange] ?: 0,
                backendToken = p[K.backendToken],
            )
            ctx.dataStore.edit { e ->
                e[K.wallets] = encode(listOf(w))
                e[K.selected] = w.id
                e[K.lockMode] = LOCK_PASSWORD
                listOf(K.chain, K.network, K.sealed, K.salt, K.backendToken, K.backendKind, K.backendUrl)
                    .forEach { e.remove(it) }
                e.remove(K.nextReceive); e.remove(K.nextChange)
            }
            return WalletState(listOf(w), w.id, LOCK_PASSWORD, null)
        }

        return WalletState(emptyList(), null, null, null)
    }

    /** Record how the app is unlocked (set once, when the first wallet is made). */
    suspend fun setLock(mode: String, appWrapped: String?) = ctx.dataStore.edit { p ->
        p[K.lockMode] = mode
        if (appWrapped == null) p.remove(K.appWrapped) else p[K.appWrapped] = appWrapped
    }

    /** Insert or replace a wallet by id. */
    suspend fun save(w: WalletConfig) = ctx.dataStore.edit { p ->
        p[K.wallets] = encode(decode(p[K.wallets]).filter { it.id != w.id } + w)
    }

    suspend fun setSelected(id: String?) = ctx.dataStore.edit { p ->
        if (id == null) p.remove(K.selected) else p[K.selected] = id
    }

    private fun ownUrlKey(chain: String) = stringPreferencesKey("own_server_$chain")
    private fun ownOnKey(chain: String) = booleanPreferencesKey("use_own_server_$chain")

    /** [chain]'s own-server setting as saved — the URL is kept while switched off. */
    suspend fun ownServerPrefs(chain: String): OwnServerPrefs {
        val p = ctx.dataStore.data.first()
        return OwnServerPrefs(p[ownUrlKey(chain)], p[ownOnKey(chain)] ?: false)
    }

    /** The URL [chain]'s wallets should use, or null for fortis servers. */
    suspend fun ownServer(chain: String): String? = ownServerPrefs(chain).takeIf { it.on }?.url

    /** Save [chain]'s URL (leaving the switch as it is); null removes it and switches off. */
    suspend fun setOwnServer(chain: String, url: String?) = ctx.dataStore.edit { p ->
        if (url == null) { p.remove(ownUrlKey(chain)); p.remove(ownOnKey(chain)) } else p[ownUrlKey(chain)] = url
    }

    suspend fun setUseOwnServer(chain: String, on: Boolean) = ctx.dataStore.edit { p ->
        p[ownOnKey(chain)] = on
    }

    override suspend fun walletConfig(walletId: String): WalletConfig? {
        val p = ctx.dataStore.data.first()
        return decode(p[K.wallets]).firstOrNull { it.id == walletId }
    }

    override suspend fun esploraUrl(walletId: String, chain: uniffi.wallet_ffi.LnChain): String =
        com.fortis.wallet.lightning.lightningEsploraUrl(
            chain,
            ownBtcServer = if (chain == uniffi.wallet_ffi.LnChain.BTC) ownServer("btc") else null,
        )

    override suspend fun vssUrl(walletId: String): String =
        "${com.fortis.wallet.HOSTED_EDGE}/ln/vss"

    override suspend fun vssAuthHeader(walletId: String): String {
        val tok = walletConfig(walletId)?.backendToken?.takeIf { it.isNotBlank() } ?: return ""
        return "Bearer $tok"
    }

    override fun dataDir(walletId: String): String =
        java.io.File(ctx.filesDir, "ln/$walletId").absolutePath

    /** Remove one wallet from the app (the seed is not destroyed — the phrase
     *  still restores it). Returns what's left. */
    suspend fun remove(id: String): WalletState {
        lateinit var out: WalletState
        ctx.dataStore.edit { p ->
            val list = decode(p[K.wallets]).filter { it.id != id }
            val sel = p[K.selected]?.takeIf { s -> list.any { it.id == s } } ?: list.firstOrNull()?.id
            val lock = if (list.isEmpty()) null else p[K.lockMode]
            val wrapped = if (list.isEmpty()) null else p[K.appWrapped]
            if (list.isEmpty()) {
                p.remove(K.wallets); p.remove(K.selected); p.remove(K.lockMode); p.remove(K.appWrapped)
            } else {
                p[K.wallets] = encode(list)
                if (sel == null) p.remove(K.selected) else p[K.selected] = sel
            }
            out = WalletState(list, sel, lock, wrapped)
        }
        return out
    }

    suspend fun wipeAll() = ctx.dataStore.edit { it.clear() }

    private fun decode(raw: String?): List<WalletConfig> {
        raw ?: return emptyList()
        val arr = JSONArray(raw)
        return (0 until arr.length()).map { WalletConfig.fromJson(arr.getJSONObject(it)) }
    }

    private fun encode(list: List<WalletConfig>) =
        JSONArray().apply { list.forEach { put(it.toJson()) } }.toString()
}
