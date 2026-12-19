package io.github.mangi.nexo.data.repository

import android.app.Application
import com.sun.net.httpserver.HttpServer
import io.github.mangi.nexo.agent.capability.NexoToolDescriptors
import io.github.mangi.nexo.agent.capability.NexoToolEffectClassifier
import io.github.mangi.nexo.agent.mcp.McpRunDirectory
import io.github.mangi.nexo.agent.mcp.mcpRuntime
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope
import io.github.mangi.nexo.agent.tool.AgentMediaDownloadTool
import io.github.mangi.nexo.data.model.McpProtocolMode
import io.github.mangi.nexo.data.model.McpServerSetting
import io.github.zhh_lgtm.nexo.kernel.api.*
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class RemoteMediaDeliveryTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private fun owner() = AgentRunController().apply {
        bindExecutionIdentity(RunRequest(RunId("remote-media"), RunSource.CHAT, RunMode.CHAT, HostId("native-android")))
    }

    @Test fun explicitDownloadFollowsBoundedRedirectsWithoutCookiesAndPublishesRealMimeAndReceipts() {
        val bytes = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)
        val cookie = AtomicReference<String?>()
        val authorization = AtomicReference<String?>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/start") { exchange ->
                exchange.responseHeaders.add("Set-Cookie", "session=private")
                exchange.responseHeaders.add("Location", "/result")
                exchange.sendResponseHeaders(302, -1); exchange.close()
            }
            createContext("/result") { exchange ->
                cookie.set(exchange.requestHeaders.getFirst("Cookie"))
                authorization.set(exchange.requestHeaders.getFirst("Authorization"))
                exchange.responseHeaders.add("Content-Type", "application/octet-stream")
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            start()
        }
        try {
            val args = JSONObject().put("url", "http://127.0.0.1:${server.address.port}/start").put("name", "无后缀成果")
                .put("expected_sha256", MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) })
            val result = RuntimeInvocationScope.withController(owner()) {
                AgentMediaDownloadTool.execute(context, AgentToolProtocol.ToolCall("download", "download_media", args.toString()), args, "conversation", "chat")
            }
            val receipt = result.artifacts.single()
            assertEquals("image/png", receipt.mediaType)
            assertEquals("无后缀成果", receipt.name)
            assertNotNull(NexoArtifactAccess(context).readableUri(receipt.id))
            assertEquals(receipt.id, NexoArtifactLedger(context).forSubject("conversation", "chat").single().id)
            assertNull(cookie.get()); assertNull(authorization.get())
            assertEquals(EffectClass.EXTERNAL_SIDE_EFFECT, NexoToolDescriptors.describe("download_media")?.effectClass)
            assertEquals(NexoToolEffectClassifier.classify("download_media"), NexoToolDescriptors.describe("download_media")?.effectClass)
        } finally { server.stop(0) }
    }

    @Test fun interruptedResponseRetriesOnceBeforePublishingOnlyOneArtifact() {
        val attempts = java.util.concurrent.atomic.AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/interrupted") { exchange ->
                val number = attempts.incrementAndGet()
                val content = byteArrayOf(1, 2, 3, 4, 5)
                exchange.sendResponseHeaders(200, content.size.toLong())
                if (number == 1) {
                    exchange.responseBody.write(content, 0, 2)
                    exchange.close()
                } else exchange.responseBody.use { it.write(content) }
            }
            start()
        }
        try {
            val args = JSONObject().put("url", "http://127.0.0.1:${server.address.port}/interrupted").put("name", "test.bin")
            val result = RuntimeInvocationScope.withController(owner()) {
                AgentMediaDownloadTool.execute(context, AgentToolProtocol.ToolCall("retry", "download_media", args.toString()),
                    args, "conversation", "retry-subject")
            }
            assertEquals(2, attempts.get())
            assertEquals(1, result.artifacts.size)
            assertEquals(1, NexoArtifactLedger(context).forSubject("conversation", "retry-subject").size)
        } finally { server.stop(0) }
    }

    @Test fun rejectedSizeOrDigestNeverCreatesAVerifiedArtifact() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/data") { exchange ->
                exchange.sendResponseHeaders(200, 5)
                exchange.responseBody.use { it.write(byteArrayOf(1, 2, 3, 4, 5)) }
            }
            start()
        }
        try {
            RuntimeInvocationScope.withController(owner()) {
                val args = JSONObject().put("url", "http://127.0.0.1:${server.address.port}/data").put("max_bytes", 4)
                assertThrows(IllegalStateException::class.java) {
                    AgentMediaDownloadTool.execute(context, AgentToolProtocol.ToolCall("limit", "download_media", args.toString()), args, "meeting", "room")
                }
                args.put("max_bytes", 1024).put("expected_sha256", "0".repeat(64))
                assertThrows(IllegalStateException::class.java) {
                    AgentMediaDownloadTool.execute(context, AgentToolProtocol.ToolCall("hash", "download_media", args.toString()), args, "meeting", "room")
                }
            }
            assertTrue(NexoArtifactLedger(context).list().isEmpty())
        } finally { server.stop(0) }
    }

    @Test fun explicitMcpResourceReadUsesProtocolMethodAndArchivesReturnedBytesWithNativeMediaMime(): Unit = runBlocking {
        McpServerRepository.init(context)
        val method = AtomicReference<String>()
        val bytes = byteArrayOf(1, 2, 3, 4)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/mcp") { exchange ->
                val request = JSONObject(exchange.requestBody.bufferedReader().use { it.readText() })
                method.set(request.getString("method"))
                val response = JSONObject().put("jsonrpc", "2.0").put("id", request.get("id"))
                    .put("result", JSONObject().put("resultType", "complete").put("contents", JSONArray().put(JSONObject()
                        .put("uri", "memory://generated/clip").put("mimeType", "video/mp4")
                        .put("blob", Base64.getEncoder().encodeToString(bytes))))).toString().toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, response.size.toLong()); exchange.responseBody.use { it.write(response) }
            }
            start()
        }
        try {
            val setting = McpServerSetting("media-mcp", "Media", "http://127.0.0.1:${server.address.port}/mcp", lastProtocolVersion = McpProtocolMode.LATEST)
            val reader = McpRunDirectory.resourceReader(setting, null)
            mcpRuntime.executor(McpRunDirectory(listOf(reader)), available = { true }).use { executor ->
                val call = AgentToolProtocol.ToolCall("resource", reader.modelName, "{\"uri\":\"memory://generated/clip\"}")
                val result = RuntimeInvocationScope.withControllerSuspend(owner()) {
                    RunArtifactCapture.externalResult(context, call, executor.execute(call), "meeting", "room")
                }
                assertEquals(result.content, "resources/read", method.get())
                assertEquals("video/mp4", result.artifacts.single().mediaType)
                assertNotNull(NexoArtifactAccess(context).readableUri(result.artifacts.single().id))
            }
        } finally { server.stop(0) }
    }
}
