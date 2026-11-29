package com.fortis.wallet.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import kotlinx.coroutines.launch
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.animation.core.animateFloat
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import com.fortis.wallet.R
import com.fortis.wallet.WalletViewModel
import com.fortis.wallet.lock.LockProblem
import com.fortis.wallet.lock.LockRecord
import com.fortis.wallet.lock.LockState
import com.fortis.wallet.lock.LockUnit
import com.fortis.wallet.lock.MIN_LOCK_SAT
import com.fortis.wallet.lock.lockProblem
import com.fortis.wallet.lock.lockProblemAt
import com.fortis.wallet.lock.lockTimeFor
import com.fortis.wallet.lock.stateOf
import com.fortis.wallet.ui.*
import com.fortis.wallet.ui.theme.Fx
import com.fortis.wallet.ui.theme.FxType
import com.fortis.wallet.ui.theme.caps
import java.text.DateFormat
import java.util.Date

/** A unix time as the phone's own date and time. */
internal fun lockWhen(sec: Long): String = whenText(sec)

private fun whenText(sec: Long): String = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(sec * 1000))

/**
 * Timelock tab: lock some of this wallet's coins until a time, enforced on-chain by Script (nobody, not even
 * this app, can spend them earlier), and open them once it has passed.
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
internal fun TimelockTab(vm: WalletViewModel) {
    val c = vm.config ?: return
    val coin = chainUnit(c.chain)
    var amount by remember { mutableStateOf("") }
    var amountInSat by remember { mutableStateOf(true) }
    var count by remember { mutableStateOf("") }
    // null: "until a date", chosen on the calendar.
    var unit by remember { mutableStateOf<LockUnit?>(LockUnit.DAYS) }
    var dateSec by remember { mutableStateOf<Long?>(null) }
    var picking by remember { mutableStateOf(false) }
    var review by remember { mutableStateOf(false) }
    // After a lock is made: drop focus and the keyboard, and scroll back up to the locks.
    val focus = androidx.compose.ui.platform.LocalFocusManager.current
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    val topOfTab = remember { androidx.compose.foundation.relocation.BringIntoViewRequester() }
    var lockMade by remember { mutableIntStateOf(0) }
    LaunchedEffect(lockMade) {
        if (lockMade > 0) {
            kotlinx.coroutines.delay(200) // after the confirm dialog has closed and handed focus back
            focus.clearFocus()
            keyboard?.hide()
            topOfTab.bringIntoView()
        }
    }
    var understood by remember { mutableStateOf(false) }
    // Chosen coins decide the amount: the lock takes them all, less a fee reserve (the rest comes back as change).
    val lockedAmount: Long? = if (vm.coinsLocked) {
        val rate = vm.feerates[6] ?: 2L
        val pr = vm.status?.pricing
        com.fortis.wallet.lock.lockAmountFromCoins(
            vm.coinChoiceSat ?: 0L, vm.coinChoice?.size ?: 0, rate, vm.config?.chain ?: "xbt",
            pr?.bps?.toInt() ?: 0, pr?.floorSat?.toLong() ?: 0L, pr?.capSat?.toLong() ?: 0L,
        )
    } else null
    val amountSat = lockedAmount ?: amountToSat(amount, amountInSat)
    val n = count.trim().toLongOrNull()
    val available = vm.coinChoiceSat ?: vm.balances?.settledSat ?: 0L

    LaunchedEffect(vm.selectedId) {
        vm.clearTimelockError()
        vm.loadTimelockAuto()
        while (true) {
            vm.refreshTimelocks()
            kotlinx.coroutines.delay(30_000)
        }
    }

    // The top of the tab: a made lock scrolls back to here.
    Box(Modifier.fillMaxWidth().height(1.dp).bringIntoViewRequester(topOfTab))

    // Something is happening: a pulsing lock and a spinner, so it is clear the app is working before the lock appears.
    // Making or opening a lock: a popup in the middle of the screen, wherever the tab is scrolled to.
    if (vm.timelockBusy) WorkingLockDialog(stringResource(if (vm.timelockCreating) R.string.timelock_working_make else R.string.timelock_working_open))
    else if (vm.timelockLoading && vm.timelocks.isEmpty()) WorkingLock(stringResource(R.string.timelock_working_load), note = null)

    // Locks still to come (waiting, ready, or opening) sit at the top; finished ones go to the history at the bottom.
    val done = vm.timelocks.filter { stateOf(it, vm.timelockMedian) == LockState.UNLOCKED }
    val active = vm.timelocks.filterNot { stateOf(it, vm.timelockMedian) == LockState.UNLOCKED }
    if (active.isNotEmpty()) {
        GlassCard {
            Text(stringResource(R.string.timelock_list), color = Fx.text, fontWeight = FontWeight.SemiBold)
            active.forEach { LockRow(vm, it, coin) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(vm.timelockAuto, { vm.changeTimelockAuto(it) })
                Text(stringResource(R.string.timelock_auto), color = Fx.text)
            }
            Text(stringResource(R.string.timelock_auto_note), style = FxType.meta, color = Fx.textFaint)
        }
        androidx.compose.material3.HorizontalDivider(color = Fx.control, modifier = Modifier.padding(vertical = Fx.s2))
    }

    GlassCard {
        Text(stringResource(R.string.timelock_title), color = Fx.text, fontWeight = FontWeight.SemiBold)
        Text(stringResource(R.string.timelock_intro), style = FxType.meta, color = Fx.textDim)

        // The coins chosen decide the amount, so they come first.
        CoinChooser(vm)
        Text(caps(stringResource(R.string.field_amount)), style = FxType.label)
        if (lockedAmount != null) {
            Text(stringResource(R.string.coin_amount_fixed, fmtCoin(lockedAmount) + " " + coin), color = Fx.text)
        } else Row(horizontalArrangement = Arrangement.spacedBy(Fx.s2), verticalAlignment = Alignment.Top) {
            Field(
                amount, { amount = it }, null,
                keyboardType = if (amountInSat) KeyboardType.Number else KeyboardType.Decimal,
                modifier = Modifier.weight(1f),
            )
            AmountUnitPicker(amountInSat, coin) { amountInSat = it }
        }
        Text(caps(stringResource(R.string.timelock_for)), style = FxType.label)
        Row(horizontalArrangement = Arrangement.spacedBy(Fx.s2), verticalAlignment = Alignment.Top) {
            val u = unit
            if (u != null) {
                Field(count, { count = it.filter(Char::isDigit) }, null, keyboardType = KeyboardType.Number, modifier = Modifier.weight(1f))
            } else {
                GhostButton(
                    dateSec?.let { whenText(it) } ?: stringResource(R.string.timelock_pick_date),
                    Modifier.weight(1f).height(56.dp),
                ) { picking = true }
            }
            LockUnitPicker(unit) { unit = it }
        }

        val now = System.currentTimeMillis() / 1000
        val u = unit
        // The unlock time asked for, once the fields say one, and what is wrong with it (if anything).
        val target: Long? = if (u != null) n?.let { if (lockProblem(u, it, MIN_LOCK_SAT, Long.MAX_VALUE) == null) lockTimeFor(now, u, it) else null } else dateSec
        val problem: LockProblem? = when {
            amountSat == null -> null
            u != null -> n?.let { lockProblem(u, it, amountSat, available) }
            else -> dateSec?.let { lockProblemAt(it, now, amountSat, available) }
        }
        val typed = (lockedAmount != null || amount.isNotBlank()) && (if (u != null) count.isNotBlank() else dateSec != null)
        if (typed && problem != null) ValidationText(problemText(problem))
        if (amountSat != null && target != null && problem == null) {
            Text(stringResource(R.string.timelock_opens, whenText(target)), style = FxType.fiatSmall)
        }
        // Under the button that threw it: this is the lock form's Review.
        if (vm.timelockErrorId == null) vm.timelockError?.let { ValidationText(it) }
        PrimaryButton(
            stringResource(R.string.timelock_review), Modifier.fillMaxWidth(),
            enabled = amountSat != null && (if (u != null) n != null else dateSec != null) && problem == null, working = vm.timelockBusy,
        ) { understood = false; review = true }
    }

    if (picking) DatePick(onPick = { dateSec = it; picking = false }, onDismiss = { picking = false })

    if (review && amountSat != null) {
        val u = unit
        val opens = whenText(if (u != null && n != null) lockTimeFor(System.currentTimeMillis() / 1000, u, n) else dateSec ?: 0L)
        AlertDialog(
            onDismissRequest = { review = false },
            containerColor = Fx.panel,
            title = { Text(stringResource(R.string.timelock_confirm_title), color = Fx.warn) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(Fx.s2)) {
                    Text(stringResource(R.string.timelock_confirm_body, fmtCoin(amountSat), coin, opens), color = Fx.text)
                    // The same service fee a Send pays, added on top of the locked amount.
                    vm.status?.pricing?.let { pr ->
                        val fee = com.fortis.wallet.lock.serviceFeeSat(amountSat, pr.bps.toInt(), pr.floorSat.toLong(), pr.capSat.toLong())
                        if (fee > 0) Text(stringResource(R.string.timelock_service_fee, fmtCoin(fee), coin), style = FxType.meta, color = Fx.textDim)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(understood, { understood = it })
                        Text(stringResource(R.string.timelock_understood), color = Fx.text)
                    }
                }
            },
            confirmButton = {
                TextButton(
                    {
                        review = false
                        if (u != null && n != null) vm.createTimelock(u, n, amountSat) else dateSec?.let { vm.createTimelockAt(it, amountSat) }
                        amount = ""; count = ""; dateSec = null
                        lockMade++
                    },
                    enabled = understood,
                ) { Text(stringResource(R.string.timelock_confirm), color = if (understood) Fx.signal else Fx.textFaint) }
            },
            dismissButton = { TextButton({ review = false }) { Text(stringResource(android.R.string.cancel), color = Fx.text) } },
        )
    }

    // Finished locks: the value and the transactions, nothing more.
    if (done.isNotEmpty()) {
        androidx.compose.material3.HorizontalDivider(color = Fx.control, modifier = Modifier.padding(vertical = Fx.s2))
        GlassCard {
            Text(stringResource(R.string.timelock_history), color = Fx.text, fontWeight = FontWeight.SemiBold)
            done.forEach { LockRow(vm, it, coin) }
        }
    }
}

/** A calendar for choosing the day a lock opens: the start of that day, on the phone's own clock. */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun DatePick(onPick: (Long) -> Unit, onDismiss: () -> Unit) {
    val state = androidx.compose.material3.rememberDatePickerState()
    androidx.compose.material3.DatePickerDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(
                {
                    state.selectedDateMillis?.let { ms ->
                        // The calendar answers in UTC midnight; the day it names, at the start of it here.
                        val day = java.time.LocalDate.ofEpochDay(Math.floorDiv(ms, 86_400_000L))
                        onPick(day.atStartOfDay(java.time.ZoneId.systemDefault()).toEpochSecond())
                    }
                },
                enabled = state.selectedDateMillis != null,
            ) { Text(stringResource(android.R.string.ok), color = Fx.signal) }
        },
        dismissButton = { TextButton(onDismiss) { Text(stringResource(android.R.string.cancel), color = Fx.text) } },
    ) { androidx.compose.material3.DatePicker(state) }
}

