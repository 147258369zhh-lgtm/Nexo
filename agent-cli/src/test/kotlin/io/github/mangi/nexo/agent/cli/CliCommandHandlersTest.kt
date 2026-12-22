package io.github.mangi.nexo.agent.cli

import io.github.mangi.nexo.agent.artifact.NexoArtifactBus
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeRequest
import io.github.zhh_lgtm.nexo.run.RunStopSignal
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CliCommandHandlersTest {
    @Test
    fun notificationExitCodeTracksWhetherTheHostPostedIt() = runBlocking {
        val request = CliBridgeRequest("notify", "send", positional = listOf("title", "body"))
        val failed = NotifyCliBridgeHandler { _, _ -> false }.handle(request)
        assertFalse(failed.ok)
        assertTrue(failed.exitCode != 0)
        assertEquals("NOTIFICATION_NOT_DELIVERED", failed.errorCode)
        assertFalse(JSONObject(failed.payloadJson).getBoolean("delivered"))

        val posted = NotifyCliBridgeHandler { _, _ -> true }.handle(request)
        assertTrue(posted.ok)
        assertEquals(0, posted.exitCode)
        assertTrue(JSONObject(posted.payloadJson).getBoolean("delivered"))
    }

    @Test
    fun notificationListUsesHistoryWithoutPosting() = runBlocking {
        var posted = false
        val handler = NotifyCliBridgeHandler(listNotifications = { request ->
            assertEquals("list", request.action)
            io.github.zhh_lgtm.nexo.kernel.api.CliBridgeResponse.ok("{\"notifications\":[]}")
        }) { _, _ -> posted = true; true }
        val result = handler.handle(CliBridgeRequest("notify", "list"))
        assertTrue(result.ok)
        assertFalse(posted)
        assertEquals("search_notification_history", CliCommandBoundary.tool(CliBridgeRequest("notify", "list")))
        assertEquals(io.github.zhh_lgtm.nexo.kernel.api.DataSensitivity.PRIVATE_READ_ONLY,
            handler.commands().first { it.action == "list" }.dataSensitivity)
    }

    @Test
    fun embeddingChecksActualBytesBeforeDispatchingEvenIfLengthIsStale() = runBlocking {
        val path = Files.createTempFile("cli-embed-test", ".txt")
        val file = object : java.io.File(path.toString()) {
            override fun length() = 1L
        }
        try {
            var calls = 0
            val handler = EmbedCliBridgeHandler(
                workspaceFile = { file },
                embedder = { text, localOnly, model ->
                    calls++
                    assertTrue(localOnly)
                    assertEquals("m", model)
                    assertEquals("x".repeat(16_000), text)
                    CliEmbeddingResult("m", floatArrayOf(1f), true)
                },
            )
            val request = CliBridgeRequest("embed", "text", mapOf("file" to "a", "local" to "true", "model" to "m"))
            file.writeText("x".repeat(128 * 1024 + 1))
            assertEquals("FILE_TOO_LARGE", handler.handle(request).errorCode)
            assertEquals(0, calls)
            file.writeText("x".repeat(128 * 1024))
            assertTrue(handler.handle(request).ok)
            assertEquals(1, calls)
        } finally {
            Files.deleteIfExists(path)
        }
    }

    @Test
    fun stopAndCancellationAreNotReportedAsCommandFailures() {
        val request = CliBridgeRequest("memory", "append", mapOf("text" to "hello"))
        val stop = object : RuntimeException(), RunStopSignal {}
        for (signal in listOf(CancellationException("cancel"), InterruptedException(), stop)) {
            val memory = MemoryCliBridgeHandler(appender = { throw signal })
            assertSame(signal, assertThrows(Exception::class.java) { runBlocking { memory.handle(request) } })
        }
        val failure = MemoryCliBridgeHandler(appender = { error("store unavailable") })
        assertEquals("MEMORY_APPEND_FAILED", runBlocking { failure.handle(request) }.errorCode)
    }

    @Test
    fun proxyRethrowsRunStopSignalsAcrossAllModelOperations() {
        val stop = object : RuntimeException(), RunStopSignal {}
        val proxy = NexoCliOpenAiProxy(object : OpenAiProxyBackend {
            override suspend fun listModels(): List<CliModelDescriptor> = throw stop
            override suspend fun completeChat(request: CliLlmCompletionRequest): CliLlmCompletionResult = throw stop
            override suspend fun embed(text: String, modelId: String?, localOnly: Boolean): CliEmbeddingResult = throw stop
        })
        assertSame(stop, assertThrows(Exception::class.java) { runBlocking { proxy.handleModels() } })
        assertSame(stop, assertThrows(Exception::class.java) {
            runBlocking { proxy.handleChatCompletions("""{"messages":[{"role":"user","content":"hello"}]}""") }
        })
        assertSame(stop, assertThrows(Exception::class.java) {
            runBlocking { proxy.handleEmbeddings("""{"input":"hello"}""") }
        })
    }

    @Test
    fun speechPreservesOriginAndLocalSelection() = runBlocking {
        val handler = SpeechCliBridgeHandler(
            asrRunner = { _, _, _ -> error("unexpected") },
            ttsRunner = { text, out, voice, language, local, runId ->
                assertEquals("hello", text)
                assertEquals("a.wav", out)
                assertEquals("v", voice)
                assertEquals("en", language)
                assertTrue(local)
                assertEquals("r", runId)
                JSONObject().put("path", out)
            },
        )
        val args = mapOf("text" to "hello", "out" to "a.wav", "voice" to "v", "language" to "en", "local" to "true")
        assertTrue(handler.handle(CliBridgeRequest("speech", "tts", args, runId = "r")).ok)
    }

    @Test
    fun wavRejectsInvalidLengthsAndIncompleteFramesAndPreservesRawPcm() {
        fun wav(chunk: Int, channels: Int = 1): ByteArray = ByteBuffer.allocate(46).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray())
            putInt(38)
            put("WAVEfmt ".toByteArray())
            putInt(16)
            putShort(1)
            putShort(channels.toShort())
            putInt(16_000)
            putInt(32_000 * channels)
            putShort((2 * channels).toShort())
            putShort(16)
            put("data".toByteArray())
            putInt(chunk)
            putShort(17)
        }.array()
        for (invalid in listOf(wav(Int.MAX_VALUE), wav(-1), wav(2, 2), wav(2).copyOf(21))) {
            assertThrows(IllegalArgumentException::class.java) { SpeechCliBridgeHandler.extractPcm16kMono(invalid) }
        }
        val raw = byteArrayOf(17, 0)
        assertArrayEquals(raw, SpeechCliBridgeHandler.extractPcm16kMono(wav(2)))
        assertSame(raw, SpeechCliBridgeHandler.extractPcm16kMono(raw))
    }

    @Test
    fun capabilityAndArtifactReadFailuresDoNotReportEmptySuccess() = runBlocking {
        val catalog = CapabilitiesCliBridgeHandler(NexoCliBridgeRegistryImpl()) { error("private") }
        val artifacts = ArtifactCliBridgeHandler(NexoArtifactBus()) { error("private") }
        assertEquals("CAPABILITIES_UNAVAILABLE", catalog.handle(CliBridgeRequest("capabilities", "list")).errorCode)
        assertEquals("ARTIFACT_REFRESH_FAILED", artifacts.handle(CliBridgeRequest("artifact", "list")).errorCode)
    }
}
