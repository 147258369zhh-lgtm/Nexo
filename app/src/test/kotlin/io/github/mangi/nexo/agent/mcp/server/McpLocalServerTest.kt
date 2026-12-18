package io.github.mangi.nexo.agent.mcp.server

import android.app.Application
import io.github.mangi.nexo.agent.mcp.McpHttpClient
import io.github.mangi.nexo.config.Prefs
import io.github.mangi.nexo.data.model.McpAuthorizationType
import io.github.mangi.nexo.data.model.McpProtocolMode
import io.github.mangi.nexo.data.model.McpServerSetting
import java.io.File
import java.net.InetAddress
import java.net.Socket
import javax.crypto.KeyGenerator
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
class McpLocalServerTest {
    private val loopback = InetAddress.getByName("127.0.0.1")
    private var settings = McpServerSettings()
    private var approved = false
    private var beforeDecision: () -> Unit = {}
    private val notes = mutableListOf<Pair<String, String>>()
    private val events = mutableListOf<String>()
    private val dispatcher = McpServerDispatcher(
        settings = { settings },
        deviceStatus = { JSONObject().put("batteryPercent", 61) },
        confirmNote = { _, _ -> beforeDecision(); approved },
        saveNote = { title, body -> notes += title to body },
        audit = { tool, outcome -> events += "$tool/$outcome" },
    )
    private fun host() = McpHttpServer(dispatcher, { it == "fixture" }, { _, _ -> })
    private fun request(name: String, args: JSONObject = JSONObject()) = JSONObject()
        .put("jsonrpc", "2.0").put("method", "tools/call").put("id", 1)
        .put("params", JSONObject().put("name", name).put("arguments", args))

    @Test fun actualHttpClientDiscoversAndCallsBothSupportedProtocols() {
        Prefs.initLocal(RuntimeEnvironment.getApplication())
        host().use { service ->
            val port = service.start(loopback, 0)
            for (protocol in listOf(McpProtocolMode.LATEST, McpProtocolMode.LEGACY)) {
                val server = McpServerSetting("fixture", "local", "http://127.0.0.1:$port/mcp",
                    protocolMode = protocol, authorizationType = McpAuthorizationType.BEARER)
                val client = McpHttpClient(server, "fixture")
                try {
                    val catalog = client.discoverTools()
                    assertEquals(protocol, catalog.protocolVersion)
                    assertEquals(setOf("current_time", "text_stats", "date_difference"), catalog.tools.map { it.name }.toSet())
                    val stats = client.callTool(catalog.tools.single { it.name == "text_stats" }, JSONObject().put("text", "甲\n🌱"))
                    assertFalse(stats.getBoolean("isError"))
                    val result = JSONObject(stats.getJSONArray("content").getJSONObject(0).getString("text"))
                    assertEquals(3, result.getInt("characters"))
                    assertEquals(2, result.getInt("lines"))
                } finally { client.close() }
            }
        }
    }

    @Test fun deniedOrRevokedCallsNeverWriteAndSummariesDoNotContainInputs() = runBlocking {
        val note = request("note_create", JSONObject().put("title", "fixture-only").put("text", "body-only"))
        suspend fun call() = checkNotNull(dispatcher.respond(note, null) { true }).getJSONObject("result").getBoolean("isError")
        assertTrue(call())
        settings = settings.copy(notes = true)
        assertTrue(call())
        approved = true
        beforeDecision = { settings = settings.copy(notes = false) }
        assertTrue(call())
        assertTrue(notes.isEmpty())
        beforeDecision = {}
        settings = settings.copy(notes = true)
        assertFalse(call())
        assertEquals(listOf("fixture-only" to "body-only"), notes)
        note.remove("id")
        assertNull(dispatcher.respond(note, null) { true })
        assertEquals(1, notes.size)
        assertFalse(events.joinToString().contains("only"))
    }

    @Test fun onlyDeclaredToolsAndArgumentsCanRun() = runBlocking {
        for (name in listOf("terminal", "read_credentials", "read_file", "device_control", "nexo_control")) {
            val response = checkNotNull(dispatcher.respond(request(name), null) { true })
            assertEquals(-32602, response.getJSONObject("error").getInt("code"))
        }
        settings = settings.copy(device = true)
        val bad = dispatcher.respond(request("device_status", JSONObject().put("action", "anything")), null) { true }
        assertEquals(-32602, checkNotNull(bad).getJSONObject("error").getInt("code"))
        val status = dispatcher.respond(request("device_status"), null) { true }
        assertTrue(checkNotNull(status).toString().contains("batteryPercent"))
        assertFalse(status.toString().contains("identifier"))
    }

    @Test fun realLoopbackChecksBearerOriginAndThrottlesRepeatedFailures() {
        host().use { service ->
            val port = service.start(loopback, 0)
            fun status(auth: String, origin: String = "") = Socket(loopback, port).use { socket ->
                socket.soTimeout = 3000
                val body = """{"jsonrpc":"2.0","id":1,"method":"ping"}"""
                val headers = "POST /mcp HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n" +
                    "Authorization: Bearer $auth\r\n${origin}Content-Type: application/json\r\nContent-Length: ${body.length}\r\n\r\n"
                socket.getOutputStream().write((headers + body).toByteArray())
                socket.getInputStream().bufferedReader().readLine().split(' ')[1].toInt()
            }
            assertEquals(200, status("fixture"))
            assertEquals(403, status("fixture", "Origin: https://fixture.invalid\r\n"))
            repeat(5) { assertEquals(401, status("wrong")) }
            assertEquals(429, status("wrong"))
        }
        host().use { service ->
            assertThrows(IllegalArgumentException::class.java) { service.start(InetAddress.getByName("192.168.1.23"), 0) }
        }
    }

    @Test fun localConfirmationsExpireAndCannotBeReused() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        McpServerHost.configure(app) { it.copy(notes = true) }
        McpServerHost.listening("fixture")
        try {
            assertFalse(McpServerHost.ask("fixture", "fixture", timeout = 1))
            assertNull(McpServerHost.confirmation.value)
        } finally {
            McpServerHost.stopped()
            McpServerHost.configure(app) { it.copy(notes = false) }
        }
    }

    @Test fun inboundKeyIsEncryptedAtRestAndOldTokenStopsWorkingAfterRotation() {
        val app = RuntimeEnvironment.getApplication()
        val key = KeyGenerator.getInstance("AES").generateKey()
        val access = McpServerAccess(app) { key }
        val original = access.token(rotate = true)
        assertEquals(original, access.token())
        assertFalse(File(app.noBackupFilesDir, "local-mcp-token.v1").readBytes().decodeToString().contains(original))
        val replacement = access.token(rotate = true)
        assertFalse(McpServerAccess.matches(replacement.toByteArray(), original))
        val reopened = McpServerAccess(app) { key }
        assertTrue(McpServerAccess.matches(replacement.toByteArray(), reopened.token()))
        assertFalse(McpServerAccess.matches(reopened.token().toByteArray(), original))
    }
}
