package io.github.mangi.nexo.agent.cli

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class CliProxyFailureTest {
    private fun proxy(failure: Exception) = NexoCliOpenAiProxy(object : OpenAiProxyBackend {
        override suspend fun listModels(): List<CliModelDescriptor> = throw failure
        override suspend fun completeChat(request: CliLlmCompletionRequest): CliLlmCompletionResult = throw failure
        override suspend fun embed(text: String, modelId: String?, localOnly: Boolean): CliEmbeddingResult = throw failure
    })

    @Test
    fun backendErrorDoesNotExposeRawDiagnosticText() = runBlocking {
        val proxy = proxy(IllegalStateException("private-test-diagnostic"))
        val replies = listOf(
            proxy.handleModels(),
            proxy.handleChatCompletions("""{"messages":[{"role":"user","content":"hello"}]}"""),
            proxy.handleEmbeddings("""{"input":"hello"}"""),
        )
        assertEquals(listOf(500, 502, 502), replies.map { it.statusCode })
        assertEquals(listOf("models_failed", "completion_failed", "embedding_failed"), replies.map {
            JSONObject(it.body).getJSONObject("error").getString("code")
        })
        replies.forEach { assertFalse(it.body.contains("private-test-diagnostic")) }
    }

    @Test
    fun cancellationReachesTheHost() {
        val cancelled = CancellationException("cancel")
        val actual = assertThrows(CancellationException::class.java) {
            runBlocking { proxy(cancelled).handleEmbeddings("""{"input":"hello"}""") }
        }
        assertSame(cancelled, actual)
    }
}
