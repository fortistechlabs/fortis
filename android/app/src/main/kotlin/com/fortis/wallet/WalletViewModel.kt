package com.fortis.wallet

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.sync.withLock
import com.fortis.wallet.data.*
import com.fortis.wallet.lightning.EdgeLnInfoApi
import com.fortis.wallet.lightning.LightningSession
import com.fortis.wallet.lightning.wire
import com.fortis.wallet.lightning.LnState
import com.fortis.wallet.lightning.canAddLightningWallet
import com.fortis.wallet.lightning.lightningWalletOf
import com.fortis.wallet.lightning.offerOrNull
import com.fortis.wallet.swap.SwapService
import com.fortis.wallet.swap.indexUsed
import com.fortis.wallet.swap.withFreshIndex
import com.fortis.wallet.swap.recoveredRecord
import com.fortis.wallet.swap.recoveryWallets
import com.fortis.wallet.swap.scanTags
import com.fortis.wallet.ui.fmtCoin
import com.fortis.wallet.ui.pendingLinkRoute
import com.fortis.wallet.ui.screens.amountError
import com.fortis.wallet.ui.screens.amountLimit
import com.fortis.wallet.ui.screens.btcLeg
import com.fortis.wallet.wallet.LightningSeedShared
import com.fortis.wallet.wallet.OtherLightningSeed
import com.fortis.wallet.wallet.LightningWalletExists
import com.fortis.wallet.wallet.LightningWalletKeys
import com.fortis.wallet.wallet.WalletSession
import com.fortis.wallet.wallet.checkCanOnboardLightning
import com.fortis.wallet.wallet.checkLightningSeedNotShared
import com.fortis.wallet.wallet.newLightningConfig
import com.fortis.wallet.wallet.newMnemonic
import com.fortis.wallet.wallet.sealSeed
import com.fortis.wallet.wallet.unsealSeed
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import uniffi.wallet_ffi.FundingPlan
import uniffi.wallet_ffi.ImportedAccount
import java.net.Proxy
import java.util.UUID
import java.util.concurrent.TimeUnit

enum class Phase { Loading, AppLock, Onboard, Gen, Create, Restore, Watch, HwConnect, Shell, RevealSeed }

/** The three top-level destinations inside [Phase.Shell]'s nav bar. */
enum class NavTab { Home, Wallet, Swaps, Settings }

/** How many wallets one install can hold. */
const val MAX_WALLETS = 10
/** How many places Back remembers. */
private const val MAX_BACK = 30

/** Longest a wallet name may be. */
const val MAX_WALLET_NAME = 30

/** A wallet name as stored: trimmed, at most [MAX_WALLET_NAME], "Wallet" when blank. */
fun cleanWalletName(name: String): String = name.trim().take(MAX_WALLET_NAME).ifBlank { "Wallet" }

/** True if another wallet on [chain] already has [name] (trimmed, ignoring case).
 *  The same name on the other chain is fine: "add to the other chain" keeps it. */
fun walletNameTaken(wallets: List<WalletConfig>, name: String, chain: String, exceptId: String? = null): Boolean {
    val n = cleanWalletName(name)
    return wallets.any { it.id != exceptId && it.chain == chain && it.name.equals(n, ignoreCase = true) }
}

/** The one backend the mobile app talks to. Not user-configurable, not shown. */
const val HOSTED_EDGE = "https://api.fortistechlabs.com"

/** The same error from the same place is reported to the server at most this often. */
private const val REPORT_REPEAT_MS = 5 * 60_000L

/** Errors kept for a support ticket. */
private const val RECENT_ERRORS = 50

/** How much of the Lightning node's log a support ticket carries (bytes). */
private const val SUPPORT_LOG_TAIL = 250_000

/** Public Esplora fallbacks, used when [HOSTED_EDGE] is unreachable.
 *  BTC was mempool.emzy.de while mempool.space timed out from this project's
 *  home network (2026-09-28); by 2026-10-22 that had reversed — emzy refused
 *  IPv4 connections on 443 (IPv6 only), mempool.space answered on both. */
const val PUBLIC_BTC_ESPLORA = "https://mempool.space/api"
const val PUBLIC_XBT_ESPLORA = "https://mempool.guide/api"

data class PlanPreview(
    val plan: FundingPlan, val feerate: ULong, val to: String,
    val sweep: Boolean, val replayProtected: Boolean = false,
    /** Set for a move to the Lightning wallet (the deposit to its transit address). */
    val transfer: com.fortis.wallet.lightning.ToLightningQuote? = null,
    /** The Lightning wallet chain ("ln" / "ln-xbt") whose transit address [transfer] pays. */
    val transferTo: String? = null,
)

data class LnPlanPreview(
    val target: uniffi.wallet_ffi.LnTarget,
    val amountMsat: ULong,
    val feeEstimateMsat: ULong,
    val description: String,
    val expirySecs: ULong?,
    val recipientLabel: String,
    /** Paid from the Fortis account (spec §7) instead of the channel. */
    val viaAccount: Boolean = false,
    /** An offer paid from the channel by first moving the amount (plus a fee reserve) to the Fortis
     *  balance, from where the LSP pays it. */
    val viaAccountTopUp: Boolean = false,
    /** Set when the LSP quoted this account payment: the invoice it quoted, the amount to name with it
     *  (amountless invoices), and the most the fee may be. [feeEstimateMsat] is then the quoted fee. */
    val quotedInvoice: String? = null,
    val quotedAmountMsat: ULong? = null,
    val maxFeeMsat: ULong? = null,
    /** The Lightning wallet ("ln" / "ln-xbt") that pays it. */
    val walletChain: String = LN_CHAIN,
)

/** The result of setting up the app lock, produced by the UI for the first wallet. */
data class LockSetup(val mode: String, val secret: String, val appWrapped: String?)

/** The swap screens shown over the Shell (Home → Swap). */
/** A lock's backup: the whole text to keep, and just its output descriptor (to paste into other software). */
data class TimelockBackup(val text: String, val descriptor: String)

sealed interface SwapRoute {
    data object List : SwapRoute
    data object New : SwapRoute
    data object Take : SwapRoute
    /** Taking all or part of a listed offer. */
    data class TakeListed(val entry: com.fortis.wallet.data.BookEntry) : SwapRoute
    data class Detail(val id: String) : SwapRoute
}

/** A taken share code's terms, shown before Accept. [reference] is this phone's
 *  own xbt.live reference (`null` if unknown); [problem] why the terms fail our own check. */
data class TakePreview(
    val taken: Taken,
    val termsJson: String,
    val role: String,
    val reference: XbtLive.Reference?,
    val problem: String?,
) {
    private val terms get() = org.json.JSONObject(termsJson)

    /** The initiator sends XBT; the participant sends BTC. */
    val sendChain: String get() = if (role == "initiator") "xbt" else "btc"
    val sendSat: Long get() = terms.getLong(if (sendChain == "xbt") "xbt_sat" else "btc_sat")
    val receiveSat: Long get() = terms.getLong(if (sendChain == "xbt") "btc_sat" else "xbt_sat")
    val priceSatPerXbt: Long get() = terms.getLong("price_sat_per_xbt")
    val acceptBy: Long get() = terms.getLong("accept_by")
}

/** A new swap's keys: its index on [seed] (the master fingerprint), the
 *  recovery tag the edge files it under, and the two wrapped secrets. */
private data class SwapKeys(
    val index: Int, val seed: String, val recoveryTag: String,
    val wrappedXbt: String, val wrappedBtc: String,
)

