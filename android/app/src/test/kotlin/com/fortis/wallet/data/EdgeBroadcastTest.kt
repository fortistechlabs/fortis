package com.fortis.wallet.data

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ServerSocket
import kotlin.concurrent.thread

/** What a failed broadcast says: the node's refusal, or no answer from it. */
class EdgeBroadcastTest {
    /** What broadcasting throws when the server answers [code] with [body]. */
    private fun failure(code: Int, body: String): Throwable = ServerSocket(0).use { ss ->
        thread(isDaemon = true) {
            runCatching {
                ss.accept().use { s ->
                    val r = s.getInputStream().bufferedReader()
                    while (r.readLine()?.isNotEmpty() == true) { /* headers */ }
                    repeat(4) { r.read() } // the posted "beef"
                    s.getOutputStream().write(
                        "HTTP/1.1 $code X\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body".toByteArray(),
                    )
                }
            }
        }
        val watch = EdgeChainWatch(OkHttpClient(), { "t" }, "http://127.0.0.1:${ss.localPort}")
        runCatching { runBlocking { watch.broadcast("xbt", "beef") } }.exceptionOrNull()!!
    }

    @Test fun aRefusalShowsTheErrorFieldNotTheJson() {
        val e = failure(400, """{"error":"node rejected the transaction: dust"}""")
        assertTrue("$e", e is BroadcastRefused)
        assertEquals("node rejected the transaction: dust", e.message)
    }

    @Test fun aPlainTextRefusalIsShownAsIs() {
        val e = failure(400, "bad-txns-inputs-missingorspent")
        assertTrue("$e", e is BroadcastRefused)
        assertEquals("bad-txns-inputs-missingorspent", e.message)
    }

    @Test fun anEmptyRefusalStillSaysSomething() {
        for (body in listOf("", "{}", """{"error":""}""")) {
            assertEquals("the xbt node rejected the transaction (400)", failure(400, body).message)
        }
    }

    @Test fun aBusyOrBrokenServerIsNotARefusal() {
        for (code in listOf(429, 500, 502, 503)) {
            val e = failure(code, """{"error":"rate limit exceeded"}""")
            assertFalse("$code: $e", e is BroadcastRefused)
            assertEquals("rate limit exceeded", e.message)
            assertTrue("$code: $e", e is BroadcastUnanswered)
        }
    }

    @Test fun anUnpaidServiceFeeKeepsItsWordsButIsNotARefusal() {
        val e = failure(402, """{"error":"transaction must pay the service fee: at least 400 sat to bc1q"}""")
        assertTrue("$e", e is BroadcastUnpaid)
        assertEquals("transaction must pay the service fee: at least 400 sat to bc1q", e.message)
    }

    @Test fun onlyTheNodes400IsARefusal() {
        for (code in listOf(401, 402, 403, 404, 413)) assertFalse("$code", failure(code, "no") is BroadcastRefused)
    }
}