/** The "Hours / Days / … / Until a date" dropdown beside the duration field; styled like the amount's unit picker. */
@Composable
private fun LockUnitPicker(unit: LockUnit?, onChange: (LockUnit?) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val names = mapOf(
        LockUnit.HOURS to stringResource(R.string.timelock_hours),
        LockUnit.DAYS to stringResource(R.string.timelock_days),
        LockUnit.WEEKS to stringResource(R.string.timelock_weeks),
        LockUnit.MONTHS to stringResource(R.string.timelock_months),
        LockUnit.YEARS to stringResource(R.string.timelock_years),
    )
    val untilDate = stringResource(R.string.timelock_until_date)
    val label = { u: LockUnit? -> if (u == null) untilDate else names.getValue(u) }
    Box {
        Row(
            Modifier
                .height(56.dp)
                .clip(RoundedCornerShape(Fx.rSm))
                .background(Fx.panel)
                .border(1.dp, Fx.control, RoundedCornerShape(Fx.rSm))
                .clickable { open = true }
                .padding(start = Fx.s3, end = Fx.s1),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(label(unit), style = FxType.body, color = Fx.text)
            Icon(Icons.Filled.ArrowDropDown, contentDescription = stringResource(R.string.timelock_cd_unit), tint = Fx.textDim)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }, containerColor = Fx.panel) {
            (LockUnit.entries + listOf<LockUnit?>(null)).forEach { u ->
                DropdownMenuItem(text = { Text(label(u), color = Fx.text) }, onClick = { onChange(u); open = false })
            }
        }
    }
}

