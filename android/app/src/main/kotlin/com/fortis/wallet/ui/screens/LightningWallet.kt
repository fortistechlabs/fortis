package com.fortis.wallet.ui.screens

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import android.widget.Toast
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.fortis.wallet.HomeBalance
import com.fortis.wallet.R
import com.fortis.wallet.WalletViewModel
import com.fortis.wallet.data.LN_CHAIN
import com.fortis.wallet.homeBalance
import com.fortis.wallet.lightning.LnState
import com.fortis.wallet.lightning.lightningWalletOf
import com.fortis.wallet.ui.*
import com.fortis.wallet.ui.theme.Fx
import com.fortis.wallet.ui.theme.FxType
import com.fortis.wallet.ui.theme.caps
import uniffi.wallet_ffi.LnChannelState
import uniffi.wallet_ffi.LnTarget
import uniffi.wallet_ffi.LnUnifiedLightning

/*
 * The Lightning wallets (chain "ln" for BTC and "ln-xbt" for XBT, one of each per app): the
 * tab — balance, Receive / Send / History on the node — the settings card, and the Lightning
 * confirm sheet. The same screens serve both, labelled by the wallet's chain. On-chain wallets
 * are on-chain only; a Lightning target there hands off to the Lightning wallet of its chain.
 */

private fun fmt(sat: Long) = fmtCoin(sat)
private const val BURST_SETTLE_MS = 2_500L

/** Funds on their way out of the Lightning wallet: a closed or closing channel's money still
 *  confirming, or waiting in the transit wallet for its sweep to the BTC wallet. */
internal fun leavingLightningSat(r: LnState.Ready): Long {
    val b = r.balances
    val open = r.channel == LnChannelState.READY || r.channel == LnChannelState.OPENING
    return if (open) b.pendingCloseSat.toLong() else (b.pendingCloseSat + b.onchainTransitSat).toLong()
}

/** A close is under way: the request is running, or the channel is closing on-chain (waiting for its confirmation). The
 *  button must say so for all of it, not only while the request runs: found live 2026-11-30, it looked untouched. */
internal fun lightningCloseInProgress(r: LnState.Ready?, requestRunning: Boolean): Boolean =
    requestRunning || (r != null && (r.channel == LnChannelState.CLOSING || r.balances.pendingCloseSat > 0uL))

/** The coin the Lightning wallet in view holds: "BTC" for "ln", "XBT" for "ln-xbt". */
private fun lnUnit(vm: WalletViewModel): String = chainUnit(vm.config?.chain)

/** How long the receive amount must stand still before a Lightning quote is
 *  bought for it. */

/** How long the Send field must stand still before an LNURL / Lightning
 *  address in it is looked up (it contacts that address's server). */
private const val LNURL_DEBOUNCE_MS = 1_000L

/** The Lightning wallet on [walletChain]'s whole balance: its channel and transit funds plus
 *  what Fortis holds for it (the account). `null` while the node is not running. */
@Composable
internal fun lightningWalletTotalSat(vm: WalletViewModel, walletChain: String): Long? {
    val id = lightningWalletOf(vm.wallets, walletChain)?.id
    val live = lightningWalletLiveTotalSat(vm, walletChain)
    if (id != null) {
        androidx.compose.runtime.LaunchedEffect(id) { vm.loadLnCachedTotal(id) }
        androidx.compose.runtime.LaunchedEffect(id, live) { if (live != null) vm.rememberLnTotal(id, live) }
    }
    return live ?: id?.let { vm.lnCachedTotals[it] }
}

/** The live total: only once the node is ready and the Fortis account has answered. */
@Composable
private fun lightningWalletLiveTotalSat(vm: WalletViewModel, walletChain: String): Long? {
    val side = vm.lnSide(walletChain)
    val lnState by side.session.state.collectAsState()
    val ready = lnState as? LnState.Ready ?: return null
    val acct = side.accountBalance ?: return null
    // What the user can use: money already on its way out (a close confirming, its sweep)
    // is shown apart ("on its way to …"), not in the balance.
    return lightningWalletBalance(vm, walletChain)?.let { it.totalSat - leavingLightningSat(ready) + (acct.balanceMsat / 1_000uL).toLong() }
}

/** The Lightning wallet on [walletChain]'s balance (Lightning plus funds moving on-chain), or
 *  null while its node has not reported one yet. */
@Composable
internal fun lightningWalletBalance(vm: WalletViewModel, walletChain: String): HomeBalance? {
    val lnState by vm.lnSide(walletChain).session.state.collectAsState()
    val stuck by vm.lnSide(walletChain).session.stuckChannel.collectAsState()
    val cancelling by vm.lnSide(walletChain).session.cancelling.collectAsState()
    return when (lnState) {
        is LnState.Ready, is LnState.Error -> homeBalance(0L, lnState, channelStuck = stuck || cancelling)
        LnState.Off, LnState.Starting -> null
    }
}

@Composable
private fun lightningStatusText(st: LnState, stuck: Boolean = false, openFailed: Boolean = false): String = when {
    st is LnState.Ready && stuck -> stringResource(R.string.settings_lightning_status_stuck)
    st is LnState.Ready && openFailed -> stringResource(R.string.settings_lightning_status_open_failed)
    else -> lightningStatusBase(st)
}

@Composable
private fun lightningStatusBase(st: LnState): String = when (st) {
    LnState.Off -> stringResource(R.string.settings_lightning_status_off)
    LnState.Starting -> stringResource(R.string.settings_lightning_status_starting)
    is LnState.Ready -> stringResource(R.string.settings_lightning_status_ready)
    is LnState.Error -> { val ctx = LocalContext.current; lnErrorText(st.error) { res, args -> ctx.getString(res, *args) } }
}

