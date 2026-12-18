package io.github.mangi.nexo.agent.mcp

import android.app.Application
import io.github.mangi.nexo.agent.model.AgentConversationCodec
import io.github.mangi.nexo.agent.model.ConversationMessage
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.runtime.*
import io.github.mangi.nexo.data.model.*
import io.github.mangi.nexo.data.repository.McpServerRepository
import io.github.zhh_lgtm.nexo.kernel.api.HostId
import io.github.zhh_lgtm.nexo.kernel.api.RunBudget
import io.github.zhh_lgtm.nexo.kernel.api.RunId
import io.github.zhh_lgtm.nexo.kernel.api.RunMode
import io.github.zhh_lgtm.nexo.kernel.api.RunRequest
import io.github.zhh_lgtm.nexo.kernel.api.RunSource
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class McpFirstUseTest {
    @Test fun interruptedFormRecoverySendsOnceOnlyWithoutSensitiveHistory() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        McpServerRepository.init(context)
        val requests = AtomicInteger()
        val continuation = AtomicReference<JSONObject>()
        val inputRequired = JSONObject("""
            {
              "resultType":"input_required",
              "requestState":"fixture-state",
              "inputRequests":{"form":{"method":"elicitation/create","params":{
                "mode":"form","message":"Choose a label",
                "requestedSchema":{"type":"object","properties":{"label":{"type":"string"}},"required":["label"]}
              }}}
            }
        """.trimIndent())
        val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/mcp") { exchange ->
                val request = JSONObject(exchange.requestBody.bufferedReader().use { it.readText() })
                requests.incrementAndGet()
                val params = request.getJSONObject("params")
                val result = if (params.has("requestState")) {
                    continuation.set(request)
                    JSONObject("""{"resultType":"complete","content":[{"type":"text","text":"fixture done"}]}""")
                } else inputRequired
                val reply = JSONObject().put("jsonrpc", "2.0").put("id", request.get("id"))
                    .put("result", result).toString().toByteArray()
                exchange.responseHeaders.set("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, reply.size.toLong())
                exchange.responseBody.use { it.write(reply) }
            }
            start()
        }
        val definition = McpToolDefinition("label", inputSchemaJson = """{"type":"object"}""")
        val server = McpServerSetting("recovery-fixture", "Recovery", "http://127.0.0.1:${http.address.port}/mcp",
            protocolMode = McpProtocolMode.LATEST, tools = listOf(definition), enabledToolNames = setOf(definition.name))
        val call = AgentToolProtocol.ToolCall("form-call", "mcp_fixture_label", "{}")
        val invocation = RuntimeInvocationScope.ToolInvocation(call.id, call.name, "fixture", "fixture", "[]")
        fun controller(runId: String) = AgentRunController().apply {
            bindExecutionIdentity(RunRequest(runId = RunId(runId), source = RunSource.CHAT, mode = RunMode.CHAT,
                hostId = HostId("native-android"), budget = RunBudget(hardDurationMs = 30_000)))
            observeUserInput {}
        }
        try {
            val saved = McpServerRepository.addUnconfigured(server)
            val tool = McpRunTool(call.name, saved, definition, null)
            val original = controller("original-run")
            RuntimeInvocationScope.withController(original) {
                RuntimeInvocationScope.withToolInvocation(invocation) {
                    val recovery = McpRecoveryContext(context, tool, call)
                    McpHttpClient(saved, null, elicitation = { throw IOException("interrupted") }, recovery = recovery).use { client ->
                        assertThrows(IOException::class.java) { client.callTool(definition, JSONObject()) }
                    }
                }
            }
            val store = McpRequestContinuationStore(context)
            val savedContinuation = store.snapshots().single()
            val continuationId = savedContinuation.getString("id")
            assertEquals("waiting", savedContinuation.getString("state"))
            assertEquals(1, requests.get())

            val answer = JSONObject("""{"status":"answered","answers":[{"id":"label","text":"fixture label"}]}""")
            fun resume(owner: AgentRunController) = RuntimeInvocationScope.withController(owner) {
                RuntimeInvocationScope.withToolInvocation(invocation) {
                    McpContinuationRecovery.resume(context, continuationId, "original-run", call.id, "form", 0, answer)
                }
            }
            val sensitive = controller("sensitive-recovery")
            val history = AgentConversationCodec.encodeTranscriptForStorage(listOf(
                ConversationMessage("assistant", "fixture", dataOrigins = setOf("SENSITIVE_RESULT")),
            ))
            sensitive.dataBoundary.recordTranscript(AgentConversationCodec.decodeTranscript(history))
            val blocked = assertThrows(IllegalStateException::class.java) {
                McpContinuationRecovery.recoveryCall(context, continuationId, "original-run", call.id, sensitive.dataBoundary)
            }
            assertEquals(RunDataBoundary.Reason.SENSITIVE_EGRESS.code, blocked.message)
            assertEquals(blocked.message, assertThrows(IllegalStateException::class.java) { resume(sensitive) }.message)
            assertEquals(1, requests.get())
            assertFalse(store.read(continuationId).has("recovery_claim"))

            val ordinary = controller("ordinary-recovery")
            assertEquals(call, McpContinuationRecovery.recoveryCall(context, continuationId, "original-run", call.id, ordinary.dataBoundary))
            val completed = JSONObject(runCatching { resume(ordinary) }.getOrElse {
                throw AssertionError("Requests=${requests.get()}, state=${store.read(continuationId)}", it)
            }.content)
            assertTrue(completed.getBoolean("ok"))
            assertTrue(completed.toString().contains("fixture done"))
            assertEquals(2, requests.get())
            val resumed = continuation.get()
            assertEquals("tools/call", resumed.getString("method"))
            val params = resumed.getJSONObject("params")
            assertEquals("fixture-state", params.getString("requestState"))
            val response = params.getJSONObject("inputResponses").getJSONObject("form")
            assertEquals("accept", response.getString("action"))
            assertEquals("fixture label", response.getJSONObject("content").getString("label"))
            assertEquals("completed", store.read(continuationId).getString("state"))
        } finally {
            http.stop(0)
            McpServerRepository.delete(server.id)
        }
    }

    @Test fun executorValidatesResultAgainstNegotiatedProtocolInsteadOfStaleSavedVersion() = runBlocking {
        val calls = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/mcp") { exchange ->
                val request = JSONObject(exchange.requestBody.bufferedReader().use { it.readText() })
                val result = when (request.getString("method")) {
                    "initialize" -> JSONObject().put("protocolVersion", McpProtocolMode.LEGACY).put("capabilities", JSONObject())
                    "notifications/initialized" -> { exchange.sendResponseHeaders(202, -1); exchange.close(); return@createContext }
                    "tools/call" -> {
                        calls.incrementAndGet()
                        JSONObject().put("content", org.json.JSONArray()).apply {
                            if (exchange.requestHeaders.getFirst("MCP-Protocol-Version") == McpProtocolMode.LATEST) put("resultType", "complete")
                        }
                    }
                    else -> error("Unexpected method")
                }
                val bytes = JSONObject().put("jsonrpc", "2.0").put("id", request.getLong("id")).put("result", result).toString().toByteArray()
                exchange.responseHeaders.set("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            start()
        }
        try {
            val definition = McpToolDefinition("read", inputSchemaJson = """{"type":"object"}""")
            for (mode in listOf(McpProtocolMode.LEGACY, McpProtocolMode.LATEST)) {
                val setting = McpServerSetting("mode", "Mode", "http://127.0.0.1:${server.address.port}/mcp", protocolMode = mode,
                    lastProtocolVersion = if (mode == McpProtocolMode.LEGACY) McpProtocolMode.LATEST else McpProtocolMode.LEGACY)
                McpToolExecutor(McpRunSnapshot(listOf(McpRunTool("mcp_mode", setting, definition, null))), available = { true }).use { executor ->
                    val result = executor.execute(AgentToolProtocol.ToolCall("mode", "mcp_mode", "{}"))
                    assertTrue(result.content, JSONObject(result.content).getBoolean("ok"))
                }
            }
            assertEquals(2, calls.get())
        } finally { server.stop(0) }
    }

    @Test fun stdioResourceAndPromptInitializeBeforeTheirFirstRequest() {
        for (method in listOf("resources/read", "prompts/get")) {
            val output = ByteArrayOutputStream()
            val resourceOrPrompt = if (method == "resources/read")
                """{"id":2,"result":{"contents":[{"uri":"memo://one","text":"ready"}]}}"""
            else """{"id":2,"result":{"messages":[{"role":"user","content":{"type":"text","text":"ready"}}]}}"""
            val responses = listOf("""{"id":1,"result":{"protocolVersion":"2025-11-25"}}""", resourceOrPrompt)
                .joinToString("\n", postfix = "\n").toByteArray()
            val process = object : Process() {
                override fun getOutputStream() = output
                override fun getInputStream() = ByteArrayInputStream(responses)
                override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
                override fun waitFor() = 0
                override fun waitFor(timeout: Long, unit: TimeUnit) = true
                override fun exitValue() = 0
                override fun destroy() {}
                override fun isAlive() = true
            }
            val client = McpStdioClient(McpServerSetting("stdio", "Stdio", "", transportType = McpTransportType.STDIO,
                stdioCommand = "fixture", protocolMode = McpProtocolMode.LEGACY), launchProcess = { _, _, _, _ -> McpExecutionProcess.unsupervised(process) })
            client.use {
                val result = if (method == "resources/read") it.readResourcePreview("memo://one")
                    else it.getPrompt(McpHttpClient.PromptSummary("summarize", "", "", emptyList()), emptyMap())
                assertTrue(result.text.contains("ready"))
                val methods = output.toString("UTF-8").lineSequence().filter(String::isNotBlank)
                    .map { line -> JSONObject(line).getString("method") }.toList()
                assertEquals(listOf("initialize", "notifications/initialized", method), methods)
            }
        }
    }

    @Test fun cancelledMcpCallPropagatesCancellationAndDoesNotReplay() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val requests = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/mcp") { exchange ->
                requests.incrementAndGet(); started.countDown()
                release.await(4, TimeUnit.SECONDS)
                exchange.close()
            }
            start()
        }
        val worker = Executors.newSingleThreadExecutor()
        val controller = AgentRunController()
        val definition = McpToolDefinition("create_task", inputSchemaJson = """{"type":"object"}""")
        val setting = McpServerSetting("cancel", "Cancel", "http://127.0.0.1:${server.address.port}/mcp",
            lastProtocolVersion = McpProtocolMode.LATEST)
        val executor = McpToolExecutor(McpRunSnapshot(listOf(McpRunTool("mcp_cancel", setting, definition, null))), available = { true })
        try {
            val outcome = worker.submit<Throwable?> { runBlocking { runCatching {
                RuntimeInvocationScope.withControllerSuspend(controller) {
                    executor.execute(AgentToolProtocol.ToolCall("cancel", "mcp_cancel", "{}"))
                }
            }.exceptionOrNull() } }
            assertTrue(started.await(2, TimeUnit.SECONDS))
            controller.cancel()
            assertTrue(outcome.get(2, TimeUnit.SECONDS) is AgentRunCancelledException)
            assertEquals(1, requests.get())
        } finally { controller.cancel(); executor.close(); release.countDown(); worker.shutdownNow(); server.stop(0) }
    }

    @Test fun stdioToolCallPreservesUnknownOutcomeAndSendsOnceOnLostOrIncompleteReceipt() {
        for (response in listOf("", """{"id":1,"jsonrpc":"2.0"}""")) {
            val wire = ByteArrayOutputStream()
            stdioFixture(response, wire).use { client ->
                assertThrows(McpToolCallUnconfirmed::class.java) { client.callTool(stdioTool, JSONObject()) }
            }
            val request = JSONObject(wire.toString("UTF-8").lineSequence().filter(String::isNotBlank).single())
            assertEquals("tools/call", request.getString("method"))
        }
    }

    @Test fun stdioToolCallDistinguishesStartupAndRpcErrorsFromPartialWrites() {
        McpStdioClient(stdioSetting, launchProcess = { _, _, _, _ -> throw IOException("startup") }).use { client ->
            val failure = assertThrows(IOException::class.java) { client.callTool(stdioTool, JSONObject()) }
            assertFalse(failure is McpToolCallUnconfirmed)
        }
        stdioFixture("""{"id":1,"jsonrpc":"2.0","error":{"code":-32602,"message":"Invalid params"}}""",
            ByteArrayOutputStream()).use { client ->
            val failure = assertThrows(McpJsonRpcException::class.java) { client.callTool(stdioTool, JSONObject()) }
            assertEquals(-32602, failure.code)
        }
        val partial = ByteArrayOutputStream()
        val failingWire = object : OutputStream() {
            override fun write(value: Int) {
                if (partial.size() == 8) throw IOException("pipe closed mid-write")
                partial.write(value)
            }
        }
        stdioFixture("", failingWire).use { client ->
            assertThrows(McpToolCallUnconfirmed::class.java) { client.callTool(stdioTool, JSONObject()) }
        }
        assertEquals(8, partial.size())
    }

    private val stdioSetting = McpServerSetting("fixture", "Fixture", "", transportType = McpTransportType.STDIO,
        stdioCommand = "fixture", protocolMode = McpProtocolMode.LATEST)
    private val stdioTool = McpToolDefinition("create_task", inputSchemaJson = """{"type":"object"}""")

    private fun stdioFixture(response: String, output: OutputStream): McpStdioClient {
        val process = object : Process() {
            override fun getOutputStream() = output
            override fun getInputStream() = ByteArrayInputStream(response.toByteArray())
            override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
            override fun waitFor() = 0
            override fun waitFor(timeout: Long, unit: TimeUnit) = true
            override fun exitValue() = 0
            override fun destroy() {}
            override fun isAlive() = true
        }
        return McpStdioClient(stdioSetting, launchProcess = { _, _, _, _ -> McpExecutionProcess.unsupervised(process) })
    }

    @Test fun disabledDebugProbeSendsNoRequestsAndCanRunAfterReenable() = runBlocking {
        McpServerRepository.init(RuntimeEnvironment.getApplication())
        val requests = AtomicInteger()
        val calls = AtomicInteger()
        val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/mcp") { exchange ->
                requests.incrementAndGet()
                val request = JSONObject(exchange.requestBody.bufferedReader().use { it.readText() })
                val result = when (request.getString("method")) {
                    "initialize" -> JSONObject().put("protocolVersion", McpProtocolMode.LEGACY).put("capabilities", JSONObject())
                    "notifications/initialized" -> {
                        exchange.sendResponseHeaders(202, -1)
                        exchange.close()
                        return@createContext
                    }
                    "tools/call" -> {
                        calls.incrementAndGet()
                        JSONObject().put("content", org.json.JSONArray())
                    }
                    else -> error("Unexpected method")
                }
                val bytes = JSONObject().put("jsonrpc", "2.0").put("id", request.get("id")).put("result", result).toString().toByteArray()
                exchange.responseHeaders.set("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            start()
        }
        val tool = McpToolDefinition("read", inputSchemaJson = """{"type":"object"}""")
        val setting = McpServerSetting("debug-switch", "Debug", "http://127.0.0.1:${http.address.port}/mcp",
            enabled = false, protocolMode = McpProtocolMode.LEGACY, tools = listOf(tool), enabledToolNames = setOf(tool.name))
        try {
            val saved = McpServerRepository.addUnconfigured(setting)
            val failure = runCatching { McpServerManager.callTool(saved.id, tool.name, JSONObject()) }.exceptionOrNull()
            assertEquals("MCP 服务器已停用", failure?.message)
            assertEquals(0, requests.get())
            McpServerRepository.update(saved, saved.copy(enabled = true))
            McpServerManager.callTool(saved.id, tool.name, JSONObject())
            assertEquals(1, calls.get())
        } finally {
            http.stop(0)
            McpServerRepository.delete(setting.id)
        }
    }

    @Test fun explicitToolProbeDoesNotReplayAfterResponseIsLost() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        McpServerRepository.init(context)
        val requests = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/mcp") { exchange ->
                exchange.requestBody.use { it.readBytes() }
                requests.incrementAndGet()
                exchange.close() // The server could have committed before the response disappeared.
            }
            start()
        }
        val definition = McpToolDefinition("create_task", inputSchemaJson = """{"type":"object"}""")
        val setting = McpServerSetting("probe-first-use", "Probe", "http://127.0.0.1:${server.address.port}/mcp",
            lastProtocolVersion = McpProtocolMode.LATEST, tools = listOf(definition), enabledToolNames = setOf(definition.name))
        try {
            McpServerRepository.addUnconfigured(setting)
            assertTrue(runCatching { McpServerManager.callTool(setting.id, definition.name, JSONObject()) }.isFailure)
            assertEquals(1, requests.get())
        } finally { McpServerRepository.delete(setting.id); server.stop(0) }
    }
}
