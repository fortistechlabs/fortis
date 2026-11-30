package com.fortis.wallet.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import com.fortis.wallet.R
import com.fortis.wallet.WalletViewModel
import com.fortis.wallet.data.HistoryEntry
import com.fortis.wallet.homeBalance
import com.fortis.wallet.lightning.LnState
import com.fortis.wallet.ui.Field
import com.fortis.wallet.ui.displaySatFromMsat
import com.fortis.wallet.ui.theme.Fx
import com.fortis.wallet.ui.theme.FxType
import com.fortis.wallet.ui.theme.caps
import uniffi.wallet_ffi.LnDirection
import uniffi.wallet_ffi.LnPayment
import uniffi.wallet_ffi.LnPaymentStatus

typealias TxRow = HistoryEntry

data class HistoryRow(
    val id: String,
    val lightning: Boolean,
    val send: Boolean,
    val amountSat: Long,
    val feeSat: Long,
    val description: String,
    val time: Long,
    val confirmations: Long = 0L,
    val internal: Boolean = false,
    val pending: Boolean = false,
    val failed: Boolean = false,
    /** A Lightning payment received or sent by the Fortis account (held by Fortis), not the channel. */
    val viaFortis: Boolean = false,
    /** Extra note for the row (a string resource), or 0. */
    val noteRes: Int = 0,
    /** In a ledger (the Lightning wallet): what this row changed the wallet's balance by, fees
     *  included (the amount shown is this); null where there is no ledger. */
    val netSat: Long? = null,
    /** A move on-chain: what arrived in the destination wallet, once known. */
    val arrivedSat: Long? = null,
    /** An on-chain receive that a move from the Lightning wallet delivered. */
    val fromLightning: Boolean = false,
    /** This transaction put coins in a timelock until this unix time. */
    val lockedUntil: Long? = null,
    /** [lockedUntil]'s lock has since been opened. */
    val lockOpened: Boolean = false,
    /** This receive is a timelock opened: its coins came back from the lock script. */
    val fromLock: Boolean = false,
    /** Of [feeSat]: the transfer fee paid to Fortis (the rest is the network fee). */
    val transferFeeSat: Long = 0L,
    /** A move out whose Fortis share could not be paid and was waived. */
    val shareWaived: Boolean = false,
    /** The on-chain transaction this row can be opened as in the explorer (a Lightning row: a channel's funding). */
    val explorerTxid: String? = null,
    /** How many of this row's amounts were rounded UP to a whole sat for display (sub-sat msat values). */
    val roundedUp: Int = 0,
) {
    /** A real payment or transaction id (worth showing and copying), not one made up here to
     *  tell rows apart (a move on-chain, an account entry without a payment). */
    val hasRealId: Boolean get() = !id.startsWith(LOCAL_ID_MOVE) && !id.startsWith(LOCAL_ID_FORTIS)
}

/** Row ids made up by the app, never shown. */
const val LOCAL_ID_MOVE = "move-"
const val LOCAL_ID_FORTIS = "fortis-"

/**
 * The balance after each row of a ledger (rows newest first), worked back from [currentSat],
 * and what is left over before the oldest row. A complete ledger starts from 0, so anything
 * else is money the rows don't account for: shown, never hidden.
 */
fun ledgerBalances(rows: List<HistoryRow>, currentSat: Long): Pair<Map<String, Long>, Long> {
    val after = HashMap<String, Long>()
    var bal = currentSat
    for (r in rows) {
        val net = r.netSat ?: continue
        after[r.id] = bal
        bal -= net
    }
    return after to bal
}

/**
 * What [ledgerBalances] may leave over without it being missing money: rows show sub-sat amounts
 * rounded UP while the balance is rounded DOWN, so the rows can add up to a few sats more than the
 * balance. Each rounded-up amount can explain at most 1 sat, never a positive leftover.
 */
fun roundingSlackSat(rows: List<HistoryRow>): Long = rows.sumOf { it.roundedUp }.toLong()

/** True when [leftover] (from [ledgerBalances]) is more than display rounding explains. */
fun isUnaccounted(rows: List<HistoryRow>, leftover: Long): Boolean =
    leftover > 0L || leftover < -roundingSlackSat(rows)

/** The most a channel opening fee can come to (the gap the history explains as the held fee). */
const val MAX_OPEN_FEE_SAT = 2_000L

/**
 * While a move into Lightning is pending its entry is net of the ESTIMATED channel opening fee,
 * which the node only takes when the channel opens: until then the wallet holds that much more
 * than the entries say. Shows it as its own entry (pending, just after the move) so the history
 * adds up; once the channel is open the entry goes and the move is settled against the real fee.
 */
