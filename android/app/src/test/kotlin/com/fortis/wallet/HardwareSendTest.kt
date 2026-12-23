package com.fortis.wallet

import com.fortis.wallet.data.WalletConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HardwareSendTest {
    private fun wallet(chain: String, watchOnly: Boolean, hardware: Boolean) =
        WalletConfig("id", "w", chain, "mainnet", watchOnly = watchOnly, hardware = hardware)

    private val btcHardware = wallet("btc", watchOnly = true, hardware = true)
    private val btcSoftware = wallet("btc", watchOnly = false, hardware = false)

    @Test fun hardwareWalletsOnEitherChainSignWithABitBox() {
        assertTrue(canSignWithBitBox(btcHardware))
        assertTrue(canSignWithBitBox(wallet("xbt", watchOnly = true, hardware = true)))
        assertFalse(canSignWithBitBox(wallet("btc", watchOnly = true, hardware = false)))
        assertFalse(canSignWithBitBox(btcSoftware))
    }

    @Test fun aPhoneWithNoLockDoesNotAskForIdentityBeforeABitBoxSend() {
        assertFalse(sendNeedsAuth(btcHardware, noLock = true))
        assertTrue(sendNeedsAuth(btcHardware, noLock = false))
        assertTrue(sendNeedsAuth(btcSoftware, noLock = false))
        assertTrue(sendNeedsAuth(btcSoftware, noLock = true))
    }

    @Test fun theOtherChainWarningOnlySuggestsSplitWhereSplitExists() {
        assertEquals(R.string.wallet_key_exposed_cross, crossExposureWarning(btcSoftware))
        assertEquals(R.string.wallet_key_exposed_cross_bitbox, crossExposureWarning(btcHardware))
        assertEquals(R.string.wallet_key_exposed_cross_bitbox, crossExposureWarning(wallet("xbt", watchOnly = true, hardware = true)))
        assertEquals(R.string.wallet_key_exposed_cross_watch, crossExposureWarning(wallet("btc", watchOnly = true, hardware = false)))
    }

    @Test fun theXbtTwinIsTheWalletWithTheSameAccountKeyWhateverItIsCalled() {
        fun key(id: String, chain: String, xpub: String) = WalletConfig(id, id, chain, "mainnet", watchOnly = true, xpub = xpub)
        val btc = key("BitBox", "btc", "zpubA")
        val renamed = key("Cold XBT", "xbt", "zpubA")
        assertEquals(renamed, twinWallet(listOf(btc, key("BitBox", "xbt", "zpubB"), renamed), btc))
        assertNull(twinWallet(listOf(btc, key("BitBox", "xbt", "zpubB"), key("copy", "btc", "zpubA")), btc))
    }
}
