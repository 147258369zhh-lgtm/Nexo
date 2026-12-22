package io.github.mangi.nexo.agent.gateway

import io.github.mangi.nexo.agent.gateway.allin.AllInProtocol
import io.github.mangi.nexo.agent.model.ModelCallControl
import io.github.mangi.nexo.agent.model.ProviderEvent
import io.github.mangi.nexo.agent.model.ProviderRequest
import io.github.mangi.nexo.agent.model.ProviderResponse
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.Socket
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import org.json.JSONObject

class NexoGatewayStreaming(
    private val completeProvider: suspend (ProviderRequest, ModelCallControl, (ProviderEvent) -> Unit) -> ProviderResponse,
    private val heartbeatIntervalMs: Long = 15_000,
) {
    private var lastWriteNanos = System.nanoTime()

    suspend fun serve(socket: Socket, body: JSONObject, request: ProviderRequest, controller: ModelCallControl, protocol: GatewayProtocol) = coroutineScope {
        require(heartbeatIntervalMs > 0)
        val output = socket.getOutputStream()
        output.write(("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream; charset=utf-8\r\n" +
            "Cache-Control: no-cache, no-transform\r\nConnection: close\r\nTransfer-Encoding: chunked\r\n\r\n").toByteArray(UTF_8))
        output.flush()
        val heartbeat = launch(Dispatchers.IO) {
            while (true) {
                delay(heartbeatIntervalMs)
                try {
                    synchronized(output) {
                        if (System.nanoTime() - lastWriteNanos >= java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(heartbeatIntervalMs)) {
                            writeChunk(output, ": keepalive\n\n".toByteArray(UTF_8))
                        }
                    }
                } catch (_: java.io.IOException) {
                    controller.cancel()
                    return@launch
                }
            }
        }
        try {
            if (protocol == GatewayProtocol.RESPONSES) responses(output, body, request, controller)
            else direct(output, body, request, controller, protocol)
        } finally {
            heartbeat.cancelAndJoin()
        }
        writeTerminator(output)
    }

    private suspend fun direct(output: OutputStream, body: JSONObject, request: ProviderRequest, controller: ModelCallControl, protocol: GatewayProtocol) {
        val messages = if (protocol == GatewayProtocol.MESSAGES) AllInProtocol.MessagesStream(body.optString("model")) else null
        fun write(bytes: ByteArray) {
            try { writeChunk(output, bytes) } catch (failure: Exception) {
                controller.cancel()
                throw failure
            }
        }
        val frames = GatewayChatFrames(request.requestId, body.optString("model")) { chunk ->
            controller.throwIfCancelled()
            if (messages != null) messages.chunk(chunk.toString()).forEach { write(it.toByteArray(UTF_8)) }
            else write("data: $chunk\n\n".toByteArray(UTF_8))
        }
        try {
            frames.start()
            val response = completeProvider(request, controller, frames::event)
            controller.throwIfCancelled()
            frames.finish(response, messages != null || body.optJSONObject("stream_options")?.optBoolean("include_usage") == true)
            if (messages != null) messages.end().forEach { write(it.toByteArray(UTF_8)) }
            else write("data: [DONE]\n\n".toByteArray(UTF_8))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            // A failed stream has an explicit error terminal and never a successful DONE.
            if (controller.isCancelled) throw failure
            if (messages != null) messages.error().forEach { write(it.toByteArray(UTF_8)) }
            else write("data: ${streamError()}\n\n".toByteArray(UTF_8))
        }
    }

    private suspend fun responses(output: OutputStream, body: JSONObject, request: ProviderRequest, controller: ModelCallControl) = coroutineScope {
        val source = PipedInputStream(64 * 1024)
        val sink = PipedOutputStream(source)
        val converted = AllInProtocol.responsesStream(source, body.optString("model"))
        val writeFailure = AtomicReference<Exception?>()
        val binding = controller.registerCancel {
            runCatching { source.close() }.onFailure { writeFailure.compareAndSet(null, it as? Exception) }
        }
        val producer = launch(Dispatchers.IO) {
            sink.use {
                fun writeFrame(frame: JSONObject) {
                    controller.throwIfCancelled()
                    it.write("data: $frame\n\n".toByteArray(UTF_8))
                    it.flush()
                }
                try {
                    val frames = GatewayChatFrames(request.requestId, body.optString("model"), ::writeFrame)
                    frames.start()
                    val response = completeProvider(request, controller, frames::event)
                    controller.throwIfCancelled()
                    frames.finish(response, includeUsage = true)
                    it.write("data: [DONE]\n\n".toByteArray(UTF_8))
                    it.flush()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    writeFailure.compareAndSet(null, failure)
                    if (!controller.isCancelled) {
                        runCatching { writeFrame(streamError()) }.onFailure { controller.cancel() }
                    }
                }
            }
        }
        try {
            converted.use { stream ->
                val buffer = ByteArray(8192)
                while (true) {
                    val count = runInterruptible(Dispatchers.IO) { stream.read(buffer) }
                    if (count < 0) break
                    writeChunk(output, buffer, count)
                }
            }
        } catch (disconnected: java.io.IOException) {
            controller.cancel()
            throw disconnected
        } finally {
            binding.close()
            source.close()
            producer.cancel()
        }
    }

    private fun writeChunk(output: OutputStream, bytes: ByteArray, count: Int = bytes.size) = synchronized(output) {
        output.write("${count.toString(16)}\r\n".toByteArray(UTF_8))
        output.write(bytes, 0, count)
        output.write("\r\n".toByteArray(UTF_8))
        output.flush()
        lastWriteNanos = System.nanoTime()
    }

    private fun writeTerminator(output: OutputStream) {
        output.write("0\r\n\r\n".toByteArray(UTF_8))
        output.flush()
    }

    private fun streamError() = JSONObject().put("error", JSONObject()
        .put("type", "upstream_error").put("message", "The selected provider request failed"))
}