fun withPendingOpenFee(rows: List<HistoryRow>, totalSat: Long, transferPending: Boolean): List<HistoryRow> {
    if (!transferPending) return rows
    val held = ledgerBalances(rows, totalSat).second
    if (held !in 1..MAX_OPEN_FEE_SAT) return rows
    val move = rows.firstOrNull { it.noteRes == R.string.history_moved_in } ?: return rows
    val entry = HistoryRow(
        id = "${LOCAL_ID_MOVE}open-fee-${move.time}", lightning = true, send = false, amountSat = held, feeSat = 0L,
        description = move.description, time = move.time + 1, confirmations = 0L, pending = true,
        noteRes = R.string.history_open_fee_held, netSat = held,
    )
    return (rows + entry).sortedByDescending { it.time }
}

/**
 * The Lightning wallet's whole history in time order: its channel's payments and the
 * Fortis account's, as one list. Moving the account's balance into the channel is one
 * wallet's money changing place, not a payment: neither side of it is listed (only a
 * fee it cost). Moves recorded before the LSP stored their payment are matched by
 * amount and time.
 */
fun mergeLightningHistory(
    ln: List<LnPayment>,
    account: List<com.fortis.wallet.lightning.AccountEntry>,
    moves: List<com.fortis.wallet.lightning.LnMove> = emptyList(),
    topUps: Set<String> = emptySet(),
): List<HistoryRow> {
    // An offer paid from the channel first moves money to the Fortis balance (an invoice the phone paid,
    // by id). The three legs (out of the channel, into the balance, the payment) are ONE record: the
    // payment's, with what the move cost added to its fee. A move with no payment after it keeps its fee as a row.
    val sentFromFortis = account.filter { it.kind == "sent" && it.paymentHash !in topUps }.sortedBy { it.atSecs }.toMutableList()
    val foldedInto = HashMap<com.fortis.wallet.lightning.AccountEntry, ULong>()
    val topUpFees = ArrayList<HistoryRow>()
    for (p in ln.filter { it.id in topUps && it.feeMsat > 0uL }.sortedBy { it.timestamp }) {
        val t = p.timestamp.toLong()
        val pay = sentFromFortis.firstOrNull { it.atSecs >= t && it.atSecs <= t + TOP_UP_PAYMENT_SECS }
        if (pay != null) {
            sentFromFortis.remove(pay)
            foldedInto[pay] = p.feeMsat
        } else {
            val fee = displaySatFromMsat(p.feeMsat)
            topUpFees += HistoryRow(
                id = "topupfee:${p.id}", lightning = true, send = true, amountSat = -fee, feeSat = 0L,
                description = "", time = t, confirmations = 6L,
                noteRes = com.fortis.wallet.R.string.history_topup_fee, netSat = -fee,
            )
        }
    }
    val accountFolded = account.filterNot { it.paymentHash in topUps }.map { e ->
        val fee = foldedInto[e]
        if (fee == null) e else e.copy(amountMsat = e.amountMsat - fee.toLong(), feeMsat = e.feeMsat + fee.toLong())
    }
    val foldedIds = foldedInto.keys.mapNotNull { it.paymentHash }.toSet()
    val folded = moves.mapNotNull { it.feePaymentId }.toSet()
    val openRows = moves.filter { it.kind == "open" && it.txid != null }.map { m ->
        HistoryRow(
            id = m.txid!!, lightning = true, send = false, amountSat = 0L, feeSat = 0L,
            description = "", time = m.atSecs, confirmations = 6L,
            noteRes = com.fortis.wallet.R.string.history_channel_open, netSat = null,
            explorerTxid = m.txid,
        )
    }
    // Money a close left in the node's coins is out of the balance already (the close row took it out, and the balance
    // leaves out what is on its way): the sweep of it a block later takes nothing more out. Found live 2026-11-30: it
    // was taken out twice, 144,269 sat "not accounted for". A sweep after a move in is the leftover of an open: that
    // money is in the balance until it is swept, so it counts.
    val ordered = moves.filter { it.kind != "open" }.sortedBy { it.atSecs }
    fun sweepsAClose(m: com.fortis.wallet.lightning.LnMove): Boolean =
        m.kind == "sweep" && ordered.lastOrNull { it.atSecs <= m.atSecs && it !== m && it.kind != "sweep" }?.kind == "close"
    val moveRows = moves.filter { it.kind != "open" }.map { m ->
        val into = m.kind == "in"
        HistoryRow(
            id = "$LOCAL_ID_MOVE${m.atSecs}",
            lightning = true,
            send = !into,
            amountSat = if (into) m.amountSat else -m.amountSat,
            feeSat = m.feeSat,
            description = m.toWallet,
            time = m.atSecs,
            confirmations = 6L,
            noteRes = when (m.kind) {
                "in" -> com.fortis.wallet.R.string.history_moved_in
                "close" -> com.fortis.wallet.R.string.history_moved_onchain_closed
                "sweep" -> com.fortis.wallet.R.string.history_swept_change
                else -> com.fortis.wallet.R.string.history_moved_onchain
            },
            netSat = if (sweepsAClose(m)) 0L else if (into) m.amountSat else -m.amountSat,
            arrivedSat = if (!into && m.txid != null) m.payoutSat else null,
            transferFeeSat = ln.firstOrNull { it.id == m.feePaymentId }?.let { displaySatFromMsat(it.amountMsat) } ?: 0L,
            shareWaived = m.feePaymentId == com.fortis.wallet.SHARE_WAIVED,
        )
    }
    val inner = mergeLightningHistoryInner(ln.filterNot { it.id in folded || it.id in topUps }, accountFolded).map { r ->
        if (r.id in foldedIds) r.copy(noteRes = com.fortis.wallet.R.string.history_offer_via_fortis) else r
    }
    return (inner + moveRows + openRows + topUpFees).sortedByDescending { it.time }
}

