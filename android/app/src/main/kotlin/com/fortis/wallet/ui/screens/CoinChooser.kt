package com.fortis.wallet.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.fortis.wallet.R
import com.fortis.wallet.WalletViewModel
import com.fortis.wallet.ui.GhostButton
import com.fortis.wallet.ui.chainUnit
import com.fortis.wallet.ui.fmtCoin
import com.fortis.wallet.ui.PrimaryButton
import com.fortis.wallet.ui.theme.Fx
import com.fortis.wallet.ui.theme.FxType
import com.fortis.wallet.wallet.chosenTotalSat
import com.fortis.wallet.wallet.coinKey

/**
 * Coin control for an on-chain BTC or XBT payment: a "Choose coins" tick box. Ticking it opens a popup listing
 * the wallet's coins that are in a block, each with a tick box; the transaction then spends only the ticked
 * coins, and whatever it does not need comes back as change. Off by default (the wallet picks). The choice is
 * the view model's [WalletViewModel.coinChoice] and is cleared when this leaves the screen.
 */
@Composable
internal fun CoinChooser(vm: WalletViewModel, walletId: String? = null, chainOverride: String? = null) {
    // The tick box and the ticked coins live in the view model, so a Max or "Send all" elsewhere can turn them off.
    val on = vm.coinControlOn
    val picked = vm.coinPicked
    var open by remember { mutableStateOf(false) }
    // The ticks made in the popup, kept only when Confirm is pressed.
    var draft by remember { mutableStateOf(setOf<String>()) }
    // Re-read after every payment, so spent coins leave the list.
    // null while the coins are being read: the popup says so instead of looking empty.
    val loadedCoins by produceState<List<uniffi.wallet_ffi.WalletUtxo>?>(null, vm.selectedId, vm.sentCount, on, walletId) {
        value = null
        value = if (on) runCatching { vm.listCoins(walletId) }.getOrDefault(emptyList()) else emptyList()
    }
    val coins = loadedCoins ?: emptyList()
    val checking = on && loadedCoins == null
    val live = coins.map(::coinKey).toSet()
    val ticked = picked.intersect(live)
    LaunchedEffect(on, ticked, coins) {
        vm.setCoinChoice(if (on) ticked else null, chosenTotalSat(coins, ticked))
    }
    DisposableEffect(Unit) { onDispose { vm.clearCoinControl() } }

    Column(verticalArrangement = Arrangement.spacedBy(Fx.s2)) {
        Row(Modifier.fillMaxWidth().clickable { vm.setCoinControl(!on); open = !on; draft = picked }, verticalAlignment = Alignment.CenterVertically) {
            Checkbox(on, { vm.setCoinControl(it); open = it; draft = picked })
            Text(stringResource(R.string.coin_control), color = Fx.text)
        }
        if (on) {
            Text(
                if (ticked.isEmpty()) stringResource(R.string.coin_choose_some)
                else stringResource(R.string.coin_summary, ticked.size, "%,d sat".format(chosenTotalSat(coins, ticked))),
                style = FxType.meta, color = if (ticked.isEmpty()) Fx.warn else Fx.text,
            )
            GhostButton(stringResource(R.string.coin_edit), Modifier.fillMaxWidth(), dense = true) { draft = ticked; open = true }
        }
    }

    // Cancel: what was ticked before stays; a first open with nothing chosen turns coin control off again.
    val cancel = { open = false; if (picked.isEmpty()) vm.setCoinControl(false) }
    if (on && open) {
        val draftLive = draft.intersect(live)
        val draftSat = chosenTotalSat(coins, draftLive)
        val chain = chainOverride ?: vm.config?.chain ?: "btc"
        AlertDialog(
            onDismissRequest = cancel,
            containerColor = Fx.panel,
            title = {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.coin_control), color = Fx.text, modifier = Modifier.weight(1f))
                    IconButton(cancel) {
                        Icon(Icons.Default.Close, contentDescription = stringResource(R.string.coin_cancel), tint = Fx.text)
                    }
                }
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(Fx.s3)) {
                    Column(
                        Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(Fx.s1),
                    ) {
                        Text(stringResource(R.string.coin_control_help), style = FxType.meta, color = Fx.textDim)
                        if (checking) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Fx.s3)) {
                                androidx.compose.material3.CircularProgressIndicator(
                                    modifier = Modifier.size(20.dp), strokeWidth = 2.dp, color = Fx.signal,
                                )
                                Text(stringResource(R.string.coin_checking), color = Fx.text)
                            }
                        } else if (coins.isEmpty()) Text(stringResource(R.string.coin_none), style = FxType.meta, color = Fx.warn)
                        for (u in coins) {
                            val k = coinKey(u)
                            Row(
                                Modifier.fillMaxWidth().clickable { draft = if (k in draft) draft - k else draft + k },
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Checkbox(k in draft, { draft = if (it) draft + k else draft - k })
                                Column {
                                    Text("%,d sat".format(u.valueSat.toLong()), color = Fx.text)
                                    Text(
                                        stringResource(if (u.isChange) R.string.coin_change else R.string.coin_receive) + " · " +
                                            stringResource(R.string.coin_conf, u.confirmations.toInt()) + " · " + u.txid.take(8) + "\u2026:" + u.vout,
                                        style = FxType.meta, color = Fx.textDim,
                                    )
                                }
                            }
                        }
                    }
                    // The running total of the ticked coins, in the coin and in the display currency.
                    Column {
                        Text(
                            stringResource(R.string.coin_total, "%,d".format(draftLive.size)),
                            style = FxType.meta, color = Fx.textDim,
                        )
                        Text(fmtCoin(draftSat) + " " + chainUnit(chain), style = FxType.balance, color = Fx.text)
                        vm.fiatText(draftSat, chain)?.let { Text(stringResource(R.string.fiat_approx, it), style = FxType.fiat) }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(Fx.s2)) {
                        GhostButton(stringResource(R.string.coin_cancel), Modifier.weight(1f), onClick = cancel)
                        PrimaryButton(stringResource(R.string.coin_confirm), Modifier.weight(1f), enabled = draftLive.isNotEmpty() && !checking) {
                            vm.setCoinControl(true, draftLive); open = false
                        }
                    }
                }
            },
            confirmButton = {},
        )
    }
}