@Composable
private fun problemText(p: LockProblem): String = when (p) {
    LockProblem.TOO_SHORT -> stringResource(R.string.timelock_err_short)
    LockProblem.TOO_LONG -> stringResource(R.string.timelock_err_long)
    LockProblem.AMOUNT_TOO_SMALL -> stringResource(R.string.timelock_err_small, com.fortis.wallet.lock.MIN_LOCK_SAT)
    LockProblem.NOT_ENOUGH -> stringResource(R.string.timelock_err_funds)
}

@Composable
private fun LockRow(vm: WalletViewModel, r: LockRecord, coin: String) {
    val state = stateOf(r, vm.timelockMedian)
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Fx.s1)) {
        Text("${fmtCoin(r.amountSat)} $coin", color = Fx.text, fontWeight = FontWeight.SemiBold)
        Text(
            when (state) {
                LockState.FUNDING -> stringResource(R.string.timelock_state_funding)
                LockState.LOCKED -> stringResource(R.string.timelock_state_locked, whenText(r.locktimeSec))
                LockState.READY -> stringResource(R.string.timelock_state_ready)
                LockState.UNLOCKING -> stringResource(R.string.timelock_state_unlocking)
                LockState.UNLOCKED -> stringResource(R.string.timelock_state_unlocked)
            },
            style = FxType.meta, color = if (state == LockState.READY) Fx.good else Fx.textDim,
        )
        // The transactions on the chain: tap to open one in the explorer, long-press to copy its id.
        val network = vm.config?.network ?: "mainnet"
        TxLink(stringResource(R.string.timelock_tx_funding), r.txid, r.chain, network)
        r.unlockTxid?.let { TxLink(stringResource(R.string.timelock_tx_unlock), it, r.chain, network) }
        // From the unlock time on: how many of the 6 blocks it needs have arrived (0 until the first one does).
        if (state == LockState.LOCKED && System.currentTimeMillis() / 1000 >= r.locktimeSec) {
            val times = vm.timelockBlockTimes
            val n = times?.let { com.fortis.wallet.lock.blocksTowardOpen(it, r.locktimeSec) } ?: 0
            val total = com.fortis.wallet.lock.BLOCKS_TO_OPEN
            if (n >= 1) {
                Text(stringResource(R.string.timelock_blocks, n, total, total - n), style = FxType.meta, color = Fx.signal)
            } else if (times != null) {
                Text(stringResource(R.string.timelock_blocks_none, whenText(times.first()), total), style = FxType.meta, color = Fx.signal)
            }
        }
        if (state == LockState.READY) {
            PrimaryButton(stringResource(R.string.timelock_unlock), Modifier.fillMaxWidth(), working = vm.timelockBusy) { vm.unlockTimelock(r.id) }
            // Under the button that threw it.
            if (vm.timelockErrorId == r.id) vm.timelockError?.let { ValidationText(it) }
        }
        if (state != LockState.UNLOCKED) BackupButton(vm, r)
    }
}