/** Wallet tab for the Lightning wallet: its balance, then Receive / Send / History. */
@Composable
fun LightningWalletTab(vm: WalletViewModel) {
    val c = vm.config ?: return
    var tab by remember { mutableStateOf("receive") }
    val lnState by vm.lightning.state.collectAsState()
    val unit = chainUnit(c.chain)
    val hb = lightningWalletBalance(vm, c.chain)
    val accountSat = ((vm.accountBalance?.balanceMsat ?: 0uL) / 1_000uL).toLong()
    val lnReadyNow = lnState is LnState.Ready
    // A bolt strikes whenever the wallet's Lightning total (channel + Fortis account) changes:
    // up for a payment in, down for one out. Only once both parts are known, so loading
    // the account is not mistaken for a payment.
    var burst by remember { mutableStateOf<com.fortis.wallet.ui.LightningBurstEvent?>(null) }
    val lnTotal = if (lnReadyNow && hb != null && vm.accountBalance != null) {
        hb.totalSat - leavingLightningSat(lnState as LnState.Ready) + accountSat
    } else null
    // The cached total until the node and the account answer, then the live one.
    val cachedOrLive = lightningWalletTotalSat(vm, c.chain)
    val shownSat = lnTotal ?: cachedOrLive
    var lastLnTotal by remember(c.id) { mutableStateOf<Long?>(null) }
    LaunchedEffect(lnTotal) {
        val t = lnTotal ?: return@LaunchedEffect
        // Let both parts catch up first: a move from the Fortis balance into the channel
        // shows in the channel a poll before it leaves the balance (no +/− flicker).
        kotlinx.coroutines.delay(BURST_SETTLE_MS)
        val prev = lastLnTotal
        lastLnTotal = t
        if (prev != null && t != prev) burst = com.fortis.wallet.ui.LightningBurstEvent(System.nanoTime(), t - prev)
    }
    burst?.let { ev ->
        androidx.compose.ui.window.Popup(alignment = Alignment.Center) {
            com.fortis.wallet.ui.LightningBurst(ev, onDone = { if (burst?.id == ev.id) burst = null })
        }
    }
    // Push notifications wake the user for payments held while the phone is off: ask once.
    val pushCtx = androidx.compose.ui.platform.LocalContext.current
    LaunchedEffect(Unit) {
        (pushCtx as? android.app.Activity)?.let { com.fortis.wallet.lightning.LightningPush.requestNotificationPermission(it) }
    }
    // The Fortis account's balance and history (spec §7), while this tab shows.
    LaunchedEffect(c.id, lnReadyNow, vm.sentCount) {
        while (lnReadyNow) {
            vm.refreshAccount()
            kotlinx.coroutines.delay(2_000)
        }
    }

    Column(
        Modifier.fillMaxSize().padding(top = Fx.s2),
        verticalArrangement = Arrangement.spacedBy(Fx.s4),
    ) {
        LightningTakeoverBanner(vm.lightning)
        GlassCard(hero = true) {
            Column(Modifier.fillMaxWidth()) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(caps(c.display), style = FxType.label, modifier = Modifier.weight(1f))
                    IconButton({ vm.lock() }) { Icon(Icons.Filled.Lock, contentDescription = stringResource(R.string.action_lock), tint = Fx.textDim) }
                }
                Column {
                    FlowRow {
                        val (whole, fraction) = splitAmount(if (shownSat != null) fmt(countUpSat(shownSat)) else "—")
                        Text(whole, style = FxType.balance, modifier = Modifier.alignByBaseline())
                        if (fraction.isNotEmpty()) Text(fraction, style = FxType.balance, modifier = Modifier.alignByBaseline())
                        Text(unit, style = FxType.label, color = Fx.signal, modifier = Modifier.alignByBaseline().padding(start = 6.dp))
                    }
                    if (vm.accountSending || lnTotal == null) Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(12.dp), color = Fx.signal, strokeWidth = 2.dp)
                        Text(
                            // With a balance already on screen it is the last one we knew: say so,
                            // not "Updating…" (which reads as if the number were wrong or missing).
                            stringResource(
                                if (!vm.accountSending && shownSat != null) R.string.ln_balance_last_known
                                else R.string.ln_balance_updating,
                            ),
                            style = FxType.fiatSmall, color = Fx.textDim,
                            modifier = Modifier.padding(start = 6.dp),
                        )
                    }
                    shownSat?.let { sat ->
                        vm.fiatText(sat, c.chain)?.let {
                            Text(stringResource(R.string.fiat_approx, it), style = FxType.fiat)
                        }
                    }
                    // Two places the money can be: the user's own channel, and the Fortis account.
                    if (accountSat > 0L && hb != null) {
                        Text(stringResource(R.string.ln_balance_in_channel, fmt(hb.totalSat)), style = FxType.fiatSmall)
                        Text(stringResource(R.string.ln_balance_held_by_fortis, fmt(accountSat)), style = FxType.fiatSmall)
                        Text(stringResource(R.string.ln_account_explainer), style = FxType.meta, color = Fx.textFaint)
                    }
                    val stuck = vm.lnSide(c.chain).session.stuckChannel.collectAsState().value
                    val openError = vm.lnSide(c.chain).session.transferError.collectAsState().value
                    val cancelling = vm.lnSide(c.chain).session.cancelling.collectAsState().value
                    if (cancelling) Text(
                        stringResource(R.string.ln_cancelling, vm.moveTargetWallet(c.chain)?.display ?: ""),
                        style = FxType.fiatSmall, color = Fx.warn,
                    )
                    else if (stuck) StuckChannelNotice(vm, c.chain)
                    else {
                        if (vm.lightning.transferPending.collectAsState().value) Text(
                            stringResource(R.string.transfer_pending),
                            style = FxType.fiatSmall, color = Fx.warn,
                        )
                        if (openError != null) Text(
                            stringResource(R.string.ln_open_failed, openError),
                            style = FxType.fiatSmall, color = Fx.bad,
                        )
                    }
                    // Part of it is still on-chain: a channel opening or closing.
                    // Leaving: a close (or its sweep) on its way to an on-chain wallet of its chain. Say how much and where.
                    val leavingSat = (lnState as? LnState.Ready)?.let { leavingLightningSat(it) } ?: 0L
                    val leavingTo = vm.moveTargetWallet()
                    if (leavingSat > 0L && !cancelling) Text(
                        // No wallet of its chain to sweep to: say what to add, not an empty name.
                        if (leavingTo != null) stringResource(R.string.ln_moving_to_wallet, String.format(java.util.Locale.getDefault(), "%,d", leavingSat), leavingTo.display)
                        else stringResource(com.fortis.wallet.lightning.noOnchainWalletRes(c.chain)),
                        style = FxType.fiatSmall, color = Fx.warn,
                    ) else if (!cancelling && !vm.lnSide(c.chain).session.transferPending.collectAsState().value) {
                        // (A move into Lightning has its own line above: "waiting for 1 confirmation".)
                        val prog = vm.lnSide(c.chain).session.openingProgress.collectAsState().value
                        when ((lnState as? LnState.Ready)?.channel) {
                            LnChannelState.OPENING -> Text(
                                if (prog != null && prog.required > 0u) stringResource(R.string.ln_channel_opening_n, prog.confirmations.toInt(), prog.required.toInt())
                                else stringResource(R.string.ln_channel_opening),
                                style = FxType.fiatSmall, color = Fx.warn,
                            )
                            LnChannelState.CLOSING -> Text(
                                stringResource(R.string.ln_channel_closing), style = FxType.fiatSmall, color = Fx.warn,
                            )
                            else -> {}
                        }
                    }
                    val dotColor = when (lnState) {
                        is LnState.Ready -> Fx.good
                        else -> Fx.warn
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(7.dp).clip(CircleShape).background(dotColor))
                        Spacer(Modifier.width(6.dp))
                        Text(lightningStatusText(lnState, stuck, openError != null), style = FxType.meta)
                    }
                    if (lnState is LnState.Error) com.fortis.wallet.ui.SendToSupportLink(lightningStatusText(lnState))
                }
            }
        }
        val tabKeys = if (com.fortis.wallet.lightning.lightningSweepWallet(vm.wallets, c.chain) != null)
            listOf("receive", "send", "move", "history") else listOf("receive", "send", "history")
        LaunchedEffect(vm.pendingSendText, c.id) {
            if (vm.pendingSendText != null) tab = "send"
        }
        val tabLabels = mapOf(
            "receive" to stringResource(R.string.tab_receive),
            "send" to stringResource(R.string.tab_send),
            "move" to stringResource(R.string.transfer_tab),
            "history" to stringResource(R.string.tab_history),
        )
        TextTabs(tabKeys.map { it to tabLabels.getValue(it) }, tab, { tab = it })
        vm.lastSentTxid?.let { id -> SentDialog(vm, id) }
        Column(
            Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(Fx.s4),
        ) {
            when (tab) {
                "receive" -> {
                    if (lnState is LnState.Ready) LightningAddressReceiveCard(vm, c.chain)
                    LightningReceiveTab(vm)
                    // BTC's offer card always shows (its offer on a tap). XBT's shows only once
                    // its LSP returned an offer, which it refuses while it holds no custody: ask
                    // for it as soon as the node is up.
                    if (c.chain == com.fortis.wallet.data.LN_XBT_CHAIN) {
                        val ready = lnState is LnState.Ready
                        LaunchedEffect(c.id, ready) {
                            if (ready && vm.accountOffer == null) vm.loadAccountOffer()
                        }
                    }
                    if (com.fortis.wallet.lightning.offerShown(c.chain, vm.accountOffer)) ReusableOfferCard(vm, c.chain)
                }
                "send" -> key(vm.sentCount) { LightningSendTab(vm) } // a sent payment starts the form over
                "move" -> key(vm.sentCount) { TransferToOnchainTab(vm) }
                else -> LightningHistory(vm)
            }
        }
    }
}

