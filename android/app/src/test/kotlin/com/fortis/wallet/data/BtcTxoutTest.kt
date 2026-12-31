package com.fortis.wallet.data

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.net.ServerSocket
import kotlin.concurrent.thread

/** A BTC output counts as unspent only when the server says so. */
class BtcTxoutTest {
    /** The output as read from a server whose outspend reply is [outspend]. */
    private fun txout(outspend: String, strict: Boolean = false): TxOutInfo? = ServerSocket(0).use { ss ->
        thread(isDaemon = true) {
            runCatching {
                while (true) ss.accept().use { s ->
                    val r = s.getInputStream().bufferedReader()
                    val path = r.readLine().split(" ")[1]
                    while (r.readLine()?.isNotEmpty() == true) { /* headers */ }
                    val body = if ("/outspend/" in path) outspend
                    else """{"status":{"confirmed":false},"vout":[{"value":700,"scriptpubkey":"0014ab"}]}"""
                    s.getOutputStream().write(
                        "HTTP/1.1 200 OK\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body".toByteArray(),
                    )
                }
            }
        }
        val watch = EdgeChainWatch(OkHttpClient(), { "t" }, "http://127.0.0.1:${ss.localPort}")
        runBlocking { if (strict) watch.txoutOrThrow("btc", "aa", 0) else watch.txout("btc", "aa", 0) }
    }

    @Test fun anExplicitFalseIsUnspent() = assertEquals(TxOutInfo(700, "0014ab", 0), txout("""{"spent":false}"""))

    @Test fun spentIsSpent() = assertNull(txout("""{"spent":true}"""))

    @Test fun aReplyWithoutTheFieldIsNotUnspent() {
        assertNull(txout("{}"))
        assertNull(txout("""{"spent":null}"""))
        assertNull(txout("""{"spent":"false"}"""))
    }

    @Test fun theStrictLookupThrowsOnAReplyWithoutTheField() {
        assertEquals(TxOutInfo(700, "0014ab", 0), txout("""{"spent":false}""", strict = true))
        assertNull(txout("""{"spent":true}""", strict = true))
        for (reply in listOf("{}", """{"spent":null}""", """{"spent":"false"}""")) {
            assertThrows(reply, IllegalStateException::class.java) { txout(reply, strict = true) }
        }
    }
}
