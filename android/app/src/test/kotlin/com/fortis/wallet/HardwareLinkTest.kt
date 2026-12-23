package com.fortis.wallet

import com.fortis.wallet.data.WalletConfig
import java.io.Closeable
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HardwareLinkTest {
    private fun wallet(id: String, chain: String, watchOnly: Boolean, hardware: Boolean = false) =
        WalletConfig(id, id, chain, "mainnet", watchOnly = watchOnly, hardware = hardware)

    private val bitbox = wallet("bitbox", "btc", watchOnly = true, hardware = true)
    private val xbt = wallet("xbt", "xbt", watchOnly = false)
    private val watch = wallet("watch", "btc", watchOnly = true)
    private val software = wallet("software", "btc", watchOnly = false)

    @Test fun aBitcoinLinkOpensInTheBitBoxWalletNotAnXbtOne() {
        assertEquals(bitbox, onChainSendWallet(listOf(watch, xbt, bitbox), selectedId = "xbt"))
        assertEquals(bitbox, onChainSendWallet(listOf(bitbox), selectedId = null))
        assertNull(onChainSendWallet(listOf(watch), selectedId = "watch"))
    }

    @Test fun theSelectedWalletComesFirstThenASoftwareOne() {
        assertEquals(bitbox, onChainSendWallet(listOf(software, bitbox), selectedId = "bitbox"))
        assertEquals(software, onChainSendWallet(listOf(bitbox, software), selectedId = null))
    }

    @Test fun cancellingWhilePreparingNeverOpensTheDevice() = runBlocking {
        var cancelled = false
        var opened = false
        val result = runUnlessCancelled(
            cancelled = { cancelled },
            prepare = { cancelled = true },
            open = { opened = true; Closeable {} },
            use = { _, _ -> "signed" },
        )
        assertNull(result)
        assertEquals(false, opened)
    }

    @Test fun aCancelAfterSigningDropsTheResultAndClosesTheLink() = runBlocking {
        var cancelled = false
        var closed = false
        val result = runUnlessCancelled(
            cancelled = { cancelled },
            prepare = {},
            open = { Closeable { closed = true } },
            use = { _, _ -> cancelled = true; "signed" },
        )
        assertNull(result)
        assertEquals(true, closed)
    }
}