class WalletViewModel(app: Application) : AndroidViewModel(app) {
    private val store = Store(app)
    private val txCache = TxCache(app)
    private fun str(id: Int, vararg args: Any) = getApplication<Application>().getString(id, *args)
    private fun plural(id: Int, n: Int) = getApplication<Application>().resources.getQuantityString(id, n, n)
    private val http = OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY) // ignore any Wi-Fi/Studio proxy — local hosts must be direct
        // A watch-only scan makes dozens to hundreds of these; EsploraBackend's
        // get() retries each one up to 3 times on top of whatever this client
        // itself waits out. At the old 15s/30s, one genuinely dead address cost
        // up to ~135s before get() gave up on it — found live, 2026-09-15, when
        // a scan against a degraded upstream took many minutes because most of
        // that time was spent waiting out timeouts one at a time, not doing
        // useful work. 6s/8s is still generous for a JSON REST call and cuts
        // that same worst case to well under a minute.
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        // OkHttp's own default `Dispatcher` caps concurrent requests at 5 per
        // host — silently below `EsploraBackend`'s `CHUNK` (8), which both
        // `watchSet()`'s gap-limit walk and `scan()`'s balance fetch batch by.
        // Every "batch of 8" was really only running 5 at a time, with 3
        // queued behind them, on top of the live-network cost `scan()`
        // already can't avoid (its UTXO fetch is deliberately never cached
        // beyond 10s, for spend safety — see `scan()`'s doc comment). Found
        // live, 2026-09-18: a deep watch-only wallet (100+ used addresses)
        // felt slow to reopen even well past any warm-cache window. Raised
        // past `CHUNK` so a full batch actually dispatches at once; all
        // traffic here goes to one host at a time (the hosted edge, or a
        // public-explorer fallback), so `maxRequestsPerHost` is the limit
        // that actually matters, not the (already-sufficient) global cap.
        .dispatcher(Dispatcher().apply { maxRequestsPerHost = 16 })
        .build()

    var phase by mutableStateOf(Phase.Loading); private set
    var nav by mutableStateOf(NavTab.Home); private set

    // --- wallets ---
    var wallets by mutableStateOf<List<WalletConfig>>(emptyList()); private set
    var selectedId by mutableStateOf<String?>(null); private set
    private val sessions = mutableStateMapOf<String, WalletSession>()

    // --- app lock ---
    var lockMode by mutableStateOf<String?>(null); private set
    private var appWrapped: String? = null
    /** The seal secret for every wallet, held only while the app is unlocked. */
    private var appSecret by mutableStateOf<String?>(null)
    val locked: Boolean get() = appSecret == null && wallets.any { !it.watchOnly }
    val appWrappedSecret: String? get() = appWrapped

    /** Where the biometric-mode unlock key actually lives (StrongBox / TEE /
     *  software), or null in password mode. For the Settings security note. */
    fun keySecurity(): com.fortis.wallet.data.SeedKeystore.KeySecurity? =
        if (lockMode == com.fortis.wallet.data.LOCK_BIOMETRIC) com.fortis.wallet.data.SeedKeystore.keySecurity() else null

    /** The key trace as text, for support or sharing (no secrets; see [com.fortis.wallet.data.KeyTrace]). */
    fun keyDiagnostics(): String =
        com.fortis.wallet.data.KeyTrace.report(getApplication(), lockMode, appWrapped)

    /** The wallet currently in view. */
    val config: WalletConfig? get() = wallets.firstOrNull { it.id == selectedId }
    val session: WalletSession? get() = selectedId?.let { sessions[it] }
    fun isUnlocked(id: String) = sessions.containsKey(id)
    /** The account xpub for a wallet, if its session is loaded (it is once the
     *  Home / Settings balance scan has run). */
    fun accountKey(id: String): String? = sessions[id]?.xpub

    // --- the selected wallet's backends + view state ---
    var backend: Backend? = null; private set
    private var fallback: Backend? = null
    private var usingFallback by mutableStateOf(false)

    private fun active(): Backend = (if (usingFallback) fallback else backend) ?: backend
        ?: error("no backend")

    // --- the user's own Esplora server, per chain (see data/OwnServer.kt) ---
    /** Saved setting per chain ("btc" / "xbt"), loaded at start. */
    var ownServers by mutableStateOf<Map<String, OwnServerPrefs>>(emptyMap()); private set
    /** The last failed check per chain; cleared once one passes. */
    var ownServerError by mutableStateOf<Map<String, OwnServerCheck>>(emptyMap()); private set
    /** The chain whose server is being checked, or null. */
    var ownServerBusy by mutableStateOf<String?>(null); private set

    private fun planFor(w: WalletConfig) =
        chooseBackend(w.chain, w.network, ownServers[w.chain]?.takeIf { it.on }?.url)

    /** The selected wallet's own server host, or null when it uses fortis servers. */
    val ownServerHost: String?
        get() = config?.let { (planFor(it).primary as? BackendTarget.Esplora)?.url }
            ?.let { ownServerHost(it) ?: it }
    val usingOwnServer: Boolean get() = config?.let { planFor(it).primary is BackendTarget.Esplora } ?: false

    var draftMnemonic by mutableStateOf<String?>(null); private set
    var status by mutableStateOf<ChainStatus?>(null); private set
    var balances by mutableStateOf<Balances?>(null); private set

    /** True for the duration of an in-flight [refresh] call — lets the UI show
     *  a "Refreshing…" state distinct from the initial, never-yet-loaded
     *  "Connecting…" one, so tapping refresh visibly does something instead
     *  of looking like a no-op until it either finishes or fails. */
    var refreshing by mutableStateOf(false); private set

    /** The exception message from the most recent failed [refresh] attempt
     *  (both the primary edge and the fallback failing), or null once a
     *  refresh has succeeded since. Distinguishes "never loaded yet" from
     *  "just tried and failed" in the UI, and gives a real, specific string
     *  to show instead of a silent, indefinite "Connecting…" — found live,
     *  2026-09-28: a malformed server response threw deep inside a batch
     *  scan parse, `runCatching` swallowed it with zero log output, and the
     *  wallet sat on "connecting…" forever with nothing anywhere — not even
     *  logcat — hinting at what had actually gone wrong. */
    var lastRefreshError by mutableStateOf<String?>(null); private set

    /** Price per whole coin by currency code, keyed by chain ("btc" / "xbt").
     *  Shared by every wallet on that chain; absent = no fiat value shown. */
    var coinPrices by mutableStateOf<Map<String, Map<String, Double>>>(emptyMap()); private set

    private val fiatPrefs = FiatPrefs(app)

    /** The currency fiat values are shown in: the one chosen in Settings, else
     *  the device region's (see [defaultFiat]). */
    var fiat by mutableStateOf(fiatPrefs.chosen() ?: defaultFiat()); private set

    /** Whether [fiat] was chosen (false = following the device region). */
    var fiatChosen by mutableStateOf(fiatPrefs.chosen() != null); private set

    /** Choose the display currency; null = follow the device region. */
    fun chooseFiat(code: String?) {
        fiatPrefs.set(code)
        fiat = code ?: defaultFiat()
        fiatChosen = code != null
    }

    /** Approximate value of `sat` on `chain` in [fiat], formatted, or null if
     *  there's no price in that currency yet. Never another currency's. */
    fun fiatText(sat: Long, chain: String): String? =
        coinPrices[com.fortis.wallet.lightning.onchainChainForLightning(chain) ?: chain]?.get(fiat)?.let { fmtFiat(it * (sat / 100_000_000.0), fiat) }
    var history by mutableStateOf<List<HistoryEntry>>(emptyList()); private set
    var feerates by mutableStateOf<Map<Int, Long>>(emptyMap()); private set
    var pending by mutableStateOf<PlanPreview?>(null); private set
    var pendingLn by mutableStateOf<LnPlanPreview?>(null); private set
    var pendingSendText by mutableStateOf<String?>(null); private set
    var lastSentTxid by mutableStateOf<String?>(null); private set

    /** Bumped by every payment sent: the Send form starts over. */
    var sentCount by mutableStateOf(0); private set
    var error by mutableStateOf<String?>(null)

    /** Payments sent from this phone the server hasn't listed yet (see [LocalSend]).
     *  Written from the main thread and the background balance scan. */
    private val localLock = Any()
    @Volatile private var localSends: List<LocalSend> = emptyList()

    /** The in-view wallet's balance and history as the server last gave them,
     *  before [localSends] are applied. */
    private var serverBalances: Balances? = null
    private var serverHistory: List<HistoryEntry> = emptyList()

    /** [id]'s local sends still unlisted — pruning those [listed] now holds. */
    private fun unseenSends(id: String, listed: List<HistoryEntry>? = null): List<LocalSend> = synchronized(localLock) {
        localSends = pruneLocalSends(localSends, id, listed?.mapTo(HashSet()) { it.txid }, System.currentTimeMillis())
        localSends.filter { it.walletId == id }
    }

    private fun noteLocalSend(s: LocalSend) = synchronized(localLock) {
        localSends = localSends.filterNot { it.walletId == s.walletId && it.txid == s.txid } + s
    }

    /** [id]'s coins spent by payments the server hasn't listed yet, as "txid:vout". */
    private fun spentLocally(id: String): Set<String> = unseenSends(id).flatMapTo(HashSet()) { it.spent }

    /** The local send for a payment [plan] just broadcast as [txid] to [to]. */
    private fun localSend(c: WalletConfig, s: WalletSession, plan: FundingPlan, txid: String, to: String): LocalSend {
        val inSat = plan.selected.sumOf { it.valueSat.toLong() }
        val change = plan.changeSat?.toLong() ?: 0L
        val out = inSat - plan.feeSat.toLong() - (plan.serviceFeeSat?.toLong() ?: 0L) - change
        return LocalSend(
            walletId = c.id, txid = txid,
            spent = plan.selected.mapTo(HashSet()) { "${it.txid}:${it.vout}" },
            inSat = inSat,
            backSat = change + if (ownsAddress(s, c, to)) out else 0L,
            feeSat = plan.feeSat.toLong(),
            at = System.currentTimeMillis(),
        )
    }

    /** Whether [addr] is one of this wallet's addresses, within the gap past its counters. */
    private fun ownsAddress(s: WalletSession, c: WalletConfig, addr: String): Boolean =
        (0..c.nextReceive + 20).any { runCatching { s.view.addressAt(0u, it.toUInt()).address }.getOrNull().equals(addr, ignoreCase = true) } ||
            (0..c.nextChange + 20).any { runCatching { s.view.addressAt(1u, it.toUInt()).address }.getOrNull().equals(addr, ignoreCase = true) }

    /** Show the in-view wallet's server balance and history with its local sends applied. */
    private fun showWithLocalSends(id: String, listed: List<HistoryEntry>? = null, toOverview: Boolean = true) {
        val unseen = unseenSends(id, listed)
        val raw = serverBalances
        if (raw == null) {
            history = withLocalSends(Balances(0, 0), serverHistory, unseen).second
            return
        }
        val (b, h) = withLocalSends(raw, serverHistory, unseen)
        history = h
        balances = b
        if (toOverview && !raw.serverDegraded) setWalletBalance(id, b)
    }

    /** The process's one swap engine and store live here (a service locator). */
    private val fortis = app as FortisApplication

    /** This ViewModel's funder, handed to the Application-level engine while it lives. */
    private val funder = swapFunder(fortis.swapStore)

    private suspend fun ensureWalletToken(walletId: String): String {
        val w = wallets.firstOrNull { it.id == walletId } ?: store.walletConfig(walletId)
        val existing = w?.backendToken?.takeIf { it.isNotBlank() }
        if (existing != null) return existing
        val fresh = withContext(Dispatchers.IO) { edgeRegister(http, HOSTED_EDGE) }
        updateConfig(walletId) { it.copy(backendToken = fresh) }
        return fresh
    }

    // --- the Lightning wallets: BTC ("ln") and XBT ("ln-xbt"), one node each, side by side ---

    /** The edge token a Lightning wallet's calls carry: its own wallet's (else the install's). */
    private suspend fun lnToken(walletChain: String): String {
        val id = lightningWalletOf(wallets, walletChain)?.id
        return if (id != null) ensureWalletToken(id) else fortis.swapStore.edgeToken(http, HOSTED_EDGE)
    }

    /** One session per Lightning wallet chain. Each only ever uses its own chain's wallets: the
     *  LSP info and token, and the on-chain wallet a transit sweep pays (never another chain's). */
    private val lnSessions = com.fortis.wallet.lightning.LightningSessions { walletChain, chain ->
        LightningSession(
            scope = viewModelScope,
            store = store,
            info = EdgeLnInfoApi(http, HOSTED_EDGE, chain) { lnToken(walletChain) },
            // The sweep goes to an on-chain wallet of this chain, never to a Lightning wallet
            // (it has no addresses) nor to the other chain's (the same-looking address).
            sweepAddressProvider = { _ ->
                com.fortis.wallet.lightning.sweepAddress(wallets, walletChain, moveChoice(walletChain)) { w ->
                    ensureSession(w.id, quiet = true)?.receiveAddress(w.nextReceive)?.address
                }
            },
            onSweepBroadcast = { _, sweptSat ->
                // The sweep paid the address at `nextReceive`: never hand it out again.
                moveTargetWallet(walletChain)?.let { w -> updateConfig(w.id) { it.copy(nextReceive = it.nextReceive + 1) } }
                // The history shows it: the change from opening the channel, sent on-chain (the payout and
                // fee are filled in from the destination wallet's receive, as for any move).
                if (sweptSat > 0L) recordLnMove(lnSide(walletChain), sweptSat, sweptSat, 0L, moveTargetWallet(walletChain)?.display ?: "", null, "sweep")
            },
            ensureAuthHeader = { walletId ->
                val tok = runCatching { ensureWalletToken(walletId) }.getOrNull().orEmpty()
                if (tok.isNotBlank()) "Bearer $tok" else ""
            },
            chain = chain,
            debugCanary = BuildConfig.DEBUG,
            // The session cancelled a stuck channel by itself: the "moved in" entry never happened.
            onStuckCancelled = { _ -> recordCancelledChannel(lnSide(walletChain)) },
            onFundingSeen = { _, txid -> recordChannelOpen(lnSide(walletChain), txid) },
            // Does the network have the channel's funding transaction? (ldk-node never rebroadcasts
            // one whose broadcast failed: found live 2026-11-16, an edge refusal left it pending.)
            fundingOnNetwork = { txid ->
                val wid = lnSide(walletChain).wallet?.id
                if (wid == null) null else {
                    val url = store.esploraUrl(wid, chain)
                    val auth = if (url.startsWith(HOSTED_EDGE)) "Bearer ${lnToken(walletChain)}" else null
                    com.fortis.wallet.lightning.txKnownToNetwork(http, url, txid, auth)
                }
            },
        )
    }

    /**
     * One Lightning wallet's node, Fortis account (spec §7: small balances its LSP holds for it)
     * and screen state. Its account calls carry its own wallet's token and are signed by its own
     * node's key; the funds it moves on-chain go only to wallets of its own chain.
     */
    inner class LnSide(val walletChain: String, val session: LightningSession) {
        val account = com.fortis.wallet.lightning.FortisAccount(
            com.fortis.wallet.lightning.EdgeAccountTransport(http, HOSTED_EDGE, session.chain) { lnToken(walletChain) },
        )
        var accountBalance by mutableStateOf<com.fortis.wallet.lightning.AccountBalance?>(null)
        var accountHistory by mutableStateOf<List<com.fortis.wallet.lightning.AccountEntry>>(emptyList())
        /** Payment ids of the invoices this wallet paid to move money to its Fortis balance before an
         *  offer (see [payOfferViaTopUp]): History lists no row for either side of such a move. */
        var topUps by mutableStateOf(loadTopUps(walletChain))
        /** The amount (msat) of the move to the Fortis balance being paid right now, until it is recorded in [topUps]. */
        @Volatile var topUpInFlightMsat: ULong? = null
        /** A send from the account is settling: the balance shows "Updating…" until it has. */
        var accountSending by mutableStateOf(false)
        var accountSendBase = 0uL
        var accountSendUntilMs = 0L
        /** The wallet's reusable BOLT12 offer, once fetched. */
        var accountOffer by mutableStateOf<String?>(null)
        var accountOfferError by mutableStateOf<String?>(null)
        /** The wallet's Lightning address name (`name@fortis.cash`); null = none, or not read yet ([lnNameLoaded]). */
        var lnName by mutableStateOf<String?>(null)
        var lnNameLoaded by mutableStateOf(false)
        /** A claim, release or read of the name is running. */
        var lnNameBusy by mutableStateOf(false)
        var lnNameError by mutableStateOf<String?>(null)
        /** The wallet's moves on-chain (shown in its history). */
        var lnMoves by mutableStateOf<List<com.fortis.wallet.lightning.LnMove>>(emptyList())
        var closing by mutableStateOf(false)
        /** The cooperative close failed because the LSP could not be reached: a force close is offered. */
        var offerForceClose by mutableStateOf(false)
        /** Why the last close of the channel failed, shown in its settings card. */
        var closeError by mutableStateOf<String?>(null)
        /** Lightning → on-chain is running: the wallet's Move button shows it. */
        var movingToOnchain by mutableStateOf(false)
        /** The last move to on-chain that went through, shown on the Move tab until the next one. */
        var lastMoveToOnchain by mutableStateOf<MoveToOnchainResult?>(null)
        /** The on-chain wallet chosen for this wallet's funds moved on-chain; null = the first. */
        var moveToWalletId by mutableStateOf<String?>(null)
        /** The feerate (sat/vB) of the chain its funds move out to, as last read; null = not yet. */
        var moveFeerate by mutableStateOf<Long?>(null)

        /** The app's Lightning wallet on this chain, if it has one. */
        val wallet: WalletConfig? get() = lightningWalletOf(wallets, walletChain)
    }

    private val lnBtc = LnSide(LN_CHAIN, lnSessions.btc)
    private val lnXbt = LnSide(LN_XBT_CHAIN, lnSessions.xbt)

    /** What to tell the user about a payment that ended after the app had stopped waiting for it. */
    var lnNotice by mutableStateOf<String?>(null)
        private set

    init {
        for (side in listOf(lnBtc, lnXbt)) {
            viewModelScope.launch {
                side.session.lateOutcome.collect { o ->
                    val sat = com.fortis.wallet.ui.displaySatFromMsat(o.amountMsat)
                    lnNotice = str(if (o.succeeded) R.string.ln_late_succeeded else R.string.ln_late_failed, sat)
                }
            }
        }
    }

    fun clearLnNotice() { lnNotice = null }
    private val lnSides get() = listOf(lnBtc, lnXbt)

    /** The Lightning wallet on [walletChain] ("ln" or "ln-xbt"). */
    fun lnSide(walletChain: String): LnSide = if (walletChain == LN_XBT_CHAIN) lnXbt else lnBtc

    /** The Lightning side of the wallet in view: its own when it is a Lightning wallet, the one it
     *  moves funds into when it is an on-chain wallet (XBT → Lightning (XBT)); BTC otherwise. */
    val ln: LnSide
        get() = when (val c = config?.chain) {
            null -> lnBtc
            else -> lnSide(com.fortis.wallet.lightning.lightningChainForOnchain(c) ?: c)
        }

    // The wallet in view's Lightning side, as the Lightning screens read it.
    val lightning: LightningSession get() = ln.session
    val accountBalance: com.fortis.wallet.lightning.AccountBalance? get() = ln.accountBalance
    val accountHistory: List<com.fortis.wallet.lightning.AccountEntry> get() = ln.accountHistory
    val accountSending: Boolean get() = ln.accountSending
    val accountOffer: String? get() = ln.accountOffer
    val accountOfferError: String? get() = ln.accountOfferError
    val lnMoves: List<com.fortis.wallet.lightning.LnMove> get() = ln.lnMoves
    val movingToOnchain: Boolean get() = ln.movingToOnchain
    val lastMoveToOnchain: MoveToOnchainResult? get() = ln.lastMoveToOnchain

    /** A Lightning wallet's last known total (sat) by wallet id, shown while its node starts. */
    var lnCachedTotals by mutableStateOf<Map<String, Long>>(emptyMap()); private set

    /** Loads [walletId]'s cached Lightning total, once. */
    fun loadLnCachedTotal(walletId: String) {
        if (lnCachedTotals.containsKey(walletId)) return
        viewModelScope.launch {
            store.lnCachedTotal(walletId)?.let { lnCachedTotals = lnCachedTotals + (walletId to it) }
        }
    }

    /** Records [walletId]'s live Lightning total for the next start. */
    fun rememberLnTotal(walletId: String, sat: Long) {
        if (lnCachedTotals[walletId] == sat) return
        lnCachedTotals = lnCachedTotals + (walletId to sat)
        viewModelScope.launch { runCatching { store.setLnCachedTotal(walletId, sat) } }
    }

    /** [side]'s own node key, signing its own account requests. */
    private fun accountSigner(side: LnSide): com.fortis.wallet.lightning.AccountSigner? {
        val n = side.session.currentNode ?: return null
        return object : com.fortis.wallet.lightning.AccountSigner {
            override fun nodeId(): String = n.nodeId()
            override fun sign(body: String): String = n.signAccountRequest(body)
        }
    }

    /** Re-reads the wallet in view's account balance and history (kept as they were on failure). */
    suspend fun refreshAccount() = refreshAccount(ln)

    /** Re-reads [side]'s account balance and history (kept as they were on failure). */
    private suspend fun refreshAccount(side: LnSide) {
        val s = accountSigner(side) ?: return
        withContext(Dispatchers.IO) {
            runCatching { side.account.balance(s) }.onSuccess { b ->
                side.accountBalance = b
                val expired = System.currentTimeMillis() > side.accountSendUntilMs
                if (side.accountSending && (expired || (b.heldMsat == 0uL && b.balanceMsat != side.accountSendBase))) side.accountSending = false
            }
            runCatching { side.account.history(s) }.onSuccess {
                side.accountHistory = it
                announceNewReceipts(s.nodeId(), it)
            }
            registerPush(side, s)
        }
    }

    private val movePrefs get() = getApplication<Application>().getSharedPreferences("lightning_move", android.content.Context.MODE_PRIVATE)

    /** Where each Lightning wallet's on-chain choice is kept: BTC's key is the one it always had. */
    private fun movePrefKey(walletChain: String) = if (walletChain == LN_XBT_CHAIN) "to_xbt" else "to"

    private fun moveChoice(walletChain: String): String? =
        lnSide(walletChain).moveToWalletId ?: movePrefs.getString(movePrefKey(walletChain), null)

    /** The on-chain wallet chosen for the wallet in view's funds moved on-chain (Move, channel close). */
    val moveToWalletId: String? get() = ln.moveToWalletId

    fun setMoveToWallet(id: String) {
        val side = ln
        side.moveToWalletId = id
        movePrefs.edit().putString(movePrefKey(side.walletChain), id).apply()
    }

    /** Where the wallet in view's Lightning funds moved on-chain go (see [moveTargetWallet]). */
    fun moveTargetWallet(): WalletConfig? = moveTargetWallet(ln.walletChain)

    /** Where the Lightning wallet on [walletChain]'s funds moved on-chain go: the chosen wallet
     *  while it is still eligible, else the first; only ever a wallet of its own chain. */
    fun moveTargetWallet(walletChain: String): WalletConfig? =
        com.fortis.wallet.lightning.moveTargetWallet(wallets, walletChain, moveChoice(walletChain))

    /** The on-chain wallets the wallet in view's Lightning funds can move to. */
    val moveTargetChoices: List<WalletConfig> get() = com.fortis.wallet.lightning.lightningSweepWallets(wallets, ln.walletChain)

    /** "Add a BTC wallet …" / "Add an XBT wallet …": [side] has no on-chain wallet of its chain. */
    private fun noOnchainWalletText(side: LnSide) = str(com.fortis.wallet.lightning.noOnchainWalletRes(side.walletChain))

    private val _accountReceived = kotlinx.coroutines.flow.MutableSharedFlow<Long>(extraBufferCapacity = 16)
    /** A payment reached the Fortis account (sat): announced like a channel receipt. */
    val accountReceived: kotlinx.coroutines.flow.SharedFlow<Long> = _accountReceived

    /** Emits each account receipt newer than the last one announced for [nodeId] — also those
     *  that arrived while the app was closed. The very first look only records where it is. */
    private fun announceNewReceipts(nodeId: String, entries: List<com.fortis.wallet.lightning.AccountEntry>) {
        val received = entries.filter { it.kind == "received" }
        val newest = received.maxOfOrNull { it.atSecs } ?: return
        // Not announced: the credit of the move to the Fortis balance that our own offer payment made
        // (it is part of that payment). Receipts from anyone else are, also during a send.
        val topUps = lnBtc.topUps + lnXbt.topUps
        val inFlight = listOfNotNull(lnBtc.topUpInFlightMsat, lnXbt.topUpInFlightMsat).firstOrNull()
        val prefs = getApplication<Application>().getSharedPreferences("lightning_receipts", android.content.Context.MODE_PRIVATE)
        val key = "seen_$nodeId"
        val seen = prefs.getLong(key, -1L)
        if (seen >= 0L) {
            received.filter { it.atSecs > seen && !com.fortis.wallet.lightning.isOwnTopUpReceipt(it, topUps, inFlight) }
                .sortedBy { it.atSecs }.forEach { _accountReceived.tryEmit(it.amountMsat / 1_000) }
        }
        if (newest > seen) prefs.edit().putLong(key, newest).apply()
    }

    /** True when a channel receipt of [amountMsat] on [walletChain]'s node is its Fortis balance
     *  being moved into the channel (the LSP moves all of it at once), not a new payment. */
    fun isAccountMove(amountMsat: ULong, walletChain: String): Boolean {
        val b = lnSide(walletChain).accountBalance ?: return false
        return b.balanceMsat == amountMsat
    }

    /** Gives [side]'s LSP this phone's push token once per token and node (a no-op after that). */
    private suspend fun registerPush(side: LnSide, s: com.fortis.wallet.lightning.AccountSigner) {
        val ctx = getApplication<Application>()
        val token = com.fortis.wallet.lightning.LightningPush.token() ?: return
        val node = s.nodeId()
        if (com.fortis.wallet.lightning.LightningPush.isRegistered(ctx, side.walletChain, node, token)) return
        runCatching { side.account.pushRegister(s, token) }
            .onSuccess { com.fortis.wallet.lightning.LightningPush.markRegistered(ctx, side.walletChain, node, token) }
    }

    fun loadAccountOffer() = viewModelScope.launch {
        val side = ln
        side.accountOfferError = null
        val s = accountSigner(side) ?: run { side.accountOfferError = str(R.string.transfer_needs_lightning); return@launch }
        try {
            // No custody (custody_full): no offer. The XBT card stays hidden; BTC says so.
            side.accountOffer = withContext(Dispatchers.IO) { side.account.offerOrNull(s) }
            if (side.accountOffer == null) side.accountOfferError = str(R.string.ln_offer_unavailable)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            side.accountOfferError = str(R.string.ln_offer_unavailable)
        }
    }

    /** Reads [walletChain]'s Lightning address name from its LSP into its side's state. */
    fun loadMyName(walletChain: String) = viewModelScope.launch {
        val side = lnSide(walletChain)
        if (side.lnNameBusy) return@launch
        side.lnNameError = null
        val s = accountSigner(side) ?: run { side.lnNameError = str(R.string.transfer_needs_lightning); return@launch }
        side.lnNameBusy = true
        try {
            side.lnName = withContext(Dispatchers.IO) { side.account.myName(s, side.session.chain.wire()) }
            side.lnNameLoaded = true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            side.lnNameError = lnNameErrorText(e)
        } finally {
            side.lnNameBusy = false
        }
    }

    /** Whether [name] (as typed) is free, from the public lookup; the UI debounces. [NameAvailability.Unknown]
     *  when it cannot be told (offline, odd answer) or the name breaks a rule: never claims it is free then. */
    suspend fun checkNameAvailable(name: String): com.fortis.wallet.lightning.NameAvailability {
        val n = com.fortis.wallet.lightning.normalizeName(name)
        if (com.fortis.wallet.lightning.checkName(n) != null) return com.fortis.wallet.lightning.NameAvailability.Unknown
        val req = okhttp3.Request.Builder()
            .url("https://${com.fortis.wallet.lightning.LN_ADDRESS_DOMAIN}/.well-known/lnurlp/$n")
            .get().build()
        return try {
            val (code, body) = http.send(req) { r -> r.code to (r.body?.string().orEmpty()) }
            com.fortis.wallet.lightning.parseAvailability(code, body)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            com.fortis.wallet.lightning.NameAvailability.Unknown
        }
    }

    /** Claims [name] (as typed; lowercased here) for [walletChain]'s wallet. */
    fun claimName(walletChain: String, name: String) = viewModelScope.launch {
        val side = lnSide(walletChain)
        if (side.lnNameBusy) return@launch
        side.lnNameError = null
        val n = com.fortis.wallet.lightning.normalizeName(name)
        com.fortis.wallet.lightning.checkName(n)?.let { side.lnNameError = nameRuleText(it); return@launch }
        val s = accountSigner(side) ?: run { side.lnNameError = str(R.string.transfer_needs_lightning); return@launch }
        side.lnNameBusy = true
        try {
            side.lnName = withContext(Dispatchers.IO) { side.account.claimName(s, side.session.chain.wire(), n) }
            side.lnNameLoaded = true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            side.lnNameError = lnNameErrorText(e)
        } finally {
            side.lnNameBusy = false
        }
    }

    /** Gives up [walletChain]'s Lightning address name; anyone may take it afterwards. */
    fun releaseName(walletChain: String) = viewModelScope.launch {
        val side = lnSide(walletChain)
        if (side.lnNameBusy) return@launch
        side.lnNameError = null
        val s = accountSigner(side) ?: run { side.lnNameError = str(R.string.transfer_needs_lightning); return@launch }
        side.lnNameBusy = true
        try {
            withContext(Dispatchers.IO) { side.account.releaseName(s, side.session.chain.wire()) }
            side.lnName = null
            side.lnNameLoaded = true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            side.lnNameError = lnNameErrorText(e)
        } finally {
            side.lnNameBusy = false
        }
    }

    /** The words for a rule a name breaks. */
    fun nameRuleText(p: com.fortis.wallet.lightning.NameProblem): String = str(
        when (p) {
            com.fortis.wallet.lightning.NameProblem.Length -> R.string.ln_address_rule_length
            com.fortis.wallet.lightning.NameProblem.Characters -> R.string.ln_address_rule_characters
            com.fortis.wallet.lightning.NameProblem.Edges -> R.string.ln_address_rule_edges
            com.fortis.wallet.lightning.NameProblem.DoubleDot -> R.string.ln_address_rule_double_dot
            com.fortis.wallet.lightning.NameProblem.Reserved -> R.string.ln_address_rule_reserved
        },
    )

    private fun lnNameErrorText(e: Exception): String = when (e) {
        is com.fortis.wallet.lightning.AccountError.NameTaken -> str(R.string.ln_address_err_taken)
        is com.fortis.wallet.lightning.AccountError.HasName -> str(R.string.ln_address_err_has_name)
        is com.fortis.wallet.lightning.AccountError.NameInvalid -> {
            val p = com.fortis.wallet.lightning.NameProblem.fromServer(e.reason)
            if (p != null) str(R.string.ln_address_err_invalid, nameRuleText(p)) else str(R.string.ln_address_err_invalid_other)
        }
        else -> str(R.string.ln_address_err_network)
    }

    /** An invoice into the wallet in view's own channel, issued and held by its LSP so the phone
     *  need not be running when it is paid (delivered when it next connects). */
    suspend fun channelInvoice(amountMsat: ULong): uniffi.wallet_ffi.LnReceiveQuote {
        val side = ln
        val s = accountSigner(side) ?: throw com.fortis.wallet.lightning.AccountError.Network("not started")
        val inv = withContext(Dispatchers.IO) { side.account.channelInvoice(s, amountMsat, "") }
        return uniffi.wallet_ffi.LnReceiveQuote(invoice = inv, amountMsat = amountMsat, feeMsat = 0uL, needsChannel = false)
    }

    /** An invoice paying into the wallet in view's Fortis account, as a quote the receive screen can show. */
    suspend fun accountInvoice(amountMsat: ULong): uniffi.wallet_ffi.LnReceiveQuote {
        val side = ln
        val s = accountSigner(side) ?: throw com.fortis.wallet.lightning.AccountError.Network("not started")
        val inv = withContext(Dispatchers.IO) { side.account.invoice(s, amountMsat, "") }
        return uniffi.wallet_ffi.LnReceiveQuote(invoice = inv, amountMsat = amountMsat, feeMsat = 0uL, needsChannel = false)
    }

    /** Pays [p] from [side]'s Fortis account: BOLT11 as is, LNURL / Lightning Address via its
     *  invoice. Only an invoice of [side]'s chain is paid (else [uniffi.wallet_ffi.LnFfiException.WrongChain]). */
    private suspend fun payFromAccount(side: LnSide, p: LnPlanPreview): String {
        val s = accountSigner(side) ?: throw com.fortis.wallet.lightning.AccountError.Network("not started")
        val offer = when (val t = p.target) {
            is uniffi.wallet_ffi.LnTarget.Bolt12Offer -> t.offer
            is uniffi.wallet_ffi.LnTarget.Unified ->
                (t.lightning as? uniffi.wallet_ffi.LnUnifiedLightning.Bolt12Offer)?.offer
            else -> null
        }
        if (offer != null) return payOfferFromAccount(side, s, p, offer)
        val (invoice, amount) = p.quotedInvoice?.let { it to p.quotedAmountMsat } ?: accountInvoice(side, p)
        val r = withContext(Dispatchers.IO) { side.account.pay(s, invoice, amount, p.maxFeeMsat) }
        side.accountSendBase = side.accountBalance?.balanceMsat ?: 0uL
        side.accountSendUntilMs = System.currentTimeMillis() + 90_000L
        side.accountSending = true
        return r.paymentHash
    }

    /** The invoice an account payment of [p] pays (fetched, for LNURL / a Lightning Address), and the
     *  amount to name with it (amountless invoices only). Only an invoice of [side]'s chain. */
    private suspend fun accountInvoice(side: LnSide, p: LnPlanPreview): Pair<String, ULong?> {
        val node = side.session.currentNode ?: throw com.fortis.wallet.lightning.AccountError.Network("not started")
        val (invoice, amount) = when (val t = p.target) {
            is uniffi.wallet_ffi.LnTarget.Bolt11 -> t.invoice to (if (t.amountMsat == null) p.amountMsat else null)
            is uniffi.wallet_ffi.LnTarget.Unified -> when (val l = t.lightning) {
                is uniffi.wallet_ffi.LnUnifiedLightning.Bolt11 -> l.invoice to (if (l.amountMsat == null) p.amountMsat else null)
                else -> throw Exception(str(R.string.ln_account_offer_unsupported))
            }
            is uniffi.wallet_ffi.LnTarget.LnurlPay, is uniffi.wallet_ffi.LnTarget.LightningAddress ->
                withContext(Dispatchers.IO) { node.lnurlInvoice(t, p.amountMsat) } to null
            else -> throw Exception(str(R.string.ln_account_offer_unsupported))
        }
        com.fortis.wallet.lightning.requireTargetChain(
            side.session.chain,
            uniffi.wallet_ffi.LnTarget.Bolt11(invoice = invoice, amountMsat = null, description = "", expirySecs = 0uL),
        )
        return invoice to amount
    }

    /** A BOLT12 offer from the Fortis balance: the LSP fetches the invoice and pays; waits for how it ended. */
    private suspend fun payOfferFromAccount(
        side: LnSide, s: com.fortis.wallet.lightning.AccountSigner, p: LnPlanPreview, offer: String,
    ): String {
        com.fortis.wallet.lightning.requireTargetChain(side.session.chain, p.target)
        val id = withContext(Dispatchers.IO) { side.account.payOffer(s, offer, p.amountMsat) }
        side.accountSendBase = side.accountBalance?.balanceMsat ?: 0uL
        side.accountSendUntilMs = System.currentTimeMillis() + 180_000L
        side.accountSending = true
        val end = System.currentTimeMillis() + 170_000L
        while (System.currentTimeMillis() < end) {
            val st = try {
                withContext(Dispatchers.IO) { side.account.payStatus(s, id) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                "pending" // a lost reply is not a result: ask again
            }
            when (st) {
                "succeeded" -> return id
                "failed" -> {
                    side.accountSending = false
                    throw uniffi.wallet_ffi.LnFfiException.Other(com.fortis.wallet.lightning.OFFER_FAILED)
                }
                "unknown" -> break
            }
            kotlinx.coroutines.delay(2_000)
        }
        throw uniffi.wallet_ffi.LnFfiException.PaymentStateUnknown()
    }

    private val topUpPrefs get() = getApplication<Application>().getSharedPreferences("lightning_topups", android.content.Context.MODE_PRIVATE)

    private fun loadTopUps(walletChain: String): Set<String> =
        topUpPrefs.getStringSet("t_$walletChain", null)?.toSet() ?: emptySet()

    /** Remembers [id] (a payment to the LSP that moved money to the Fortis balance), as soon as it is known, so that
     *  no History row can appear for it unexplained. */
    private fun rememberTopUp(side: LnSide, id: String) {
        side.topUps = side.topUps + id
        topUpPrefs.edit().putStringSet("t_${side.walletChain}", side.topUps).apply()
    }

    val lnTopUps: Set<String> get() = ln.topUps

    /** An offer from the channel: pays the LSP an invoice for the amount plus the fee reserve (it lands
     *  in the Fortis balance), waits for that credit, then has the LSP pay the offer from it. If the
     *  offer then fails, the money is in the Fortis balance and the message says so. */
    private suspend fun payOfferViaTopUp(side: LnSide, p: LnPlanPreview): String {
        val s = accountSigner(side) ?: throw com.fortis.wallet.lightning.AccountError.Network("not started")
        val offer = when (val t = p.target) {
            is uniffi.wallet_ffi.LnTarget.Bolt12Offer -> t.offer
            is uniffi.wallet_ffi.LnTarget.Unified ->
                (t.lightning as? uniffi.wallet_ffi.LnUnifiedLightning.Bolt12Offer)?.offer
            else -> null
        } ?: throw Exception(str(R.string.ln_account_offer_unsupported))
        com.fortis.wallet.lightning.requireTargetChain(side.session.chain, p.target)
        val total = p.amountMsat + com.fortis.wallet.lightning.offerReserveMsat(p.amountMsat)
        // Nothing has moved until this payment succeeds: its errors are shown as they are.
        val inv = try {
            withContext(Dispatchers.IO) { side.account.invoice(s, total, "") }
        } catch (e: CancellationException) {
            throw e
        } catch (e: com.fortis.wallet.lightning.AccountError) {
            // The server cannot take the move now (its custody is full, or it is unreachable): nothing has
            // moved, so pay the offer over the channel as before rather than fail a payment that could work.
            return side.session.pay(p.target, p.amountMsat)
        }
        side.topUpInFlightMsat = total
        val startedSecs = System.currentTimeMillis() / 1_000
        try {
            side.session.pay(uniffi.wallet_ffi.lnParse(inv, "bitcoin"), null).also { rememberTopUp(side, it) }
        } catch (e: Throwable) {
            // The wait can end with the outcome unknown while the payment is still going through (or has
            // gone through): remember it now, or its send and its credit show in History unexplained.
            runCatching {
                com.fortis.wallet.lightning.findTopUpPayment(side.session.payments(), total, startedSecs - 2, side.topUps)
            }.getOrNull()?.let { rememberTopUp(side, it) }
            side.topUpInFlightMsat = null
            throw e
        }
        val end = System.currentTimeMillis() + 45_000L
        var credited = false
        while (System.currentTimeMillis() < end) {
            val b = withContext(Dispatchers.IO) { runCatching { side.account.balance(s) }.getOrNull() }
            if (b != null) {
                side.accountBalance = b
                if (b.freeMsat >= total) { credited = true; break }
            }
            kotlinx.coroutines.delay(1_000)
        }
        side.topUpInFlightMsat = null
        // Paid but not credited yet: the money is on its way, so do not say it failed.
        if (!credited) throw uniffi.wallet_ffi.LnFfiException.PaymentStateUnknown()
        return try {
            payOfferFromAccount(side, s, p, offer)
        } catch (e: CancellationException) {
            throw e
        } catch (e: uniffi.wallet_ffi.LnFfiException.PaymentStateUnknown) {
            throw e
        } catch (e: Exception) {
            runCatching { refreshAccount(side) }
            throw Exception(str(R.string.ln_offer_topup_kept, errorText(e, "offer_topup")))
        }
    }

    val closingLightningChannel: Boolean get() = ln.closing

    /** Set when the cooperative close failed because the LSP could not be reached: the
     *  settings screen then offers a force close, which the user has to choose. */
    val offerForceClose: Boolean get() = ln.offerForceClose

    /** The wallet holds [deltaSat] more (less) than the newest move in counted: the channel opening fee was
     *  an estimate. Settles that move against the real fee so the history adds up (fee-sized gaps only). */
    fun settleMoveInFee(deltaSat: Long) = viewModelScope.launch {
        val side = ln
        val id = side.wallet?.id ?: return@launch
        val fixed = com.fortis.wallet.lightning.adjustLatestMoveIn(store.lnMoves(id), deltaSat) ?: return@launch
        runCatching { store.setLnMoves(id, fixed) }
        side.lnMoves = fixed
    }

    /** The node now knows what the closing transaction pays this wallet ([payoutSat]): settles the newest
     *  close record against it so the history shows the real fee and what arrives. */
    fun settleCloseMove(payoutSat: Long) = viewModelScope.launch {
        val side = ln
        val id = side.wallet?.id ?: return@launch
        val fixed = com.fortis.wallet.lightning.adjustLatestClose(store.lnMoves(id), payoutSat) ?: return@launch
        runCatching { store.setLnMoves(id, fixed) }
        side.lnMoves = fixed
    }

    /** Adds the history entry for a channel's funding transaction (once per transaction): the
     *  user can see it and open it in the explorer. It moves no money of its own (the move in did). */
    private suspend fun recordChannelOpen(side: LnSide, txid: String) {
        val id = side.wallet?.id ?: return
        val current = store.lnMoves(id)
        if (current.any { it.kind == "open" && it.txid == txid }) return
        val funded = current.lastOrNull { it.kind == "in" }?.amountSat ?: 0L
        val entry = com.fortis.wallet.lightning.LnMove(System.currentTimeMillis() / 1_000, funded, funded, 0L, "", null, "open", txid)
        runCatching { store.addLnMove(id, entry) }
        side.lnMoves = current + entry
    }

    /** Adds the history entry for a cancelled stuck channel (once): its funds came back out. */
    private suspend fun recordCancelledChannel(side: LnSide) {
        val id = side.wallet?.id ?: return
        val to = moveTargetWallet(side.walletChain)?.display ?: ""
        val current = store.lnMoves(id)
        val entry = com.fortis.wallet.lightning.cancelMoveFor(current, System.currentTimeMillis() / 1_000, to) ?: return
        runCatching { store.addLnMove(id, entry) }
        side.lnMoves = current + entry
    }

    /** Gives up a channel whose funding transaction never reached the network ([LightningSession.stuckChannel]):
     *  the channel is force closed (nothing is at stake in it), its pending transfer dropped, the coins the
     *  node still holds go back to an on-chain wallet of the chain, and the "moved in" history entry
     *  that never happened is answered by a "close" entry. The session does this by itself; this is the manual button for when it could not. */
    fun cancelStuckChannel(walletChain: String = ln.walletChain) = viewModelScope.launch {
        val side = lnSide(walletChain)
        if (side.closing) return@launch
        if (!reauth.consume()) {
            side.closeError = str(R.string.reauth_needed)
            return@launch
        }
        side.closeError = null
        val sweep = moveTargetWallet(side.walletChain)
        if (sweep == null) {
            side.closeError = noOnchainWalletText(side)
            return@launch
        }
        val s = withContext(Dispatchers.Default) { ensureSession(sweep.id, quiet = true) }
        if (s == null) {
            side.closeError = str(R.string.error_open_wallet)
            return@launch
        }
        side.closing = true
        try {
            val addr = s.receiveAddress(sweep.nextReceive).address
            val txid = side.session.cancelStuckChannel(addr)
            if (txid != null) updateConfig(sweep.id) { it.copy(nextReceive = it.nextReceive + 1) }
            recordCancelledChannel(side)
            refreshSoon()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            side.closeError = errorText(e, "cancel_stuck_channel")
        } finally {
            side.closing = false
        }
    }

    /** Cancels a transfer to Lightning that never became a channel and returns the deposit to an
     *  on-chain wallet of the chain (the button on the Move to Lightning screen). */
    fun cancelTransferToLightning(walletChain: String = ln.walletChain) = viewModelScope.launch {
        val side = lnSide(walletChain)
        if (side.closing) return@launch
        if (!reauth.consume()) {
            side.closeError = str(R.string.reauth_needed)
            return@launch
        }
        side.closeError = null
        val sweep = moveTargetWallet(side.walletChain)
        if (sweep == null) {
            side.closeError = noOnchainWalletText(side)
            return@launch
        }
        val s = withContext(Dispatchers.Default) { ensureSession(sweep.id, quiet = true) }
        if (s == null) {
            side.closeError = str(R.string.error_open_wallet)
            return@launch
        }
        side.closing = true
        try {
            val addr = s.receiveAddress(sweep.nextReceive).address
            val txid = side.session.cancelTransfer(addr)
            if (txid != null) updateConfig(sweep.id) { it.copy(nextReceive = it.nextReceive + 1) }
            refreshSoon()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            side.closeError = errorText(e, "cancel_transfer")
        } finally {
            side.closing = false
        }
    }

    fun dismissForceCloseOffer(walletChain: String = ln.walletChain) { lnSide(walletChain).offerForceClose = false }

    /** Why the last close of the Lightning channel failed, shown in the Lightning settings card. */
    val lightningCloseError: String? get() = ln.closeError

    /** Closes the channel of the Lightning wallet on [walletChain] and moves its funds to an
     *  on-chain wallet of that chain (none: the close is refused with a message).
     *  [force] broadcasts the latest commitment instead of asking the LSP: the funds are locked
     *  for the LSP's CSV delay and the fees are higher. Only ever from the user's explicit choice. */
    fun closeLightningAndMoveToOnchain(
        force: Boolean = false,
        feePaymentId: String? = null,
        feeSat: Long = 0L,
        walletChain: String = ln.walletChain,
        requireReauth: Boolean = true,
    ) = viewModelScope.launch {
        val side = lnSide(walletChain)
        if (side.closing) return@launch
        if (requireReauth && !reauth.consume()) {
            side.closeError = str(R.string.reauth_needed)
            return@launch
        }
        side.offerForceClose = false
        side.closeError = null
        val sweep = moveTargetWallet(side.walletChain)
        if (sweep == null) {
            side.closeError = noOnchainWalletText(side)
            return@launch
        }
        val s = withContext(Dispatchers.Default) { ensureSession(sweep.id, quiet = true) }
        if (s == null) {
            side.closeError = str(R.string.error_open_wallet)
            return@launch
        }
        side.closing = true
        try {
            val addr = s.receiveAddress(sweep.nextReceive).address
            val before = (side.session.state.value as? com.fortis.wallet.lightning.LnState.Ready)?.balances?.lightningSat?.toLong() ?: 0L
            val txid = side.session.closeAndSweep(addr, force)
            if (txid != null) {
                updateConfig(sweep.id) { it.copy(nextReceive = it.nextReceive + 1) }
            }
            // The closing fee is not known here: the record shows what left the channel.
            if (before > 0L) recordLnMove(side, before + feeSat, before, feeSat, sweep.display, feePaymentId, "close")
            refreshSoon()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            side.closeError = errorText(e, "close_channel")
            // A cooperative close needs the LSP online. If it is not, say so and let the user decide.
            if (!force && e is uniffi.wallet_ffi.LnFfiException.LspUnreachable) side.offerForceClose = true
        } finally {
            side.closing = false
        }
    }

    /** Start the node of each Lightning wallet the app has whenever the app is unlocked, whichever
     *  wallet is selected; stop it when there is none or the app is locked. A no-op while a
     *  node already runs (or is starting) for its wallet: opening another wallet must not
     *  restart it. An Error state is retried. */
    private fun syncLightning() = lnSides.forEach { syncLightning(it) }

    private fun syncLightning(side: LnSide) {
        val c = side.wallet
        val secret = appSecret
        if (secret == null || c == null) {
            side.session.onRelocked()
            return
        }
        // No early return on "already running": a start can still be in progress when the app
        // is locked and unlocked again, and its queued onRelocked would then leave the node Off.
        // LightningSession.onUnlocked is itself a no-op for the wallet whose node is Ready.
        val gen = lockGeneration
        viewModelScope.launch(Dispatchers.Default) {
            val seed = lightningSeedCopy(c, secret, gen) ?: return@launch
            try {
                // On the main thread, like lock(): if the app was locked (or the wallet removed)
                // while the seed was unsealed, do not start a node now. onUnlocked's launch runs
                // up to its lock at once here, so it queues before any later onRelocked.
                withContext(Dispatchers.Main) {
                    if (lockGeneration == gen && appSecret != null && side.wallet?.id == c.id) {
                        side.session.onUnlocked(c.id, seed)
                    }
                }
            } finally {
                seed.fill(0)
            }
        }
    }

    /** Whether "Add wallet" may offer Lightning (XBT): `/ln/info`'s `xbt` object is enabled. */
    var xbtLightningEnabled by mutableStateOf(false); private set

    /** Debug builds (.dev / .dev2) always offer Lightning (XBT). */
    val lightningDebug: Boolean get() = BuildConfig.DEBUG

    /** Can a Lightning wallet on [chain] be added now (one per chain; XBT only while offered). */
    fun canAddLightning(chain: String): Boolean =
        canAddLightningWallet(wallets, chain, xbtLightningEnabled, lightningDebug)

    /** The Lightning wallets the create ([restoring] false) or restore screen offers: a restore
     *  is never gated on the edge's switch. */
    fun lightningOnboardChoices(restoring: Boolean): List<String> =
        com.fortis.wallet.lightning.lightningOnboardChoices(wallets, restoring, xbtLightningEnabled, lightningDebug)

    /** Re-reads whether the edge offers Lightning (XBT) (an old edge has no `xbt`: not offered). */
    fun refreshXbtLightningOffered() = viewModelScope.launch {
        if (!canAddLightningWallet(wallets, LN_XBT_CHAIN, xbtEnabled = true, debug = true)) return@launch
        xbtLightningEnabled = withContext(Dispatchers.IO) {
            runCatching { EdgeLnInfoApi(http, HOSTED_EDGE, uniffi.wallet_ffi.LnChain.XBT) { lnToken(LN_XBT_CHAIN) }.fetch().enabled }
                .getOrDefault(false)
        }
    }

    init {
        lnSessions.all.forEach { it.errorReporter = { where, t -> reportError(where, t) } }
        fortis.unlockedFunder = funder
        viewModelScope.launch {
            val s = store.load()
            ownServers = listOf("btc", "xbt").associateWith { store.ownServerPrefs(it) }
            wallets = s.wallets
            selectedId = s.selectedId
            lockMode = s.lockMode
            appWrapped = s.appWrapped
            resolvePhase()
        }
    }

    private fun resolvePhase() {
        phase = when {
            wallets.isEmpty() -> Phase.Onboard
            wallets.all { it.watchOnly } -> Phase.Shell // no lock exists yet to check
            appSecret == null -> Phase.AppLock
            else -> Phase.Shell
        }
        if (phase == Phase.Shell) {
            routePendingSend()
            routePendingPush()
            enterTab()
        }
    }

    /** Send [pendingSendText] where it belongs, now that the wallets are loaded and the app is
     *  open: the Lightning wallet, a BTC wallet, or (no Lightning wallet for a Lightning-only
     *  target) the prompt to create one, which drops the text. Before that it waits. */
    private fun routePendingSend() {
        val target = pendingSendTarget() ?: return
        if (selectedId != target.id) {
            selectedId = target.id
            viewModelScope.launch { store.setSelected(target.id) }
            resetView()
        }
        nav = NavTab.Wallet
    }

    /** The wallet [pendingSendText] opens in, or null to wait (wallets not loaded, app not
     *  open) or when it cannot go anywhere. A Lightning-only target with no Lightning wallet
     *  raises the create prompt and drops the text. */
    private fun pendingSendTarget(): WalletConfig? {
        val text = pendingSendText ?: return null
        if (phase != Phase.Shell) return null
        return when (val route = pendingLinkRoute(wallets, text, "bitcoin") ?: return null) {
            is com.fortis.wallet.ui.LightningLinkRoute.OpenLightningWallet -> wallets.firstOrNull { it.id == route.id }
            is com.fortis.wallet.ui.LightningLinkRoute.CreateLightningWallet -> {
                pendingSendText = null
                promptLightningWallet(route.chain)
                null
            }
            com.fortis.wallet.ui.LightningLinkRoute.OnChain -> onChainSendWallet()
        }
    }

    /** Prepare state for the nav tab currently in view. The Wallet tab's
     *  composable drives the actual refresh loop. */
    private fun enterTab() {
        if (nav == NavTab.Wallet) {
            val id = selectedId
            // The Lightning wallet has no on-chain session or backend: its tab runs on the node.
            if (config?.isLightning == true) return
            if (id == null || ensureSession(id) == null) { nav = NavTab.Home; return }
            ensureBackend()
        }
    }

    /** Unseal a wallet with the in-memory app secret (no extra prompt).
     *  `quiet` suppresses the error banner (used by the bulk balance scan). */
    private fun ensureSession(id: String, quiet: Boolean = false): WalletSession? {
        synchronized(sessions) { sessions[id]?.let { return it } }
        val c = wallets.firstOrNull { it.id == id } ?: return null
        if (c.isLightning) return null // no on-chain session: its keys are [ensureLightningKeys]
        val gen = lockGeneration
        return try {
            val session = if (c.watchOnly) {
                WalletSession.watchOnly(c.chain, c.network, c.xpub ?: return null)
            } else {
                val secret = appSecret ?: return null
                val (mnemonic, passphrase) = unsealSeed(c.sealed!!, c.salt!!, secret)
                WalletSession.signing(c.chain, c.network, mnemonic, passphrase)
            }
            synchronized(sessions) {
                if (lockGeneration != gen || (!c.watchOnly && appSecret == null)) {
                    session.close()
                    return null
                }
                sessions[id]?.let { existing ->
                    session.close()
                    return existing
                }
                session.setIndices(c.nextReceive, c.nextChange)
                sessions[id] = session
                session
            }
        } catch (e: Exception) {
            if (!quiet) error = e.message ?: str(R.string.error_open_wallet)
            null
        }
    }

    /** The Lightning wallet's node keys, cached until lock. Guarded by its own monitor. */
    private val lnKeys = mutableMapOf<String, LightningWalletKeys>()

    /** Bumped by [lock] (inside the [lnKeys] monitor): work begun before a lock sees it changed. */
    @Volatile private var lockGeneration = 0L

    /** A copy of the Lightning wallet's node seed (the caller wipes it), unsealing its keys with
     *  [secret] when they are not cached. The unseal (Argon2) runs outside the [lnKeys] monitor,
     *  so [lock] never waits on it; the seed is copied inside it, so [lock] cannot close the keys
     *  in between. Null when the app was locked meanwhile ([gen] is stale) or the unseal failed. */
    private fun lightningSeedCopy(c: WalletConfig, secret: String, gen: Long): ByteArray? =
        (lightningSeedRead(c, secret, gen) as? OtherLightningSeed.Seed)?.bytes

    /** [lightningSeedCopy] as a typed result, so a lock race ([OtherLightningSeed.LockRace]: [gen]
     *  is stale) is never confused with a seed that can't be read under the valid [secret]
     *  ([OtherLightningSeed.Unreadable]). */
    private fun lightningSeedRead(c: WalletConfig, secret: String, gen: Long): OtherLightningSeed {
        synchronized(lnKeys) {
            if (lockGeneration != gen) return OtherLightningSeed.LockRace
            lnKeys[c.id]?.let { return OtherLightningSeed.Seed(it.copySeed()) }
        }
        val keys = try {
            val (mnemonic, passphrase) = unsealSeed(c.sealed!!, c.salt!!, secret)
            LightningWalletKeys.fromMnemonic(mnemonic, passphrase)
        } catch (e: Exception) {
            // Locked meanwhile (the secret may be gone with it): a race, not a corrupt seed.
            synchronized(lnKeys) { if (lockGeneration != gen) return OtherLightningSeed.LockRace }
            return OtherLightningSeed.Unreadable(e)
        }
        synchronized(lnKeys) {
            if (lockGeneration != gen) { keys.close(); return OtherLightningSeed.LockRace }
            lnKeys[c.id]?.let { cached -> keys.close(); return OtherLightningSeed.Seed(cached.copySeed()) }
            lnKeys[c.id] = keys
            return OtherLightningSeed.Seed(keys.copySeed())
        }
    }

    /** Confirmed and pending balances (sat) per wallet id, for the Home / Settings
     *  overviews. Absent = not yet known. */
    private var overview by mutableStateOf(OverviewBalances())
    val walletBalances: Map<String, Long> get() = overview.confirmed
    /** What can be spent: coins in a block, not your own pending change. */
    val swapBalances: Map<String, Long> get() = overview.settled
    val walletPending: Map<String, Long> get() = overview.pending
    private val overviewBackends = java.util.concurrent.ConcurrentHashMap<String, Backend>()
    private val balanceLock = Any()
    private var scanningAll = false

    /** Record one wallet's balance — serialised, since the bulk scan runs off the
     *  main thread while [refresh] writes from it. */
    private fun setWalletBalance(id: String, b: Balances) = synchronized(balanceLock) {
        overview = overview.with(id, b)
    }

    private fun setCoinPrices(chain: String, prices: Map<String, Double>) = synchronized(balanceLock) {
        coinPrices = coinPrices + (chain to prices)
    }

    /** Scan every wallet's balance in the background; failures leave that
     *  wallet's entry absent. Off the main thread — unsealing runs Argon2id. */
    fun refreshAllBalances() {
        if (appSecret == null || scanningAll) return
        // Each Lightning wallet's balance held by Fortis (shown on Home too).
        lnSides.forEach { side -> viewModelScope.launch { refreshAccount(side) } }
        scanningAll = true
        viewModelScope.launch(Dispatchers.Default) {
            try {
                val priced = HashSet<String>()
                for (w in wallets.toList()) {
                    val s = ensureSession(w.id, quiet = true) ?: continue
                    val id = w.id
                    val b = overviewBackend(w, s)
                    runCatching { b.prewarm() }
                    if (unseenSends(id).isEmpty()) {
                        runCatching { b.balances() }.getOrNull()?.let { setWalletBalance(id, it) }
                    } else {
                        // A payment sent from here the server may not list yet: its history decides.
                        runCatching { b.balancesAndHistory(50) }.getOrNull()?.let { (bal, h) ->
                            setWalletBalance(id, withLocalSends(bal, h, unseenSends(id, h)).first)
                        }
                    }
                    // one price lookup per chain, reused across its wallets
                    if (priced.add(w.chain)) {
                        runCatching { b.prices() }.getOrNull()?.let { setCoinPrices(w.chain, it) }
                    }
                }
            } finally {
                scanningAll = false
            }
        }
    }

    /** The hosted edge (or the chain's own server) as an Esplora backend for any
     *  wallet (not just the one in view), shared by the balance scan and the swap funder. */
    private fun overviewBackend(w: WalletConfig, s: WalletSession): Backend {
        val id = w.id
        return overviewBackends.getOrPut(id) {
            val own = planFor(w).primary as? BackendTarget.Esplora
            if (own != null) return@getOrPut EsploraBackend(
                http, own.url, s.view,
                { (wallets.firstOrNull { it.id == id } ?: w).let { c -> c.nextReceive to c.nextChange } },
                chain = w.chain, txCache = txCache,
            )
            EsploraBackend(
                http, "$HOSTED_EDGE/${w.chain}", s.view,
                { (wallets.firstOrNull { it.id == id } ?: w).let { c -> c.nextReceive to c.nextChange } },
                w.backendToken ?: "",
                "$HOSTED_EDGE/pricing",
                bulkPrewarm = w.chain == "btc",
                chain = w.chain,
                txCache = txCache,
                batchScan = true,
            ) {
                val fresh = edgeRegister(http, HOSTED_EDGE)
                updateConfig(id) { it.copy(backendToken = fresh) }
                fresh
            }
        }
    }

    /**
     * Funds a swap's HTLC from its from-wallet, over the ordinary send path:
     * `plan_payment` to the HTLC address plus the commission (0.5%, at least 400 sat)
     * (`ServiceFee`, to the `/pricing` address — which the engine already checked
     * is the terms' fee address), then `sign_funding_tx`, then broadcast. The
     * txid (computed from the signed hex) and the signed hex are saved as
     * `pendingFundingTxid` / `pendingFundingHex` before the broadcast, so a
     * process death or lost answer in between can't fund twice: the engine
     * re-sends that same tx. `null` while the app is locked (the engine then
     * notifies NEED_FUNDING).
     */
    fun swapFunder(swaps: SwapStore): com.fortis.wallet.swap.Funder = com.fortis.wallet.swap.Funder { r, htlc ->
        if (appSecret == null) return@Funder null
        val w = wallets.firstOrNull { it.id == r.fromWalletId } ?: error("the swap's wallet was removed")
        require(w.chain == r.sendChain) { "the swap's wallet is on the wrong chain" }
        require(!w.watchOnly) { "a watch-only wallet can't fund a swap" }
        val s = withContext(Dispatchers.Default) { ensureSession(w.id, quiet = true) } ?: return@Funder null
        val b = overviewBackend(w, s)
        // From the edge itself: the wallet's own server (if set) has no pricing.
        val pricing = fetchPricing(http, "$HOSTED_EDGE/pricing") ?: error("the edge advertises no commission address")
        val terms = org.json.JSONObject(r.termsJson ?: error("no terms yet"))
        require(pricing.address == terms.getString("fee_address")) { "the commission address changed" }
        val fee = uniffi.wallet_ffi.ServiceFee(pricing.address, 50u, com.fortis.wallet.ui.screens.SWAP_FEE_FLOOR_SAT.toULong(), 0uL)
        // Capped like every swap spend: a hostile edge's estimate can't make funding a gift to miners.
        val feerate = b.feerateSatVb(6).coerceIn(1uL, uniffi.wallet_ffi.maxSwapFeerateSatVb())
        val spent = spentLocally(w.id)
        // The coins the user chose when they started the swap (coin control), else the wallet picks.
        val utxos = com.fortis.wallet.wallet.coinsForSwapFunding(b.utxos(1u).filterNot { "${it.txid}:${it.vout}" in spent }, r.fundingCoins)
        require(utxos.isNotEmpty()) { str(R.string.error_no_coins) }
        s.setIndices(w.nextReceive, w.nextChange)
        // On BTC, an OP_RETURN the XBT chain can't mine: the funding can't be replayed there.
        val plan = s.view.planPayment(
            utxos, listOf(uniffi.wallet_ffi.PayTo(htlc.address, htlc.amountSat)), feerate, 1u,
            com.fortis.wallet.swap.swapFundingGuard(w.chain), fee, false,
        )
        val signed = s.sign(plan.txHex, plan.selected)
        val txid = uniffi.wallet_ffi.txidOf(signed)
        // Saved before the broadcast: the engine re-sends this exact tx until it is
        // seen (or definitively rejected) and never plans a second funding meanwhile.
        val rec = swaps.get(r.id) ?: error("the swap record is gone")
        swaps.put(rec.copy(pendingFundingTxid = txid, pendingFundingHex = signed))
        b.broadcast(signed)
        runCatching { noteLocalSend(localSend(w, s, plan, txid, htlc.address)) }
        val idx = s.view.nextIndices()
        updateConfig(w.id) { it.copy(nextChange = maxOf(it.nextChange, idx.nextChange.toInt())) }
        txid
    }

    // --- timelocks (the Timelock tab of an on-chain wallet; the flows live in lock/LockEngine) ---

    /** The in-view wallet's locks, soonest unlock first. */
    var timelocks by mutableStateOf<List<com.fortis.wallet.lock.LockRecord>>(emptyList()); private set

    /** The in-view wallet's chain's median time past (unix seconds), once known: the clock a lock opens by. */
    var timelockMedian by mutableStateOf<Long?>(null); private set

    /** The chain's last 11 block times, newest first, once known: how far each lock is from opening. */
    var timelockBlockTimes by mutableStateOf<List<Long>?>(null); private set

    /** A lock is being made or opened: the screen disables its buttons. */
    var timelockBusy by mutableStateOf(false); private set
    /** What the busy lock work is: a new lock being made (true) or one being opened (false). Drives the screen's spinner text. */
    var timelockCreating by mutableStateOf(false); private set
    /** The locks are being read against the chain (the Timelock tab shows a spinner while its list is still empty). */
    var timelockLoading by mutableStateOf(false); private set
    var timelockError by mutableStateOf<String?>(null)
    /** The lock the error belongs to (an unlock that failed), or null when it belongs to the lock form. The screen
     *  shows the error under the button that threw it. */
    var timelockErrorId by mutableStateOf<String?>(null); private set

    private val timelockLock = kotlinx.coroutines.sync.Mutex()

    /** When each lock's last automatic unlock was tried (unix seconds), so a failing one waits between tries. */
    private val timelockAutoTried = HashMap<String, Long>()

    /** Opens the wallet's ready locks by themselves (if the user hasn't turned that off): it only pays the coins
     *  back to this wallet, so nothing here sends value anywhere else. */
    private suspend fun autoUnlockReady(w: WalletConfig, s: WalletSession, engine: com.fortis.wallet.lock.LockEngine) {
        if (appSecret == null || timelockBusy || !fortis.lockStore.autoUnlock()) return
        val median = timelockMedian
        val now = System.currentTimeMillis() / 1000
        val due = fortis.lockStore.all().filter {
            it.walletId == w.id && com.fortis.wallet.lock.shouldAutoUnlock(it, median, timelockAutoTried[it.id], now)
        }
        for (rec in due) {
            timelockAutoTried[rec.id] = now
            timelockBusy = true
            try {
                engine.unlock(rec, ChainLockWallet(w, s))
            } catch (_: com.fortis.wallet.lock.LockNotYet) {
                // the node's own clock is behind ours: the next pass tries again
            } catch (e: Exception) {
                // A background try never puts a red message on the screen: it tries again after a while, and
                // "Unlock now" shows the reason if the user asks for it.
            } finally {
                timelockBusy = false
            }
        }
        if (due.isNotEmpty()) refresh()
    }

    /** The "unlock by itself" setting. */
    var timelockAuto by mutableStateOf(true); private set

    fun loadTimelockAuto() { viewModelScope.launch { timelockAuto = fortis.lockStore.autoUnlock() } }

    fun changeTimelockAuto(on: Boolean) {
        timelockAuto = on
        viewModelScope.launch { fortis.lockStore.setAutoUnlock(on) }
    }

    /** Wallets whose history was already searched for locks this run (a restore finds them from their funding tx). */
    private val timelockSearched = HashSet<String>()

    /** Whether [c] can hold timelocks: a software on-chain wallet on mainnet. */
    fun timelockOffered(c: WalletConfig?): Boolean = c != null && !c.isLightning && !c.watchOnly && !c.hardware &&
        (c.network == "mainnet" || c.network == "bitcoin")

    /** [w] as the lock engine's wallet: funding over the ordinary send path, unlocking to its next receive address. */
    private inner class ChainLockWallet(val w: WalletConfig, val s: WalletSession) : com.fortis.wallet.lock.LockWallet {
        override val walletId get() = w.id
        override val chain get() = w.chain
        override val seed: String get() = s.fingerprint ?: ""
        private val b get() = overviewBackend(w, s)
        private var plan: FundingPlan? = null

        private suspend fun coins(): List<uniffi.wallet_ffi.WalletUtxo> {
            val spent = spentLocally(w.id)
            return withCoinChoice(b.utxos(1u).filterNot { "${it.txid}:${it.vout}" in spent })
        }

        override suspend fun availableSat(): Long = coins().sumOf { it.valueSat.toLong() }

        override suspend fun signFunding(spec: com.fortis.wallet.lock.LockSpec, amountSat: Long): String? {
            if (appSecret == null) return null
            val feerate = b.feerateSatVb(6).coerceIn(1uL, uniffi.wallet_ffi.maxSwapFeerateSatVb())
            val utxos = coins()
            require(utxos.isNotEmpty()) { str(R.string.error_no_coins) }
            s.setIndices(w.nextReceive, w.nextChange)
            // The marker is the one OP_RETURN: on BTC 100 bytes, so the funding can't be replayed on XBT.
            // The hosted server refuses a broadcast that pays no service fee, so a lock's funding pays the same
            // fee a Send does (opening it later needs none: its coins already paid).
            // Read from the backend now: the screen's status can be empty for a moment after unlocking, and a
            // funding built without the fee would be refused.
            val serviceFee = (b.servicePricing() ?: status?.pricing)?.let {
                uniffi.wallet_ffi.ServiceFee(it.address, it.bps.toUInt(), it.floorSat.toULong(), it.capSat.toULong())
            }
            val p = s.view.planPayment(
                utxos, listOf(uniffi.wallet_ffi.PayTo(spec.address, amountSat.toULong())), feerate, 1u,
                spec.markerHex.chunked(2).map { it.toInt(16).toByte() }.toByteArray(), serviceFee, false,
            )
            plan = p
            return s.sign(p.txHex, p.selected)
        }

        override suspend fun receiveAddress(): String = s.receiveAddress(w.nextReceive).address

        override suspend fun sent(hex: String) {
            val p = plan
            if (p != null) {
                runCatching { noteLocalSend(localSend(w, s, p, uniffi.wallet_ffi.txidOf(hex), "")) }
                val idx = s.view.nextIndices()
                updateConfig(w.id) { it.copy(nextChange = maxOf(it.nextChange, idx.nextChange.toInt())) }
            }
        }
    }

    private fun lockEngine(w: WalletConfig, s: WalletSession): com.fortis.wallet.lock.LockEngine = com.fortis.wallet.lock.LockEngine(
        fortis.lockStore, fortis.swapChain,
        com.fortis.wallet.lock.FfiLockCrypto(s.wallet ?: error("watch-only"), w.network),
    ) { System.currentTimeMillis() / 1000 }

    private fun timelockMessage(e: Exception): String = when (e) {
        is com.fortis.wallet.lock.LockRefused -> when (e.problem) {
            com.fortis.wallet.lock.LockProblem.TOO_SHORT -> str(R.string.timelock_err_short)
            com.fortis.wallet.lock.LockProblem.TOO_LONG -> str(R.string.timelock_err_long)
            com.fortis.wallet.lock.LockProblem.AMOUNT_TOO_SMALL -> str(R.string.timelock_err_small, com.fortis.wallet.lock.MIN_LOCK_SAT)
            com.fortis.wallet.lock.LockProblem.NOT_ENOUGH -> str(R.string.timelock_err_funds)
            null -> if (e.message == "locked") str(R.string.timelock_err_locked) else (e.message ?: str(R.string.timelock_err_generic))
        }
        is com.fortis.wallet.lock.LockNotYet -> str(R.string.timelock_err_not_yet)
        else -> when (com.fortis.wallet.lock.lockErrorKind(e.message)) {
            com.fortis.wallet.lock.LockErrorKind.SERVICE_FEE -> str(R.string.timelock_err_service)
            com.fortis.wallet.lock.LockErrorKind.GENERIC -> str(R.string.timelock_err_generic)
            com.fortis.wallet.lock.LockErrorKind.AS_IS -> e.message ?: str(R.string.timelock_err_generic)
        }
    }

    /** A stale lock message goes when the Timelock tab is opened. */
    fun clearTimelockError() { timelockError = null; timelockErrorId = null }

    /** Re-reads the in-view wallet's locks against the chain (and finds ones its history funded, once per run). */
    fun refreshTimelocks() {
        val w = config?.takeIf { timelockOffered(it) } ?: return
        viewModelScope.launch {
            // What is saved on this phone shows at once; the chain's answer updates it a moment later.
            if (selectedId == w.id) {
                timelocks = com.fortis.wallet.lock.sortedForList(fortis.lockStore.all().filter { it.walletId == w.id })
            }
            timelockLoading = true
            val s = withContext(Dispatchers.Default) { ensureSession(w.id, quiet = true) }
            if (s == null) { timelockLoading = false; return@launch }
            val engine = lockEngine(w, s)
            timelockLock.withLock { // one pass at a time: two could both open the same lock
                runCatching {
                    if (history.isNotEmpty() && timelockSearched.add(w.id)) {
                        engine.restore(ChainLockWallet(w, s), history.filter { it.send }.map { it.txid })
                    }
                    fortis.lockStore.all().filter { it.walletId == w.id }.forEach { engine.refresh(it) }
                    timelockMedian = engine.medianTime(w.chain)
                    timelockBlockTimes = runCatching { engine.blockTimes(w.chain) }.getOrNull()
                }
                autoUnlockReady(w, s, engine)
            }
            if (selectedId == w.id) {
                timelocks = com.fortis.wallet.lock.sortedForList(fortis.lockStore.all().filter { it.walletId == w.id })
            }
            timelockLoading = false
        }
    }

    /** Locks [amountSat] of the in-view wallet for [n] [unit]s. Refused (with the reason in [timelockError]) before anything is signed. */
    fun createTimelock(unit: com.fortis.wallet.lock.LockUnit, n: Long, amountSat: Long) = createTimelock(amountSat) { e, lw ->
        e.create(lw, unit, n, amountSat)
    }

    /** Locks [amountSat] of the in-view wallet until the unix time [locktime] (a date the user chose). */
    fun createTimelockAt(locktime: Long, amountSat: Long) = createTimelock(amountSat) { e, lw -> e.createAt(lw, locktime, amountSat) }

    private fun createTimelock(
        @Suppress("UNUSED_PARAMETER") amountSat: Long,
        make: suspend (com.fortis.wallet.lock.LockEngine, com.fortis.wallet.lock.LockWallet) -> Unit,
    ) {
        val w = config?.takeIf { timelockOffered(it) } ?: return
        if (timelockBusy) return
        timelockBusy = true; timelockCreating = true; timelockError = null; timelockErrorId = null
        viewModelScope.launch {
            try {
                val s = withContext(Dispatchers.Default) { ensureSession(w.id) } ?: error(str(R.string.timelock_err_locked))
                make(lockEngine(w, s), ChainLockWallet(w, s))
            } catch (e: Exception) {
                timelockError = timelockMessage(e)
            } finally {
                // The new lock is in the list before the spinner goes, so there is no empty moment between them.
                if (selectedId == w.id) {
                    timelocks = com.fortis.wallet.lock.sortedForList(fortis.lockStore.all().filter { it.walletId == w.id })
                }
                timelockBusy = false
                refreshTimelocks()
                refresh()
            }
        }
    }

    /** The backup text for lock [id] (see [com.fortis.wallet.lock.lockBackupText]) and its descriptor alone; null while the app is locked. */
    suspend fun timelockBackup(id: String): TimelockBackup? {
        val w = config?.takeIf { timelockOffered(it) } ?: return null
        val rec = fortis.lockStore.get(id)?.takeIf { it.walletId == w.id } ?: return null
        val s = withContext(Dispatchers.Default) { ensureSession(w.id, quiet = true) } ?: return null
        val d = com.fortis.wallet.lock.FfiLockCrypto(s.wallet ?: return null, w.network)
            .details(rec.chain, rec.index, rec.locktimeSec, rec.amountSat)
        return TimelockBackup(com.fortis.wallet.lock.lockBackupText(rec, d), d.descriptor)
    }

    /** Opens a lock whose time has come, paying its coins back to this wallet. */
    fun unlockTimelock(id: String) {
        val w = config?.takeIf { timelockOffered(it) } ?: return
        if (timelockBusy) return
        timelockBusy = true; timelockCreating = false; timelockError = null; timelockErrorId = null
        viewModelScope.launch {
            try {
                val rec = fortis.lockStore.get(id)?.takeIf { it.walletId == w.id } ?: return@launch
                val s = withContext(Dispatchers.Default) { ensureSession(w.id) } ?: error(str(R.string.timelock_err_locked))
                lockEngine(w, s).unlock(rec, ChainLockWallet(w, s))
            } catch (e: Exception) {
                timelockError = timelockMessage(e); timelockErrorId = id
            } finally {
                timelockBusy = false
                refreshTimelocks()
                refresh()
            }
        }
    }

    // --- swaps (P2P BTC ⇄ XBT; the engine itself lives in FortisApplication) ---

    /** The edge's swap quote; `null` while unknown, or when the edge has swaps off
     *  (`/swap/quote` → 404). The Home Swap button hides then. */
    var swapQuote by mutableStateOf<Quote?>(null); private set

    /** Every swap on this phone, newest first (re-read from the store). */
    var swaps by mutableStateOf<List<SwapRecord>>(emptyList()); private set

    /** Which swap screen is open over the Shell, or `null` for the nav tabs. */
    var swapRoute by mutableStateOf<SwapRoute?>(null); private set

    /** A create / take / accept is in flight: the screens disable their buttons. */
    var swapBusy by mutableStateOf(false); private set

    /** A taken share code whose terms are showing, awaiting Accept or Decline. */
    var takePreview by mutableStateOf<TakePreview?>(null); private set

    /** Wallets that may swap: seed wallets only (no watch-only, no hardware). */
    /** The wallets that can sign a swap: software on-chain wallets (never the Lightning wallet). */
    val seedWallets: List<WalletConfig> get() = wallets.filter { !it.watchOnly && !it.hardware && it.sealed != null && !it.isLightning }

    /** Show Home's Swap button: the edge quotes swaps (and there is a wallet to
     *  swap from), or a swap is still running and must stay reachable. */
    /** The Swaps tab shows whenever the edge offers swaps — even with only
     *  watch-only / hardware wallets, where the page explains what's needed —
     *  or while a swap is running. */
    /** The Swaps tab is retired. Running swaps stay reachable from Home and the wallet card. */
    val showSwap: Boolean get() = false
    /** Swaps are on offer, but no wallet here can sign one. */
    val swapNeedsPhrase: Boolean get() = swapQuote != null && seedWallets.isEmpty()

    fun openSwaps() { error = null; pushPlace(); swapRoute = SwapRoute.List; refreshSwaps(); refreshQuote() }
    fun openNewSwap() { error = null; pushPlace(); swapRoute = SwapRoute.New; refreshQuote() }
    fun openTakeCode() { error = null; takePreview = null; pushPlace(); swapRoute = SwapRoute.Take }
    fun openTakeListed(entry: com.fortis.wallet.data.BookEntry) {
        error = null
        pushPlace()
        swapRoute = SwapRoute.TakeListed(entry)
        seedWallets.forEach { loadSwapFeeReserve(it.id) }
    }

    /** The open public offers (Swaps page); `null` until the first load. */
    var book by mutableStateOf<com.fortis.wallet.data.Book?>(null); private set

    fun refreshBook() = viewModelScope.launch { } // retired with new swaps

    /** The take being attempted, kept for its retries: (offer id | amount) →
     *  client id and keys, so a retry after a lost reply takes once, and under
     *  the recovery tag the edge already holds for it. */
    private var listedTake: Triple<String, String, SwapKeys>? = null

    /** The keys drawn for the share code being taken (its tag is on the edge). */
    private var takeCodeKeys: SwapKeys? = null

    /**
     * Take [amountSat] (on [fromId]'s chain) of listed [entry] at its own price,
     * then check the match's terms ourselves (a problem declines it at once) and
     * start the swap from [fromId] into [toId].
     */
    fun takeListed(entry: com.fortis.wallet.data.BookEntry, fromId: String, toId: String, amountSat: Long) = swapWrap {
        val from = seedWallet(fromId)
        val to = seedWallet(toId)
        val send = com.fortis.wallet.ui.screens.takerSendChain(entry)
        if (from.chain != send) throw Exception(str(R.string.swap_error_wrong_chain, send.uppercase()))
        if (from.chain == to.chain) throw Exception(str(R.string.swap_error_same_chain))
        requireSwapCoins(amountSat)
        val key = "${entry.id}|$amountSat"
        val t = try {
            withFreshIndex(onUsed = { catchUpSwapIndex(from.id) }) {
                val (_, clientId, keys) = listedTake?.takeIf { it.first == key }
                    ?: Triple(key, newClientId(), drawKeys(from.id)).also { listedTake = it }
                try {
                    fortis.swapApi.takeOffer(entry.id, amountSat, entry.priceSatPerXbt, clientId, keys.recoveryTag)
                } catch (e: SwapHttpException) {
                    // Refused: nothing was taken, so the next try starts afresh. Its
                    // index goes back unless the edge holds it (used before).
                    if (e.code in 400..499) {
                        listedTake = null
                        if (!indexUsed(e)) fortis.swapStore.releaseSwapIndex(keys.seed, keys.index)
                    }
                    throw e
                }
            }
        } catch (e: Exception) {
            val plain = com.fortis.wallet.ui.screens.takeError(e) ?: throw e
            if (plain == R.string.swap_take_gone || plain == R.string.swap_take_price_changed) {
                listedTake = null
                refreshBook()
            }
            throw Exception(str(plain))
        }
        val keys = listedTake!!.third
        listedTake = null
        val p = preview(t, entry.priceSatPerXbt)
        if (p.problem != null) {
            takePreview = p
            declineTaken()
            throw Exception(p.problem)
        }
        startTaken(p, from, to, keys)
    }
    fun openSwap(id: String) { error = null; pushPlace(); swapRoute = SwapRoute.Detail(id) }

    /** Back from a swap screen: to the list, and from the list to the tabs. A
     *  taken code left without accepting is declined so the match ends at once. */
    fun swapBack() {
        if (back()) return
        error = null
        if (swapRoute == SwapRoute.Take && takePreview != null) declineTaken()
        swapRoute = when (swapRoute) {
            null, SwapRoute.List -> null
            else -> SwapRoute.List
        }
        // Back from the Swaps tab's own list leaves the tab for Home.
        if (swapRoute == null && nav == NavTab.Swaps) nav = NavTab.Home
    }

    /** Network-fee reserve (sat) for funding a swap from each wallet, for the
     *  New swap screen's "up to 100%" slider. Absent until [loadSwapFeeReserve]. */
    var swapFeeReserves by mutableStateOf<Map<String, Long>>(emptyMap()); private set

    /** Look up [walletId]'s confirmed coins and today's fee rate, and record what
     *  funding a swap from it would cost in network fees. Failures leave it unknown. */
    fun loadSwapFeeReserve(walletId: String) = viewModelScope.launch(Dispatchers.Default) {
        runCatching {
            val w = wallets.firstOrNull { it.id == walletId } ?: return@runCatching
            val s = ensureSession(w.id, quiet = true) ?: return@runCatching
            val b = overviewBackend(w, s)
            val feerate = b.feerateSatVb(6).coerceIn(1uL, uniffi.wallet_ffi.maxSwapFeerateSatVb()).toLong()
            val reserve = com.fortis.wallet.ui.screens.swapFeeReserve(b.utxos(1u).size, feerate, w.chain)
            synchronized(balanceLock) { swapFeeReserves = swapFeeReserves + (walletId to reserve) }
        }
    }

    /** This phone's own xbt.live reading, shown as the reference on the new-swap screen (`null` when unavailable). */
    var swapReference by mutableStateOf<XbtLive.Reference?>(null); private set

    /** New swaps are retired: no quote is ever fetched, so nothing can start one. Swaps already in
     *  flight still run, refund and show in the list. */
    fun refreshQuote() = viewModelScope.launch {
        swapQuote = null
        swapReference = null
    }

    fun refreshSwaps() = viewModelScope.launch {
        runCatching { fortis.swapStore.all() }.getOrNull()?.let { all ->
            swaps = all.sortedByDescending { it.createdAt }
        }
    }

    private fun nowSecs() = System.currentTimeMillis() / 1000

    private fun seedWallet(id: String): WalletConfig =
        seedWallets.firstOrNull { it.id == id } ?: throw Exception(str(R.string.swap_error_seed_only))

    /**
     * The swap's two signing secrets (XBT and BTC, both from the from-wallet's
     * seed at [index]), wrapped by [SwapKeystore]; the plain copies are zeroed.
     * Needs the app unlocked.
     */
    private suspend fun wrappedSwapSecrets(from: WalletSession, index: Int): Pair<String, String> =
        withContext(Dispatchers.Default) {
            val w = from.wallet ?: error(str(R.string.swap_error_seed_only))
            fun wrapped(chain: String): String {
                val secret = w.swapSecret(chain, 0u, index.toUInt())
                return try { SwapKeystore.wrap(secret) } finally { secret.fill(0) }
            }
            wrapped("xbt") to wrapped("btc")
        }

    /**
     * A new swap's keys from seed wallet [walletId]'s seed, while unlocked: the
     * seed's next swap index (its counter, so a restore can find the swap again),
     * the index's recovery tag, and the wrapped secrets.
     */
    private suspend fun drawKeys(walletId: String): SwapKeys {
        if (appSecret == null) throw Exception(str(R.string.swap_error_locked))
        val fs = withContext(Dispatchers.Default) { ensureSession(walletId, quiet = true) }
            ?: throw Exception(str(R.string.error_open_wallet))
        val w = fs.wallet ?: throw Exception(str(R.string.swap_error_seed_only))
        val seed = fs.fingerprint ?: w.masterFingerprint()
        val index = fortis.swapStore.nextSwapIndex(seed)
        val tag = withContext(Dispatchers.Default) { w.swapRecoveryTag(0u, index.toUInt()) }
        val (xbt, btc) = wrappedSwapSecrets(fs, index)
        return SwapKeys(index, seed, tag, xbt, btc)
    }

    /**
     * A new swap's redeem address (the to-wallet's next receive, which is then
     * advanced since the redeem always pays it) and refund address (the
     * from-wallet's next receive — only paid if the swap fails, so it isn't
     * advanced), while unlocked.
     */
    private suspend fun swapAddresses(from: WalletConfig, to: WalletConfig): Pair<String, String> {
        if (appSecret == null) throw Exception(str(R.string.swap_error_locked))
        if (from.chain == to.chain) throw Exception(str(R.string.swap_error_same_chain))
        val (fs, ts) = withContext(Dispatchers.Default) {
            ensureSession(from.id, quiet = true) to ensureSession(to.id, quiet = true)
        }
        if (fs == null || ts == null) throw Exception(str(R.string.error_open_wallet))
        return ts.receiveAddress(to.nextReceive).address to fs.receiveAddress(from.nextReceive).address
    }

    /** A new swap's preimage nonce: 16 random bytes, hex (only the initiator's is used). */
    private fun newPreimageNonce(): String =
        ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }

    /**
     * The edge says a drawn index was used before: this phone's counter for
     * [walletId]'s seed is behind (a restore whose search didn't run, another
     * phone on the seed). Move it past every index the edge knows, looking
     * only — nothing is re-keyed.
     */
    private suspend fun catchUpSwapIndex(walletId: String) {
        val fs = withContext(Dispatchers.Default) { ensureSession(walletId, quiet = true) } ?: return
        val w = fs.wallet ?: return
        val seed = fs.fingerprint ?: w.masterFingerprint()
        val (_, highest) = scanTags({ i -> w.swapRecoveryTag(0u, i.toUInt()) }, { fortis.swapApi.recover(it, claim = false) })
        if (highest >= 0) fortis.swapStore.bumpSwapIndex(seed, highest)
    }

    /** Persist first, then start the service (so its first pass sees the swap). */
    private suspend fun startSwap(rec: SwapRecord) {
        fortis.swapStore.put(rec)
        updateConfig(rec.toWalletId) { it.copy(nextReceive = it.nextReceive + 1) }
        showSwap(rec.id)
    }

    /** Coin control for a swap: the coins ticked must be enough for [amountSat]; nothing ticked is refused. */
    private fun requireSwapCoins(amountSat: Long) {
        val chosen = coinChoice ?: return
        if (chosen.isEmpty()) throw Exception(str(R.string.coin_choose_some))
        if ((coinChoiceSat ?: 0L) < amountSat) throw Exception(str(R.string.coin_choose_more))
    }

    /**
     * Post an offer to swap [amountSat] (on the from-wallet's chain) for the other
     * chain: on the public book (**Find a match**), or [private] with a share code
     * (**Swap with a person**).
     *
     * A provisional record (keys, addresses, the request and a random client id)
     * is saved **before** the POST, so no offer can exist that no record follows:
     * the engine re-posts with the same client id after a lost response or a
     * crash, and the edge hands back the same offer. The POST then promotes it.
     */
    fun createOffer(fromId: String, toId: String, amountSat: Long, priceSatPerXbt: Long, private: Boolean) = swapWrap {
        val from = seedWallet(fromId)
        val to = seedWallet(toId)
        val q = swapQuote ?: throw Exception(str(R.string.swap_unavailable))
        // a doomed offer must not leave a provisional record behind
        if (priceSatPerXbt <= 0) throw Exception(str(R.string.swap_error_price))
        requireSwapCoins(amountSat)
        amountError(btcLeg(amountSat, from.chain, priceSatPerXbt), q.minBtcSat, q.maxBtcSat)?.let {
            throw Exception(str(it, fmtCoin(amountLimit(it, q.minBtcSat, q.maxBtcSat))))
        }
        val (redeem, refund) = swapAddresses(from, to)
        updateConfig(to.id) { it.copy(nextReceive = it.nextReceive + 1) }
        val posted = withFreshIndex(onUsed = { catchUpSwapIndex(from.id) }) {
            val keys = drawKeys(from.id)
            val clientId = newClientId()
            val provisional = SwapRecord(
                id = clientId, clientId = clientId, step = Step.PROVISIONAL, privateOffer = private,
                fromWalletId = from.id, toWalletId = to.id, sendChain = from.chain,
                amountSat = amountSat, limitPrice = priceSatPerXbt, ownerSecret = "",
                swapIndex = keys.index, wrappedXbt = keys.wrappedXbt, wrappedBtc = keys.wrappedBtc,
                redeemAddress = redeem, refundAddress = refund, createdAt = nowSecs(),
                seed = keys.seed, recoveryTag = keys.recoveryTag, preimageNonce = newPreimageNonce(),
                fundingCoins = coinChoice?.toList(),
            )
            fortis.swapStore.put(provisional)
            try {
                fortis.swapEngine.postOffer(clientId)
            } catch (e: SwapHttpException) {
                if (e.code != 400 && e.code != 429 && !indexUsed(e)) {
                    // no answer we can trust: the engine re-posts (and adopts) in the background
                    showSwap(clientId)
                } else {
                    // refused: the edge made no offer, so there is nothing to follow
                    // (a used index is tried again on the next one; any other
                    // refusal gives the index back)
                    fortis.swapStore.remove(clientId)
                    if (!indexUsed(e)) fortis.swapStore.releaseSwapIndex(keys.seed, keys.index)
                    refreshSwaps()
                }
                throw e
            } catch (e: Exception) {
                showSwap(clientId)
                throw e
            }
        }
        showSwap(posted.id)
    }

    /** A swap search is running (Settings → Find my swaps). */
    var recovering by mutableStateOf(false); private set

    /** What the last swap search found, shown under its button. */
    var recoverNote by mutableStateOf<String?>(null); private set

    /**
     * Find this phone's seeds' swaps that still have coins locked — after a
     * restore, the records are gone but the edge knows each swap by its
     * recovery tag — and rebuild them, so the engine refunds or completes them.
     * [quiet] (after a restore): note only what was found, never a failure.
     */
    fun recoverSwaps(quiet: Boolean = false) = viewModelScope.launch {
        if (recovering) return@launch
        recovering = true
        // a fresh result each time, so a search visibly ran
        if (!quiet) recoverNote = null
        try {
            val note = try {
                findSwaps()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (quiet) null else str(R.string.swap_recover_failed, e.message ?: e.toString())
                // (quiet: the note says to search again from here)
            }
            if (!quiet || note != str(R.string.swap_recover_none)) recoverNote = note ?: str(R.string.swap_recover_retry)
        } finally {
            recovering = false
        }
    }

    /**
     * [recoverSwaps]' work, per seed: look up its tags (changing nothing),
     * move its counter past them, and pick the swaps to take over — our own
     * leg funded, not settled, and not one this phone already runs (taking
     * that over would re-key it under the running swap). Only those are then
     * claimed (the edge hands out new owner secrets) and rebuilt.
     */
    private suspend fun findSwaps(): String {
        if (appSecret == null) throw Exception(str(R.string.swap_error_locked))
        val bySeed = withContext(Dispatchers.Default) {
            seedWallets.mapNotNull { w ->
                val s = ensureSession(w.id, quiet = true) ?: return@mapNotNull null
                val seed = s.fingerprint ?: s.wallet?.masterFingerprint() ?: return@mapNotNull null
                seed to w
            }.groupBy({ it.first }, { it.second })
        }
        var found = 0
        var needWallets = 0
        for ((seed, ws) in bySeed) {
            val fs = withContext(Dispatchers.Default) { ensureSession(ws.first().id, quiet = true) } ?: continue
            val w = fs.wallet ?: continue
            val (entries, highest) = scanTags(
                { i -> w.swapRecoveryTag(0u, i.toUInt()) },
                { tags -> fortis.swapApi.recover(tags, claim = false) },
            )
            if (highest >= 0) fortis.swapStore.bumpSwapIndex(seed, highest)
            if (BuildConfig.DEBUG) runCatching {
                android.util.Log.i("SwapRecovery", "seed ${seed.take(4)}…: ${entries.size} tags known (highest $highest), ${entries.count { it.second.match != null }} matched")
            }
            val have = fortis.swapStore.all()
            val wanted = mutableMapOf<String, Triple<Int, WalletConfig, WalletConfig>>()
            for ((index, r) in entries) {
                val m = r.match ?: continue
                if (r.offerId == null) continue
                if (have.any { it.id == r.offerId || it.matchId == m.id || it.recoveryTag == r.tag }) continue
                val initiator = m.role == "initiator"
                val own = (if (initiator) m.xbtFunding else m.btcFunding) ?: continue // nothing of ours locked
                // The initiator's XBT already spent: refunded or redeemed, so settled. The
                // participant's BTC spent may be the initiator's redeem, which our XBT
                // redeem still needs: always taken over, the engine tells which.
                if (initiator && fortis.swapCheck.unspent("xbt", own.txid, own.vout) == null) continue
                val (from, to) = recoveryWallets(if (initiator) "xbt" else "btc", ws, seedWallets) ?: run { needWallets++; continue }
                if (BuildConfig.DEBUG) runCatching { android.util.Log.i("SwapRecovery", "taking over ${r.offerId?.take(8)}: ${m.role}, ${from.chain} → ${to.chain}") }
                wanted[r.tag] = Triple(index, from, to)
            }
            for (batch in wanted.keys.chunked(100)) {
                for (r in fortis.swapApi.recover(batch, claim = true)) {
                    val (index, from, to) = wanted[r.tag] ?: continue
                    if (r.ownerSecret == null) continue
                    val (redeem, refund) = swapAddresses(from, to)
                    val (xbt, btc) = wrappedSwapSecrets(fs, index)
                    val rec = recoveredRecord(index, r, seed, from, to, xbt, btc, redeem, refund, nowSecs()) ?: continue
                    fortis.swapStore.put(rec)
                    updateConfig(to.id) { it.copy(nextReceive = it.nextReceive + 1) }
                    found++
                }
            }
        }
        if (found > 0) {
            SwapService.start(getApplication())
            swaps = fortis.swapStore.all().sortedByDescending { it.createdAt }
        }
        return listOfNotNull(
            plural(R.plurals.swap_recovered, found).takeIf { found > 0 },
            plural(R.plurals.swap_recover_need_wallets, needWallets).takeIf { needWallets > 0 },
        ).joinToString("\n").ifEmpty { str(R.string.swap_recover_none) }
    }

    /** Start the service (it drives the saved record) and open the swap — in
     *  place of the New / Take screen it came from, so Back skips that form. */
    private suspend fun showSwap(id: String) {
        SwapService.start(getApplication())
        swaps = fortis.swapStore.all().sortedByDescending { it.createdAt }
        swapRoute = SwapRoute.Detail(id)
    }

    /** A fresh offer idempotency key: 16 random bytes, hex. */
    private fun newClientId(): String =
        ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }

    /**
     * Take a share code: the edge matches us at once (we are the code's opposite
     * direction). The terms are checked (everything but the price, which is the
     * code's own) and shown before the user accepts; nothing is saved until then.
     */
    fun takeCode(code: String) = swapWrap {
        val clean = code.trim().uppercase().filter { it.isLetterOrDigit() }
        if (clean.isEmpty()) throw Exception(str(R.string.swap_error_enter_code))
        takePreview = null
        takeCodeKeys = null
        // The wallets are picked after the terms show, so the keys come from the
        // open seed wallet's seed (or the first one's): any of the user's seeds
        // holds them, and that seed's restore finds the swap by its tag.
        val keyWallet = seedWallets.firstOrNull { it.id == selectedId } ?: seedWallets.firstOrNull()
            ?: throw Exception(str(R.string.swap_error_seed_only))
        val t = withFreshIndex(onUsed = { catchUpSwapIndex(keyWallet.id) }) {
            val keys = drawKeys(keyWallet.id)
            try {
                fortis.swapApi.take(clean, keys.recoveryTag).also { takeCodeKeys = keys }
            } catch (e: SwapHttpException) {
                // refused (a mistyped code…): nothing taken, the index goes back
                if (e.code in 400..499 && !indexUsed(e)) fortis.swapStore.releaseSwapIndex(keys.seed, keys.index)
                throw e
            }
        }
        takePreview = preview(t, limitPrice = null)
    }

    /** The match [t] made, with its terms checked by us: against [limitPrice]
     *  (the price we were shown), or — for a share code, whose maker sets the
     *  price — everything but the price. A failed read cancels our offer. */
    private suspend fun preview(t: Taken, limitPrice: Long?): TakePreview {
        val info = try {
            fortis.swapApi.match(t.matchId, t.ownerSecret)
        } catch (e: Exception) {
            runCatching { fortis.swapApi.cancelOffer(t.offerId, t.ownerSecret) }
            throw e
        }
        val termsJson = info.terms.toString()
        val limit = limitPrice ?: info.terms.getLong("price_sat_per_xbt")
        val problem = runCatching {
            uniffi.wallet_ffi.validateSwapTerms(termsJson, limit.toULong(), info.role, nowSecs().toUInt(), com.fortis.wallet.swap.SWAP_NETWORK)
        }.exceptionOrNull()?.let { it.message ?: it.toString() }
        val reference = runCatching { fortis.swapReference() }.getOrNull()
        return TakePreview(t, termsJson, info.role, reference, problem)
    }

    /** Accept the shown terms: build and save the swap record, then start it. */
    fun acceptTaken(fromId: String, toId: String) = swapWrap {
        val p = takePreview ?: return@swapWrap
        val keys = takeCodeKeys ?: return@swapWrap
        startTaken(p, seedWallet(fromId), seedWallet(toId), keys)
    }

    /** Build and save the swap record for taken match [p] (taken under [keys]' tag), then start it. */
    private suspend fun startTaken(p: TakePreview, from: WalletConfig, to: WalletConfig, keys: SwapKeys) {
        if (from.chain != p.sendChain) throw Exception(str(R.string.swap_error_wrong_chain, p.sendChain.uppercase()))
        requireSwapCoins(p.sendSat)
        val (redeem, refund) = swapAddresses(from, to)
        val rec = SwapRecord(
            id = p.taken.offerId, matchId = p.taken.matchId, fromWalletId = from.id, toWalletId = to.id,
            sendChain = p.sendChain, amountSat = p.sendSat, limitPrice = p.priceSatPerXbt,
            ownerSecret = p.taken.ownerSecret, swapIndex = keys.index,
            wrappedXbt = keys.wrappedXbt, wrappedBtc = keys.wrappedBtc,
            redeemAddress = redeem, refundAddress = refund, createdAt = nowSecs(),
            seed = keys.seed, recoveryTag = keys.recoveryTag, preimageNonce = newPreimageNonce(),
            fundingCoins = coinChoice?.toList(),
        )
        startSwap(rec)
        takePreview = null
        takeCodeKeys = null
    }

    /** Turn the shown terms down: the match ends now and our taking offer comes off the book. */
    fun declineTaken() {
        val p = takePreview ?: return
        takePreview = null
        fortis.appScope.launch {
            runCatching {
                fortis.swapApi.post(p.taken.matchId, p.taken.ownerSecret, org.json.JSONObject().put("type", "decline"))
            }
            runCatching { fortis.swapApi.cancelOffer(p.taken.offerId, p.taken.ownerSecret) }
        }
    }

    /**
     * Take an unmatched offer off the book; the engine then marks the swap
     * cancelled. A record still provisional (its POST unanswered) keeps the
     * cancel, and the engine adopts the offer and takes it down.
     */
    fun cancelOffer(id: String) = swapWrap {
        if (fortis.swapEngine.cancelProvisional(id)) {
            runCatching { fortis.swapEngine.step(id) }
            refreshSwaps()
            return@swapWrap
        }
        val r = fortis.swapStore.find(id) ?: return@swapWrap
        if (r.step != Step.WAITING_MATCH) return@swapWrap
        try {
            fortis.swapApi.cancelOffer(r.id, r.ownerSecret)
        } catch (e: SwapHttpException) {
            if (e.code == 409) throw Exception(str(R.string.swap_error_already_matched))
            throw e
        }
        fortis.swapEngine.step(r.id)
        refreshSwaps()
    }

    /**
     * Confirmations of the counterparty's funding, as the edge announced it, or
     * `null` if it isn't announced yet (or can't be read now). For the detail
     * screen's "they funded n/6".
     */
    suspend fun theirConfirmations(r: SwapRecord): Long? = runCatching {
        val m = r.matchId ?: return null
        val info = fortis.swapApi.match(m, r.ownerSecret)
        val op = (if (r.recvChain == "btc") info.btcFunding else info.xbtFunding) ?: return null
        fortis.swapChain.txout(r.recvChain, op.txid, op.vout)?.confirmations
    }.getOrNull()

    private fun swapWrap(block: suspend () -> Unit) = viewModelScope.launch {
        if (swapBusy) return@launch
        swapBusy = true
        error = null
        try {
            runCatching { block() }.onFailure { error = it.message ?: it.toString() }
        } finally {
            swapBusy = false
        }
    }

    override fun onCleared() {
        // The engine outlives this ViewModel; with no unlocked wallet it gets
        // `null` from the funder (→ NEED_FUNDING) until the next unlock.
        if (fortis.unlockedFunder === funder) fortis.unlockedFunder = null
        // The Lightning nodes live in this process, not in the ViewModel: a node left running keeps
        // its wallet claimed, and the next ViewModel's start then fails with "already_running".
        val sessions = lnSessions.all
        Thread({ sessions.forEach { runCatching { it.shutdownBlocking() } } }, "fortis-ln-shutdown").start()
        super.onCleared()
    }

    /** Drop the in-view backend + derived state — call when the selected wallet changes. */
    private fun resetView() {
        backend = null; fallback = null; usingFallback = false
        status = null; history = emptyList(); feerates = emptyMap()
        pending = null; pendingLn = null; lastSentTxid = null
        serverHistory = emptyList(); refreshAgain = false
        // Seed with the last successful refresh's balance rather than a blank
        // 0, so opening a wallet shows *something* immediately instead of
        // always starting from scratch — refresh() overwrites this with a
        // fresh value shortly. `status` staying null keeps the "connecting…"
        // hint showing alongside it, so a stale number still reads as
        // "still checking", not as a confirmed-current one.
        serverBalances = wallets.firstOrNull { it.id == selectedId }?.lastKnownBalanceSat
            ?.let { Balances(confirmedSat = it, pendingSat = 0) }
        balances = serverBalances
        selectedId?.let { if (serverBalances != null) showWithLocalSends(it, toOverview = false) }
    }

    // --- navigation ---

    /** One place in the Shell: a tab, and the swap screen open over it (if any). */
    private data class Place(val nav: NavTab, val swapRoute: SwapRoute?)

    /** Where Back goes: the places visited before this one, newest last. */
    private val backStack = ArrayDeque<Place>()

    /** Remember the place in view before moving somewhere else. */
    private fun pushPlace() {
        val here = Place(nav, swapRoute)
        if (backStack.lastOrNull() != here) backStack.addLast(here)
        while (backStack.size > MAX_BACK) backStack.removeFirst()
    }

    /** A fresh start (locked, wallet added or removed): nothing to go back to. */
    private fun clearBack() = backStack.clear()

    /**
     * Back within the Shell: return to the place visited before this one, or
     * Home. False on Home with nothing behind it — the caller then asks before
     * leaving the app.
     */
    fun back(): Boolean {
        val prev = backStack.removeLastOrNull() ?: Place(NavTab.Home, null).takeIf {
            // Nothing remembered (e.g. after a restart): Home is where Back ends up.
            nav != NavTab.Home || swapRoute != null
        } ?: return false
        error = null
        if (swapRoute != null && prev.swapRoute != swapRoute) declineTaken()
        swapRoute = prev.swapRoute
        nav = prev.nav
        if (nav == NavTab.Swaps || swapRoute == SwapRoute.List) { refreshSwaps(); refreshQuote() }
        if (phase == Phase.Shell) enterTab()
        return true
    }

    /** Switch the Shell's top-nav tab. */
    fun go(tab: NavTab) {
        error = null
        if (nav == tab && swapRoute == null) return
        pushPlace()
        if (swapRoute != null) { declineTaken(); swapRoute = null }
        nav = tab
        if (tab == NavTab.Swaps) { refreshSwaps(); refreshQuote() }
        if (phase == Phase.Shell) enterTab()
    }
    fun goHome() = go(NavTab.Home)
    fun goSettings() = go(NavTab.Settings)
    /** Legacy call sites — the picker / manage screen are now the Home / Settings tabs. */
    fun goWalletList() = go(NavTab.Home)
    fun goManageWallets() = go(NavTab.Settings)

    val canAddWallet: Boolean get() = wallets.size < MAX_WALLETS
    fun addWallet() {
        if (!canAddWallet) { error = str(R.string.error_wallet_max, MAX_WALLETS); return }
        error = null; draftMnemonic = null; onboardChain = null; phase = Phase.Onboard
    }
    /** The chain the create / restore screens start on ("ln" / "ln-xbt" when adding a Lightning wallet). */
    var onboardChain by mutableStateOf<String?>(null); private set

    /** Add-wallet flow with the Lightning wallet on [chain] preselected (from a Lightning link or Send). */
    fun addLightningWallet(chain: String = lightningPromptChain) {
        lightningWalletPrompt = false
        viewModelScope.launch {
            // Whether the edge offers Lightning (XBT) may not have been asked yet.
            if (chain == LN_XBT_CHAIN && !canAddLightning(chain)) refreshXbtLightningOffered().join()
            if (!canAddLightning(chain)) { error = str(cannotAddLightningRes(chain)); return@launch }
            addWallet()
            if (phase == Phase.Onboard) onboardChain = chain
        }
    }

    /** Why a Lightning wallet on [chain] can't be added: it exists, or XBT is not offered yet. */
    private fun cannotAddLightningRes(chain: String): Int =
        if (chain == LN_XBT_CHAIN && wallets.none { it.chain == LN_XBT_CHAIN }) R.string.error_lightning_xbt_unavailable
        else R.string.error_lightning_wallet_exists

    fun cancelOnboard() {
        draftMnemonic = null
        onboardChain = null
        phase = if (wallets.isEmpty()) Phase.Onboard else Phase.Shell
    }

    /** Back from a step of adding a wallet (generate, restore, watch, hardware)
     *  to the screen where you chose how to add it. */
    fun backToOnboard() { error = null; phase = Phase.Onboard }

    /** Adding a wallet over existing ones (Back then returns to them). */
    val addingWallet: Boolean get() = wallets.isNotEmpty()

    /** "Create a new wallet": the create screen opens on its default chain. */
    fun goCreate() {
        onboardChain = null
        phase = if (draftMnemonic != null) Phase.Create else Phase.Gen
    }

    /** "Create a Lightning wallet": the create screen opens with Lightning chosen. Only while the app has none. */
    fun goCreateLightning(wanted: String? = null) {
        // The button's own chain, or (no button) the first Lightning wallet the app can still add.
        val choices = lightningOnboardChoices(restoring = false)
        val chain = if (wanted != null) com.fortis.wallet.lightning.lightningCreateTarget(wanted, choices) else choices.firstOrNull()
        if (chain == null) { error = str(R.string.error_lightning_wallet_exists); return }
        onboardChain = chain
        phase = if (draftMnemonic != null) Phase.Create else Phase.Gen
    }
    fun generateSeed(extra: ByteArray, words: Int) = wrap {
        draftMnemonic = newMnemonic(extra, words)
        phase = Phase.Create
    }
    fun goRestore() { phase = Phase.Restore }
    fun goWatch() { phase = Phase.Watch }
    fun goHwConnect() { error = null; phase = Phase.HwConnect }

    /** Is the next wallet the first one requiring an app lock? True until a
     *  signing wallet exists — a device holding only watch-only wallets has
     *  never actually set one up. */
    val settingUp: Boolean get() = wallets.all { it.watchOnly }

    /** Pick a wallet from the Home list — opens it on the Wallet tab. */
    fun selectWallet(id: String) {
        if (id != selectedId) {
            selectedId = id
            viewModelScope.launch { store.setSelected(id) }
            resetView()
        }
        if (nav != NavTab.Wallet || swapRoute != null) pushPlace()
        if (swapRoute != null) { declineTaken(); swapRoute = null }
        nav = NavTab.Wallet
        resolvePhase()
    }

    // --- app unlock ---

    /** Biometric mode: the UI unwrapped the app secret via the Keystore. */
    fun appUnlockWithSecret(secret: String) = wrap {
        appSecret = secret
        resolvePhase()
        fortis.onAppUnlocked()
        syncLightning()
    }

    /** Password mode: open a wallet with the password off the main thread (it
     *  runs Argon2id), caching the session so the balance scan reuses it. */
    fun appUnlockWithPassword(pw: String) = wrap {
        val c = config?.takeIf { !it.watchOnly } ?: wallets.first { !it.watchOnly }
        withContext(Dispatchers.Default) {
            val (mnemonic, passphrase) = try {
                unsealSeed(c.sealed!!, c.salt!!, pw)
            } catch (e: com.fortis.wallet.wallet.WrongPassword) {
                throw Exception(str(R.string.error_wrong_password))
            }
            if (c.isLightning) {
                val keys = LightningWalletKeys.fromMnemonic(mnemonic, passphrase)
                synchronized(lnKeys) { lnKeys.put(c.id, keys)?.close() }
            } else {
                val s = WalletSession.signing(c.chain, c.network, mnemonic, passphrase)
                synchronized(sessions) {
                    s.setIndices(c.nextReceive, c.nextChange)
                    sessions.put(c.id, s)?.close()
                }
            }
        }
        appSecret = pw
        resolvePhase()
        fortis.onAppUnlocked()
        syncLightning()
    }

    /** Lock the whole app — clears every seed and the app secret from memory. */
    fun lock() {
        lnSides.forEach { it.session.onRelocked() }
        appSecret = null
        synchronized(lnKeys) {
            lockGeneration++
            lnKeys.values.forEach { it.close() }
            lnKeys.clear()
        }
        synchronized(sessions) {
            sessions.values.forEach { it.close() }
            sessions.clear()
        }
        draftMnemonic = null
        onboardChain = null
        synchronized(balanceLock) { overview = OverviewBalances(); coinPrices = emptyMap() }
        overviewBackends.clear()
        revealingId = null
        lnSides.forEach { it.closeError = null }
        declineTaken()
        swapRoute = null
        resetView()
        nav = NavTab.Home
        clearBack()
        phase = when {
            wallets.isEmpty() -> Phase.Onboard
            wallets.all { it.watchOnly } -> Phase.Shell // nothing was ever locked
            else -> Phase.AppLock
        }
    }

    // --- create / restore ---

    fun createWallet(name: String, chain: String, network: String, passphrase: String, lock: LockSetup? = null) = wrap {
        finishOnboard(name, chain, network, draftMnemonic!!, passphrase, lock, restoring = false)
    }

    fun restoreWallet(name: String, phrase: String, passphrase: String, chain: String, network: String, lock: LockSetup? = null) = wrap {
        val words = phrase.trim().split(Regex("\\s+")).joinToString(" ")
        finishOnboard(name, chain, network, words, passphrase, lock, restoring = true)
        if (!isLightningChain(chain)) recoverSwaps(quiet = true)
    }

    private suspend fun finishOnboard(
        name: String, chain: String, network: String,
        mnemonic: String, passphrase: String, lock: LockSetup?, restoring: Boolean,
    ) {
        if (settingUp) {
            requireNotNull(lock) { "the first wallet sets up the app lock" }
            appSecret = lock.secret
            appWrapped = lock.appWrapped
            lockMode = lock.mode
            store.setLock(lock.mode, lock.appWrapped)
        }
        val isLn = isLightningChain(chain)
        if (isLn) {
            // Creating a Lightning (XBT) wallet waits for the edge to offer it; restoring one never
            // does (its funds must be reachable — the node starts in exit mode when it is off).
            try {
                checkCanOnboardLightning(wallets, chain, restoring, xbtLightningEnabled, lightningDebug)
            } catch (e: LightningWalletExists) {
                throw Exception(str(R.string.error_lightning_wallet_exists))
            } catch (e: com.fortis.wallet.wallet.LightningWalletUnavailable) {
                throw Exception(str(R.string.error_lightning_xbt_unavailable))
            }
        }
        requireFreeName(name, chain)
        val secret = appSecret ?: error("the app is locked")
        // Validate the phrase before sealing or saving anything.
        val s = if (isLn) null else WalletSession.signing(chain, network, mnemonic, passphrase)
        val keys = if (isLn) LightningWalletKeys.fromMnemonic(mnemonic, passphrase) else null
        if (keys != null) refuseSeedOfOtherLightningWallet(keys, chain, secret, restoring)
        val sealed = sealSeed(mnemonic, passphrase, secret)
        val id = UUID.randomUUID().toString()
        // Reaching here means the user re-typed words of the phrase (create) or restored from it.
        val c = (if (isLn) {
            newLightningConfig(id, cleanWalletName(name), sealed, chain)
        } else {
            WalletConfig(id, cleanWalletName(name), chain, network, sealed.blobHex, sealed.saltHex)
        }).copy(backupConfirmed = true)
        store.save(c); store.setSelected(id)
        wallets = wallets + c
        selectedId = id
        resetView()
        if (s != null) synchronized(sessions) { sessions.put(id, s)?.close() }
        if (keys != null) synchronized(lnKeys) { lnKeys.put(id, keys)?.close() }
        draftMnemonic = null
        onboardChain = null
        nav = NavTab.Wallet
        clearBack()
        resolvePhase()
        // Only a Lightning wallet's own creation or restore starts its node; a new on-chain
        // wallet leaves a running node alone.
        if (isLn) syncLightning(lnSide(chain))
    }

    /** Throws (closing [keys]) when [keys] are the app's other Lightning wallet's: one phrase
     *  (and passphrase) is never both the BTC and the XBT Lightning wallet. When the other
     *  wallet's seed can't be read: a lock race refuses a restore ("unlock and try again"); a
     *  corrupt seed (or any failure while creating) never blocks — the new wallet goes ahead with
     *  a warning, and a corrupt seed is reported. */
    private fun refuseSeedOfOtherLightningWallet(keys: LightningWalletKeys, chain: String, secret: String, restoring: Boolean) {
        val other = wallets.firstOrNull { isLightningChain(it.chain) && it.chain != chain }
        val read = other?.let { lightningSeedRead(it, secret, lockGeneration) } ?: OtherLightningSeed.None
        val seed = keys.copySeed()
        try {
            val check = checkLightningSeedNotShared(seed, read, restoring)
            if (read is OtherLightningSeed.Unreadable) reportError("ln_seed_check", read.cause)
            if (check == com.fortis.wallet.wallet.SeedCheck.Unchecked) {
                runCatching {
                    android.widget.Toast.makeText(
                        getApplication(), str(R.string.warn_lightning_seed_unchecked), android.widget.Toast.LENGTH_LONG,
                    ).show()
                }
            }
        } catch (e: LightningSeedShared) {
            keys.close()
            throw Exception(str(R.string.error_lightning_seed_shared))
        } catch (e: com.fortis.wallet.wallet.LightningSeedUnverified) {
            keys.close()
            throw Exception(str(R.string.error_lightning_seed_unverified))
        } finally {
            seed.fill(0)
            (read as? OtherLightningSeed.Seed)?.bytes?.fill(0)
        }
    }

    /** Import an account-level xpub with no seed at all — nothing to sign
     *  with, nothing to seal, no app-lock interaction even as a device's
     *  very first wallet. */
    fun watchWallet(name: String, xpub: String, chain: String) = wrap {
        val trimmed = xpub.trim()
        if (trimmed.isEmpty()) throw Exception(str(R.string.error_enter_xpub))
        if (xpubDepth(trimmed) == 0) throw Exception(str(R.string.error_xpub_is_master_key))
        try {
            WalletSession.watchOnly(chain, "mainnet", trimmed).close() // throws on a malformed xpub
        } catch (e: Exception) {
            val invalid = e.message?.contains("invalid account xpub", ignoreCase = true) == true
            throw Exception(if (invalid) str(R.string.error_invalid_xpub) else (e.message ?: str(R.string.error_invalid_xpub)))
        }
        finishWatchOnly(name, chain, trimmed)
    }

    // --- hardware wallet ---

    /** The BTC hardware wallet just connected, while its "open the matching XBT
     *  wallet?" offer is showing. */
    var hwOfferXbtFor by mutableStateOf<String?>(null); private set

    /** Parse pasted / single-frame-scanned export text (zpub, `[fp/84h/0h/0h]xpub`,
     *  single-part UR) as a BTC BIP-84 account. Throws with a user-facing message. */
    fun importAccountText(text: String): ImportedAccount =
        friendlyImportError { uniffi.wallet_ffi.importAccount(text, "btc", "mainnet") }

    /** The finished result of an animated-QR scan, as [importAccountText]. */
    fun importAccountScan(scanner: uniffi.wallet_ffi.UrAccountScanner): ImportedAccount =
        friendlyImportError { scanner.result("btc", "mainnet") }

    private fun <T> friendlyImportError(block: () -> T): T = try {
        block()
    } catch (e: Exception) {
        val m = e.message.orEmpty()
        throw Exception(when {
            m.contains("Native SegWit") -> str(R.string.error_not_bip84)
            m.contains("invalid account xpub", ignoreCase = true) -> str(R.string.error_invalid_xpub)
            else -> m.ifBlank { str(R.string.error_invalid_xpub) }
        })
    }

    /** Add the device's BTC account as a hardware watch-only wallet, then offer
     *  the same addresses on XBT. */
    fun connectHardware(name: String, account: ImportedAccount) = wrap {
        if (!canAddWallet) throw Exception(str(R.string.error_wallet_max, MAX_WALLETS))
        WalletSession.watchOnly("btc", "mainnet", account.xpub).close() // same check watchWallet makes
        hwOfferXbtFor = finishWatchOnly(name, "btc", account.xpub, hardware = true, masterFingerprint = account.masterFingerprint)
    }

    fun acceptXbtOffer() {
        val id = hwOfferXbtFor ?: return
        hwOfferXbtFor = null
        cloneToOtherChain(id)
    }

    fun dismissXbtOffer() { hwOfferXbtFor = null }

    private suspend fun finishWatchOnly(
        name: String,
        chain: String,
        xpub: String,
        hardware: Boolean = false,
        masterFingerprint: String? = null,
    ): String {
        requireFreeName(name, chain)
        val id = UUID.randomUUID().toString()
        val c = WalletConfig(
            id, cleanWalletName(name), chain, "mainnet", watchOnly = true, xpub = xpub,
            hardware = hardware, masterFingerprint = masterFingerprint,
        )
        store.save(c); store.setSelected(id)
        wallets = wallets + c
        selectedId = id
        resetView()
        draftMnemonic = null
        nav = NavTab.Wallet
        clearBack()
        resolvePhase()
        return id
    }

    // --- manage ---

    fun renameWallet(id: String, name: String) = wrap {
        val clean = name.trim().take(MAX_WALLET_NAME)
        if (clean.isEmpty()) return@wrap
        val chain = wallets.firstOrNull { it.id == id }?.chain ?: return@wrap
        requireFreeName(clean, chain, exceptId = id)
        updateConfig(id) { it.copy(name = clean) }
    }

    /** Throws (shown as the screen's error) when [name] is taken on [chain]. */
    private fun requireFreeName(name: String, chain: String, exceptId: String? = null) {
        if (walletNameTaken(wallets, name, chain, exceptId)) {
            val label = when (chain) {
                LN_CHAIN -> "BTC Lightning"
                LN_XBT_CHAIN -> "XBT Lightning"
                else -> chain.uppercase()
            }
            throw Exception(str(R.string.error_name_taken, label, cleanWalletName(name)))
        }
    }

    // --- reveal recovery phrase ---

    var revealingId by mutableStateOf<String?>(null); private set

    /** Go to the (screenshot-blocked) recovery-phrase screen for a wallet. */
    /** A fresh "it's you" (fingerprint or password) for a reveal or a send. */
    private val reauth = com.fortis.wallet.security.Reauth(com.fortis.wallet.security.REAUTH_FRESH_MS)

    /** The UI proved it's the user: [given] is the app secret their fingerprint
     *  unwrapped, or their password. True if it matches the unlocked app's. */
    fun confirmIdentity(given: String): Boolean = reauth.confirm(given, appSecret)

    /** Reveal a recovery phrase — only right after [confirmIdentity]. */
    fun startReveal(id: String) {
        if (!reauth.consume()) { error = str(R.string.reauth_needed); return }
        error = null; revealingId = id; phase = Phase.RevealSeed
    }
    fun closeReveal() { revealingId = null; resolvePhase() }

    /** The user re-typed the words asked for from this wallet's phrase. */
    fun confirmBackup(id: String) { viewModelScope.launch { updateConfig(id) { it.copy(backupConfirmed = true) } } }

    /** Decrypt a wallet's seed for display. `(words, passphrase)`; passphrase is
     *  "" when none was set. Runs Argon2id — call from a coroutine. */
    suspend fun seedFor(id: String): Pair<List<String>, String>? {
        val c = wallets.firstOrNull { it.id == id } ?: return null
        if (c.watchOnly) return null
        val secret = appSecret ?: return null
        return withContext(Dispatchers.Default) {
            val (mnemonic, passphrase) = unsealSeed(c.sealed!!, c.salt!!, secret)
            mnemonic.trim().split(Regex("\\s+")) to passphrase
        }
    }

    /** Add a wallet to the other chain under the same name (same seed, same
     *  addresses). Doesn't change the selection. */
    fun cloneToOtherChain(id: String) = wrap {
        val c = wallets.firstOrNull { it.id == id } ?: return@wrap
        val other = c.otherChain ?: return@wrap // the Lightning wallet has no on-chain twin
        if (!canAddWallet) { error = str(R.string.error_wallet_max, MAX_WALLETS); return@wrap }
        if (walletNameTaken(wallets, c.name, other)) {
            error = str(R.string.error_clone_exists, c.name, other.uppercase())
            return@wrap
        }
        // Fresh chain: start address discovery at 0 rather than inheriting the
        // source wallet's counters (it's never received on this chain yet).
        val clone = c.copy(
            id = UUID.randomUUID().toString(), chain = other, backendToken = null,
            nextReceive = 0, nextChange = 0,
        )
        store.save(clone)
        wallets = wallets + clone
        // the seed may have swaps that needed this chain's wallet to recover
        if (!c.watchOnly && !c.hardware) recoverSwaps(quiet = true)
    }

    /** Remove a wallet from the app. The seed is not destroyed — its recovery
     *  phrase still restores it. Stays on the current screen unless the wallet
     *  in view was the one removed. */
    fun removeWallet(id: String) = viewModelScope.launch {
        val wasCurrent = id == selectedId
        val removed = wallets.firstOrNull { it.id == id }
        if (removed?.isLightning == true) {
            lnSide(removed.chain).session.forget(id).join()
            synchronized(lnKeys) { lnKeys.remove(id)?.close() }
        }
        synchronized(sessions) { sessions.remove(id) }?.close()
        overviewBackends.remove(id)
        synchronized(balanceLock) { overview = overview.without(id) }
        val remaining = store.remove(id)
        wallets = remaining.wallets
        selectedId = remaining.selectedId
        lockMode = remaining.lockMode
        appWrapped = remaining.appWrapped
        if (wallets.isEmpty()) {
            appSecret = null
            com.fortis.wallet.data.SeedKeystore.deleteKey()
            nav = NavTab.Home
            clearBack()
            resetView()
            resolvePhase()
        } else if (wasCurrent) {
            resetView()
            nav = NavTab.Home
            clearBack()
            resolvePhase()
        }
    }

    // --- backend ---

    /** Drop the stored token and mint a fresh one (Settings → Reconnect).
     *  Found live, 2026-09-28: this used to reset connection state and call
     *  `backend!!.status()` only to discard its result, then rely on
     *  whatever ambient poll loop the Wallet screen happens to be running to
     *  eventually notice — which meant tapping this while already on that
     *  screen could look like a complete no-op until the next scheduled
     *  tick. Now calls [refresh] itself directly, so the button visibly does
     *  something every time regardless of any poll timing. */
    fun reconnect() = wrap {
        val id = selectedId ?: return@wrap
        if (ensureSession(id) == null) return@wrap // needs the wallet open
        if (usingOwnServer) {
            backend = null; fallback = null; usingFallback = false
            status = null; history = emptyList()
            ensureBackend()
            resolvePhase()
            refreshSoon()
            return@wrap
        }
        val token = edgeRegister(http, HOSTED_EDGE)
        updateConfig(id) { it.copy(backendToken = token) }
        backend = edgeBackend(token)
        usingFallback = false
        status = null; history = emptyList()
        resolvePhase()
        refresh()
    }

    // --- Settings → Connection: Refresh and Reconnect say what they are doing and how it went ---

    /** Which Connection action is running, for its label ("Refreshing…" / "Reconnecting…"). */
    var connBusy by mutableStateOf<ConnBusy?>(null); private set

    /** One debug line about the last Refresh or Reconnect (what ran, result, time, server, reason). */
    var connDebug by mutableStateOf<String?>(null); private set

    /** The selected wallet is a Lightning wallet: it has no chain status of its own. */
    val selectedIsLightning: Boolean get() = config?.isLightning == true

    private fun connAction(busy: ConnBusy, name: String, work: suspend () -> Unit) = viewModelScope.launch {
        if (connBusy != null) return@launch
        connBusy = busy
        connDebug = null
        val t0 = System.currentTimeMillis()
        var failure: String? = null
        try {
            work()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failure = e.message ?: e::class.simpleName
        } finally {
            connBusy = null
        }
        val lightning = selectedIsLightning
        val error = failure ?: lastRefreshError
            ?: if (!lightning && status == null) "no answer from the server" else null
        val detail = if (lightning) {
            val st = ln.session.state.value
            val node = when (st) {
                is com.fortis.wallet.lightning.LnState.Ready -> "node ready, channel ${st.channel}"
                is com.fortis.wallet.lightning.LnState.Error -> "node error ${st.error::class.simpleName}"
                else -> "node $st"
            }
            node + (if (ln.session.stuckChannel.value) ", channel stuck" else "")
        } else status?.blocks?.let { "height $it" }
        val server = if (usingOwnServer) "your server" else HOSTED_EDGE.removePrefix("https://")
        connDebug = connectionDebugLine(
            name, error == null, System.currentTimeMillis() - t0, error, server, detail,
            java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.ROOT).format(java.util.Date()),
        )
    }

    fun refreshWithFeedback() = connAction(ConnBusy.Refreshing, "Refresh") {
        if (selectedIsLightning) ln.session.refreshBalances() else refresh().join()
    }

    fun reconnectWithFeedback() = connAction(ConnBusy.Reconnecting, "Reconnect") {
        if (selectedIsLightning) {
            ln.session.onConnectivityRestored().join()
            ln.session.refreshBalances()
        } else {
            reconnect().join()
        }
    }

    /** The hosted fortis-edge as an Esplora backend at `{HOSTED_EDGE}/{chain}`. */
    private fun edgeBackend(token: String): EsploraBackend {
        val c = config!!
        val id = c.id
        return EsploraBackend(
            http, "$HOSTED_EDGE/${c.chain}", session!!.view,
            { (wallets.firstOrNull { it.id == id } ?: c).let { w -> w.nextReceive to w.nextChange } },
            token,
            "$HOSTED_EDGE/pricing",
            bulkPrewarm = c.chain == "btc",
            chain = c.chain,
            txCache = txCache,
            batchScan = true,
        ) {
            val fresh = edgeRegister(http, HOSTED_EDGE)
            updateConfig(id) { it.copy(backendToken = fresh) }
            fresh
        }
    }

    private suspend fun updateConfig(id: String, f: (WalletConfig) -> WalletConfig) =
        withContext(Dispatchers.Main.immediate) {
            val cur = wallets.firstOrNull { it.id == id } ?: return@withContext
            val next = f(cur)
            store.save(next)
            wallets = wallets.map { if (it.id == id) next else it }
        }

    private fun ensureBackend() {
        val c = config ?: return
        val view = session?.view ?: return
        val plan = planFor(c)
        if (backend == null) backend = when (val p = plan.primary) {
            BackendTarget.Edge -> edgeBackend(c.backendToken ?: "")
            is BackendTarget.Esplora -> EsploraBackend(
                http, p.url, view, { config!!.nextReceive to config!!.nextChange },
                chain = c.chain, txCache = txCache,
            )
        }
        // An own server has no fallback: when it's down, nothing goes elsewhere.
        val f = plan.fallback as? BackendTarget.Esplora
        if (fallback == null && f != null) {
            fallback = EsploraBackend(
                http, f.url, view, { config!!.nextReceive to config!!.nextChange },
                chain = c.chain, txCache = txCache,
            )
        }
    }

    /** Check [url] as [chain]'s server and, if it passes, save it and switch to it. */
    fun saveOwnServer(chain: String, url: String) = viewModelScope.launch { checkAndUse(chain, url) }

    /** Switch [chain] between its saved server (re-checked first) and fortis servers. */
    fun useOwnServer(chain: String, on: Boolean) = viewModelScope.launch {
        if (on) {
            ownServers[chain]?.url?.let { checkAndUse(chain, it) }
        } else {
            store.setUseOwnServer(chain, false)
            ownServerError = ownServerError - chain
            onOwnServerChanged(chain)
        }
    }

    /** Forget [chain]'s server; its wallets go back to fortis servers. */
    fun removeOwnServer(chain: String) = viewModelScope.launch {
        store.setOwnServer(chain, null)
        ownServerError = ownServerError - chain
        onOwnServerChanged(chain)
    }

    private suspend fun checkAndUse(chain: String, url: String) {
        ownServerBusy = chain
        try {
            when (val r = validateOwnServer(http, chain, url)) {
                is OwnServerCheck.Ok -> {
                    store.setOwnServer(chain, r.url)
                    store.setUseOwnServer(chain, true)
                    ownServerError = ownServerError - chain
                    onOwnServerChanged(chain)
                }
                else -> ownServerError = ownServerError + (chain to r)
            }
        } finally {
            ownServerBusy = null
        }
    }

    /** Rebuild [chain]'s backends — and only that chain's — after its setting changed. */
    private suspend fun onOwnServerChanged(chain: String) {
        ownServers = ownServers + (chain to store.ownServerPrefs(chain))
        wallets.filter { it.chain == chain }.forEach { overviewBackends.remove(it.id) }
        if (config?.chain == chain && session != null) {
            backend = null; fallback = null; usingFallback = false
            status = null; lastRefreshError = null
            ensureBackend()
            refreshSoon()
        }
    }

    fun refresh(): kotlinx.coroutines.Job = viewModelScope.launch {
        // The wallet-detail screen's poll loop calls this every 20s with no
        // memory of whether the last call ever finished — without this guard,
        // a scan that runs longer than 20s (any real watch-only import with
        // more than a handful of used addresses; a deep one can take minutes)
        // gets a *second*, fully overlapping refresh() stacked on top of it
        // every single tick, then a third, then a fourth. Found live,
        // 2026-09-15: this is what turned "a slow scan" into "an ever-growing
        // pile of concurrent scans all sharing one OkHttpClient and one
        // EsploraBackend's mutable cache fields", which is a completely
        // different and far worse problem — the request volume alone was
        // enough to make an otherwise-healthy edge look unreliable.
        if (refreshing) return@launch
        refreshing = true
        refreshAgain = false
        lastRefreshError = null
        val edge = backend ?: run { refreshing = false; return@launch }
        // The wallet this refresh() call is for — captured now because
        // `selectedId`/`config` can change while the suspend calls below are
        // in flight (a wallet switch runs freely at any suspension point).
        val refreshingFor = selectedId
        val refreshingChain = config?.chain
        suspend fun load(b: Backend, degraded: Boolean) {
            // Fire-and-forget: prewarm() only ever speeds up a *live* gap-limit
            // walk (it batch-primes the edge's own cache before the per-address
            // fetches that follow). Awaiting it here used to block everything
            // else in load() behind a full network POST — pointless, and
            // actively defeating TxCache's whole point, on a reopen/wallet
            // switch that already has a warm local cache: `EsploraBackend` is
            // recreated on every such switch (see resetView()), so prewarm()'s
            // own 45s throttle resets too and it fired on every single reopen
            // regardless of whether a live walk was even about to happen.
            viewModelScope.launch { runCatching { b.prewarm() } }
            val newStatus = b.status().copy(degraded = degraded)
            // balancesAndHistory(), not two separate calls: a batch-capable
            // backend answers both from the exact same underlying fetch (see
            // EsploraBackend.balancesAndHistory's doc) — calling them
            // separately used to risk one succeeding and the other hitting a
            // network hiccup in the gap right after, showing history with no
            // balance to go with it even though the server had already
            // answered both together. Found live, 2026-09-28, with a flaky
            // DNS resolver in the mix. Committed together right below, for
            // the same reason: there's nothing left to stagger once they
            // come from one call.
            val (newBalances, newHistory) = b.balancesAndHistory(50)
            if (backend !== b && fallback !== b) return
            status = newStatus
            usingFallback = degraded
            // History is always safe to show as-is, even from a degraded
            // answer — every entry in it is a real, permanently-confirmed
            // transaction (see fortis-edge's btc_history doc), just possibly
            // an incomplete list. Balance is not: a degraded answer's
            // `utxos` is deliberately empty (see scan_chain's fallback), and
            // committing that to the screen — even for one refresh cycle —
            // means a wallet whose real balance we already know flashes to
            // 0 before the next successful poll corrects it. Found live,
            // 2026-09-28: fixed the *persistence* of a degraded 0 as "last
            // known" earlier the same day, but missed that the live display
            // had the identical problem one line up from it — keep
            // whatever's already showing (a real balance from this session,
            // or the seeded last-known one) instead of overwriting it with
            // data the server itself said not to trust.
            serverHistory = newHistory
            if (!newBalances.serverDegraded) serverBalances = newBalances
            // Payments this phone sent that the server hasn't listed yet still show.
            if (refreshingFor != null) showWithLocalSends(refreshingFor, newHistory)
            else {
                history = newHistory
                if (!newBalances.serverDegraded) balances = newBalances
            }
            // Only when this landed via the primary backend (not the old
            // public-explorer fallback, `degraded`) *and* the edge itself
            // didn't flag the data as its own degraded answer — same
            // reasoning as the display guard just above, applied to what
            // gets remembered as "last known" for next time.
            if (!degraded && !newBalances.serverDegraded) {
                refreshingFor?.let { id ->
                    // Skip the write entirely when unchanged — this runs on
                    // every successful poll (every 20s while a wallet's
                    // open), and the common case is an unchanged balance.
                    val prev = wallets.firstOrNull { it.id == id }?.lastKnownBalanceSat
                    if (prev != newBalances.confirmedSat) {
                        updateConfig(id) { it.copy(lastKnownBalanceSat = newBalances.confirmedSat) }
                    }
                }
            }

            val newPrices = refreshingChain?.let { ch -> runCatching { b.prices() }.getOrNull()?.let { ch to it } }
            val newFeerates =
                if (feerates.isEmpty()) listOf(1, 6, 144).associateWith { b.feerateSatVb(it).toLong() } else null
            val cur = wallets.firstOrNull { it.id == refreshingFor }?.nextReceive ?: 0
            val freshReceive = runCatching { b.firstUnusedReceive(cur) }.getOrDefault(cur)

            // The user may have switched wallets while the suspend calls above
            // were awaiting a network response — `resetView()`/`ensureBackend()`
            // would have replaced `backend`/`fallback` with a new wallet's by
            // now. Committing this call's results to the shared fields at that
            // point would show the *previous* wallet's data under the *new*
            // one: found live, a slow BTC scan finishing after switching to an
            // XBT wallet displayed the BTC balance/history there until the
            // next XBT poll tick corrected it. Discard silently instead — the
            // new selection's own refresh() owns the UI now. (balances/history
            // already passed this same check right after they were fetched;
            // this second check guards newPrices/newFeerates/freshReceive, which
            // were fetched afterward and could race a switch on their own.)
            if (backend !== b && fallback !== b) return

            newPrices?.let { (ch, p) -> setCoinPrices(ch, p) }
            newFeerates?.let { feerates = it }
            if (refreshingFor != null && freshReceive > cur) {
                updateConfig(refreshingFor) { it.copy(nextReceive = freshReceive) }
            }
            if (!degraded) {
                for (ln in lnSessions.all) {
                    if (ln.state.value is LnState.Error) {
                        ln.onConnectivityRestored()
                    } else {
                        ln.refreshBalances()
                    }
                }
            }
        }
        try {
            runCatching { load(edge, false) }
                .recoverCatching { e -> fallback?.let { load(it, true) } ?: throw e }
                .onFailure { e ->
                    // Found live, 2026-09-28: this used to swallow every
                    // exception with zero trace anywhere — not logcat, not
                    // the UI, nothing — which turned a real, fixable bug (a
                    // malformed server response the client threw parsing)
                    // into hours of blind guessing. Now always logged, and
                    // surfaced to the UI via lastRefreshError so a real
                    // failure reads as a real failure, not an indefinite
                    // "Connecting…".
                    // Debug builds only: the message can carry request paths with addresses.
                    if (BuildConfig.DEBUG) android.util.Log.e("WalletRefresh", "refresh failed for ${refreshingChain ?: "?"}", e)
                    // A backend replaced meanwhile (a server switch) isn't the new one's failure.
                    if (backend !== edge) return@onFailure
                    lastRefreshError = e.message ?: e::class.simpleName ?: "unknown error"
                    status = null
                }
        } finally {
            refreshing = false
            if (refreshAgain) refresh()
        }
    }

    /** Set when [refreshSoon] found a refresh already running: one more follows it. */
    private var refreshAgain = false

    /** Like [refresh], but never skipped: when one is already running (and may have
     *  fetched before a payment just sent), another runs right after it. */
    fun refreshSoon() {
        if (refreshing) refreshAgain = true else refresh()
    }

    fun newReceiveAddress() = viewModelScope.launch {
        val id = selectedId ?: return@launch
        updateConfig(id) { it.copy(nextReceive = it.nextReceive + 1) }
    }

    /** Review is building the payment (fee rate, coins, plan): the button shows it. */
    var reviewing by mutableStateOf(false); private set

    /** Sign & send is signing and broadcasting: the button shows it. */
    var sending by mutableStateOf(false); private set
    /** A line under "Sending…" saying what is being waited for (an offer's invoice), or null. */
    var sendingNote by mutableStateOf<String?>(null); private set

    /** Coin control: the coins the user ticked ([com.fortis.wallet.wallet.coinKey]s), or null for "the wallet picks". */
    var coinChoice by mutableStateOf<Set<String>?>(null); private set
    /** What the ticked coins add up to, for the amount limits while choosing; null when not choosing. */
    var coinChoiceSat by mutableStateOf<Long?>(null); private set

    fun setCoinChoice(ids: Set<String>?, totalSat: Long?) { coinChoice = ids; coinChoiceSat = if (ids == null) null else totalSat }

    /** The "Choose coins" box is ticked, and the coins ticked in its popup. Kept here so another control (a Max or
     *  "Send all") can turn coin control off. */
    var coinControlOn by mutableStateOf(false); private set
    var coinPicked by mutableStateOf<Set<String>>(emptySet()); private set
    fun setCoinControl(on: Boolean, picked: Set<String> = coinPicked) { coinControlOn = on; coinPicked = picked }

    /** Coins have been chosen: they decide the amount, so the amount can no longer be typed. */
    val coinsLocked: Boolean get() = coinChoice?.isNotEmpty() == true

    /** Turn coin control off (a Max or "Send all" was chosen: that spends all coins, not the chosen ones). */
    fun clearCoinControl() { coinControlOn = false; coinPicked = emptySet(); coinChoice = null; coinChoiceSat = null }

    /** The coins a payment can spend, biggest first: in a block, and not just spent by a payment of ours. */
    suspend fun listCoins(walletId: String? = null): List<uniffi.wallet_ffi.WalletUtxo> {
        val c = (if (walletId == null || walletId == config?.id) config else wallets.firstOrNull { it.id == walletId }) ?: return emptyList()
        val spent = spentLocally(c.id)
        val b = if (c.id == config?.id) active() else {
            val s = withContext(Dispatchers.Default) { ensureSession(c.id, quiet = true) } ?: return emptyList()
            overviewBackend(c, s)
        }
        return b.utxos(1u).filterNot { "${it.txid}:${it.vout}" in spent }.sortedByDescending { it.valueSat }
    }

    /** [utxos] narrowed to the coins the user chose; with nothing chosen there is nothing to spend. */
    private fun withCoinChoice(utxos: List<uniffi.wallet_ffi.WalletUtxo>): List<uniffi.wallet_ffi.WalletUtxo> {
        val chosen = com.fortis.wallet.wallet.chooseCoins(utxos, coinChoice)
        require(chosen.isNotEmpty() || coinChoice == null) { str(R.string.coin_choose_some) }
        return chosen
    }

    fun buildPayment(
        to: String, amountSat: Long, sweep: Boolean,
        feerateOverride: Long?, confTarget: Int, replayProtect: Boolean,
        feeFromAmount: Boolean = false,
    ) {
        if (reviewing) return
        reviewing = true
        wrap {
            try {
                planPayment(to, amountSat, sweep, feerateOverride, confTarget, replayProtect, feeFromAmount)
            } finally {
                reviewing = false
            }
        }
    }

    private suspend fun planPayment(
        to: String, amountSat: Long, sweep: Boolean,
        feerateOverride: Long?, confTarget: Int, replayProtect: Boolean,
        feeFromAmount: Boolean,
    ) {
        require(sweep || amountSat > 0L) { str(R.string.error_enter_amount) }
        val to = to.trim()
        val b = active(); val s = session!!; val c = config!!
        s.checkAddress(to) // clear "… is not a valid address" before any network I/O
        val feerate = (feerateOverride ?: b.feerateSatVb(confTarget).toLong())
            .coerceIn(1L, uniffi.wallet_ffi.maxSwapFeerateSatVb().toLong())
        // Not the coins a payment just sent spent, while the server may still list them.
        val spent = spentLocally(c.id)
        val utxos = withCoinChoice(b.utxos(1u).filterNot { "${it.txid}:${it.vout}" in spent })
        require(utxos.isNotEmpty()) { str(R.string.error_no_coins) }
        s.setIndices(c.nextReceive, c.nextChange)
        val opReturn = if (replayProtect && c.chain == "btc" && !sweep)
            com.fortis.wallet.wallet.randomBytes(100) else null
        // From the backend now: the screen's status can be empty for a moment after unlocking.
        val serviceFee = (b.servicePricing() ?: status?.pricing)?.let {
            uniffi.wallet_ffi.ServiceFee(it.address, it.bps.toUInt(), it.floorSat.toULong(), it.capSat.toULong())
        }
        val plan = if (sweep) s.view.planSweep(utxos, to, feerate.toULong(), 1u, serviceFee)
        else s.view.planPayment(
            utxos, listOf(uniffi.wallet_ffi.PayTo(to, amountSat.toULong())), feerate.toULong(), 1u, opReturn, serviceFee, feeFromAmount,
        )
        pending = PlanPreview(plan, feerate.toULong(), to, sweep, replayProtected = opReturn != null)
    }

    fun cancelPending() { pending = null }

    /** One wallet's line in the Settings key-exposure scan: [exposure] null = it could not be checked. */
    data class ExposureResult(val name: String, val chain: String, val exposure: KeyExposure?)

    var exposureScan by mutableStateOf<List<ExposureResult>?>(null); private set
    var exposureScanning by mutableStateOf(false); private set

    /** Scan every on-chain wallet (watch-only ones too) for coins on addresses whose key is already public. */
    fun scanKeyExposure() {
        if (exposureScanning) return
        exposureScanning = true
        exposureScan = null
        viewModelScope.launch {
            try {
                exposureScan = wallets.filter { !it.isLightning }.map { w ->
                    val ex = runCatching {
                        val b = if (w.id == config?.id) active() else {
                            val sess = withContext(Dispatchers.Default) { ensureSession(w.id, quiet = true) }
                                ?: return@runCatching null
                            overviewBackend(w, sess)
                        }
                        b.balances().exposure
                    }.getOrNull()
                    ExposureResult(w.display, w.chain, ex)
                }
            } finally {
                exposureScanning = false
            }
        }
    }

    /** Quantum-exposed coins (their address already revealed its key): plan sweeping just those to this
     *  wallet's next fresh receive address. The review sheet then signs and sends it as any payment. */
    fun moveExposedCoins() {
        val ex = balances?.exposure?.takeIf { it.any } ?: return
        if (reviewing) return
        reviewing = true
        wrap {
            try {
                val c = config!!; val s = session!!
                val to = s.receiveAddress(c.nextReceive).address
                setCoinChoice(ex.coinKeys, ex.sat)
                try {
                    planPayment(to, 0L, true, null, 6, false, false)
                } finally {
                    clearCoinControl() // the choice was only for this plan
                }
            } finally {
                reviewing = false
            }
        }
    }

    /** On-chain → Lightning: plans moving [amountSat] (everything leaving this wallet, fees
     *  included) from the selected on-chain wallet to the Lightning wallet of its chain. The
     *  review sheet then signs and sends the deposit as any payment. */
    fun moveToLightning(amountSat: Long) {
        if (reviewing) return
        reviewing = true
        wrap {
            try {
                planMoveToLightning(amountSat)
            } finally {
                reviewing = false
            }
        }
    }

    /** The most one move to Lightning may carry (the LSP's channel maximum), or null before the node is up. */
    fun moveInMaxSat(): Long? {
        val lnChain = config?.chain?.let { com.fortis.wallet.lightning.lightningChainForOnchain(it) } ?: return null
        return lnSide(lnChain).session.currentNode?.limits()?.channelMaxSat?.toLong()
            ?.let { com.fortis.wallet.lightning.maxMoveInSat(it) }
    }

    private suspend fun planMoveToLightning(amountSat: Long) {
        val b = active(); val s = session!!; val c = config!!
        // A bigger deposit could never be opened as a channel (the LSP refuses it): stop before any money moves.
        moveInMaxSat()?.let { max ->
            if (com.fortis.wallet.lightning.moveInOverMax(amountSat, max))
                throw Exception(str(R.string.transfer_over_max, "%,d sat".format(max)))
        }
        // Into the Lightning wallet of this wallet's own chain (BTC → "ln", XBT → "ln-xbt"),
        // to that node's transit address: never the other chain's.
        val lnChain = com.fortis.wallet.lightning.lightningChainForOnchain(c.chain)
            ?: throw Exception(str(R.string.transfer_needs_lightning))
        val node = lnSide(lnChain).session.currentNode ?: throw Exception(str(R.string.transfer_needs_lightning))
        val feerate = b.feerateSatVb(6).toLong()
            .coerceIn(1L, uniffi.wallet_ffi.maxSwapFeerateSatVb().toLong())
        val transit = withContext(Dispatchers.IO) { node.transitAddress() }
        val spent = spentLocally(c.id)
        val utxos = withCoinChoice(b.utxos(1u).filterNot { "${it.txid}:${it.vout}" in spent })
        require(utxos.isNotEmpty()) { str(R.string.error_no_coins) }
        s.setIndices(c.nextReceive, c.nextChange)
        val pricing = status?.pricing
        val floor = pricing?.floorSat?.toLong() ?: 0L
        val tooSmall = { Exception(str(R.string.transfer_too_small)) }
        fun quote(depositFee: Long) = com.fortis.wallet.lightning.quoteToLightning(amountSat, depositFee, feerate, floor)
            ?.let { q -> if (pricing == null) q.copy(shareSat = 0L, toTransitSat = q.toTransitSat + q.shareSat) else q }
        fun plan(q: com.fortis.wallet.lightning.ToLightningQuote): FundingPlan {
            val outs = mutableListOf(uniffi.wallet_ffi.PayTo(transit, q.toTransitSat.toULong()))
            if (q.shareSat > 0 && pricing != null) outs += uniffi.wallet_ffi.PayTo(pricing.address, q.shareSat.toULong())
            return s.view.planPayment(utxos, outs, feerate.toULong(), 1u, null, null, false)
        }
        // The deposit's own fee depends on the plan: plan, re-quote with it, plan again.
        // The first guess of the deposit fee can be short (it depends on how many coins the planner
        // needs): raise it until a plan fits, then re-quote with that plan's real fee.
        val first = com.fortis.wallet.lightning.withFeeRetry(150 * feerate, 50 * feerate, 12) { fee ->
            plan(quote(fee) ?: throw tooSmall())
        }
        val q = quote(first.feeSat.toLong()) ?: throw tooSmall()
        val final = plan(q)
        pending = PlanPreview(
            final, feerate.toULong(), transit, sweep = false,
            transfer = q.copy(depositFeeSat = final.feeSat.toLong()), transferTo = lnChain,
        )
    }

    /** The quote for moving [amountSat] out of the Lightning wallet in view, at its destination
     *  chain's feerate ([refreshMoveFeerate]; 2 sat/vB, marked as a stand-in, until that is
     *  known). It carries its feerate: confirming it runs it at that rate ([moveToOnchain]). */
    fun quoteMoveToOnchain(amountSat: Long, closing: Boolean = false): com.fortis.wallet.lightning.ToOnchainQuote? {
        val rate = ln.moveFeerate
        return com.fortis.wallet.lightning.quoteToOnchain(
            amountSat, rate ?: 2L, fallbackFeerate = rate == null,
            networkFeeSat = if (closing) ln.session.closingFeeSat() else null,
            allowDust = closing,
        )
    }

    /** Reads the feerate of the chain the wallet in view's funds move out to (its move target's). */
    fun refreshMoveFeerate() = viewModelScope.launch { moveOutFeerate(ln) }

    /** [side]'s move-out feerate from its move target wallet's own chain backend; null (and the
     *  quotes' 2 sat/vB stand-in) when there is no target or it can't be read. */
    private suspend fun moveOutFeerate(side: LnSide): Long? {
        val dest = moveTargetWallet(side.walletChain) ?: return null
        val rate = com.fortis.wallet.lightning.moveOutFeerateOrNull(dest) { w ->
            val s = withContext(Dispatchers.Default) { ensureSession(w.id, quiet = true) } ?: error("wallet locked")
            withContext(Dispatchers.IO) { overviewBackend(w, s).feerateSatVb(6) }
        }
        if (rate != null) side.moveFeerate = rate
        return rate
    }

    /** Lightning → on-chain: splices [amountSat] (fees included) out of the channel of the
     *  Lightning wallet in view to an on-chain wallet of its own chain (none: refused with a
     *  message), then pays the operator's share over Lightning. Moving everything closes the
     *  channel instead. [approved] is the quote the user confirmed (null: none was shown);
     *  it runs as shown, at its own feerate. When fees rose well past it meanwhile, nothing
     *  moves: the new amounts are shown to confirm again. Call after the identity check. */
    fun moveToOnchain(
        approved: com.fortis.wallet.lightning.ToOnchainQuote?, amountSat: Long, all: Boolean, fromAccount: Boolean = false,
    ) = viewModelScope.launch {
        val side = ln
        if (side.movingToOnchain) return@launch
        error = null
        side.lastMoveToOnchain = null
        if (!reauth.consume()) { error = str(R.string.reauth_needed); return@launch }
        // The destination chain's own feerate now (a Lightning tab has no on-chain feerates):
        // only a check on the confirmed quote, never a silent re-quote.
        val step = com.fortis.wallet.lightning.moveOutStep(approved, amountSat, all, moveOutFeerate(side))
        val (q, feerate) = when (step) {
            is com.fortis.wallet.lightning.MoveOutStep.Execute -> step.quote to step.feerateSatVb
            is com.fortis.wallet.lightning.MoveOutStep.Requote -> {
                side.moveFeerate = step.feerateSatVb // the summary shows the new amounts
                error = str(R.string.transfer_fees_changed)
                return@launch
            }
            com.fortis.wallet.lightning.MoveOutStep.TooSmall -> { error = str(R.string.transfer_too_small); return@launch }
        }
        val dest = moveTargetWallet(side.walletChain) ?: run {
            error = noOnchainWalletText(side); return@launch
        }
        val s = withContext(Dispatchers.Default) { ensureSession(dest.id, quiet = true) }
            ?: run { error = str(R.string.error_open_wallet); return@launch }
        side.movingToOnchain = true
        try {
            if (fromAccount) {
                // The LSP sends it from its wallet; the whole fee stays with it.
                val signer = accountSigner(side) ?: throw Exception(str(R.string.transfer_needs_lightning))
                val addr = s.receiveAddress(dest.nextReceive).address
                withContext(Dispatchers.IO) {
                    side.account.withdraw(signer, amountSat.toULong() * 1_000uL, addr, feerate)
                }
                updateConfig(dest.id) { it.copy(nextReceive = it.nextReceive + 1) }
                refreshAccount(side)
                side.lastMoveToOnchain = MoveToOnchainResult(amountSat, q.payoutSat, q.feeSat, dest.display, closing = false)
            } else {
            // The share first when closing: after the close there is no channel to pay it from.
            if (all) {
                val ready = side.session.state.value as? com.fortis.wallet.lightning.LnState.Ready
                if (side.session.currentNode == null || ready == null) {
                    error = str(R.string.transfer_needs_lightning)
                    return@launch
                }
                side.closeError = null
                val feeId = payTransferShare(side, q.shareSat)
                closeLightningAndMoveToOnchain(
                    feePaymentId = feeId ?: if (q.shareSat > 0L) SHARE_WAIVED else null,
                    feeSat = if (feeId != null) q.shareSat else 0L,
                    walletChain = side.walletChain,
                    requireReauth = false,
                ).join()
                if (side.closeError != null) {
                    error = side.closeError
                    return@launch
                }
                if (error == null && side.closeError == null) {
                    side.lastMoveToOnchain = MoveToOnchainResult(amountSat, maxOf(0L, q.payoutSat), q.feeSat, dest.display, closing = true)
                }
            } else {
                val addr = s.receiveAddress(dest.nextReceive).address
                val before = channelSatNow(side)
                side.session.spliceOut(q.payoutSat, addr)
                updateConfig(dest.id) { it.copy(nextReceive = it.nextReceive + 1) }
                val feeId = payTransferShare(side, q.shareSat)
                // What actually left the channel (payout, its network fee, the transfer fee);
                // the estimate only when the channel has not shown the change yet.
                val drop = before - channelSatNow(side)
                val estimate = q.payoutSat + q.networkFeeSat + (if (feeId != null) q.shareSat else 0L)
                val left = if (drop > q.payoutSat) drop else estimate
                recordLnMove(side, left, q.payoutSat, left - q.payoutSat, dest.display, feeId ?: if (q.shareSat > 0L) SHARE_WAIVED else null, "splice")
                side.lastMoveToOnchain = MoveToOnchainResult(left, q.payoutSat, left - q.payoutSat, dest.display, closing = false)
            }
            }
            sentCount++
            refreshSoon()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = when {
                e is uniffi.wallet_ffi.LnFfiException.Other && e.reason == "splice_failed" -> { reportError("move_to_onchain", e); str(R.string.transfer_splice_busy) }
                e is com.fortis.wallet.lightning.AccountError.Insufficient -> str(R.string.transfer_more_than_balance)
                e is com.fortis.wallet.lightning.AccountError -> { reportError("move_to_onchain", e); e.message ?: errorText(e, "move_to_onchain") }
                else -> errorText(e, "move_to_onchain")
            }
        } finally {
            side.movingToOnchain = false
        }
    }

    /** Pays the operator's share of a transfer over [side]'s Lightning; its payment id, or null
     *  when nothing was paid. A failure is logged, not shown. */
    private suspend fun payTransferShare(side: LnSide, shareSat: Long): String? {
        if (shareSat <= 0L) return null
        val signer = accountSigner(side) ?: return null
        return runCatching {
            val inv = withContext(Dispatchers.IO) { side.account.feeInvoice(signer, shareSat.toULong() * 1_000uL) }
            side.session.pay(uniffi.wallet_ffi.lnParse(inv, "bitcoin"), null)
        }.onFailure {
            if (it is CancellationException) throw it
            // A channel that cannot send the share (a tiny one, nearly all reserve) waives it: expected, not an error.
            if (it !is uniffi.wallet_ffi.LnFfiException.InsufficientLightning) reportError("transfer_fee", it)
        }.getOrNull()
    }

    private suspend fun channelSatNow(side: LnSide): Long {
        side.session.refreshBalances()
        return (side.session.state.value as? com.fortis.wallet.lightning.LnState.Ready)?.balances?.lightningSat?.toLong() ?: 0L
    }

    /** Fills in each of the wallet in view's Lightning moves' delivering transaction from
     *  [history] (an on-chain wallet of its chain's), see [com.fortis.wallet.lightning.settleMoves]. */
    fun settleLnMoves(history: List<HistoryEntry>) = viewModelScope.launch {
        val side = ln
        val id = side.wallet?.id ?: return@launch
        val current = store.lnMoves(id)
        val settled = com.fortis.wallet.lightning.settleMoves(current, history) ?: return@launch
        runCatching { store.setLnMoves(id, settled) }
        side.lnMoves = settled
    }

    fun loadLnMoves() = viewModelScope.launch {
        val side = ln
        val id = side.wallet?.id ?: return@launch
        if (side === lnBtc) importFirstMove(id)
        if (side === lnXbt) importDevSweep(id)
        side.lnMoves = store.lnMoves(id)
        com.fortis.wallet.lightning.normalizeCancelMoves(side.lnMoves)?.let { fixed ->
            runCatching { store.setLnMoves(id, fixed) }
            side.lnMoves = fixed
        }
        // A "close" written for a move in whose deposit had not confirmed yet, before its channel opened: not a cancel.
        com.fortis.wallet.lightning.dropFalseCancelCloses(side.lnMoves)?.let { fixed ->
            runCatching { store.setLnMoves(id, fixed) }
            side.lnMoves = fixed
        }
        // A stuck channel cancelled by an earlier build left a "moved in" with no close: add it.
        if (com.fortis.wallet.lightning.needsCancelBackfill(side.lnMoves, side.session.state.value, side.session.transferPending.value)) recordCancelledChannel(side)
    }

    private suspend fun recordLnMove(side: LnSide, amountSat: Long, payoutSat: Long, feeSat: Long, to: String, feeId: String?, kind: String) {
        val id = side.wallet?.id ?: return
        val m = com.fortis.wallet.lightning.LnMove(System.currentTimeMillis() / 1_000, amountSat, payoutSat, feeSat, to, feeId, kind)
        runCatching { store.addLnMove(id, m) }
        side.lnMoves = side.lnMoves + m
    }

    /**
     * The change sweep of the first XBT channel close on the dev phone (2026-11-16, block 982292) ran
     * before sweeps were recorded: 644 sat of the funding transaction d34c0b24… (output 1) went to the
     * on-chain wallet as 532 sat (112 sat fee) in 74fea715…. Added once, debug builds only.
     */
    private suspend fun importDevSweep(walletId: String) {
        if (!BuildConfig.DEBUG) return
        val txid = "74fea715f9fcb02d44c91da2ccf3b8dfd16ca42255525987d036542326605b76"
        if (store.lnMoves(walletId).any { it.txid == txid }) return
        val to = moveTargetWallet(LN_XBT_CHAIN)?.display ?: return
        store.addLnMove(walletId, com.fortis.wallet.lightning.LnMove(1794868037, 644, 532, 112, to, null, "sweep", txid))
    }

    /**
     * The first move on-chain (2026-11-05, a debug build) ran before moves were recorded.
     * Its figures come from its splice transaction 748496929a…: 56,324 sat out, 183 sat
     * network fee, 600 sat transfer fee (payment 27c2e836…). Added once, debug builds only.
     * The BTC Lightning wallet's.
     */
    private suspend fun importFirstMove(walletId: String) {
        if (!BuildConfig.DEBUG) return
        val feeId = "27c2e8360daefc3df9e135a7c5b805bed8ddfbd9f6c4ead83999dfa6552d50c7"
        if (store.lnMoves(walletId).any { it.feePaymentId == feeId }) return
        if (lnBtc.session.payments().none { it.id == feeId }) return
        val to = moveTargetWallet(LN_CHAIN)?.display ?: ""
        store.addLnMove(walletId, com.fortis.wallet.lightning.LnMove(1793878595, 57_107, 56_324, 783, to, feeId, "splice"))
    }

    fun cancelPendingLn() { if (!sending) pendingLn = null }

    /** Set when a Lightning link arrived (or Send was asked to pay one) and there is no
     *  Lightning wallet of its chain: the Shell offers to create one ([lightningPromptChain]). */
    var lightningWalletPrompt by mutableStateOf(false); private set

    /** The chain of the Lightning wallet [lightningWalletPrompt] offers to create. */
    var lightningPromptChain by mutableStateOf(LN_CHAIN); private set

    private fun promptLightningWallet(chain: String) {
        lightningPromptChain = chain
        lightningWalletPrompt = true
    }

    fun dismissLightningWalletPrompt() { lightningWalletPrompt = false }

    /** The wallet an on-chain payment link opens in: the selected (or first) BTC signing wallet. */
    private fun onChainSendWallet(): WalletConfig? =
        wallets.firstOrNull { it.id == selectedId && !it.watchOnly && it.chain == "btc" }
            ?: wallets.firstOrNull { !it.watchOnly && it.chain == "btc" }
            ?: wallets.firstOrNull { !it.watchOnly && !it.isLightning }

    /** A `lightning:` / `bitcoin:` link opened the app: Lightning targets go to the Lightning
     *  wallet of their chain (or ask to create one); on-chain ones to a BTC wallet's Send. On a
     *  cold start the wallets are not loaded yet, so the link waits in [pendingSendText] until
     *  they are and the app is unlocked ([resolvePhase]). */
    fun openSendWithUri(text: String) {
        pendingSendText = text
        pendingSendTarget()?.let { selectWallet(it.id) }
    }

    /** From another wallet's Send: pay [text] (a Lightning target) with the Lightning wallet on
     *  [walletChain] ("ln" or "ln-xbt"), or offer to create it. */
    fun payWithLightningWallet(text: String, walletChain: String = LN_CHAIN) {
        val w = lightningWalletOf(wallets, walletChain) ?: run { promptLightningWallet(walletChain); return }
        pendingSendText = text
        selectWallet(w.id)
    }

    /** A Lightning push was tapped: open the Lightning wallet on [walletChain] (see
     *  [com.fortis.wallet.lightning.pushTargetChain]) once the app is open. */
    fun openLightningFromPush(walletChain: String) {
        pendingPushChain = walletChain
        routePendingPush()
    }

    private var pendingPushChain: String? = null

    /** Opens the wallet a tapped push named, once the wallets are loaded and the app is unlocked. */
    private fun routePendingPush() {
        val chain = pendingPushChain ?: return
        if (phase != Phase.Shell) return
        pendingPushChain = null
        lightningWalletOf(wallets, chain)?.let { selectWallet(it.id) }
    }

    fun consumePendingSendText(): String? {
        val v = pendingSendText
        pendingSendText = null
        return v
    }

    fun buildLightningPayment(
        target: uniffi.wallet_ffi.LnTarget,
        amountMsat: ULong,
        descriptionOverride: String? = null,
    ) {
        error = null
        val side = ln
        val feeMsat = side.session.currentNode?.estimateFeeMsat(target, amountMsat)
            ?: uniffi.wallet_ffi.lnEstimateFeeMsat(target, amountMsat)
        val (desc, expiry, recipient) = when (target) {
            is uniffi.wallet_ffi.LnTarget.Bolt11 ->
                Triple(target.description, target.expirySecs, target.invoice)
            is uniffi.wallet_ffi.LnTarget.Bolt12Offer ->
                Triple(target.description, null, target.offer)
            is uniffi.wallet_ffi.LnTarget.LnurlPay ->
                Triple(descriptionOverride.orEmpty(), null, target.url)
            is uniffi.wallet_ffi.LnTarget.LightningAddress ->
                Triple(descriptionOverride.orEmpty(), null, "${target.user}@${target.domain}")
            is uniffi.wallet_ffi.LnTarget.Unified -> when (val l = target.lightning) {
                is uniffi.wallet_ffi.LnUnifiedLightning.Bolt11 ->
                    Triple(l.description, l.expirySecs, l.invoice)
                is uniffi.wallet_ffi.LnUnifiedLightning.Bolt12Offer ->
                    Triple(l.description, null, l.offer)
            }
            is uniffi.wallet_ffi.LnTarget.OnChain ->
                Triple("", null, target.address)
        }
        val isOffer = target is uniffi.wallet_ffi.LnTarget.Bolt12Offer ||
            (target is uniffi.wallet_ffi.LnTarget.Unified &&
                target.lightning is uniffi.wallet_ffi.LnUnifiedLightning.Bolt12Offer)
        val accountFreeMsat = side.accountBalance?.freeMsat ?: 0uL
        val route = com.fortis.wallet.lightning.payRoute(
            amountMsat, feeMsat, side.session.sendableMsat, accountFreeMsat,
            isOffer = isOffer,
            accountMaxMsat = side.accountBalance?.maxMsat ?: 0uL,
            accountBalanceMsat = side.accountBalance?.balanceMsat ?: 0uL,
        )
        val preview = LnPlanPreview(
            target = target,
            amountMsat = amountMsat,
            feeEstimateMsat = feeMsat,
            description = desc,
            expirySecs = expiry,
            recipientLabel = recipient,
            viaAccount = route == com.fortis.wallet.lightning.PayRoute.Account,
            viaAccountTopUp = route == com.fortis.wallet.lightning.PayRoute.ChannelViaAccount,
            walletChain = side.walletChain,
        )
        if (com.fortis.wallet.lightning.shouldQuoteAccount(route, amountMsat, accountFreeMsat, isOffer)) {
            quoteThenReview(side, preview, accountFreeMsat)
        } else {
            pendingLn = preview
        }
    }

    /** Review of a payment from the Fortis balance: the LSP finds a route and says its fee before the
     *  confirm sheet opens. A server without quotes shows [preview] as it is. */
    private fun quoteThenReview(side: LnSide, preview: LnPlanPreview, accountFreeMsat: ULong) {
        if (reviewing) return
        reviewing = true
        wrap {
            try {
                val s = accountSigner(side) ?: throw com.fortis.wallet.lightning.AccountError.Network("not started")
                val (invoice, amount) = try {
                    accountInvoice(side, preview)
                } catch (e: uniffi.wallet_ffi.LnFfiException.WrongChain) {
                    throw Exception(wrongChainText(side.walletChain, preview.target))
                }
                val quote = withContext(Dispatchers.IO) { side.account.quote(s, invoice, amount) }
                if (quote == null) {
                    pendingLn = preview
                    return@wrap
                }
                val short = com.fortis.wallet.lightning.quoteShortfallMsat(preview.amountMsat, quote, accountFreeMsat)
                if (short > 0uL) {
                    val feeSat = com.fortis.wallet.ui.displaySatFromMsat(quote.feeMsat)
                    val shortSat = com.fortis.wallet.ui.displaySatFromMsat(short)
                    throw Exception(str(R.string.ln_account_fee_short, feeSat.toString(), shortSat.toString()))
                }
                pendingLn = preview.copy(
                    viaAccount = true,
                    feeEstimateMsat = quote.feeMsat,
                    quotedInvoice = invoice,
                    quotedAmountMsat = amount,
                    maxFeeMsat = quote.maxFeeMsat,
                )
            } finally {
                reviewing = false
            }
        }
    }

    fun confirmLightningSend() {
        if (sending) return
        sending = true
        lnNotice = null
        wrap {
            try {
                // Nothing to confirm: leave the single-use re-authentication unspent.
                val p = pendingLn ?: return@wrap
                if (!reauth.consume()) throw Exception(str(R.string.reauth_needed))
                val side = lnSide(p.walletChain)
                if (p.target is uniffi.wallet_ffi.LnTarget.Bolt12Offer ||
                    (p.target as? uniffi.wallet_ffi.LnTarget.Unified)?.lightning is uniffi.wallet_ffi.LnUnifiedLightning.Bolt12Offer
                ) sendingNote = str(R.string.ln_offer_working)
                val id = try {
                    when {
                        p.viaAccountTopUp -> payOfferViaTopUp(side, p)
                        p.viaAccount -> payFromAccount(side, p)
                        else -> side.session.pay(p.target, p.amountMsat)
                    }
                } catch (e: com.fortis.wallet.lightning.AccountError.Insufficient) {
                    throw Exception(str(R.string.ln_err_insufficient_lightning))
                } catch (e: uniffi.wallet_ffi.LnFfiException.WrongChain) {
                    // An invoice (or one an address returned) for the other chain: nothing was paid.
                    pendingLn = null
                    throw Exception(wrongChainText(side.walletChain, p.target))
                } catch (e: com.fortis.wallet.lightning.LnFfiError) {
                    // Outcome unknown: close the confirm sheet so it can't invite a second tap.
                    if (e is uniffi.wallet_ffi.LnFfiException.PaymentStateUnknown) pendingLn = null
                    throw e
                }
                pendingLn = null
                lastSentTxid = id
                sentCount++
            } finally {
                sendingNote = null
                sending = false
            }
        }
    }

    /** Sign and send the pending payment — only right after [confirmIdentity]. */
    fun confirmSend() {
        if (sending) return
        sending = true
        wrap {
            try {
                signAndSend()
            } finally {
                sending = false
            }
        }
    }

    private suspend fun signAndSend() {
        if (!reauth.consume()) throw Exception(str(R.string.reauth_needed))
        val p = pending!!; val b = active(); val s = session!!; val c = config!!
        val signed = s.sign(p.plan.txHex, p.plan.selected)
        // A deposit to the Lightning wallet: once it confirms it becomes channel funds.
        // Persisted before broadcast so a process crash or lost response during/after broadcast
        // cannot let sweepOrphanTransit mistake the deposit for an orphan transit balance.
        val transferSide = p.transferTo?.let { lnSide(it) }
        if (p.transfer != null && transferSide != null) runCatching { transferSide.session.commitTransfer(p.feerate.toLong()) }
            .onFailure { if (it is CancellationException) throw it }
        val txid = b.broadcast(signed)
        // Sent: nothing below may turn that into an error on screen, or leave the
        // confirm sheet up inviting a second tap.
        val sent = runCatching { uniffi.wallet_ffi.txidOf(signed) }.getOrNull() ?: txid.trim()
        pending = null
        lastSentTxid = sent
        sentCount++
        // In the Lightning wallet's ledger: what reaches it (about, once the deposit confirms), and the fees.
        if (transferSide != null) p.transfer?.let { t -> runCatching { recordLnMove(transferSide, t.arrivesSat, t.arrivesSat, t.feeSat, c.display, null, "in") } }
        runCatching {
            val idx = s.view.nextIndices()
            updateConfig(c.id) { it.copy(nextChange = maxOf(it.nextChange, idx.nextChange.toInt())) }
        }.onFailure { if (it is CancellationException) throw it }
        runCatching { noteLocalSend(localSend(c, s, p.plan, sent, p.to)) }
        if (selectedId == c.id) showWithLocalSends(c.id)
        refreshSoon()
        followSend(c.id)
    }

    /** Refresh again a few times after a payment, until the server lists it. */
    private fun followSend(id: String) = viewModelScope.launch {
        for (wait in longArrayOf(3_000, 5_000, 10_000, 15_000, 30_000)) {
            kotlinx.coroutines.delay(wait)
            if (selectedId != id || unseenSends(id).isEmpty()) return@launch
            refreshSoon()
        }
    }

    fun dismissLastSent() { lastSentTxid = null }

    private fun wrap(block: suspend () -> Unit) = viewModelScope.launch {
        error = null
        runCatching { block() }.onFailure { error = errorText(it) }
    }

    /** The Lightning wallet on [walletChain]'s refusal of [target] (the exact wrong-chain copy). */
    private fun wrongChainText(walletChain: String, target: uniffi.wallet_ffi.LnTarget): String =
        com.fortis.wallet.lightning.wrongChainPayMessage(walletChain, target) { str(it) }

    /** User-facing text for a failure; Lightning errors get their localized copy. */
    /** The text shown for [t], which is also reported to the server (see [reportError]). */
    private fun errorText(t: Throwable, where: String = "action"): String {
        reportError(where, t)
        return when (t) {
            is uniffi.wallet_ffi.LnFfiException.AmountOutOfRange ->
                str(R.string.ln_err_amount_out_of_range_range, (t.minMsat / 1000uL).toString(), (t.maxMsat / 1000uL).toString())
            is com.fortis.wallet.lightning.LnFfiError ->
                com.fortis.wallet.ui.screens.lnErrorText(t) { res, args -> str(res, *args) }
            is com.fortis.wallet.lightning.AccountError.NoRoute -> str(R.string.ln_account_no_route)
            is com.fortis.wallet.lightning.AccountError.SendFailed -> str(R.string.ln_account_send_failed)
            else -> t.message ?: t.toString()
        }
    }

    private val reportedErrors = HashMap<String, Long>()

    /** The last [RECENT_ERRORS] errors (reported or not, repeats included), for a support ticket. */
    private val recentErrors = ArrayDeque<String>()

    /**
     * Sends a support ticket: the user's [message], an optional reply [email], and — when
     * [includeLogs] — [supportDiagnostics]. The ticket id (e.g. "FT-3A9C01B2") for the user
     * to quote. Throws when it could not be sent.
     */
    suspend fun sendSupportTicket(message: String, email: String, includeLogs: Boolean): String = withContext(Dispatchers.IO) {
        val id = wallets.firstOrNull { it.isLightning }?.id ?: selectedId ?: wallets.firstOrNull()?.id
            ?: throw Exception(str(R.string.support_needs_wallet))
        val tok = ensureWalletToken(id)
        val o = org.json.JSONObject()
        o.put("message", message.trim())
        o.put("email", email.trim())
        o.put("app", BuildConfig.VERSION_NAME + " (" + BuildConfig.VERSION_CODE + ")")
        if (includeLogs) o.put("diagnostics", supportDiagnostics())
        val req = okhttp3.Request.Builder()
            .url("$HOSTED_EDGE/support")
            .header("Authorization", "Bearer $tok")
            .post(o.toString().toRequestBody("application/json".toMediaType()))
            .build()
        http.newCall(req).execute().use { r ->
            val text = r.body?.string().orEmpty()
            if (!r.isSuccessful) throw Exception(str(R.string.support_send_failed) + " (" + r.code + ")")
            org.json.JSONObject(text).getString("ticket")
        }
    }

    /**
     * What a support ticket carries when the user agrees: the app and phone, the Lightning
     * wallet's state, the recent errors, and the tail of the Lightning node's own log. Never
     * a recovery phrase, key, xpub or the backup (those are not read here at all).
     */
    private fun supportDiagnostics(): org.json.JSONObject {
        val d = org.json.JSONObject()
        d.put("device", android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL)
        d.put("android", android.os.Build.VERSION.RELEASE + " (SDK " + android.os.Build.VERSION.SDK_INT + ")")
        d.put("locale", java.util.Locale.getDefault().toLanguageTag())
        d.put("time_zone", java.util.TimeZone.getDefault().id)
        d.put("key_report", keyDiagnostics())
        d.put("wallets", org.json.JSONArray(wallets.map { w ->
            listOf(w.chain, w.network, if (w.isLightning) "lightning" else if (w.watchOnly) "watch-only" else if (w.hardware) "hardware" else "software").joinToString("/")
        }))
        fun stateText(st: LnState) = when (st) {
            is com.fortis.wallet.lightning.LnState.Ready -> "ready: channel=${st.channel} balances=${st.balances}"
            is com.fortis.wallet.lightning.LnState.Error -> "error: ${describeError(st.error as Throwable)}"
            else -> st.toString()
        }
        d.put("lightning_state", stateText(lnBtc.session.state.value))
        d.put("lightning_xbt_state", stateText(lnXbt.session.state.value))
        d.put("lsp_info", lnBtc.session.lastInfo?.toString() ?: "")
        d.put("lsp_info_xbt", lnXbt.session.lastInfo?.toString() ?: "")
        d.put("account", lnBtc.accountBalance?.toString() ?: "")
        d.put("account_xbt", lnXbt.accountBalance?.toString() ?: "")
        d.put("recent_errors", org.json.JSONArray(synchronized(recentErrors) { recentErrors.toList() }))
        // The BTC Lightning wallet's node log as before; the XBT one's under its own keys.
        for ((w, suffix) in listOf(lnBtc.wallet to "", lnXbt.wallet to "_xbt")) {
            w ?: continue
            val dir = java.io.File(getApplication<Application>().filesDir, "ln/${w.id}")
            d.put("ln_start_timing$suffix", tailOf(java.io.File(dir, "start_timing.log"), 4_000))
            d.put("ln_node_log$suffix", tailOf(java.io.File(dir, "ldk_node.log"), SUPPORT_LOG_TAIL))
        }
        return d
    }

    /** The last [maxBytes] of [f], from a line start; "" when missing. */
    private fun tailOf(f: java.io.File, maxBytes: Int): String = runCatching {
        java.io.RandomAccessFile(f, "r").use { r ->
            val start = maxOf(0L, r.length() - maxBytes)
            r.seek(start)
            val buf = ByteArray((r.length() - start).toInt())
            r.readFully(buf)
            val text = String(buf, Charsets.UTF_8)
            if (start > 0) text.substringAfter('\n') else text
        }
    }.getOrDefault("")

    /** "LnFfi.Other(chain_sync_failed: …)", "LspUnreachable", "IOException: timeout": the kind and its reason. */
    private fun describeError(t: Throwable): String = CrashReporter.redact(when (t) {
        is uniffi.wallet_ffi.LnFfiException.Other -> "LnFfi.Other(${t.reason})"
        is com.fortis.wallet.lightning.LnFfiError -> "LnFfi." + (t::class.simpleName ?: "Error")
        else -> (t::class.simpleName ?: "Error") + ": " + (t.message ?: "")
    })

    /**
     * Sends an error the app hit to the server (`POST /ln/log` on the edge), so the operator
     * sees its real cause: where, the error itself and the top of its stack. The same error
     * from the same place at most once per [REPORT_REPEAT_MS] (a start retried every 2 s
     * must not flood it). Best effort: never fails or delays the caller.
     */
    fun reportError(where: String, t: Throwable) {
        val err = CrashReporter.redact(describeError(t))
        val key = "$where|$err"
        val now = System.currentTimeMillis()
        synchronized(reportedErrors) {
            val last = reportedErrors[key]
            if (last != null && now - last < REPORT_REPEAT_MS) return
            reportedErrors[key] = now
        }
        runCatching { android.util.Log.w("FortisError", "$where: $err", t) }
        synchronized(recentErrors) {
            recentErrors.addLast("${java.time.Instant.ofEpochMilli(now)} $where: $err")
            while (recentErrors.size > RECENT_ERRORS) recentErrors.removeFirst()
        }
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val id = wallets.firstOrNull { it.isLightning }?.id ?: selectedId ?: return@runCatching
                val tok = ensureWalletToken(id)
                if (tok.isBlank()) return@runCatching
                val o = org.json.JSONObject()
                o.put("app", BuildConfig.VERSION_NAME)
                o.put("where", where)
                o.put("error", err)
                o.put("detail", CrashReporter.redact(t.stackTraceToString()).take(1_500))
                val req = okhttp3.Request.Builder()
                    .url("$HOSTED_EDGE/ln/log")
                    .header("Authorization", "Bearer $tok")
                    .post(o.toString().toRequestBody("application/json".toMediaType()))
                    .build()
                http.newCall(req).execute().close()
            }
        }
    }
}

