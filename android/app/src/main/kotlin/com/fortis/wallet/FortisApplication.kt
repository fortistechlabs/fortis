package com.fortis.wallet

import android.app.Application
import android.content.Context
import com.fortis.wallet.data.ChainWatch
import com.fortis.wallet.data.EdgeChainWatch
import com.fortis.wallet.data.InstallToken
import com.fortis.wallet.ui.localeWrap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.net.Proxy
import java.util.concurrent.TimeUnit

class FortisApplication : Application() {
    override fun attachBaseContext(base: Context) = super.attachBaseContext(localeWrap(base))

    override fun onCreate() {
        super.onCreate()
        CrashReporter.install()
        com.fortis.wallet.data.KeyTrace.init(this)
        com.fortis.wallet.lightning.LightningPush.createChannel(this)
    }

    /** Process-wide work that outlives any screen. */
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(60, TimeUnit.SECONDS)
            .build()
    }

    /** The only `LockStore` (timelocks) over the `fortis_locks` DataStore: never build a second one. */
    val lockStore: com.fortis.wallet.lock.LockStore by lazy { com.fortis.wallet.lock.LockStore(this) }

    private val installToken by lazy { InstallToken(this) }

    /** The install's edge token, minted on first use. */
    suspend fun edgeToken(client: OkHttpClient = http): String = installToken.get(client, HOSTED_EDGE)

    /** Chain reads for timelocks (the edge). */
    val chainWatch: ChainWatch by lazy { EdgeChainWatch(http, { edgeToken() }, HOSTED_EDGE) }
}
