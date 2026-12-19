package io.github.mangi.nexo.data.repository

import android.app.Application
import com.sun.net.httpserver.HttpServer
import io.github.mangi.nexo.agent.capability.*
import io.github.mangi.nexo.agent.mcp.*
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.runtime.*
import io.github.mangi.nexo.agent.terminal.TerminalPrivateStorage
import io.github.mangi.nexo.data.model.*
import io.github.zhh_lgtm.nexo.application.api.InMemoryCapabilityDirectory
import io.github.zhh_lgtm.nexo.kernel.api.*
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.net.InetSocketAddress
import java.util.Base64

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class ExternalArtifactCaptureTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private fun owner() = AgentRunController().apply { bindExecutionIdentity(RunRequest(RunId("external-artifact-run"), RunSource.CHAT,
        RunMode.CHAT, HostId("native-android"), projectId = "project-original")) }

    @Test fun captureUsesOnlyTheActiveExecutionBindingAndReleasesItAfterReturn() {
        val call = AgentToolProtocol.ToolCall("binding", "mcp_read_resource", "{}")
        val input = AgentToolProtocol.ToolResult(JSONObject().put("ok", true).toString(), files = listOf(
            AgentToolProtocol.ToolFile("bound.txt", "text/plain", "bound".toByteArray()),
        ))
        fun capture() = RunArtifactCapture.externalResult(context, call, input, "conversation", "chat")
        assertTrue(capture().artifacts.isEmpty())
        val controller = owner()
        val bound = RuntimeInvocationScope.withController(controller) {
            assertEquals(controller.executionIdentity, io.github.zhh_lgtm.nexo.run.RunExecutionScope.current()?.executionIdentity)
            capture()
        }
        val entry = requireNotNull(NexoArtifactLedger(context).find(bound.artifacts.single().id))
        assertEquals("external-artifact-run", entry.runId)
        assertEquals("project-original", entry.projectId)
        assertTrue(capture().artifacts.isEmpty())
        assertEquals(1, NexoArtifactLedger(context).list().size)
    }

    @Test fun duplicateAttachmentKeepsTheOriginalDocumentAndUserEdits() {
        val call = AgentToolProtocol.ToolCall("received-file", "mcp_read_resource", "{}")
        fun capture(text: String) = RuntimeInvocationScope.withController(owner()) {
            RunArtifactCapture.externalResult(context, call, AgentToolProtocol.ToolResult("{\"ok\":true}", files = listOf(
                AgentToolProtocol.ToolFile("sort.csv", "text/csv", text.toByteArray()))), "conversation", "chat")
        }
        val first = capture("a,1")
        val original = first.artifacts.single()
        val file = File(JSONObject(first.content).getJSONArray("artifacts").getJSONObject(0).getString("path"))
        assertEquals(original, capture("a,1").artifacts.single())
        file.writeText("b,2")
        val late = capture("a,1")
        assertEquals("b,2", file.readText())
        assertTrue(late.artifacts.isEmpty())
        assertEquals("content_conflict", JSONObject(late.content).getString("artifact_registration"))
        assertEquals(original.id, NexoArtifactLedger(context).forSubject("conversation", "chat").single().id)
        assertTrue(file.delete())
        assertTrue(capture("a,1").artifacts.isEmpty())
        assertFalse(file.exists())
    }

    @Test fun concurrentDifferentAttachmentsCannotReplaceEachOther() {
        val call = AgentToolProtocol.ToolCall("parallel", "mcp_read_resource", "{}")
        val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
        val gate = java.util.concurrent.CyclicBarrier(2)
        try {
            val attempts = listOf("first", "other").map { text -> pool.submit<Pair<String, AgentToolProtocol.ToolResult>> {
                val owner = owner()
                gate.await(5, java.util.concurrent.TimeUnit.SECONDS)
                text to RuntimeInvocationScope.withController(owner) {
                    RunArtifactCapture.externalResult(context, call, AgentToolProtocol.ToolResult("{\"ok\":true}",
                        files = listOf(AgentToolProtocol.ToolFile("same.csv", "text/csv", text.toByteArray()))), "conversation", "chat")
                }
            } }.map { it.get(20, java.util.concurrent.TimeUnit.SECONDS) }
            val winner = attempts.single { it.second.artifacts.size == 1 }
            val lost = attempts.single { it.second.artifacts.isEmpty() }
            assertEquals("content_conflict", JSONObject(lost.second.content).getString("artifact_registration"))
            val file = File(JSONObject(winner.second.content).getJSONArray("artifacts").getJSONObject(0).getString("path"))
            assertEquals(winner.first, file.readText())
            assertEquals(1, NexoArtifactLedger(context).forSubject("conversation", "chat").size)
        } finally { pool.shutdownNow() }
    }
    @Test fun actualApiBinaryResponseKeepsItsBytesAndTheExistingHostRecordsAndSharesTheFile(): Unit = runBlocking {
        val bytes = byteArrayOf(0x25, 0x50, 0x44, 0x46, 0, -1, 12)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/report") { exchange ->
                exchange.responseHeaders.add("Content-Type", "application/pdf")
                exchange.responseHeaders.add("Content-Disposition", "attachment; filename=\"../../report.pdf\"")
                exchange.sendResponseHeaders(200, bytes.size.toLong()); exchange.responseBody.use { it.write(bytes) }
            }; start()
        }
        try {
            val action = ApiConnectorAction("report", "Report", ApiHttpMethod.GET, "/report", """{"type":"object","properties":{}}""", enabled = true)
            val definition = ApiConnectorDefinition(id = "report-api", name = "Reports", baseUrl = "http://127.0.0.1:${server.address.port}",
                actions = listOf(action))
            // The store normalizes GET to destructive=false; freeze the validated definition
            // just as the runtime does, so the authorization recheck compares equal actions.
            val stored = ApiConnectorStore(context).upsert(definition).single { it.id == definition.id }
            val snapshot = ApiConnectorSnapshot(listOf(ApiConnectorRunTool("api_report", stored, stored.activeActions.single())))
            val schemas = JSONArray().also(snapshot::appendModelTools)
            val binding = RunHostBinding(HostId("external-files"), listOf(ToolDescriptor("api_report", "api", "Report", "Report", "schema://report",
                effectClass = EffectClass.READ, replayPolicy = ReplayPolicy.AUTOMATIC, timeoutMs = 10_000, hostKind = HostKind.CONNECTOR)), schemas, ApiToolExecutor(context, snapshot, allowPrivateEndpoints = true))
            NexoRunHosts(InMemoryCapabilityDirectory(emptyList()), listOf(binding), captureResult = { call, result ->
                RunArtifactCapture.externalResult(context, call, result, "conversation", "original-chat")
            }).use { host ->
                val call = AgentToolProtocol.ToolCall("download-report", "api_report", "{}")
                val result = RuntimeInvocationScope.withControllerSuspend(owner()) { host.execute(call) }
                val json = JSONObject(result.content)
                assertTrue(json.toString(), json.getBoolean("ok")); assertTrue(result.files.isEmpty())
                val saved = NexoArtifactLedger(context).forSubject("conversation", "original-chat").single()
                assertEquals(json.getString("artifact_id"), saved.id); assertEquals("project-original", saved.projectId)
                assertEquals("application/pdf", saved.mediaType); assertEquals(bytes.size.toLong(), saved.sizeBytes)
                assertArrayEquals(bytes, File(TerminalPrivateStorage.workspace(context.filesDir), saved.path).readBytes())
                assertTrue(saved.path.endsWith("report.pdf")); assertFalse(saved.path.contains(".."))
                assertNotNull(NexoArtifactAccess(context).readableUri(saved.id))
            }
        } finally { server.stop(0) }
    }
    @Test fun realMcpEmbeddedResourceBecomesALocalFileButAnUnfetchedRemoteLinkDoesNot(): Unit = runBlocking {
        McpServerRepository.init(context)
        val bytes = "MCP report body".toByteArray()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/mcp") { exchange ->
                val request = JSONObject(exchange.requestBody.bufferedReader(Charsets.UTF_8).use { it.readText() })
                val reply = JSONObject().put("jsonrpc", "2.0").put("id", request.get("id"))
                when {
                    request.optString("method") != "tools/call" ->
                        reply.put("error", JSONObject().put("code", -32601).put("message", "Unknown method"))
                    request.optJSONObject("params")?.optString("name") != "report" ->
                        reply.put("error", JSONObject().put("code", -32602).put("message", "Unknown tool"))
                    else -> {
                        val resource = JSONObject().put("uri", "memory://reports/report.txt")
                            .put("mimeType", "text/plain").put("blob", Base64.getEncoder().encodeToString(bytes))
                        val content = JSONArray().put(JSONObject().put("type", "resource").put("resource", resource))
                            .put(JSONObject().put("type", "resource_link").put("uri", "https://example.invalid/unfetched.txt").put("name", "Link"))
                        reply.put("result", JSONObject().put("resultType", "complete").put("content", content))
                    }
                }
                val body = reply.toString().toByteArray(Charsets.UTF_8)
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }; start()
        }
        try {
            val definition = McpToolDefinition("report", inputSchemaJson = """{"type":"object"}""")
            val setting = McpServerSetting("mcp-files", "Files", "http://127.0.0.1:${server.address.port}/mcp", lastProtocolVersion = McpProtocolMode.LATEST)
            mcpRuntime.executor(McpRunDirectory(listOf(McpRunTool("mcp_report", setting, definition, null))), available = { true }).use { executor ->
                val call = AgentToolProtocol.ToolCall("mcp-download", "mcp_report", "{}")
                val result = RuntimeInvocationScope.withControllerSuspend(owner()) {
                    RunArtifactCapture.externalResult(context, call, executor.execute(call), "meeting", "meeting-original")
                }
                assertTrue(result.content, JSONObject(result.content).getBoolean("ok"))
                val record = NexoArtifactLedger(context).forSubject("meeting", "meeting-original").single()
                assertArrayEquals(bytes, File(TerminalPrivateStorage.workspace(context.filesDir), record.path).readBytes())
                assertEquals(1, NexoArtifactLedger(context).list().size)
            }
        } finally { server.stop(0) }
    }
    @Test fun failedResultsNeverRegisterFilesAndNativeVoiceReceiptsKeepTheirRealMetadata() {
        val call = AgentToolProtocol.ToolCall("voice-output", "voice_synthesize", "{}")
        RuntimeInvocationScope.withController(owner()) {
            val rejected = RunArtifactCapture.externalResult(context, call, AgentToolProtocol.ToolResult("{\"ok\":false}",
                files = listOf(AgentToolProtocol.ToolFile("bad.txt", "text/plain", byteArrayOf(1)))), "conversation", "chat")
            assertTrue(rejected.files.isEmpty()); assertTrue(NexoArtifactLedger(context).list().isEmpty())
            val audio = File(TerminalPrivateStorage.workspace(context.filesDir), "audio/voice.wav").apply { parentFile!!.mkdirs(); writeBytes(byteArrayOf(1, 2, 3, 4)) }
            val raw = JSONObject().put("ok", true).put("path", audio.absolutePath).put("mime_type", "audio/wav").put("bytes", audio.length())
            val result = JSONObject(RunArtifactCapture.fileResult(context, call, raw.toString(), "conversation", "chat"))
            assertTrue(result.toString(), result.has("artifact_id"))
            val artifact = NexoArtifactLedger(context).forSubject("conversation", "chat").single()
            assertEquals("audio/wav", artifact.mediaType); assertEquals(4L, artifact.sizeBytes)
        }
    }
}