/** Receive by invoice: an amount, then a `lightning:` QR once the node has quoted it. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun LightningReceiveTab(vm: WalletViewModel) {
    val ctx = LocalContext.current
    val unit = lnUnit(vm)
    val lnState by vm.lightning.state.collectAsState()
    val minLnSat = vm.lightning.lastInfo?.minPaymentSat ?: 10_000L
    val maxLnSat = vm.lightning.lastInfo?.maxPaymentSat ?: (DEFAULT_LN_LIMITS.maxPaymentMsat / 1_000uL).toLong()
    val remoteEnabled = vm.lightning.remoteEnabled
    val remoteMessage = vm.lightning.lastInfo?.message?.takeIf { it.isNotBlank() }

    var amount by remember { mutableStateOf("") }
    var amountInSat by remember { mutableStateOf(true) }
    val amountSat = amountToSat(amount, amountInSat)
    // The amount the user asked an invoice for (the button); a new amount clears it.
    var requestedSat by remember { mutableStateOf<Long?>(null) }
    if (requestedSat != null && requestedSat != amountSat) requestedSat = null
    var quote by remember { mutableStateOf<uniffi.wallet_ffi.LnReceiveQuote?>(null) }
    var quoting by remember { mutableStateOf(false) }
    // Where this amount is received: own channel, a new (JIT) channel, or the Fortis account.
    var viaAccount by remember { mutableStateOf(false) }
    // Only a receive that opens a new channel (JIT) has a minimum.
    var viaJit by remember { mutableStateOf(false) }
    var accountError by remember { mutableStateOf<String?>(null) }
    val custodyFullText = stringResource(R.string.ln_account_custody_full, fmtSat(minLnSat))

    // Keyed on "is it ready", not on the whole state: a balance update must not
    // buy another quote (each one is an LSPS2 request and a stored payment).
    val lnReady = lnState is LnState.Ready
    LaunchedEffect(requestedSat, lnReady, remoteEnabled) {
        quote = null
        quoting = false
        accountError = null
        val req = requestedSat
        if (req != null && req > 0L && lnReady) {
            quoting = true
            val amountMsat = req.toULong() * 1_000uL
            val node = vm.lightning.currentNode
            val room = node?.let { n -> kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { n.receivableMsat() } } ?: 0uL
            val route = com.fortis.wallet.lightning.receiveRoute(amountMsat, room, minLnSat.toULong() * 1_000uL)
            viaAccount = route == com.fortis.wallet.lightning.ReceiveRoute.Account
            viaJit = route == com.fortis.wallet.lightning.ReceiveRoute.JitChannel
            quote = if (viaAccount) {
                try {
                    vm.accountInvoice(amountMsat)
                } catch (e: com.fortis.wallet.lightning.AccountError.CustodyFull) {
                    accountError = custodyFullText
                    null
                } catch (e: Exception) {
                    accountError = e.message
                    null
                }
            } else if (route == com.fortis.wallet.lightning.ReceiveRoute.OwnInvoice) {
                // Held by the LSP until this phone takes it: it need not be open when paid.
                runCatching { vm.channelInvoice(amountMsat) }.getOrElse { e ->
                    accountError = e.message
                    null
                }
            } else {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    runCatching { node?.receive(amountMsat, "") }
                        .getOrNull()
                        ?.takeIf { remoteEnabled || !it.needsChannel }
                }
            }
            quoting = false
        }
    }

    // An account invoice has no minimum.
    val rxMin = if (viaJit) minLnSat else 1L
    val rxQr = remember(amountSat, quote, rxMin) { buildLightningReceiveQr(amountSat, quote, rxMin) }
    val invoice = quote?.invoice?.takeIf { rxQr.lightning }

    val chooserTitle = stringResource(R.string.share_address_chooser)
    GlassCard {
        Text(stringResource(R.string.tab_receive), color = Fx.text, fontWeight = FontWeight.SemiBold)
        val ready = lnState as? LnState.Ready
        if (ready != null && ready.channel == LnChannelState.NONE && ready.balances.lightningSat == 0uL) {
            Text(stringResource(R.string.ln_wallet_first_receive_hint, fmtSat(minLnSat)), style = FxType.meta, color = Fx.textDim)
        }
        Text(caps(stringResource(R.string.field_amount)), style = FxType.label)
        Row(
            horizontalArrangement = Arrangement.spacedBy(Fx.s2),
            verticalAlignment = Alignment.Top,
        ) {
            Field(
                amount, { amount = it }, null,
                keyboardType = if (amountInSat) KeyboardType.Number else KeyboardType.Decimal,
                modifier = Modifier.weight(1f),
            )
            AmountUnitPicker(amountInSat, unit) { amountInSat = it }
        }
        val focus = androidx.compose.ui.platform.LocalFocusManager.current
        if (invoice == null) PrimaryButton(
            stringResource(R.string.ln_create_invoice),
            modifier = Modifier.fillMaxWidth(),
            // While the node starts the request is queued and runs as soon as it is ready.
            enabled = (lnReady || lnState == LnState.Starting) && amountSat != null && amountSat > 0L,
            working = quoting || (!lnReady && lnState == LnState.Starting && requestedSat != null),
        ) {
            focus.clearFocus()
            requestedSat = amountSat
        }
        accountError?.let { Text(it, style = FxType.meta, color = Fx.warn) }
        if (invoice != null && viaAccount) {
            Text(stringResource(R.string.ln_receive_to_account), style = FxType.meta, color = Fx.textDim)
        }
        if (!lnReady) {
            Text(lightningStatusText(lnState), style = FxType.meta, color = Fx.textDim)
        } else if (rxQr.lightning && rxQr.feeSat != null && rxQr.feeSat > 0L && rxQr.youGetSat != null && amountSat != null) {
            Text(
                stringResource(
                    R.string.receive_ln_fee_summary,
                    fmt(amountSat),
                    unit,
                    fmt(rxQr.feeSat),
                    fmt(rxQr.youGetSat),
                ),
                style = FxType.meta,
                color = Fx.warn,
            )
        }
        if (!remoteEnabled && remoteMessage != null) {
            Text(remoteMessage, style = FxType.meta, color = Fx.warn)
        } else {
            when (rxQr.hint) {
                ReceiveHint.AddAmountForLightning ->
                    Text(stringResource(R.string.receive_ln_needs_amount), style = FxType.meta, color = Fx.textDim)
                ReceiveHint.BelowLightningMin ->
                    Text(
                        stringResource(R.string.ln_err_amount_out_of_range_range, fmtSat(minLnSat), fmtSat(maxLnSat)),
                        style = FxType.meta,
                        color = Fx.textDim,
                    )
                null -> {}
            }
        }
        if (invoice != null) {
            // What the wallet holds (channel + Fortis account) when this invoice was shown:
            // more than that means it was paid.
            val heldNow = (ready?.balances?.lightningSat?.toLong() ?: 0L) +
                ((vm.accountBalance?.balanceMsat ?: 0uL) / 1_000uL).toLong()
            val heldAtInvoice = remember(invoice) { heldNow }
            val gained = heldNow - heldAtInvoice

            Row(verticalAlignment = Alignment.CenterVertically) {
                if (gained > 0L) {
                    Text(stringResource(R.string.ln_receive_received, fmtSat(gained)), style = FxType.body, color = Fx.good)
                } else {
                    CircularProgressIndicator(Modifier.size(14.dp), color = Fx.signal, strokeWidth = 2.dp)
                    Text(
                        stringResource(R.string.ln_receive_waiting),
                        style = FxType.meta, color = Fx.textDim,
                        modifier = Modifier.padding(start = 8.dp),
                    )
                }
            }
            val qr = remember(rxQr.uri) { qrBitmap(rxQr.uri) }
            val copyQr = { copyImageToClipboard(ctx, qr) }
            Image(
                bitmap = qr.asImageBitmap(),
                contentDescription = stringResource(R.string.cd_address_qr),
                modifier = Modifier
                    .align(Alignment.CenterHorizontally)
                    .size(224.dp)
                    .clip(RoundedCornerShape(Fx.rSm))
                    .background(Color.White)
                    .combinedClickable(onClick = copyQr, onLongClick = copyQr, onDoubleClick = copyQr)
                    .padding(10.dp),
            )
            XbtLightningCaption(vm, Modifier.align(Alignment.CenterHorizontally))
            Text(
                stringResource(R.string.receive_qr_hint),
                style = FxType.meta,
                color = Fx.textFaint,
                modifier = Modifier.align(Alignment.CenterHorizontally),
            )
            val copy = { copyToClipboard(ctx, "invoice", invoice) }
            Text(
                if (invoice.length > 48) "${invoice.take(24)}…${invoice.takeLast(16)}" else invoice,
                style = FxType.amount,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(Fx.rSm))
                    .background(Fx.panelRaised)
                    .clickable { copy() }
                    .padding(Fx.s4),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(Fx.s2)) {
                GhostButton(stringResource(R.string.action_copy), Modifier.weight(1f)) { copy() }
                GhostButton(stringResource(R.string.action_share), Modifier.weight(1f)) {
                    ctx.startActivity(
                        Intent.createChooser(
                            Intent(Intent.ACTION_SEND).apply { type = "text/plain"; putExtra(Intent.EXTRA_TEXT, invoice) },
                            chooserTitle,
                        ),
                    )
                }
            }
        }
    }
}

/** A plain sat count with thousands separators, for the Lightning bounds hint. */
private fun fmtSat(sat: Long): String = "%,d".format(java.util.Locale.ROOT, sat)

/** The Lightning part of [target] as text [planSend] plans on Lightning: a BIP21 URI's
 *  `lightning=` invoice or `lno=` offer; anything else unchanged. */
private fun lightningPart(text: String, target: LnTarget?): String = when (target) {
    is LnTarget.Unified -> when (val l = target.lightning) {
        is LnUnifiedLightning.Bolt11 -> l.invoice
        is LnUnifiedLightning.Bolt12Offer -> l.offer
    }
    else -> text
}

