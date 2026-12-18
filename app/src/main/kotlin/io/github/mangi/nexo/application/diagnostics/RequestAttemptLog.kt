package io.github.mangi.nexo.application.diagnostics

import android.content.Context
import io.github.mangi.nexo.agent.model.AgentModelFailure
import io.github.mangi.nexo.agent.model.ProviderEvent
import io.github.mangi.nexo.agent.runtime.AgentAppContext
import io.github.mangi.nexo.agent.runtime.AgentTokenUsage
import io.github.mangi.nexo.agent.runtime.mergeCumulative
import java.io.File
import java.security.MessageDigest
import java.time.Instant
import java.util.concurrent.CancellationException

/** Typed request telemetry only. Keep provider-controlled strings out of the report. */
internal class RequestAttemptLog(
    requestId: String, provider: String, model: String,
    private val sink: (String) -> Unit = { line -> AgentAppContext.resolve()?.let { append(it, line) } },
) {
    private val request = tag(requestId)
    private val configuredRoute = tag(provider)
    private val configuredModel = tag(model)
    private var attempt = 0
    private var headers: ProviderEvent.ResponseHeaders? = null
    private var usage = AgentTokenUsage()
    private var started = false

    fun event(event: ProviderEvent) {
        when (event) {
            ProviderEvent.RequestStarted -> {
                if (started) record("NEXT_TRANSPORT")
                attempt++
                started = true
            }
            is ProviderEvent.ResponseHeaders -> headers = event
            is ProviderEvent.Usage -> usage = usage.mergeCumulative(event.usage)
            else -> Unit
        }
    }

    fun finish(failure: Throwable?) {
        val code = when (failure) {
            null -> "RESPONSE"
            is CancellationException -> "CANCELLED"
            is AgentModelFailure -> failure.code.takeIf { it in errors || it.matches(Regex("HTTP_[1-5][0-9]{2}")) } ?: "MODEL_ERROR"
            else -> "INTERRUPTED"
        }
        if (!started) attempt++
        record(code)
    }

    private fun record(reason: String) {
        val h = headers
        runCatching {
            sink(buildString {
                append(System.currentTimeMillis()).append("  req=").append(request).append(" #").append(attempt)
                append(" route=").append(h?.upstreamProvider?.let(::tag) ?: configuredRoute)
                append(" model=").append(h?.upstreamModel?.let(::tag) ?: configuredModel)
                h?.upstreamAccount?.let { append(" account=").append(tag(it)) }
                h?.httpCode?.takeIf { it in 100..599 }?.let { append(" HTTP=").append(it) }
                append(" in=").append(usage.inputTokens ?: "?").append(" out=").append(usage.outputTokens ?: "?")
                val cost = usage.upstreamCost?.takeIf { it >= 0 && it.isFinite() }
                append(" reported=").append(cost ?: "?")
                usage.upstreamCurrency?.takeIf { it in setOf("USD", "CNY", "EUR", "JPY") }?.let { append(" ").append(it) }
                append(" ").append(reason)
            })
        }
        started = false
        headers = null
        usage = AgentTokenUsage()
    }

    companion object {
        private val errors = setOf("STREAM_INCOMPLETE", "MODEL_EMPTY_RESPONSE", "MODEL_CONNECTION_FAILED",
            "MODEL_TIMEOUT", "CONTEXT_OVERFLOW", "RATE_LIMITED", "MODEL_QUOTA_EXHAUSTED", "MODEL_CANCELLED")
        private fun tag(raw: String): String = MessageDigest.getInstance("SHA-256")
            .digest(raw.toByteArray()).take(6).joinToString("") { "%02x".format(it) }
        private fun directory(context: Context) = File(context.noBackupFilesDir, "request-attempts")
        @Synchronized private fun append(context: Context, line: String) {
            val dir = directory(context).also { it.mkdirs() }
            val file = File(dir, "p-${android.os.Process.myPid()}")
            if (file.length() > 160_000L) file.writeText(file.readLines().takeLast(300).joinToString("\n", postfix = "\n"))
            file.appendText("$line\n")
            dir.listFiles()?.filter { it != file }?.sortedByDescending { it.lastModified() }?.forEachIndexed { i, f ->
                if (i >= 5 || f.lastModified() < System.currentTimeMillis() - 86_400_000L) f.delete()
            }
        }
        @Synchronized fun recent(context: Context, cutoff: Long, now: Long): List<String> =
            directory(context).listFiles().orEmpty().filter { it.isFile && it.lastModified() >= cutoff }
                .flatMap { it.readLines() }.mapNotNull { line ->
                    val time = line.substringBefore(' ').toLongOrNull()?.takeIf { it in cutoff..now } ?: return@mapNotNull null
                    Instant.ofEpochMilli(time).toString() + line.substringAfter(time.toString())
                }.sortedDescending().take(200)
    }
}