/** Base58Check-decode just far enough to read a BIP-32 extended key's depth
 *  byte — for a friendlier check than wasm/wallet-ffi's generic "invalid xpub"
 *  error in the one case worth calling out by name: a *master* key (depth 0)
 *  is structurally valid, so it parses fine, but it silently derives
 *  addresses from a non-standard path that no real wallet ever used, leaving
 *  a wallet that looks connected but has permanently empty history. Ported
 *  from the identical helper in web/src/app.js. */
private fun xpubDepth(s: String): Int? {
    val alphabet = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
    val fiftyEight = java.math.BigInteger.valueOf(58)
    var num = java.math.BigInteger.ZERO
    for (ch in s) {
        val idx = alphabet.indexOf(ch)
        if (idx == -1) return null
        num = num * fiftyEight + java.math.BigInteger.valueOf(idx.toLong())
    }
    var hex = num.toString(16)
    if (hex.length % 2 != 0) hex = "0$hex"
    val bytes = hex.chunked(2)
    return if (bytes.size > 4) bytes[4].toInt(16) else null
}

/** Per-wallet confirmed and pending balances for the overviews. A degraded scan
 *  (the edge flagged it incomplete; its UTXO list is empty) is ignored, as the
 *  wallet screen does, so a known balance never flashes to 0. */