/** "Back up details": the text to keep outside the app (copy or share), so the lock can be opened with other software. */
@Composable
private fun BackupButton(vm: WalletViewModel, r: LockRecord) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var backup by remember { mutableStateOf<com.fortis.wallet.TimelockBackup?>(null) }
    GhostButton(stringResource(R.string.timelock_backup), Modifier.fillMaxWidth()) {
        scope.launch {
            backup = vm.timelockBackup(r.id)
            if (backup == null) android.widget.Toast.makeText(ctx, R.string.timelock_err_locked, android.widget.Toast.LENGTH_SHORT).show()
        }
    }
    backup?.let { b ->
        val t = b.text
        AlertDialog(
            onDismissRequest = { backup = null },
            containerColor = Fx.panel,
            // A visible X beside the title closes it (tapping outside also does).
            title = {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.timelock_backup_title), color = Fx.text, modifier = Modifier.weight(1f))
                    androidx.compose.material3.IconButton({ backup = null }) {
                        Icon(Icons.Default.Close, contentDescription = stringResource(R.string.timelock_backup_close), tint = Fx.text)
                    }
                }
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(Fx.s3)) {
                    Column(
                        Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(Fx.s2),
                    ) {
                        Text(stringResource(R.string.timelock_backup_note), style = FxType.meta, color = Fx.textDim)
                        Text(t, style = FxType.meta.copy(fontFamily = com.fortis.wallet.ui.theme.Mono), color = Fx.text)
                    }
                    GhostButton(stringResource(R.string.timelock_backup_copy_descriptor), Modifier.fillMaxWidth()) {
                        copyToClipboard(ctx, "timelock descriptor", b.descriptor)
                    }
                    GhostButton(stringResource(R.string.timelock_backup_copy), Modifier.fillMaxWidth()) {
                        copyToClipboard(ctx, "timelock backup", t)
                    }
                    PrimaryButton(stringResource(R.string.timelock_backup_share), Modifier.fillMaxWidth()) {
                        ctx.startActivity(
                            android.content.Intent.createChooser(
                                android.content.Intent(android.content.Intent.ACTION_SEND).apply { type = "text/plain"; putExtra(android.content.Intent.EXTRA_TEXT, t) },
                                null,
                            ),
                        )
                    }
                }
            },
            confirmButton = {},
        )
    }
}

