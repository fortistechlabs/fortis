package com.fortis.wallet.ui

import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import com.fortis.wallet.data.LN_CHAIN
import com.fortis.wallet.canSignWithBitBox
import com.fortis.wallet.data.WalletConfig
import com.fortis.wallet.lightning.LnState
import com.fortis.wallet.lightning.lightningWalletOf
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import uniffi.wallet_ffi.LnFfiException
import uniffi.wallet_ffi.LnLspLimits
import uniffi.wallet_ffi.LnReceiveQuote
import uniffi.wallet_ffi.LnTarget
import uniffi.wallet_ffi.LnUnifiedLightning
import uniffi.wallet_ffi.LnurlParams
import uniffi.wallet_ffi.lnParse
import uniffi.wallet_ffi.lnParseAt
import uniffi.wallet_ffi.lnResolveLnurl
import java.net.URI

/** Render `text` as a QR code bitmap. Black-on-white so any scanner reads it. */
fun qrBitmap(text: String, sizePx: Int = 640): Bitmap {
    val hints = mapOf(
        EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M,
        EncodeHintType.MARGIN to 1,
    )
    val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, sizePx, sizePx, hints)
    val w = matrix.width
    val h = matrix.height
    val pixels = IntArray(w * h)
    for (y in 0 until h) {
        val row = y * w
        for (x in 0 until w) pixels[row + x] = if (matrix[x, y]) Color.BLACK else Color.WHITE
    }
    return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { setPixels(pixels, 0, w, 0, 0, w, h) }
}

/** Bare address from a scanned string — tolerates a `bitcoin:` URI with params. */
fun addressFromScan(raw: String): String =
    raw.trim()
        .removePrefix("bitcoin:")
        .removePrefix("BITCOIN:")
        .substringBefore("?")
        .trim()

enum class ReceiveHint {
    AddAmountForLightning,
    BelowLightningMin,
}

data class ReceiveQr(
    val uri: String,
    val lightning: Boolean,
    val feeSat: Long?,
    val youGetSat: Long?,
    val hint: ReceiveHint?,
)

/** Converts millisatoshis to satoshis for UI display, rounding sub-satoshi
 *  amounts up so a non-zero sub-sat fee or amount never displays as 0. */
fun displaySatFromMsat(msat: ULong): Long =
    if (msat == 0uL) 0L else (((msat - 1uL) / 1_000uL) + 1uL).toLong()

/** A BTC wallet's receive QR: always on-chain — the address, or a BIP21 URI with
 *  the amount. Lightning is the Lightning wallet's ([buildLightningReceiveQr]);
 *  [quote] and [minLnSat] are ignored. */
@Suppress("UNUSED_PARAMETER")
fun buildReceiveQr(
    address: String,
    amountSat: Long?,
    quote: LnReceiveQuote? = null,
    minLnSat: Long = 0L,
): ReceiveQr {
    val uri = if (amountSat != null && amountSat > 0L) {
        "bitcoin:$address?amount=${fmtCoin(amountSat)}"
    } else {
        address
    }
    return ReceiveQr(uri = uri, lightning = false, feeSat = null, youGetSat = null, hint = null)
}

/** The Lightning wallet's receive QR: `lightning:<invoice>` once [quote] exists for
 *  [amountSat]; until then no QR (empty uri), with a hint when the amount is missing
 *  or below [minLnSat]. */
fun buildLightningReceiveQr(amountSat: Long?, quote: LnReceiveQuote?, minLnSat: Long): ReceiveQr {
    fun none(hint: ReceiveHint?) = ReceiveQr(uri = "", lightning = false, feeSat = null, youGetSat = null, hint = hint)
    if (amountSat == null || amountSat <= 0L) return none(ReceiveHint.AddAmountForLightning)
    if (amountSat < minLnSat) return none(ReceiveHint.BelowLightningMin)
    if (quote == null) return none(null)
    val feeSat = displaySatFromMsat(quote.feeMsat)
    val displayTotalSat = maxOf(amountSat, displaySatFromMsat(quote.amountMsat))
    val youGetSat = (displayTotalSat - feeSat).coerceAtLeast(0L)
    return ReceiveQr(
        uri = "lightning:${quote.invoice}",
        lightning = true,
        feeSat = feeSat,
        youGetSat = youGetSat,
        hint = null,
    )
}

/** Alias kept for on-chain callers expecting a bare address from a scan. */
fun bareAddress(raw: String): String = addressFromScan(raw)

val DEFAULT_LN_LIMITS = LnLspLimits(
    minPaymentMsat = 1_000uL,
    maxPaymentMsat = 500_000_000uL,
    channelMinSat = 100_000uL,
    channelMaxSat = 500_000uL,
)