data class OverviewBalances(
    val confirmed: Map<String, Long> = emptyMap(),
    val pending: Map<String, Long> = emptyMap(),
    /** [confirmed] without your own pending change: what swaps can build on. */
    val settled: Map<String, Long> = emptyMap(),
) {
    fun with(id: String, b: Balances): OverviewBalances =
        if (b.serverDegraded) this
        else OverviewBalances(confirmed + (id to b.confirmedSat), pending + (id to b.pendingSat), settled + (id to b.settledSat))

    fun without(id: String) = OverviewBalances(confirmed - id, pending - id, settled - id)
}

/** Transit (on-chain) amounts up to this are leftovers (a channel funding's change), not a move. */
const val MOVING_DUST_SAT = 1_000L

data class HomeBalance(
    val totalSat: Long,
    val onchainSat: Long,
    val lightningSat: Long,
    val moving: Boolean,
)

fun homeBalance(
    onchainSat: Long,
    ln: LnState,
    lastKnownLightningSat: Long = 0L,
    /** A pending channel whose funding transaction never reached the network: its balance is not
     *  real (the node counts it while the same coins still show as spendable), so only the
     *  coins count and nothing is moving. */
    channelStuck: Boolean = false,
): HomeBalance = when (ln) {
    LnState.Off, LnState.Starting -> HomeBalance(
        totalSat = onchainSat,
        onchainSat = onchainSat,
        lightningSat = 0L,
        moving = false,
    )
    is LnState.Ready -> {
        val b = ln.balances
        val movingSat = (b.onchainTransitSat + b.pendingCloseSat + b.pendingTransitSat).toLong()
        val lnSat = (if (channelStuck) 0L else b.lightningSat.toLong()) + movingSat
        // A few hundred sat of change from the channel's funding stay in the node wallet for good:
        // that is not money on the move (2026-11-16: "Moving…" on a ready channel).
        val moving = !channelStuck && (
            movingSat > MOVING_DUST_SAT ||
                ln.channel == uniffi.wallet_ffi.LnChannelState.OPENING ||
                ln.channel == uniffi.wallet_ffi.LnChannelState.CLOSING
            )
        HomeBalance(
            totalSat = onchainSat + lnSat,
            onchainSat = onchainSat,
            lightningSat = lnSat,
            moving = moving,
        )
    }
    is LnState.Error -> {
        val b = ln.lastBalances
        val movingSat = (b.onchainTransitSat + b.pendingCloseSat + b.pendingTransitSat).toLong()
        val fromErr = b.lightningSat.toLong() + movingSat
        val lnSat = if (fromErr > 0L) fromErr else lastKnownLightningSat
        HomeBalance(
            totalSat = onchainSat + lnSat,
            onchainSat = onchainSat,
            lightningSat = lnSat,
            moving = movingSat > 0L,
        )
    }
}

