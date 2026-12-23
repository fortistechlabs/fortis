package com.fortis.wallet

import com.fortis.wallet.data.WalletConfig
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HardwareSendTest {
    private fun wallet(chain: String, watchOnly: Boolean, hardware: Boolean) =
        WalletConfig("id", "w", chain, "mainnet", watchOnly = watchOnly, hardware = hardware)

    private val btcHardware = wallet("btc", watchOnly = true, hardware = true)
    private val btcSoftware = wallet("btc", watchOnly = false, hardware = false)

    @Test fun onlyBtcHardwareWalletsSignWithABitBox() {
        assertTrue(canSignWithBitBox(btcHardware))
        assertFalse(canSignWithBitBox(wallet("xbt", watchOnly = true, hardware = true)))
        assertFalse(canSignWithBitBox(wallet("btc", watchOnly = true, hardware = false)))
        assertFalse(canSignWithBitBox(btcSoftware))
    }

    @Test fun aPhoneWithNoLockDoesNotAskForIdentityBeforeABitBoxSend() {
        assertFalse(sendNeedsAuth(btcHardware, noLock = true))
        assertTrue(sendNeedsAuth(btcHardware, noLock = false))
        assertTrue(sendNeedsAuth(btcSoftware, noLock = false))
        assertTrue(sendNeedsAuth(btcSoftware, noLock = true))
    }
}