/** One transaction of a lock: its label and a shortened id. Tap opens it in the block explorer; long-press copies the id. */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun TxLink(label: String, txid: String, chain: String, network: String) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val url = explorerTxUrl(chain, network, txid)
    Row(
        Modifier.fillMaxWidth().combinedClickable(
            onClick = { if (url != null) openInBrowser(ctx, url) else copyToClipboard(ctx, "transaction id", txid) },
            onLongClick = { copyToClipboard(ctx, "transaction id", txid) },
        ),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(label, style = FxType.meta, color = Fx.textDim)
        Text(txid.take(10) + "\u2026", style = FxType.meta.copy(fontFamily = com.fortis.wallet.ui.theme.Mono), color = if (url != null) Fx.signal else Fx.text)
    }
}

/** "Working": a pulsing padlock beside a spinner and what is being done. Shown while a lock is made or opened. */
@Composable
private fun WorkingLock(text: String, note: String? = stringResource(R.string.timelock_working_note)) {
    val pulse = androidx.compose.animation.core.rememberInfiniteTransition(label = "lock-working")
    val alpha by pulse.animateFloat(
        initialValue = 1f, targetValue = 0.25f,
        animationSpec = androidx.compose.animation.core.infiniteRepeatable(
            androidx.compose.animation.core.tween(700),
            androidx.compose.animation.core.RepeatMode.Reverse,
        ),
        label = "lock-working-alpha",
    )
    GlassCard {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Fx.s3)) {
            Text("\uD83D\uDD12", style = FxType.balance, modifier = Modifier.graphicsLayer { this.alpha = alpha })
            androidx.compose.material3.CircularProgressIndicator(
                modifier = Modifier.size(22.dp), strokeWidth = 2.dp, color = Fx.signal,
            )
            Column(Modifier.weight(1f)) {
                Text(text, color = Fx.text, fontWeight = FontWeight.SemiBold)
                note?.let { Text(it, style = FxType.meta, color = Fx.textDim) }
            }
        }
    }
}

/** A popup that cannot be dismissed while a lock is made or opened: the pulsing padlock, a spinner and what is happening. */
@Composable
private fun WorkingLockDialog(text: String) {
    androidx.compose.ui.window.Dialog(
        onDismissRequest = {},
        properties = androidx.compose.ui.window.DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false),
    ) {
        Column(
            Modifier.clip(RoundedCornerShape(Fx.rSm)).background(Fx.panel).border(1.dp, Fx.control, RoundedCornerShape(Fx.rSm)).padding(Fx.s4),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(Fx.s3),
        ) {
            val pulse = androidx.compose.animation.core.rememberInfiniteTransition(label = "lock-dialog")
            val alpha by pulse.animateFloat(
                initialValue = 1f, targetValue = 0.25f,
                animationSpec = androidx.compose.animation.core.infiniteRepeatable(
                    androidx.compose.animation.core.tween(700),
                    androidx.compose.animation.core.RepeatMode.Reverse,
                ),
                label = "lock-dialog-alpha",
            )
            Text("\uD83D\uDD12", style = FxType.balance, modifier = Modifier.graphicsLayer { this.alpha = alpha })
            androidx.compose.material3.CircularProgressIndicator(modifier = Modifier.size(28.dp), strokeWidth = 3.dp, color = Fx.signal)
            Text(text, color = Fx.text, fontWeight = FontWeight.SemiBold, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
            Text(stringResource(R.string.timelock_working_note), style = FxType.meta, color = Fx.textDim, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        }
    }
}
