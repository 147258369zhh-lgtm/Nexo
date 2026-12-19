package io.github.mangi.nexo.agent.model

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class MagpieControlTransportTest {
    @Test fun acceptsJsonAndExplicitNoContent() = runBlocking {
        assertEquals(17, executeGatewayControl(call(200, """{"id":17}""")).getInt("id"))
        assertEquals(0, executeGatewayControl(call(204, "")).length())
    }

    @Test fun rejectsMalformedAndOversizedSuccess() {
        for (raw in listOf("not-json", " ".repeat(8 * 1024 * 1024) + "{}")) {
            assertThrows(IOException::class.java) {
                runBlocking { executeGatewayControl(call(200, raw)) }
            }
        }
    }

    @Test fun upstreamErrorCannotExposeCallbackOrCredentials() {
        val error = assertThrows(IOException::class.java) {
            runBlocking { executeGatewayControl(call(403, """{"error":"secret"}""")) }
        }
        assertEquals("Gateway HTTP 403", error.message)
    }

    @Test fun cancellationAbortsInFlightRequest() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val call = call(200, "{}") { active ->
            entered.complete(Unit)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!active.isCanceled() && System.nanoTime() < deadline) Thread.sleep(5)
            throw IOException("cancelled")
        }
        val work = launch(Dispatchers.IO) { executeGatewayControl(call) }
        withTimeout(5_000) { entered.await() }
        work.cancelAndJoin()
        assertTrue(call.isCanceled())
    }

    @Test fun terminationClosesChildAndPreservesInterrupt() {
        var destroyed = false
        var closed = false
        val child = object : Process() {
            override fun destroy() { destroyed = true }
            override fun getInputStream() = ByteArrayInputStream(byteArrayOf())
            override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
            override fun getOutputStream() = object : ByteArrayOutputStream() {
                override fun close() { closed = true }
            }
            override fun exitValue() = 0
            override fun waitFor() = 0
            override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = throw InterruptedException()
        }
        try {
            terminateGateway(child)
            assertTrue(destroyed && closed)
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
    }

    private fun call(status: Int, raw: String, onRequest: (Call) -> Unit = {}): Call =
        OkHttpClient.Builder().addInterceptor { chain ->
            onRequest(chain.call())
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(status).message("fixture").body(raw.toResponseBody("application/json".toMediaType())).build()
        }.build().newCall(Request.Builder().url("https://fixture.invalid").build())
}