/** Pay an invoice, offer, LNURL or Lightning address from the node. */
@Composable
internal fun LightningSendTab(vm: WalletViewModel) {
    var to by remember { mutableStateOf(vm.consumePendingSendText() ?: "") }
    var amount by remember { mutableStateOf("") }
    var amountInSat by remember { mutableStateOf(true) }
    // "Send all" is a tick above the amount: while ticked the amount follows the most one payment can carry.
    // Typing an amount or changing the unit unticks it.
    var sendAll by remember { mutableStateOf(false) }
    val c = vm.config
    val network = c?.network ?: "bitcoin"
    val walletChain = c?.chain ?: LN_CHAIN
    val unit = lnUnit(vm)
    val amountSat = amountToSat(amount, amountInSat)
    val lnState by vm.lightning.state.collectAsState()
    val limits = remember(vm.lightning.lastInfo) {
        vm.lightning.lastInfo?.toLspLimits() ?: DEFAULT_LN_LIMITS
    }

    LaunchedEffect(vm.pendingSendText) {
        vm.consumePendingSendText()?.let { to = it }
    }

    var resolvedLnurl by remember { mutableStateOf<uniffi.wallet_ffi.LnurlParams?>(null) }
    var lnurlError by remember { mutableStateOf<String?>(null) }
    var resolvingLnurl by remember { mutableStateOf(false) }

    val parsedTarget = remember(to, network) {
        if (to.isBlank()) null
        else runCatching { parseScan(to, network) }.getOrNull()
    }
    // A BIP21 URI is paid by its Lightning part here: this wallet has no on-chain funds.
    val lnText = remember(to, parsedTarget) { lightningPart(to, parsedTarget) }
    val onchainOnly = parsedTarget is LnTarget.OnChain
    val isLnurlTarget = parsedTarget is LnTarget.LnurlPay || parsedTarget is LnTarget.LightningAddress
    // An invoice or offer of the other chain (or of none this app can tell) is refused before
    // anything else. An LNURL / address is checked when its invoice is fetched, at pay time.
    val wrongChain = remember(parsedTarget, walletChain) {
        val t = parsedTarget
        if (t == null || onchainOnly || isLnurlTarget) null
        else com.fortis.wallet.lightning.targetChainRefusal(walletChain, t)?.let { it to com.fortis.wallet.lightning.isOfferTarget(t) }
    }

    LaunchedEffect(parsedTarget) {
        val bip21Sat = (parsedTarget as? LnTarget.Unified)?.amountSat?.toLong()
        if (bip21Sat != null && amount.isEmpty()) {
            amountInSat = true
            amount = bip21Sat.toString()
        }
    }

    val ctx = LocalContext.current
    LaunchedEffect(to, isLnurlTarget) {
        resolvedLnurl = null
        lnurlError = null
        resolvingLnurl = false
        val t = parsedTarget
        if (t is LnTarget.LnurlPay || t is LnTarget.LightningAddress) {
            resolvingLnurl = true
            kotlinx.coroutines.delay(LNURL_DEBOUNCE_MS)
            try {
                resolvedLnurl = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    uniffi.wallet_ffi.lnResolveLnurl(t)
                }
            } catch (e: com.fortis.wallet.lightning.LnFfiError) {
                lnurlError = lnErrorText(e) { res, args -> ctx.getString(res, *args) }
            } catch (e: Exception) {
                lnurlError = e.message ?: e.toString()
            } finally {
                resolvingLnurl = false
            }
        }
    }

    val sendableNow by vm.lightning.sendableFlow.collectAsState()
    val sendPlan = remember(to, lnText, network, lnState, limits, amountSat, resolvedLnurl, lnurlError, isLnurlTarget, onchainOnly, wrongChain, sendableNow) {
        if (to.isBlank() || onchainOnly || wrongChain != null) null
        else if (isLnurlTarget && resolvedLnurl == null) {
            if (lnurlError != null) SendPlan.Invalid(lnurlError!!) else null
        } else {
            planSend(
                text = lnText,
                onchainSat = 0L,
                ln = lnState,
                network = network,
                limits = limits,
                userAmountMsat = amountSat?.takeIf { it > 0L }?.let { it.toULong() * 1_000uL },
                lnurlResolver = {
                    resolvedLnurl ?: throw IllegalStateException(lnurlError ?: "Resolving LNURL…")
                },
                sendableMsat = sendableNow,
                extraSendableMsat = vm.accountBalance?.freeMsat ?: 0uL,
            )
        }
    }

    val typingPaused = com.fortis.wallet.ui.rememberTypingPaused(to)
    var scanning by remember { mutableStateOf(false) }
    if (scanning) QrScanDialog(
        onResult = { raw -> scanning = false; to = textFromIntent(raw) ?: raw.trim() },
        onDismiss = { scanning = false },
    )
    GlassCard {
        Text(stringResource(R.string.tab_send), color = Fx.text, fontWeight = FontWeight.SemiBold)
        // A paste (many characters at once, not typing) is done: put the keyboard away so the
        // result of the check is in view.
        val pasteFocus = LocalFocusManager.current
        Field(to, { new ->
            val cleaned = new.filterNot(Char::isWhitespace)
            if (cleaned.length - to.length >= 20) pasteFocus.clearFocus()
            to = cleaned
        }, stringResource(R.string.field_to_address), mono = true)
        GhostButton(stringResource(R.string.action_scan_qr)) { scanning = true }
        // Paste: a text (invoice, offer, LNURL, address) or a picture of its QR code from the clipboard goes in
        // the To field; the checks and the review below are the same as for anything typed or scanned.
        val pasteScope = rememberCoroutineScope()
        // From image: pick a picture (Downloads, Photos, a screenshot) with a QR code in it, same result.
        val pickImage = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            if (uri != null) pasteScope.launch {
                val found = withContext(kotlinx.coroutines.Dispatchers.Default) { com.fortis.wallet.ui.readQrFromImage(ctx, uri) }
                if (found != null) { to = found; pasteFocus.clearFocus() }
                else Toast.makeText(ctx, R.string.pick_no_qr, Toast.LENGTH_SHORT).show()
            }
        }
        GhostButton(stringResource(R.string.action_pick_image)) { pickImage.launch("image/*") }
        GhostButton(stringResource(R.string.action_paste_clipboard)) {
            pasteScope.launch {
                when (val r = withContext(kotlinx.coroutines.Dispatchers.Default) { com.fortis.wallet.ui.readClipboard(ctx) }) {
                    is com.fortis.wallet.ui.ClipResult.Target -> { to = r.text; pasteFocus.clearFocus() }
                    com.fortis.wallet.ui.ClipResult.NoQr -> Toast.makeText(ctx, R.string.paste_no_qr, Toast.LENGTH_SHORT).show()
                    com.fortis.wallet.ui.ClipResult.Empty -> Toast.makeText(ctx, R.string.paste_nothing, Toast.LENGTH_SHORT).show()
                }
            }
        }

        if (lnState is LnState.Off || lnState is LnState.Starting) {
            Text(lightningStatusText(lnState), style = FxType.meta, color = Fx.textDim)
        }
        if (wrongChain != null) {
            val (targetChain, isOffer) = wrongChain
            ValidationText(com.fortis.wallet.lightning.wrongChainMessage(walletChain, targetChain, isOffer) { ctx.getString(it) })
            // The other chain's Lightning wallet can pay it: hand it over when the app has one.
            val other = if (walletChain == com.fortis.wallet.data.LN_XBT_CHAIN) LN_CHAIN else com.fortis.wallet.data.LN_XBT_CHAIN
            val otherChain = if (other == LN_CHAIN) uniffi.wallet_ffi.LnTargetChain.BTC else uniffi.wallet_ffi.LnTargetChain.XBT
            if (targetChain == otherChain && lightningWalletOf(vm.wallets, other) != null) {
                PrimaryButton(stringResource(com.fortis.wallet.lightning.payFromOtherWalletRes(other))) {
                    vm.payWithLightningWallet(to, other)
                }
            }
        } else if (onchainOnly) {
            ValidationText(stringResource(com.fortis.wallet.lightning.onchainTargetRes(walletChain)))
        } else if (resolvingLnurl) {
            Text(stringResource(R.string.send_ln_resolving), style = FxType.meta, color = Fx.textDim)
        } else if (sendPlan != null) {
            val baseNeedsAmount = remember(lnText, network, lnState, limits, resolvedLnurl, sendableNow) {
                if (isLnurlTarget && resolvedLnurl == null) null
                else planSend(
                    text = lnText,
                    onchainSat = 0L,
                    ln = lnState,
                    network = network,
                    limits = limits,
                    userAmountMsat = null,
                    lnurlResolver = { resolvedLnurl ?: throw IllegalStateException() },
                    sendableMsat = sendableNow,
                extraSendableMsat = vm.accountBalance?.freeMsat ?: 0uL,
                ) as? SendPlan.NeedsAmount
            }

            if (baseNeedsAmount != null) {
                val minSat = displaySatFromMsat(baseNeedsAmount.minMsat)
                val maxSat = displaySatFromMsat(baseNeedsAmount.maxMsat)
                // What can be sent, in the unit the amount field is in. A 1 sat minimum is not worth
                // showing: "up to X". The top is what the channel can send NOW (the balance less the
                // channel reserve and fee buffer), plus any Fortis-held balance.
                val rangeUnit = if (amountInSat) "sat" else unit
                val showAmt: (Long) -> String = { if (amountInSat) fmtSat(it) else fmt(it) }
                Text(
                    caps(
                        if (minSat <= 1L) stringResource(R.string.send_ln_amount_up_to, showAmt(maxSat), rangeUnit)
                        else stringResource(R.string.send_ln_amount_range_unit, showAmt(minSat), showAmt(maxSat), rangeUnit),
                    ),
                    style = FxType.label,
                )
                // Part of the balance is the channel's reserve: say so, or the balance looks wrong.
                val channelBalanceSat = (lnState as? LnState.Ready)?.balances?.lightningSat?.toLong() ?: 0L
                if (channelBalanceSat > maxSat && maxSat > 0L) {
                    Text(
                        stringResource(R.string.send_ln_reserve_note, fmtSat(channelBalanceSat - maxSat)),
                        style = FxType.meta, color = Fx.textDim,
                    )
                }
                // Send all: the most one payment can carry (the channel's sendable or the Fortis balance,
                // whichever is larger, since one payment uses one of them) less its own routing-fee cap,
                // within what the recipient accepts. The unused part of the cap stays in the balance.
                val availableMsat = maxOf(sendableNow, vm.accountBalance?.freeMsat ?: 0uL)
                val allSat = minOf(com.fortis.wallet.lightning.sendAllSat(availableMsat), maxSat.toULong()).toLong()
                val canSendAll = allSat >= minSat && allSat > 0L
                // Ticked: the amount is the most that can be sent, and follows it when the balance moves.
                // When that is no longer possible the tick goes.
                LaunchedEffect(sendAll, allSat, canSendAll) {
                    if (sendAll) {
                        if (canSendAll) {
                            amountInSat = true
                            amount = allSat.toString()
                        } else {
                            sendAll = false
                        }
                    }
                }
                if (canSendAll) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(sendAll, { sendAll = it })
                        Text(stringResource(R.string.send_ln_all, fmtSat(allSat)), color = Fx.text)
                    }
                    Text(stringResource(R.string.send_ln_all_note), style = FxType.meta, color = Fx.textDim)
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(Fx.s2),
                    verticalAlignment = Alignment.Top,
                ) {
                    Field(
                        amount, { amount = it; sendAll = false }, null,
                        keyboardType = if (amountInSat) KeyboardType.Number else KeyboardType.Decimal,
                        modifier = Modifier.weight(1f),
                    )
                    AmountUnitPicker(amountInSat, unit) { amountInSat = it; sendAll = false }
                }
            }

            when (val plan = sendPlan) {
                is SendPlan.Lightning -> {
                    val sat = plan.amountMsat?.let { displaySatFromMsat(it) } ?: amountSat ?: 0L
                    kv(stringResource(R.string.confirm_amount), "${fmt(sat)} $unit")
                    val desc = when (val t = plan.target) {
                        is LnTarget.Bolt11 -> t.description
                        is LnTarget.Bolt12Offer -> t.description
                        else -> resolvedLnurl?.description.orEmpty()
                    }
                    if (desc.isNotBlank()) {
                        kv(stringResource(R.string.confirm_ln_description), desc)
                    }
                }
                is SendPlan.NeedsAmount -> {}
                // Not enough on Lightning (a transfer from a BTC wallet comes later).
                is SendPlan.NeedsMove -> if (lnState == LnState.Starting) {
                    // The sendable amount is not known until the node is up: no verdict yet.
                    Text(lightningStatusText(lnState), style = FxType.meta, color = Fx.textDim)
                } else {
                    // Say what it is for and show the sum: the balance is not all sendable (the channel
                    // keeps a reserve and a fee buffer).
                    // The same total as the header, so the sum adds up to the number the user sees.
                    val readyState = lnState as? LnState.Ready
                    val channelSat = readyState?.balances?.lightningSat?.toLong() ?: 0L
                    val accountTotalSat = ((vm.accountBalance?.balanceMsat ?: 0uL) / 1_000uL).toLong()
                    val accountFreeSat = ((vm.accountBalance?.freeMsat ?: 0uL) / 1_000uL).toLong()
                    val balanceSat = (lightningWalletBalance(vm, walletChain)?.totalSat ?: channelSat) -
                        (readyState?.let { leavingLightningSat(it) } ?: 0L) + accountTotalSat
                    val channelSendSat = minOf(channelSat, (sendableNow / 1_000uL).toLong())
                    val canSendSat = channelSendSat + accountFreeSat
                    val needSat = canSendSat + plan.shortfallSat
                    // Held back inside the channel (reserve + fee buffer), and whatever else is part of the
                    // balance but cannot be sent now (on its way, or held by Fortis).
                    val heldBack = maxOf(0L, channelSat - channelSendSat)
                    val otherSat = maxOf(0L, balanceSat - heldBack - canSendSat)
                    // What the "other" is made of, from the parts the header adds up.
                    val fortisHeldSat = maxOf(0L, accountTotalSat - accountFreeSat)
                    val fortisRowSat = minOf(otherSat, fortisHeldSat)
                    val nodeSideSat = otherSat - fortisRowSat
                    // Coins in this wallet's own on-chain part (change from opening the channel, spendable
                    // on-chain, not over Lightning); anything beyond that is still unconfirmed.
                    val inWalletSat = minOf(nodeSideSat, readyState?.balances?.onchainTransitSat?.toLong() ?: 0L)
                    val arrivingSat = nodeSideSat - inWalletSat
                    val forWhat = when (val t = parsedTarget) {
                        is LnTarget.Bolt11 -> t.description
                        is LnTarget.Bolt12Offer -> t.description
                        else -> resolvedLnurl?.description.orEmpty()
                    }
                    Text(stringResource(R.string.ln_err_insufficient_lightning), style = FxType.meta, color = Fx.warn)
                    if (forWhat.isNotBlank()) kv(stringResource(R.string.confirm_ln_description), forWhat)
                    // A reconciliation: the balance shown above, less what cannot be sent, = what can.
                    kv(stringResource(R.string.ln_math_balance), "${fmtSat(balanceSat)} sat")
                    if (heldBack > 0L) kv(stringResource(R.string.ln_math_held_back), "\u2212${fmtSat(heldBack)} sat")
                    if (inWalletSat > 0L) kv(stringResource(R.string.ln_math_in_wallet), "\u2212${fmtSat(inWalletSat)} sat")
                    if (arrivingSat > 0L) kv(stringResource(R.string.ln_math_arriving), "\u2212${fmtSat(arrivingSat)} sat")
                    if (fortisRowSat > 0L) kv(stringResource(R.string.ln_math_held_by_fortis), "\u2212${fmtSat(fortisRowSat)} sat")
                    kv(stringResource(R.string.ln_math_can_send), "= ${fmtSat(maxOf(0L, canSendSat))} sat")
                    kv(stringResource(R.string.ln_math_payment), "${fmtSat(needSat)} sat")
                    kv(stringResource(R.string.ln_math_short), "${fmtSat(plan.shortfallSat)} sat")
                    if (heldBack > 0L) {
                        Text(stringResource(R.string.ln_insufficient_reserve, fmtSat(heldBack)), style = FxType.meta, color = Fx.textDim)
                    }
                }
                is SendPlan.Invalid -> {
                    // Off / Starting already shows the node's status above. An error waits until the typing stops.
                    if (lnState !is LnState.Off && lnState !is LnState.Starting && typingPaused) {
                        // A failed address lookup is not a typing mistake: offer the report link with it.
                        if (plan.reason == lnurlError) ErrorText(plan.reason) else ValidationText(plan.reason)
                    }
                }
                is SendPlan.OnChain -> {}
            }
        }

        ErrorText(vm.error)
        vm.lnNotice?.let { Text(it, style = FxType.meta, color = Fx.textDim) }
        val focus = LocalFocusManager.current
        val lnReadyPlan = sendPlan as? SendPlan.Lightning
        PrimaryButton(
            stringResource(R.string.action_review),
            enabled = lnReadyPlan != null && (lnReadyPlan.amountMsat ?: 0uL) > 0uL,
            working = vm.reviewing,
        ) {
            focus.clearFocus()
            if (lnReadyPlan != null && lnReadyPlan.amountMsat != null) {
                vm.buildLightningPayment(
                    target = lnReadyPlan.target,
                    amountMsat = lnReadyPlan.amountMsat,
                    descriptionOverride = resolvedLnurl?.description,
                )
            }
        }
    }
}

