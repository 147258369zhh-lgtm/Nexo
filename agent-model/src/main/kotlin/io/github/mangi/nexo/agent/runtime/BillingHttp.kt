package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.capability.CapabilityHttpSession
import io.github.mangi.nexo.agent.model.AgentHttpClient
import io.github.zhh_lgtm.nexo.run.RunExecutionScope
import io.github.zhh_lgtm.nexo.run.RunStopSignal
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.HttpUrl
import okhttp3.Request

internal fun String.isBillingDomain(domain: String): Boolean =
    this == domain || endsWith(".$domain")

internal class BillingHttp(private val maxBytes: Long, timeoutSeconds: Long) {
    data class Reply(val code: Int, val body: String?)

    private val client by lazy {
        AgentHttpClient.client.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .callTimeout(timeoutSeconds, TimeUnit.SECONDS)
            .build()
    }

    suspend fun get(url: HttpUrl, bearerToken: String?): Reply {
        currentCoroutineContext().ensureActive()
        RunExecutionScope.current()?.throwIfStopped()
        val request = try {
            Request.Builder().url(url).header("Accept", "application/json").apply {
                if (!bearerToken.isNullOrBlank()) header("Authorization", "Bearer $bearerToken")
            }.get().build()
        } catch (_: IllegalArgumentException) {
            return Reply(0, null)
        }
        return try {
            CapabilityHttpSession(client).use { session ->
                session.executeSuspending(request) { response ->
                    val body = if (response.isSuccessful) {
                        val source = response.body.source()
                        if (source.request(maxBytes + 1)) null else source.readUtf8()
                    } else null
                    Reply(response.code, body)
                }
            }
        } catch (failure: IOException) {
            if (failure is RunStopSignal) throw failure
            currentCoroutineContext().ensureActive()
            RunExecutionScope.current()?.throwIfStopped()
            Reply(0, null)
        }
    }
}
