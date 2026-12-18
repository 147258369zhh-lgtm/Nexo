package io.github.mangi.nexo.agent.model

import com.sun.net.httpserver.HttpServer
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.zhh_lgtm.nexo.approval.DataSensitivityClassifier
import io.github.zhh_lgtm.nexo.kernel.api.DataSensitivity
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class OnDeviceProviderBoundaryTest {
    @Test
    fun explicitOnDeviceOnlyBlocksCloudWhilePrivateReadOnlyReachesSelectedCloudModel() {
        val received = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.requestBody.use { it.readBytes() }
            received.incrementAndGet()
            val body = ("data: " + """{"choices":[{"delta":{"content":"OK"},"finish_reason":"stop"}]}""" +
                "\n\ndata: [DONE]\n\n").toByteArray()
            exchange.responseHeaders.add("Content-Type", "text/event-stream")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val config = ModelConfig(
                baseUrl = "http://127.0.0.1:${server.address.port}",
                apiKey = "fixture",
                model = "fixture",
                systemPrompt = "",
                contextWindow = 128_000,
            )
            val provider = BudgetedAgentProvider.wrap(OpenAiChatCompletionsProvider)
            val messages = JSONArray().put(AgentConversationCodec.userTextMessage("虚构工资表，甲 100，乙 200"))
            val request = ProviderRequest(config, messages, JSONArray())

            // 1. Explicit isOnDeviceOnly MUST block all cloud requests.
            val parent = AgentRunController()
            val child = AgentRunController(parent)
            assertTrue(parent.steer("只在本机处理"))
            for (purpose in ProviderRequestPurpose.entries) {
                val blocked = assertThrows(AgentModelFailure::class.java) {
                    provider.complete(request.copy(purpose = purpose), child)
                }
                assertEquals("ON_DEVICE_MODEL_REQUIRED", blocked.code)
                assertFalse(blocked.retryable)
            }
            assertEquals(0, received.get())

            // 2. Under §1.4, read_file & browser_use are NORMAL (not sensitive).
            assertEquals(DataSensitivity.NORMAL, DataSensitivityClassifier.classifyTool("read_file"))
            assertEquals(DataSensitivity.NORMAL, DataSensitivityClassifier.classifyTool("browser_use"))
            assertEquals(DataSensitivity.PRIVATE_READ_ONLY, DataSensitivityClassifier.classifyTool("get_clipboard"))

            // 3. Under §1.4, PRIVATE_READ_ONLY results ARE allowed to go to the user's selected cloud model.
            val privateController = AgentRunController()
            privateController.dataBoundary.recordResult("get_clipboard", "fixture private result", sensitive = true)
            assertTrue(privateController.dataBoundary.containsSensitiveData())
            val privateResponse = provider.complete(request, privateController)
            assertEquals("OK", privateResponse.assistantMessage.getString("content"))
            assertEquals(1, received.get())

            // 4. Historical SENSITIVE_RESULT also continues on the user's selected cloud model (when not isOnDeviceOnly).
            val historyController = AgentRunController()
            val historicalLocation = ConversationMessage(
                role = "assistant",
                content = "fixture summary",
                dataOrigins = setOf(io.github.mangi.nexo.agent.model.AgentConversationCodec.Origin.SENSITIVE_RESULT.name),
            )
            val historyAnswer = AgentModelClient.complete(
                config = config,
                prompt = "follow-up",
                history = listOf(historicalLocation),
                provider = provider,
                runController = historyController,
                toolExecutor = AgentToolProtocol.ToolExecutor { error("unexpected tool") },
            )
            assertEquals("OK", historyAnswer.content)
            assertEquals(2, received.get())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun untrustedProviderCannotImpersonateEmbeddedEngineWhenOnDeviceOnly() {
        var estimates = 0
        val pretender = object : AgentProviderClient by LlamaCppAgentProvider {
            override fun estimateInputTokens(request: ProviderRequest, runController: AgentRunController): Int {
                estimates++
                return 21
            }
        }
        val config = ModelConfig(
            providerId = "nexo-local-model-runtime-gguf",
            baseUrl = "http://127.0.0.1",
            apiKey = "",
            model = "fixture",
            systemPrompt = "",
        )
        val request = ProviderRequest(config, JSONArray(), JSONArray())
        val guarded = BudgetedAgentProvider.wrap(pretender)
        val parent = AgentRunController()
        val child = AgentRunController(parent)
        assertEquals(21, guarded.estimateInputTokens(request, child))

        // PRIVATE_READ_ONLY alone does NOT trigger ON_DEVICE_MODEL_REQUIRED; explicit isOnDeviceOnly DOES.
        parent.dataBoundary.recordResult("get_clipboard", "private fixture", sensitive = true)
        assertEquals(21, guarded.estimateInputTokens(request, child))
        assertEquals(2, estimates)

        parent.requireOnDeviceProcessing()
        assertNull(guarded.estimateInputTokens(request, child))
        assertEquals(2, estimates)
        assertEquals("ON_DEVICE_MODEL_REQUIRED", assertThrows(AgentModelFailure::class.java) {
            guarded.complete(request, child)
        }.code)
    }
}