fun LnUnifiedLightning.toLnTarget(): LnTarget = when (this) {
    is LnUnifiedLightning.Bolt11 -> LnTarget.Bolt11(
        invoice = invoice,
        amountMsat = amountMsat,
        description = description,
        expirySecs = expirySecs,
    )
    is LnUnifiedLightning.Bolt12Offer -> LnTarget.Bolt12Offer(
        offer = offer,
        amountMsat = amountMsat,
        description = description,
    )
}

/** Parse a scanned or pasted payment string via `wallet-ffi`. */
fun parseScan(
    text: String,
    network: String = "bitcoin",
    nowSecs: ULong? = null,
): LnTarget =
    if (nowSecs != null) lnParseAt(text, network, nowSecs)
    else lnParse(text, network)

/** True when [text] is something only the Lightning wallet pays: an invoice, an
 *  offer, an LNURL / Lightning address, or a BIP21 URI carrying `lightning=` / `lno=`.
 *  False for a plain on-chain address or BIP21 URI, and for anything unparseable
 *  (except an expired invoice, which is still Lightning's to explain). */
fun isLightningTarget(text: String, network: String, nowSecs: ULong? = null): Boolean {
    val trimmed = text.trim()
    if (trimmed.isEmpty()) return false
    return try {
        parseScan(trimmed, network, nowSecs) !is LnTarget.OnChain
    } catch (e: LnFfiException.InvoiceExpired) {
        true
    } catch (e: Exception) {
        false
    }
}

/** Where a payment link goes: a Lightning wallet, a prompt to create one, or on-chain. */
sealed interface LightningLinkRoute {
    data class OpenLightningWallet(val id: String) : LightningLinkRoute
    /** No Lightning wallet on [chain] ("ln" or "ln-xbt") to pay it: offer to create that one. */
    data class CreateLightningWallet(val chain: String) : LightningLinkRoute
    data object OnChain : LightningLinkRoute
}

/** The chain of [text]'s Lightning target (an invoice's or offer's bit 512), or UNKNOWN for an
 *  LNURL / Lightning address (known only once its invoice is fetched) or anything unparseable. */
fun lightningTargetChain(text: String, network: String, nowSecs: ULong? = null): uniffi.wallet_ffi.LnTargetChain =
    runCatching { uniffi.wallet_ffi.lnTargetChain(parseScan(text.trim(), network, nowSecs)) }
        .getOrDefault(uniffi.wallet_ffi.LnTargetChain.UNKNOWN)

/** A Lightning target goes to the Lightning wallet of its chain (an XBT invoice to "ln-xbt",
 *  wherever it was opened or scanned; an LNURL or address to [fromChain]'s own). With no such
 *  wallet, a BIP21 URI that also carries an on-chain address still goes to a BTC wallet that
 *  can pay it there (its Send then offers to create the Lightning wallet). */
fun lightningLinkRoute(
    wallets: List<WalletConfig>,
    text: String,
    network: String,
    nowSecs: ULong? = null,
    /** The chain of the wallet it was scanned in; a link from outside the app counts as BTC. */
    fromChain: String = "btc",
): LightningLinkRoute {
    if (!isLightningTarget(text, network, nowSecs)) return LightningLinkRoute.OnChain
    val lnChain = com.fortis.wallet.lightning.lightningChainForTarget(lightningTargetChain(text, network, nowSecs), fromChain)
    lightningWalletOf(wallets, lnChain)?.let { return LightningLinkRoute.OpenLightningWallet(it.id) }
    val unified = runCatching { parseScan(text.trim(), network, nowSecs) }.getOrNull() is LnTarget.Unified
    val canPayOnChain = lnChain == LN_CHAIN && wallets.any { it.chain == "btc" && (!it.watchOnly || canSignWithBitBox(it)) }
    return if (unified && canPayOnChain) LightningLinkRoute.OnChain else LightningLinkRoute.CreateLightningWallet(lnChain)
}

/**
 * What an on-chain wallet's Send offers for [text]:
 * - [lightningChain]: the Lightning wallet ("ln" / "ln-xbt") that pays its Lightning part,
 *   null when it has none;
 * - [onchain]: whether this wallet may also pay it on-chain (no Lightning part, or a BIP21
 *   URI whose Lightning part is this wallet's own chain);
 * - [wrongChain]: the Lightning part's chain when it is the other chain's (its copy is shown,
 *   and the on-chain address, almost certainly that chain's, is not offered).
 */
data class OnchainSendOffer(
    val lightningChain: String?,
    val onchain: Boolean,
    val wrongChain: uniffi.wallet_ffi.LnTargetChain? = null,
)