private fun mergeLightningHistoryInner(
    ln: List<LnPayment>,
    account: List<com.fortis.wallet.lightning.AccountEntry>,
): List<HistoryRow> {
    val moves = account.filter { it.kind == "converted" }
    val movedIds = moves.mapNotNull { it.paymentHash }.toSet()
    val unmatched = moves.filter { it.paymentHash == null }.toMutableList()
    val channel = mergeHistory(emptyList(), ln).map { r ->
        // A send's fee leaves the wallet too: the amount shown is the whole of it.
        val net = when {
            r.failed -> 0L
            r.send -> r.amountSat - r.feeSat
            else -> r.amountSat
        }
        r.copy(amountSat = if (r.send && !r.failed) net else r.amountSat, netSat = net)
    }.filterNot { row ->
        if (row.id in movedIds) return@filterNot true
        if (row.send) return@filterNot false
        val m = unmatched.firstOrNull { c ->
            -c.amountMsat / 1_000 == row.amountSat && kotlin.math.abs(c.atSecs - row.time) <= MOVE_MATCH_SECS
        }
        if (m != null) {
            unmatched.remove(m)
            true
        } else {
            false
        }
    }
    val fortis = account.mapIndexedNotNull { i, e ->
        val id = e.paymentHash ?: "$LOCAL_ID_FORTIS${e.atSecs}-$i"
        when (e.kind) {
            "received", "sent", "withdrawn", "internal" -> HistoryRow(
                id = id,
                lightning = true,
                send = e.amountMsat < 0,
                amountSat = e.amountMsat / 1_000,
                feeSat = e.feeMsat / 1_000,
                description = "",
                time = e.atSecs,
                confirmations = 6L,
                viaFortis = true,
                noteRes = if (e.kind == "withdrawn") com.fortis.wallet.R.string.ln_account_withdrawn else 0,
                netSat = e.amountMsat / 1_000,
            )
            // Only what the move cost is a payment: the fee for the channel it opened.
            "converted" -> if (e.feeMsat >= 1_000) HistoryRow(
                id = id,
                lightning = true,
                send = true,
                amountSat = -(e.feeMsat / 1_000),
                feeSat = 0L,
                description = "",
                time = e.atSecs,
                confirmations = 6L,
                viaFortis = true,
                noteRes = com.fortis.wallet.R.string.history_move_fee,
                netSat = -(e.feeMsat / 1_000),
            ) else null
            else -> null
        }
    }
    return (channel + fortis).sortedByDescending { it.time }
}

/** How long after a move to the Fortis balance its offer payment may be recorded (s), to be one record. */
private const val TOP_UP_PAYMENT_SECS = 900L

/** How far apart (s) a move's ledger entry and its channel payment may be, to be paired. */
private const val MOVE_MATCH_SECS = 120L

fun mergeHistory(onchain: List<TxRow>, ln: List<LnPayment>): List<HistoryRow> {
    val rows = ArrayList<HistoryRow>(onchain.size + ln.size)
    for (h in onchain) {
        rows += HistoryRow(
            id = h.txid,
            lightning = false,
            send = h.send,
            // A send's amount is the whole of what left the wallet, fee included (as for Lightning rows).
            amountSat = if (h.send) h.amountSat - h.feeSat else h.amountSat,
            feeSat = h.feeSat,
            description = "",
            time = h.time,
            confirmations = h.confirmations,
            internal = h.internal,
            pending = h.confirmations < 1L,
            failed = false,
            netSat = if (h.send) h.amountSat - h.feeSat else h.amountSat,
        )
    }
    for (p in ln) {
        val isSend = p.direction == LnDirection.OUT
        val rawSat = displaySatFromMsat(p.amountMsat)
        val signedSat = if (isSend) -rawSat else rawSat
        val feeSat = displaySatFromMsat(p.feeMsat)
        val rounded = (if (p.amountMsat % 1_000uL != 0uL) 1 else 0) + (if (p.feeMsat % 1_000uL != 0uL) 1 else 0)
        rows += HistoryRow(
            id = p.id,
            lightning = true,
            send = isSend,
            amountSat = signedSat,
            feeSat = feeSat,
            description = p.description,
            time = p.timestamp.toLong(),
            confirmations = if (p.status == LnPaymentStatus.SUCCEEDED) 6L else 0L,
            internal = false,
            pending = p.status == LnPaymentStatus.PENDING,
            failed = p.status == LnPaymentStatus.FAILED,
            roundedUp = rounded,
        )
    }
    return rows.sortedByDescending { it.time }
}