/** The node's payments, newest first. */
@Composable
internal fun LightningHistory(vm: WalletViewModel) {
    val c = vm.config
    val lnState by vm.lightning.state.collectAsState()
    // Reads node files: loaded off the main thread, the rows fill in when it returns.
    val lnPayments by produceState(emptyList<uniffi.wallet_ffi.LnPayment>(), lnState, vm.sentCount) {
        value = vm.lightning.payments()
    }
    LaunchedEffect(lnState is LnState.Ready, vm.sentCount) { vm.loadLnMoves() }
    val rows = remember(lnPayments, vm.accountHistory, vm.lnMoves, vm.lnTopUps) { mergeLightningHistory(lnPayments, vm.accountHistory, vm.lnMoves, vm.lnTopUps) }
    // A ledger: each row's balance after it, worked back from the balance now.
    // Money already on its way out (a close confirming, then its sweep) was moved by the
    // ledger's move row: it is not in the balance the rows add up to, and that row is pending.
    val leaving = (lnState as? LnState.Ready)?.let { leavingLightningSat(it) } ?: 0L
    val total = c?.let { lightningWalletTotalSat(vm, it.chain) }
    val shown = remember(rows, leaving) {
        if (leaving <= 0L) rows else {
            // The newest move out (a close, or a splice out of an open channel) is still on its way.
            val newestOut = rows.firstOrNull {
                it.noteRes == R.string.history_moved_onchain_closed || it.noteRes == R.string.history_moved_onchain
            }
            rows.map { if (it === newestOut) it.copy(pending = true) else it }
        }
    }
    val transferPending by vm.lightning.transferPending.collectAsState()
    val withHeldFee = remember(shown, total, transferPending) {
        if (total == null) shown else withPendingOpenFee(shown, total, transferPending)
    }
    val (after, unaccounted) = remember(withHeldFee, total) {
        if (total == null) emptyMap<String, Long>() to 0L else ledgerBalances(withHeldFee, total)
    }
    // The channel opened: its real fee is known, so the move in is settled against it.
    val settled = (lnState as? LnState.Ready)?.channel in listOf(uniffi.wallet_ffi.LnChannelState.OPENING, uniffi.wallet_ffi.LnChannelState.READY)
    LaunchedEffect(unaccounted, transferPending, settled, leaving) {
        if (!transferPending && settled && leaving <= 0L && unaccounted != 0L) vm.settleMoveInFee(unaccounted)
    }
    // A closing transaction the node has seen pays this much to the wallet: the history settles against it.
    val closePayoutSat = (lnState as? LnState.Ready)?.balances?.pendingCloseSat?.toLong() ?: 0L
    LaunchedEffect(closePayoutSat) { if (closePayoutSat > 0L) vm.settleCloseMove(closePayoutSat) }
    val unit = lnUnit(vm)
    // The channel's funding transaction is pending until it confirms.
    val fundingNow by vm.lightning.fundingTxid.collectAsState()
    val withOpen = remember(withHeldFee, fundingNow) {
        withHeldFee.map { if (it.explorerTxid != null && it.explorerTxid == fundingNow) it.copy(pending = true) else it }
    }
    HistoryList(vm, withOpen, unit, chain = c?.chain ?: LN_CHAIN, network = c?.network ?: "bitcoin", balanceAfter = after)
    if (total != null && rows.isNotEmpty() && isUnaccounted(withHeldFee, unaccounted)) GlassCard {
        Text(stringResource(R.string.history_unaccounted, fmt(unaccounted), unit), style = FxType.meta, color = Fx.warn)
    }
}