/**
 * A payment this phone broadcast that the server hasn't listed yet. Until it
 * does, the wallet shows it (a pending history row, the new balance) and the
 * next payment leaves its coins alone — otherwise a second send planned from
 * the server's stale coin list would spend the same coins again.
 */
data class LocalSend(
    val walletId: String,
    val txid: String,
    /** The coins it spent, as "txid:vout". */
    val spent: Set<String>,
    /** Their total. Payments spend confirmed coins only. */
    val inSat: Long,
    /** What comes back to this wallet: the change, plus the payment itself when it went to one of its own addresses. */
    val backSat: Long,
    val feeSat: Long,
    val at: Long,
) {
    /** The row the server will list for it (see EsploraBackend.historyFrom). */
    fun entry() = HistoryEntry(
        txid = txid, send = true, amountSat = backSat - inSat + feeSat,
        confirmations = 0L, time = at / 1000, feeSat = feeSat,
    )
}

/** How long a local send is still trusted without the server listing it — past
 *  this it was most likely dropped, and its coins are spendable again. */
const val LOCAL_SEND_MS = 30 * 60_000L

/** The server's balance and history with the [unseen] local sends applied. */
fun withLocalSends(b: Balances, h: List<HistoryEntry>, unseen: List<LocalSend>): Pair<Balances, List<HistoryEntry>> {
    if (unseen.isEmpty()) return b to h
    val listed = h.mapTo(HashSet()) { it.txid }
    val add = unseen.filter { it.txid !in listed }
    if (add.isEmpty()) return b to h
    val shown = b.copy(
        confirmedSat = (b.confirmedSat - add.sumOf { it.inSat }).coerceAtLeast(0L),
        pendingSat = b.pendingSat + add.sumOf { it.backSat },
    )
    return shown to (add.sortedByDescending { it.at }.map { it.entry() } + h)
}

/** [sends] without those [listed] for [walletId] (the server has them now) and the expired. */
fun pruneLocalSends(sends: List<LocalSend>, walletId: String, listed: Set<String>?, now: Long): List<LocalSend> =
    sends.filter { now - it.at < LOCAL_SEND_MS && (listed == null || it.walletId != walletId || it.txid !in listed) }

/** A move to on-chain that went through: [amountSat] left Lightning, [payoutSat] arrives in
 *  [toWallet] once the transaction confirms, [feeSat] went on fees. A [closing] move closes
 *  the channel, so its payout is only known when the close confirms. */
data class MoveToOnchainResult(
    val amountSat: Long,
    val payoutSat: Long,
    val feeSat: Long,
    val toWallet: String,
    val closing: Boolean,
)

/** Stored as a move's fee-payment id when Fortis's share was quoted but could not be paid: shown as waived. */
const val SHARE_WAIVED = "waived"