/** See [OnchainSendOffer]; [walletChain] is the on-chain wallet's ("btc" / "xbt"). */
fun onchainSendOffer(walletChain: String, text: String, network: String, nowSecs: ULong? = null): OnchainSendOffer {
    if (!isLightningTarget(text, network, nowSecs)) return OnchainSendOffer(null, onchain = true)
    val targetChain = lightningTargetChain(text, network, nowSecs)
    val lnChain = com.fortis.wallet.lightning.lightningChainForTarget(targetChain, walletChain)
    val own = com.fortis.wallet.lightning.lightningChainForOnchain(walletChain) == lnChain
    val unified = runCatching { parseScan(text.trim(), network, nowSecs) }.getOrNull() is LnTarget.Unified
    return OnchainSendOffer(
        lightningChain = lnChain,
        onchain = unified && own,
        wrongChain = targetChain.takeIf { !own && it != uniffi.wallet_ffi.LnTargetChain.UNKNOWN },
    )
}

/** Where a link that opened the app goes, or null while the wallet list is not loaded yet
 *  (on a cold start the link arrives before the wallets do, and an empty list would wrongly
 *  ask to create a Lightning wallet). */
fun pendingLinkRoute(
    wallets: List<WalletConfig>,
    text: String,
    network: String,
    nowSecs: ULong? = null,
): LightningLinkRoute? =
    if (wallets.isEmpty()) null else lightningLinkRoute(wallets, text, network, nowSecs)

sealed interface SendPlan {
    data class OnChain(val address: String, val amountSat: Long?) : SendPlan
    data class Lightning(val target: LnTarget, val amountMsat: ULong?) : SendPlan
    data class NeedsAmount(val target: LnTarget, val minMsat: ULong, val maxMsat: ULong) : SendPlan
    data class NeedsMove(val shortfallSat: Long) : SendPlan
    data class Invalid(val reason: String) : SendPlan
}

fun planSend(
    text: String,
    onchainSat: Long,
    ln: LnState,
    network: String,
    nowSecs: ULong? = null,
    limits: LnLspLimits = DEFAULT_LN_LIMITS,
    userAmountMsat: ULong? = null,
    lnurlResolver: (LnTarget) -> LnurlParams = ::lnResolveLnurl,
    /** What the channels can send now (the outbound HTLC limit, below the balance by the channel reserve); the balance when unknown. */
    sendableMsat: ULong? = null,
    /** What the Fortis account can spend now (spec §7), on top of the channel. */
    extraSendableMsat: ULong = 0uL,
): SendPlan {
    val trimmed = text.trim()
    if (trimmed.isEmpty()) return SendPlan.Invalid("empty")

    val target = try {
        parseScan(trimmed, network, nowSecs)
    } catch (e: LnFfiException.WrongNetwork) {
        return SendPlan.Invalid("Wrong network for this wallet")
    } catch (e: LnFfiException.InvoiceExpired) {
        return SendPlan.Invalid("Invoice has expired")
    } catch (e: LnFfiException.Other) {
        return SendPlan.Invalid(e.reason)
    } catch (e: Exception) {
        return SendPlan.Invalid(e.message ?: "Invalid payment request")
    }

    val lightningSat = when (ln) {
        is LnState.Ready -> ln.balances.lightningSat.toLong()
        is LnState.Error -> ln.lastBalances.lightningSat.toLong()
        LnState.Off, LnState.Starting -> 0L
    }

    // What a payment is judged against: what can be sent now, which is less than the balance.
    // Rounded DOWN: a limit of 130.6 sat is 130 sat, not 131 (the node would refuse 131).
    val sendableSat = minOf(lightningSat, sendableMsat?.let { (it / 1_000uL).toLong() } ?: lightningSat) +
        (extraSendableMsat / 1_000uL).toLong()

    return when (target) {
        is LnTarget.OnChain -> SendPlan.OnChain(
            address = target.address,
            amountSat = target.amountSat?.toLong(),
        )
        is LnTarget.Unified -> {
            val lnPart = target.lightning.toLnTarget()
            val lnAmountMsat = when (val l = target.lightning) {
                is LnUnifiedLightning.Bolt11 -> l.amountMsat
                is LnUnifiedLightning.Bolt12Offer -> l.amountMsat
            } ?: target.amountSat?.let { it * 1_000uL } ?: userAmountMsat

            if (ln is LnState.Ready && lnAmountMsat != null) {
                val neededSat = displaySatFromMsat(lnAmountMsat)
                if (sendableSat >= neededSat) {
                    return SendPlan.Lightning(target = lnPart, amountMsat = lnAmountMsat)
                }
            }
            SendPlan.OnChain(
                address = target.address,
                amountSat = target.amountSat?.toLong(),
            )
        }
        is LnTarget.Bolt11 -> {
            if (ln is LnState.Off) {
                return SendPlan.Invalid("Lightning is disabled — enable it in Settings → Lightning")
            }
            // The LSP's payment bounds are for what it forwards to us; they do not limit what we send.
            planLightningWithAmount(
                target = target,
                fixedAmountMsat = target.amountMsat,
                userAmountMsat = userAmountMsat,
                minMsat = 1_000uL,
                maxMsat = maxOf(1_000uL, sendableSat.toULong() * 1_000uL),
                enforceMax = false,
                lightningSat = sendableSat,
            )
        }
        is LnTarget.Bolt12Offer -> {
            if (ln is LnState.Off) {
                return SendPlan.Invalid("Lightning is disabled — enable it in Settings → Lightning")
            }
            // The LSP's payment bounds are for what it forwards to us; they do not limit what we send.
            planLightningWithAmount(
                target = target,
                fixedAmountMsat = target.amountMsat,
                userAmountMsat = userAmountMsat,
                minMsat = 1_000uL,
                maxMsat = maxOf(1_000uL, sendableSat.toULong() * 1_000uL),
                enforceMax = false,
                lightningSat = sendableSat,
            )
        }
        is LnTarget.LnurlPay, is LnTarget.LightningAddress -> {
            if (ln is LnState.Off) {
                return SendPlan.Invalid("Lightning is disabled — enable it in Settings → Lightning")
            }
            val params = try {
                lnurlResolver(target)
            } catch (e: LnFfiException.Other) {
                return SendPlan.Invalid(e.reason)
            } catch (e: Exception) {
                return SendPlan.Invalid(e.message ?: "Failed to resolve LNURL")
            }
            planLightningWithAmount(
                target = target,
                fixedAmountMsat = null,
                userAmountMsat = userAmountMsat,
                minMsat = params.minMsat,
                maxMsat = params.maxMsat,
                lightningSat = sendableSat,
            )
        }
    }
}

