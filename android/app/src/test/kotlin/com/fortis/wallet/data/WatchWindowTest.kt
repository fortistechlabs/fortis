package com.fortis.wallet.data

import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Test
import uniffi.wallet_ffi.AddressInfo
import uniffi.wallet_ffi.WalletViewInterface
import java.lang.reflect.Proxy

/** The per-address scan (an own server, or the public fallback) reaches the wallet's counter plus the
 *  gap, so a claim that paid an address far past the used ones shows in the wallet it paid. */
class WatchWindowTest {
    /** Address "a<branch>x<index>" at each index; nothing else is asked of it. */
    private val view = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(WalletViewInterface::class.java)) { _, m, args ->
        check(m.name.startsWith("addressAt")) { "unexpected ${m.name}" }
        AddressInfo("a${args[0]}x${args[1]}", "0014")
    } as WalletViewInterface

    /** An Esplora server whose only used address is [used], holding one 5000 sat coin. */
    private fun server(used: String) = OkHttpClient.Builder().addInterceptor { chain ->
        val path = chain.request().url.encodedPath
        val body = when {
            path == "/blocks/tip/height" -> "100"
            path == "/address/$used/txs" ->
                """[{"txid":"cc","vin":[],"vout":[{"scriptpubkey_address":"$used","value":5000}],"status":{"confirmed":true,"block_height":90}}]"""
            path == "/address/$used/utxo" -> """[{"txid":"cc","vout":0,"value":5000,"status":{"confirmed":true,"block_height":90}}]"""
            else -> "[]"
        }
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .body(body.toResponseBody("application/json".toMediaType())).build()
    }.build()

    private fun coins(used: String, counters: Pair<Int, Int>) = runBlocking {
        EsploraBackend(server(used), "http://node", view, { counters }).utxos(1u).map { it.derivationIndex }
    }

    @Test fun aCoinJustBelowTheReceiveCounterIsFound() = assertEquals(listOf(40u), coins("a0x40", 41 to 0))

    @Test fun aCoinWithinTheGapPastTheCounterIsFound() = assertEquals(listOf(60u), coins("a0x60", 41 to 0))

    @Test fun theChangeBranchReachesItsOwnCounter() = assertEquals(listOf(40u), coins("a1x40", 0 to 41))

    @Test fun aFreshWalletStillStopsAtTheGap() {
        assertEquals(listOf(19u), coins("a0x19", 0 to 0))
        assertEquals(emptyList<UInt>(), coins("a0x20", 0 to 0))
    }
}
