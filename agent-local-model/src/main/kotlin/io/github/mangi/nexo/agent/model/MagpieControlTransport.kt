package io.github.mangi.nexo.agent.model

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import okhttp3.Call
import org.json.JSONObject

/** Also handles interruption or cancellation between native startup and handshake adoption. */
internal fun terminateGateway(process: Process) {
    process.destroyForcibly()
    runCatching { process.outputStream.close() }
    runCatching { process.inputStream.close() }
    runCatching { process.errorStream.close() }
    try {
        process.waitFor(300, TimeUnit.MILLISECONDS)
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
    }
}

@OptIn(kotlinx.coroutines.InternalCoroutinesApi::class)
internal suspend fun executeGatewayControl(call: Call): JSONObject {
    val context = currentCoroutineContext()
    context.ensureActive()
    val binding = context.job.invokeOnCompletion(onCancelling = true, invokeImmediately = true) { cause ->
        if (cause != null) call.cancel()
    }
    try {
        call.execute().use { response ->
            context.ensureActive()
            if (!response.isSuccessful) throw IOException("Gateway HTTP ${response.code}")
            if (response.code == 204) return JSONObject()
            val body = response.body ?: throw IOException("Missing gateway response")
            if (body.contentLength() > MAX_CONTROL_BYTES || body.source().request(MAX_CONTROL_BYTES + 1)) {
                throw IOException("Gateway response too large")
            }
            context.ensureActive()
            return try {
                JSONObject(body.string())
            } catch (_: org.json.JSONException) {
                throw IOException("Invalid gateway response")
            }
        }
    } catch (failure: IOException) {
        context.ensureActive()
        throw failure
    } finally {
        binding.dispose()
    }
}

private const val MAX_CONTROL_BYTES = 8L * 1024 * 1024
