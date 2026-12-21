package com.fortis.wallet.ui.screens

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.fortis.wallet.R
import com.fortis.wallet.ui.*
import com.fortis.wallet.ui.theme.Fx
import com.fortis.wallet.ui.theme.FxType

private fun unit(chain: String) = chain.uppercase()

private fun coin(sat: Long, chain: String) = "${fmtCoin(sat)} ${unit(chain)}"

/** Where the amount slider sits for [sat] out of [maxSat] (0..1, pinned at the ends). */
fun fractionOf(sat: Long?, maxSat: Long): Float =
    if (sat == null || maxSat <= 0) 0f else (sat.toDouble() / maxSat).coerceIn(0.0, 1.0).toFloat()

/** The amount at slider position [fraction] of [maxSat], rounded down. */
fun amountAtFraction(fraction: Float, maxSat: Long): Long =
    (maxSat * fraction.toDouble().coerceIn(0.0, 1.0)).toLong()

/** The amount field and, once the most that can be sent is known, the
 *  two-way slider (sliding fills in the amount; typing moves the slider), with
 *  marks at 25 / 50 / 75 % that set the amount when tapped. [hint] explains
 *  what "all the way" is. */
@Composable
internal fun AmountSlider(
    amount: String,
    onAmount: (String) -> Unit,
    chain: String,
    maxSat: Long?,
    @StringRes hint: Int = R.string.slider_help,
    minSat: Long? = null,
    /** Non-null: the amount is typed in sat (true) or the coin (false), with a picker to switch. */
    inSat: Boolean? = null,
    onUnit: (Boolean) -> Unit = {},
    /** Coin control: coins are chosen, so they decide the amount; it is shown, not typed. */
    locked: Boolean = false,
    /** Max was chosen: that spends all coins, so coin control goes off. */
    onMax: () -> Unit = {},
) {
    val sat = inSat == true
    // The slider and Min / Max write the amount in the unit being typed.
    val show: (Long) -> String = { v -> if (sat) v.toString() else fmtCoin(v) }
    if (locked && maxSat != null) {
        LaunchedEffect(maxSat, sat) { onAmount(show(maxSat)) }
        Text(stringResource(R.string.coin_amount_fixed, coin(maxSat, chain)), color = Fx.text)
        return
    }
    if (inSat == null) {
        Field(amount, onAmount, stringResource(R.string.amount_label, unit(chain)), keyboardType = KeyboardType.Decimal)
    } else {
        Row(horizontalArrangement = Arrangement.spacedBy(Fx.s2), verticalAlignment = Alignment.Top) {
            Field(
                amount, onAmount, null,
                keyboardType = if (sat) KeyboardType.Number else KeyboardType.Decimal,
                modifier = Modifier.weight(1f),
            )
            AmountUnitPicker(sat, unit(chain)) { toSat ->
                // Keep the same value when switching unit.
                amountToSat(amount, sat)?.let { v -> onAmount(if (toSat) v.toString() else fmtCoin(v)) }
                onUnit(toSat)
            }
        }
    }
    if (maxSat != null && maxSat > 0) {
        Column(Modifier.fillMaxWidth().padding(horizontal = Fx.s3)) {
            Slider(
                value = fractionOf(amountToSat(amount, sat), maxSat),
                onValueChange = { f -> onAmount(show(amountAtFraction(f, maxSat))) },
                colors = SliderDefaults.colors(
                    thumbColor = Fx.signal, activeTrackColor = Fx.signal, inactiveTrackColor = Fx.control,
                ),
            )
            // The track runs between the thumb's centres at either end. Min and
            // Max sit quietly at its two ends; tapping one fills the amount in.
            BoxWithConstraints(Modifier.fillMaxWidth().height(32.dp)) {
                minSat?.takeIf { it in 1..maxSat }?.let { min ->
                    Text(
                        stringResource(R.string.amount_min), style = FxType.meta, color = Fx.textFaint,
                        modifier = Modifier.align(Alignment.BottomStart)
                            .clickable { onAmount(show(min)) }.padding(vertical = Fx.s1),
                    )
                }
                Text(
                    stringResource(R.string.amount_max), style = FxType.meta, color = Fx.textFaint,
                    modifier = Modifier.align(Alignment.BottomEnd)
                        .clickable { onMax(); onAmount(show(maxSat)) }.padding(vertical = Fx.s1),
                )
                val track = maxWidth - SLIDER_THUMB_INSET * 2
                SLIDER_MARKS.forEach { f ->
                    val x = SLIDER_THUMB_INSET + track * f
                    Column(
                        Modifier
                            .offset(x = x - 20.dp)
                            .width(40.dp)
                            .clickable { onAmount(show(amountAtFraction(f, maxSat))) },
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Box(Modifier.width(1.dp).height(6.dp).background(Fx.control))
                        Text("${(f * 100).toInt()}%", style = FxType.meta, color = Fx.textDim)
                    }
                }
            }
        }
        Text(stringResource(hint, coin(maxSat, chain)), style = FxType.meta, color = Fx.textFaint)
    }
}

/** Where the slider's marks sit. */
private val SLIDER_MARKS = listOf(0.25f, 0.5f, 0.75f)

/** Material 3's slider track starts and ends half a thumb in from its edges. */
private val SLIDER_THUMB_INSET = 10.dp

// ---------------------------------------------------------------------------
// Take a listed offer
// ---------------------------------------------------------------------------