/** "Create a Lightning wallet to pay this": a Lightning link arrived and there is none. */
@Composable
internal fun CreateLightningWalletDialog(vm: WalletViewModel) {
    AlertDialog(
        onDismissRequest = { vm.dismissLightningWalletPrompt() },
        containerColor = Fx.panel,
        title = {
            Text(
                stringResource(
                    if (vm.lightningPromptChain == com.fortis.wallet.data.LN_XBT_CHAIN) R.string.send_create_lightning_xbt_wallet
                    else R.string.send_create_lightning_wallet,
                ),
                color = Fx.text,
            )
        },
        confirmButton = {
            TextButton({ vm.addLightningWallet() }) {
                Text(stringResource(R.string.action_add_wallet), color = Fx.signal)
            }
        },
        dismissButton = {
            TextButton({ vm.dismissLightningWalletPrompt() }) {
                Text(stringResource(R.string.action_cancel), color = Fx.text)
            }
        },
    )
}

/** Settings → Lightning, one card per Lightning wallet the app has ([walletChain]
 *  "ln" or "ln-xbt"): the node's status, the takeover from another device, and "Close channel
 *  and move to on-chain" to a wallet of its own chain (with the force-close offer when the LSP
 *  cannot be reached). */
@Composable
internal fun LightningWalletSettingsCard(vm: WalletViewModel, walletChain: String) {
    val c = lightningWalletOf(vm.wallets, walletChain) ?: return
    val side = vm.lnSide(walletChain)
    val session = side.session
    val lnState by session.state.collectAsState()
    var confirmClose by remember { mutableStateOf(false) }
    val gate = rememberIdentityGate()
    val gateAct = rememberFragmentActivity()
    val gateScope = rememberCoroutineScope()
    ConfirmIdentityDialog(gate, vm)

    GlassCard {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.settings_lightning_title), color = Fx.text, fontWeight = FontWeight.SemiBold)
                Text(c.display, style = FxType.meta, color = Fx.textDim)
            }
        }
        Text(stringResource(com.fortis.wallet.lightning.lightningBodyRes(walletChain)), style = FxType.meta, color = Fx.textFaint)
        val statusText = lightningStatusText(lnState)
        val statusColor = when (lnState) {
            is LnState.Ready -> Fx.good
            is LnState.Error -> Fx.warn
            else -> Fx.textDim
        }
        Text(statusText, style = FxType.meta, color = statusColor)

        if (shouldShowTakeoverBanner(lnState)) {
            LightningTakeoverButton(session)
        }

        val ready = lnState as? LnState.Ready
        val remoteEnabled = session.remoteEnabled
        val remoteMessage = session.lastInfo?.message?.takeIf { it.isNotBlank() }
        if (!remoteEnabled && remoteMessage != null) {
            Text(remoteMessage, style = FxType.meta, color = Fx.warn)
        }
        val canCloseOrSweep = ready != null && (
            ready.channel != uniffi.wallet_ffi.LnChannelState.NONE ||
                ready.balances.onchainTransitSat > 0uL
            )
        if (canCloseOrSweep) {
            val closingNow = lightningCloseInProgress(ready, side.closing)
            GhostButton(
                stringResource(if (closingNow) R.string.settings_lightning_closing else R.string.settings_lightning_close_action),
                enabled = !closingNow,
                dense = true,
            ) { confirmClose = true }
        }
        ErrorText(side.closeError)
    }

    if (lnState is LnState.Ready) LightningAddressCard(vm, walletChain)

    if (side.offerForceClose) {
        AlertDialog(
            onDismissRequest = { vm.dismissForceCloseOffer(walletChain) },
            containerColor = Fx.panel,
            title = { Text(stringResource(R.string.settings_lightning_force_title), color = Fx.text) },
            text = { Text(stringResource(R.string.settings_lightning_force_body), color = Fx.textDim) },
            confirmButton = {
                TextButton({
                    vm.dismissForceCloseOffer(walletChain)
                    gate.require(vm, gateAct, gateScope) {
                        vm.closeLightningAndMoveToOnchain(force = true, walletChain = walletChain)
                    }
                }) {
                    Text(stringResource(R.string.settings_lightning_force_action), color = Fx.warn)
                }
            },
            dismissButton = {
                TextButton({ vm.dismissForceCloseOffer(walletChain) }) {
                    Text(stringResource(R.string.action_cancel), color = Fx.text)
                }
            },
        )
    }

    if (confirmClose) {
        // Name the on-chain wallet (of this wallet's chain) the funds go to (the one chosen on
        // the Move tab, else the first).
        val sweepTo = vm.moveTargetWallet(walletChain)
        val closeBody = if (sweepTo != null) {
            stringResource(com.fortis.wallet.lightning.closeBodyRes(walletChain, named = true), sweepTo.display)
        } else {
            stringResource(com.fortis.wallet.lightning.closeBodyRes(walletChain, named = false))
        }
        AlertDialog(
            onDismissRequest = { confirmClose = false },
            containerColor = Fx.panel,
            title = { Text(stringResource(R.string.settings_lightning_close_title), color = Fx.text) },
            text = { Text(closeBody, color = Fx.textDim) },
            confirmButton = {
                TextButton({
                    confirmClose = false
                    gate.require(vm, gateAct, gateScope) {
                        vm.closeLightningAndMoveToOnchain(walletChain = walletChain)
                    }
                }) {
                    Text(stringResource(R.string.action_confirm), color = Fx.signal)
                }
            },
            dismissButton = {
                TextButton({ confirmClose = false }) {
                    Text(stringResource(R.string.action_cancel), color = Fx.text)
                }
            },
        )
    }
}


@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LnConfirmSheet(vm: WalletViewModel, p: com.fortis.wallet.LnPlanPreview, unit: String) {
    val gate = com.fortis.wallet.ui.rememberIdentityGate()
    val gateAct = com.fortis.wallet.ui.rememberFragmentActivity()
    val gateScope = rememberCoroutineScope()
    com.fortis.wallet.ui.ConfirmIdentityDialog(gate, vm)
    val sheet = rememberModalBottomSheetState(
        skipPartiallyExpanded = true,
        confirmValueChange = { it != SheetValue.Hidden || !vm.sending },
    )
    ModalBottomSheet(
        onDismissRequest = { if (!vm.sending) vm.cancelPendingLn() },
        sheetState = sheet,
        containerColor = Fx.panel,
    ) {
        Column(
            Modifier.verticalScroll(rememberScrollState()).padding(horizontal = Fx.s5).padding(top = Fx.s2, bottom = Fx.s6),
            verticalArrangement = Arrangement.spacedBy(Fx.s4),
        ) {
            Text(
                stringResource(R.string.confirm_payment_title),
                style = MaterialTheme.typography.titleLarge, color = Fx.text,
            )
            val chain = p.walletChain
            val amountSat = displaySatFromMsat(p.amountMsat)
            val feeEstimateSat = displaySatFromMsat(p.feeEstimateMsat)

            @Composable
            fun amountLine(sat: Long): String {
                val fiat = vm.fiatText(sat, chain)
                return if (fiat != null) stringResource(R.string.value_with_fiat, fmt(sat), unit, fiat)
                else "${fmt(sat)} $unit"
            }

            Column(verticalArrangement = Arrangement.spacedBy(Fx.s1)) {
                Text(stringResource(R.string.confirm_to), style = FxType.body, color = Fx.textDim)
                Text(
                    if (p.recipientLabel.length > 48) "${p.recipientLabel.take(24)}…${p.recipientLabel.takeLast(16)}" else p.recipientLabel,
                    style = FxType.amount,
                    color = Fx.text,
                )
            }
            kv(stringResource(R.string.confirm_amount), amountLine(amountSat))
            if (p.viaAccount) kv(stringResource(R.string.ln_confirm_from), stringResource(R.string.ln_confirm_from_account))
            if (p.viaAccountTopUp) {
                val reserveSat = (com.fortis.wallet.lightning.offerReserveMsat(p.amountMsat) + 999uL) / 1_000uL
                kv(stringResource(R.string.ln_confirm_from), stringResource(R.string.ln_confirm_from_topup))
                Text(
                    stringResource(R.string.ln_confirm_topup_note, fmt(amountSat + reserveSat.toLong()), unit, fmt(reserveSat.toLong())),
                    style = FxType.body,
                    color = Fx.textDim,
                )
            }
            if (p.description.isNotBlank()) {
                kv(stringResource(R.string.confirm_ln_description), p.description)
            }
            p.expirySecs?.let { exp ->
                val expLabel = if (exp >= 60uL) {
                    stringResource(R.string.confirm_ln_expiry_mins, (exp / 60uL).toInt())
                } else {
                    stringResource(R.string.confirm_ln_expiry_secs, exp.toInt())
                }
                kv(stringResource(R.string.confirm_ln_expiry), expLabel)
            }
            val maxFee = p.maxFeeMsat
            if (maxFee != null) {
                kv(
                    stringResource(R.string.confirm_ln_fee_quoted),
                    stringResource(R.string.confirm_ln_fee_quoted_value, fmt(feeEstimateSat), fmt(displaySatFromMsat(maxFee)), unit),
                )
            } else {
                kv(
                    stringResource(R.string.confirm_ln_fee_estimate),
                    stringResource(R.string.confirm_ln_fee_estimate_value, fmt(feeEstimateSat), unit),
                )
            }
            if (vm.sending) {
                Text(stringResource(R.string.send_ln_sending), style = FxType.meta, color = Fx.textDim)
                vm.sendingNote?.let { Text(it, style = FxType.meta, color = Fx.textDim) }
            }
            ErrorText(vm.error)
            Row(horizontalArrangement = Arrangement.spacedBy(Fx.s2)) {
                GhostButton(stringResource(R.string.action_cancel), Modifier.weight(1f), enabled = !vm.sending) {
                    if (!vm.sending) vm.cancelPendingLn()
                }
                PrimaryButton(
                    stringResource(if (vm.sending) R.string.send_ln_sending else R.string.action_sign_send),
                    Modifier.weight(1f),
                    working = vm.sending,
                ) {
                    gate.require(vm, gateAct, gateScope) { vm.confirmLightningSend() }
                }
            }
        }
    }
}


