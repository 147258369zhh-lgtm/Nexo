package io.github.mangi.nexo.agent.plugin2

import io.github.mangi.nexo.agent.network.NexoHttpClient
import io.github.zhh_lgtm.nexo.run.RunExecutionScope
import io.github.mangi.nexo.agent.web.WebHttpResponse
import io.github.mangi.nexo.agent.web.WebHttpTransport
import java.net.Proxy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import okhttp3.Dns
import okhttp3.HttpUrl

object Plugin2HttpsResource {
    private val client by lazy {
        NexoHttpClient.base.newBuilder()
            .proxy(Proxy.NO_PROXY)
            .dns(object : Dns {
                override fun lookup(hostname: String) = Plugin2ResourceValidation.requirePublicAddresses(Dns.SYSTEM.lookup(hostname))
            })
            .build()
    }

    suspend fun get(url: HttpUrl): WebHttpResponse =
        runInterruptible(Dispatchers.IO + (RunExecutionScope.current() ?: kotlin.coroutines.EmptyCoroutineContext)) {
            WebHttpTransport(client).use {
                it.request(
                    rawUrl = url.toString(),
                    headers = mapOf("Accept" to "image/png,image/jpeg,image/webp"),
                    maxBytes = Plugin2ResourceValidation.MAX_BYTES,
                    followRedirects = false,
                )
            }
        }
}
