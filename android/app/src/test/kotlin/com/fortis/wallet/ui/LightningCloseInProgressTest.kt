package com.fortis.wallet.ui

import com.fortis.wallet.lightning.LnState
import com.fortis.wallet.ui.screens.lightningCloseInProgress
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.wallet_ffi.LnBalances
import uniffi.wallet_ffi.LnChannelState

/** Found live 2026-11-30: after Confirm the close button looked untouched while the close waited for its confirmation. */
class LightningCloseInProgressTest {
    private fun ready(channel: LnChannelState, ln: ULong = 0uL, transit: ULong = 0uL, close: ULong = 0uL) =
        LnState.Ready(LnBalances(ln, transit, close, 0uL, 0uL, 0uL), channel)

    @Test
    fun anOpenChannelNotBeingClosedLeavesTheButtonAlone() {
        assertFalse(lightningCloseInProgress(ready(LnChannelState.READY, ln = 795_417uL), requestRunning = false))
        assertFalse(lightningCloseInProgress(null, requestRunning = false))
    }

    @Test
    fun whileTheRequestRunsTheButtonSaysClosing() {
        assertTrue(lightningCloseInProgress(ready(LnChannelState.READY, ln = 795_417uL), requestRunning = true))
    }

    @Test
    fun afterTheRequestItStillSaysClosingUntilTheCloseIsConfirmed() {
        assertTrue(lightningCloseInProgress(ready(LnChannelState.CLOSING), requestRunning = false))
        assertTrue(lightningCloseInProgress(ready(LnChannelState.NONE, close = 795_417uL), requestRunning = false))
    }

    @Test
    fun coinsWaitingForTheirSweepAreNotAClose() {
        // No channel, just coins in the node: the button is how they are swept, so it stays pressable.
        assertFalse(lightningCloseInProgress(ready(LnChannelState.NONE, transit = 2_000uL), requestRunning = false))
    }
}