/** Map every [com.fortis.wallet.lightning.LnFfiError] variant to a user-facing string resource. */
@androidx.annotation.StringRes
fun lnErrorMessage(e: com.fortis.wallet.lightning.LnFfiError): Int = when (e) {
    is uniffi.wallet_ffi.LnFfiException.BackupUnavailable -> R.string.ln_err_backup_unavailable
    is uniffi.wallet_ffi.LnFfiException.ActiveOnAnotherDevice -> R.string.ln_err_active_on_another_device
    is uniffi.wallet_ffi.LnFfiException.LspUnreachable -> R.string.ln_err_lsp_unreachable
    is uniffi.wallet_ffi.LnFfiException.InsufficientLightning -> R.string.ln_err_insufficient_lightning
    is uniffi.wallet_ffi.LnFfiException.NoRoute -> R.string.ln_err_no_route
    is uniffi.wallet_ffi.LnFfiException.InvoiceExpired -> R.string.ln_err_invoice_expired
    is uniffi.wallet_ffi.LnFfiException.WrongNetwork -> R.string.ln_err_wrong_network
    is uniffi.wallet_ffi.LnFfiException.WrongChain -> R.string.ln_err_wrong_chain
    is uniffi.wallet_ffi.LnFfiException.PaymentStateUnknown -> R.string.ln_err_payment_state_unknown
    is uniffi.wallet_ffi.LnFfiException.AmountOutOfRange -> R.string.ln_err_amount_out_of_range
    is uniffi.wallet_ffi.LnFfiException.Other -> R.string.ln_err_other
}

/**
 * The message for [e]: a specific one for the common causes, and for anything else the
 * generic one with its short code ("Lightning error (splice_failed)…"), so a user can
 * say which it was.
 */
fun lnErrorText(e: com.fortis.wallet.lightning.LnFfiError, get: (Int, Array<out Any>) -> String): String {
    if (e is uniffi.wallet_ffi.LnFfiException.Other) {
        val r = e.reason
        val res = when {
            r == "not_started" || r == "lightning not ready" || r == "start_in_progress" || r == "cancelled" -> R.string.ln_err_not_ready
            r.startsWith("chain_sync_failed") || r == "chain_source_timeout" -> R.string.ln_err_chain_sync
            r == "insufficient_channel" -> R.string.ln_err_insufficient_channel
            r == "no_channel" -> R.string.ln_err_no_channel
            r == "channel_opening" -> R.string.ln_err_channel_opening
            r == "channel_exists" -> R.string.ln_err_channel_exists
            r == "Payment failed" -> R.string.ln_err_payment_failed
            r == "lnurl_description_hash" -> R.string.ln_err_lnurl_hash
            r.startsWith("lnurl ") -> R.string.ln_err_lnurl_service
            r.startsWith("http:") -> {
                // The address's own website could not be reached (name not found, refused, timed out, an error page).
                val host = Regex("""https?://([^/\s):]+)""").find(r)?.groupValues?.get(1)
                return get(R.string.ln_err_lnurl_unreachable, arrayOf(host ?: ""))
            }
            r == com.fortis.wallet.lightning.OFFER_FAILED -> R.string.ln_err_offer_failed
            r == "offer_tor_only" -> R.string.ln_err_offer_tor_only
            r == "splice_failed" -> R.string.transfer_splice_busy
            else -> null
        }
        return if (res != null) get(res, arrayOf()) else get(R.string.ln_err_other_code, arrayOf(r.take(40)))
    }
    return get(lnErrorMessage(e), arrayOf())
}

/** True when the Lightning node is stopped because another device holds the VSS lock. */
fun shouldShowTakeoverBanner(state: LnState): Boolean =
    state is LnState.Error && state.error is uniffi.wallet_ffi.LnFfiException.ActiveOnAnotherDevice

/** The node of [session] stopped because another device holds its lock: offer the takeover. */
@Composable
internal fun LightningTakeoverBanner(
    session: com.fortis.wallet.lightning.LightningSession,
    /** Whose banner it is, where both Lightning wallets' can show (Home); null inside a wallet. */
    walletName: String? = null,
) {
    val lnState by session.state.collectAsState()
    if (!shouldShowTakeoverBanner(lnState)) return
    GlassCard {
        walletName?.let { Text(it, color = Fx.text, fontWeight = FontWeight.SemiBold) }
        Text(
            stringResource(R.string.ln_err_active_on_another_device),
            style = FxType.meta,
            color = Fx.warn,
        )
        LightningTakeoverButton(session)
    }
}

@Composable
private fun LightningTakeoverButton(session: com.fortis.wallet.lightning.LightningSession) {
    var confirm by remember { mutableStateOf(false) }
    GhostButton(
        stringResource(R.string.ln_takeover_action),
        dense = true,
    ) { confirm = true }
    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            containerColor = Fx.panel,
            title = { Text(stringResource(R.string.ln_takeover_title), color = Fx.text) },
            text = { Text(stringResource(R.string.ln_takeover_body), color = Fx.textDim) },
            confirmButton = {
                TextButton({
                    confirm = false
                    session.takeover()
                }) { Text(stringResource(R.string.action_confirm), color = Fx.signal) }
            },
            dismissButton = {
                TextButton({ confirm = false }) {
                    Text(stringResource(R.string.action_cancel), color = Fx.text)
                }
            },
        )
    }
}


/** Settings → a Lightning wallet's `name@fortis.cash` address: claim one (checked live), or show,
 *  copy, share and release the one it has. The chain is fixed by the wallet. */