private fun planLightningWithAmount(
    target: LnTarget,
    fixedAmountMsat: ULong?,
    userAmountMsat: ULong?,
    minMsat: ULong,
    maxMsat: ULong,
    lightningSat: Long,
    /** False when [maxMsat] is only a hint: a larger amount is then a shortfall to move, not out of range. */
    enforceMax: Boolean = true,
): SendPlan {
    val effectiveMsat = if (fixedAmountMsat != null) {
        fixedAmountMsat
    } else {
        if (userAmountMsat == null || userAmountMsat == 0uL) {
            return SendPlan.NeedsAmount(target = target, minMsat = minMsat, maxMsat = maxMsat)
        }
        if (userAmountMsat < minMsat || (enforceMax && userAmountMsat > maxMsat)) {
            return SendPlan.Invalid("Amount out of range (${displaySatFromMsat(minMsat)}–${displaySatFromMsat(maxMsat)} sat)")
        }
        userAmountMsat
    }

    val neededSat = displaySatFromMsat(effectiveMsat)
    if (lightningSat < neededSat) {
        return SendPlan.NeedsMove(shortfallSat = neededSat - lightningSat)
    }
    return SendPlan.Lightning(target = target, amountMsat = effectiveMsat)
}

/** Extract a Send-ready string from an incoming `lightning:` or `bitcoin:` URI. */
fun textFromIntent(raw: String?): String? {
    val s = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return when {
        s.startsWith("lightning:", ignoreCase = true) -> {
            val body = s.substring("lightning:".length).removePrefix("//").trim()
            body.takeIf { it.isNotEmpty() }
        }
        s.startsWith("bitcoin:", ignoreCase = true) -> {
            val body = s.substring("bitcoin:".length).removePrefix("//").trim()
            if (body.isEmpty()) null else "bitcoin:$body"
        }
        else -> null
    }
}

fun textFromIntent(uri: URI?): String? = textFromIntent(uri?.toString())

fun textFromIntent(uri: Uri?): String? = textFromIntent(uri?.toString())


/** How long the Send address field must stand still before an error about it is shown. */
const val TYPING_PAUSE_MS = 1_200L

/**
 * True once [key] (what the user is typing) has not changed for [ms]. An error about half-typed input
 * ("unrecognized") must wait for this, or it flashes at every keystroke: found 2026-11-16, it came up
 * while the address was still being typed. Valid results are never delayed, only errors.
 */
@androidx.compose.runtime.Composable
fun rememberTypingPaused(key: Any?, ms: Long = TYPING_PAUSE_MS): Boolean {
    val paused = androidx.compose.runtime.remember(key) { androidx.compose.runtime.mutableStateOf(false) }
    androidx.compose.runtime.LaunchedEffect(key) {
        kotlinx.coroutines.delay(ms)
        paused.value = true
    }
    return paused.value
}
