package io.nekohasekai.sagernet.bg.proto

import io.nekohasekai.sagernet.BuildConfig
import io.nekohasekai.sagernet.bg.GuardedProcessPool
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.fmt.buildConfig
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.runOnDefaultDispatcher
import io.nekohasekai.sagernet.ktx.tryResume
import io.nekohasekai.sagernet.ktx.tryResumeWithException
import kotlinx.coroutines.delay
import libcore.Libcore
import moe.matsuri.nb4a.net.LocalResolverImpl
import kotlin.coroutines.suspendCoroutine

class TestInstance(profile: ProxyEntity, val link: String, private val timeout: Int) :
    BoxInstance(profile) {

    data class Result(val latencyMs: Int, val exitLookupJson: String?)

    suspend fun doTest(): Result {
        return suspendCoroutine { c ->
            processes = GuardedProcessPool {
                Logs.w(it)
                c.tryResumeWithException(it)
            }
            runOnDefaultDispatcher {
                use {
                    try {
                        init()
                        launch()
                        if (processes.processCount > 0) {
                            // wait for plugin start
                            delay(500)
                        }
                        // Three independent complete HTTP request/response round trips through
                        // this profile's sing-box instance. Only successful real measurements
                        // enter the median; no cached or synthetic values are used.
                        val samples = IntArray(3)
                        for (index in samples.indices) {
                            samples[index] = Libcore.urlTest(box, link, timeout)
                            if (samples[index] <= 0) throw IllegalStateException("invalid HTTP RTT")
                        }
                        samples.sort()
                        val geo = try {
                            Libcore.proxyHttpGet(box, "https://ipwho.is/", timeout)
                        } catch (_: Exception) {
                            null
                        }
                        c.tryResume(Result(samples[1], geo))
                    } catch (e: Exception) {
                        c.tryResumeWithException(e)
                    }
                }
            }
        }
    }

    override fun buildConfig() {
        config = buildConfig(profile, true)
    }

    override suspend fun loadConfig() {
        // don't call destroyAllJsi here
        if (BuildConfig.DEBUG) Logs.d(config.config)
        box = Libcore.newSingBoxInstance(config.config, LocalResolverImpl)
    }

}