@Composable
internal fun LightningAddressCard(vm: WalletViewModel, walletChain: String) {
    val ctx = LocalContext.current
    val side = vm.lnSide(walletChain)
    val chainName = if (walletChain == com.fortis.wallet.data.LN_XBT_CHAIN) "XBT" else "BTC"
    val domain = com.fortis.wallet.lightning.LN_ADDRESS_DOMAIN
    var input by remember { mutableStateOf("") }
    var availability by remember { mutableStateOf<com.fortis.wallet.lightning.NameAvailability?>(null) }
    var confirmRelease by remember { mutableStateOf(false) }
    val name = com.fortis.wallet.lightning.normalizeName(input)
    val problem = com.fortis.wallet.lightning.checkName(name)

    LaunchedEffect(walletChain) { if (!side.lnNameLoaded) vm.loadMyName(walletChain) }
    // Debounced; a newer keystroke cancels this one, so a late answer never labels another name.
    LaunchedEffect(name) {
        availability = null
        if (name.isNotEmpty() && problem == null) {
            kotlinx.coroutines.delay(500)
            availability = vm.checkNameAvailable(name)
        }
    }

    GlassCard {
        Text(stringResource(R.string.ln_address_title, chainName), color = Fx.text, fontWeight = FontWeight.SemiBold)
        val mine = side.lnName
        when {
            mine != null -> {
                val address = "$mine@$domain"
                Text(address, style = FxType.amount, color = Fx.text)
                Row(horizontalArrangement = Arrangement.spacedBy(Fx.s2)) {
                    GhostButton(stringResource(R.string.action_copy), Modifier.weight(1f)) {
                        copyToClipboard(ctx, "lightning address", address)
                    }
                    GhostButton(stringResource(R.string.action_share), Modifier.weight(1f)) {
                        ctx.startActivity(
                            Intent.createChooser(
                                Intent(Intent.ACTION_SEND).apply { type = "text/plain"; putExtra(Intent.EXTRA_TEXT, address) },
                                null,
                            ),
                        )
                    }
                }
                GhostButton(stringResource(R.string.ln_address_release), tint = Fx.warn, dense = true, enabled = !side.lnNameBusy) {
                    confirmRelease = true
                }
            }
            !side.lnNameLoaded -> {
                // Not read yet (or the read failed): no claim form, which would guess at what the server holds.
                if (side.lnNameError != null && !side.lnNameBusy) {
                    GhostButton(stringResource(R.string.ln_address_load), dense = true) { vm.loadMyName(walletChain) }
                } else {
                    Text(stringResource(R.string.ln_address_checking), style = FxType.meta, color = Fx.textDim)
                }
            }
            else -> {
                Text(stringResource(R.string.ln_address_help, domain, chainName), style = FxType.meta, color = Fx.textDim)
                Field(
                    value = input,
                    onValueChange = { input = it.lowercase(java.util.Locale.ROOT) },
                    label = stringResource(R.string.ln_address_field),
                    maxLen = 64,
                )
                val (status, color) = when {
                    name.isEmpty() -> null to Fx.textDim
                    problem != null -> stringResource(R.string.ln_address_not_allowed, vm.nameRuleText(problem)) to Fx.warn
                    availability == null -> stringResource(R.string.ln_address_checking) to Fx.textDim
                    availability == com.fortis.wallet.lightning.NameAvailability.Available ->
                        stringResource(R.string.ln_address_available) to Fx.good
                    availability == com.fortis.wallet.lightning.NameAvailability.Taken ->
                        stringResource(R.string.ln_address_taken) to Fx.warn
                    else -> stringResource(R.string.ln_address_unknown) to Fx.textDim
                }
                status?.let { Text(it, style = FxType.meta, color = color) }
                GhostButton(
                    stringResource(if (side.lnNameBusy) R.string.ln_address_claiming else R.string.ln_address_claim),
                    enabled = problem == null && name.isNotEmpty() &&
                        availability == com.fortis.wallet.lightning.NameAvailability.Available && !side.lnNameBusy,
                ) { vm.claimName(walletChain, name) }
            }
        }
        ErrorText(side.lnNameError)
    }

    if (confirmRelease) {
        AlertDialog(
            onDismissRequest = { confirmRelease = false },
            containerColor = Fx.panel,
            title = { Text(stringResource(R.string.ln_address_release_title, chainName), color = Fx.text) },
            text = {
                Text(stringResource(R.string.ln_address_release_body, "${side.lnName.orEmpty()}@$domain"), color = Fx.textDim)
            },
            confirmButton = {
                TextButton({
                    confirmRelease = false
                    vm.releaseName(walletChain)
                }) { Text(stringResource(R.string.ln_address_release), color = Fx.warn) }
            },
            dismissButton = {
                TextButton({ confirmRelease = false }) { Text(stringResource(R.string.action_cancel), color = Fx.text) }
            },
        )
    }
}

/** The help text under the reusable address: XBT's must not recommend a BTC wallet. */
internal fun offerHelpRes(chain: String): Int =
    if (chain == com.fortis.wallet.data.LN_XBT_CHAIN) R.string.ln_offer_help_xbt else R.string.ln_offer_help

/** The wallet's reusable BOLT12 address: one QR to share, paid any number of times, even while
 *  this phone is off (the LSP receives it into the Fortis balance). */
@Composable
internal fun ReusableOfferCard(vm: WalletViewModel, chain: String) {
    val ctx = LocalContext.current
    val offer = vm.accountOffer
    GlassCard {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            com.fortis.wallet.ui.LightningBoltIcon()
            Text(stringResource(R.string.ln_offer_title), color = Fx.text, fontWeight = FontWeight.SemiBold)
        }
        Text(stringResource(offerHelpRes(chain)), style = FxType.meta, color = Fx.textDim)
        vm.accountOfferError?.let { Text(it, style = FxType.meta, color = Fx.warn) }
        if (offer == null) {
            GhostButton(stringResource(R.string.ln_offer_show)) { vm.loadAccountOffer() }
        } else {
            val qr = remember(offer) { qrBitmap(offer.uppercase()) }
            // Like every QR in the app: a tap (or long press) copies the QR image.
            val copyQr = { copyImageToClipboard(ctx, qr) }
            Image(
                bitmap = qr.asImageBitmap(),
                contentDescription = stringResource(R.string.cd_address_qr),
                modifier = Modifier
                    .align(Alignment.CenterHorizontally)
                    .size(224.dp)
                    .clip(RoundedCornerShape(Fx.rSm))
                    .background(Color.White)
                    .combinedClickable(onClick = copyQr, onLongClick = copyQr, onDoubleClick = copyQr)
                    .padding(10.dp),
            )
            XbtLightningCaption(vm, Modifier.align(Alignment.CenterHorizontally))
            val copy = { copyToClipboard(ctx, "offer", offer) }
            Text(
                "${offer.take(24)}…${offer.takeLast(16)}",
                style = FxType.amount,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(Fx.rSm))
                    .background(Fx.panelRaised)
                    .clickable { copy() }
                    .padding(Fx.s4),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(Fx.s2)) {
                GhostButton(stringResource(R.string.action_copy), Modifier.weight(1f)) { copy() }
                GhostButton(stringResource(R.string.action_share), Modifier.weight(1f)) {
                    ctx.startActivity(
                        Intent.createChooser(
                            Intent(Intent.ACTION_SEND).apply { type = "text/plain"; putExtra(Intent.EXTRA_TEXT, offer) },
                            null,
                        ),
                    )
                }
            }
        }
    }
}

/** The wallet's Lightning address (`name@fortis.cash`) on the Receive tab: QR, copy and share. A wallet
 *  with no name gets the same claim form as Settings (and its retry while the name can't be read). */
@Composable
internal fun LightningAddressReceiveCard(vm: WalletViewModel, walletChain: String) {
    val ctx = LocalContext.current
    val side = vm.lnSide(walletChain)
    val chainName = if (walletChain == com.fortis.wallet.data.LN_XBT_CHAIN) "XBT" else "BTC"
    val domain = com.fortis.wallet.lightning.LN_ADDRESS_DOMAIN
    val mine = side.lnName
    if (mine == null) {
        LightningAddressCard(vm, walletChain)
        return
    }
    GlassCard {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            com.fortis.wallet.ui.LightningBoltIcon()
            Text(stringResource(R.string.ln_address_title, chainName), color = Fx.text, fontWeight = FontWeight.SemiBold)
        }
        val address = "$mine@$domain"
        val qr = remember(address) { qrBitmap(address.uppercase()) }
        val copyQr = { copyImageToClipboard(ctx, qr) }
        Image(
            bitmap = qr.asImageBitmap(),
            contentDescription = stringResource(R.string.cd_address_qr),
            modifier = Modifier
                .align(Alignment.CenterHorizontally)
                .size(224.dp)
                .clip(RoundedCornerShape(Fx.rSm))
                .background(Color.White)
                .combinedClickable(onClick = copyQr, onLongClick = copyQr, onDoubleClick = copyQr)
                .padding(10.dp),
        )
        XbtLightningCaption(vm, Modifier.align(Alignment.CenterHorizontally))
        val copy = { copyToClipboard(ctx, "lightning address", address) }
        Text(
            address,
            style = FxType.amount,
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(Fx.rSm))
                .background(Fx.panelRaised)
                .clickable { copy() }
                .padding(Fx.s4),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(Fx.s2)) {
            GhostButton(stringResource(R.string.action_copy), Modifier.weight(1f)) { copy() }
            GhostButton(stringResource(R.string.action_share), Modifier.weight(1f)) {
                ctx.startActivity(
                    Intent.createChooser(
                        Intent(Intent.ACTION_SEND).apply { type = "text/plain"; putExtra(Intent.EXTRA_TEXT, address) },
                        null,
                    ),
                )
            }
        }
    }
}

/** "XBT Lightning" under the XBT wallet's QR codes: they look like any Lightning QR, and only
 *  an XBT Lightning wallet can pay them. Nothing for the BTC wallet. */
@Composable
private fun XbtLightningCaption(vm: WalletViewModel, modifier: Modifier = Modifier) {
    if (vm.config?.chain != com.fortis.wallet.data.LN_XBT_CHAIN) return
    Text(stringResource(R.string.ln_qr_caption_xbt), style = FxType.label, color = Fx.signal, modifier = modifier)
}

/** A channel whose funding transaction never reached the network: say so and offer to cancel it. */
@Composable
internal fun StuckChannelNotice(vm: WalletViewModel, walletChain: String) {
    val side = vm.lnSide(walletChain)
    val gate = com.fortis.wallet.ui.rememberIdentityGate()
    val gateAct = com.fortis.wallet.ui.rememberFragmentActivity()
    val gateScope = rememberCoroutineScope()
    Column(Modifier.padding(top = 6.dp)) {
        Text(stringResource(R.string.ln_stuck_title), color = Fx.bad, fontWeight = FontWeight.SemiBold)
        Text(stringResource(R.string.ln_stuck_body), style = FxType.fiatSmall, color = Fx.textDim)
        Spacer(Modifier.height(6.dp))
        GhostButton(
            stringResource(if (side.closing) R.string.ln_stuck_working else R.string.ln_stuck_action),
            enabled = !side.closing,
            dense = true,
        ) {
            gate.require(vm, gateAct, gateScope) { vm.cancelStuckChannel(walletChain) }
        }
        ErrorText(side.closeError)
    }
}
