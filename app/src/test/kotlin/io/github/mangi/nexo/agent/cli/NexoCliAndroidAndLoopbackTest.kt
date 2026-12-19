package io.github.mangi.nexo.agent.cli

import io.github.mangi.nexo.agent.terminal.NexoRemoteDevPortMonitor
import io.github.mangi.nexo.agent.terminal.RemoteDevPortSpec
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.memory.AgentMemoryScope
import java.net.HttpURLConnection
import java.net.Socket
import java.net.URI
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NexoCliAndroidAndLoopbackTest {

    private data class HttpReply(val status: Int, val exitHeader: Int?, val json: JSONObject)

    private fun postInvoke(baseUrl: String, token: String, body: JSONObject): HttpReply {
        val conn = URI("$baseUrl/v1/invoke").toURL().openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.connectTimeout = 5_000
        conn.readTimeout = 5_000
        conn.setRequestProperty("Content-Type", "application/json")
        conn.setRequestProperty("Authorization", "Bearer $token")
        conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
        val status = conn.responseCode
        val exitHeader = conn.getHeaderField("X-Nexo-Exit-Code")?.toIntOrNull()
        val stream = if (status in 200..299) conn.inputStream else conn.errorStream
        val text = stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        conn.disconnect()
        return HttpReply(status, exitHeader, JSONObject(text))
    }

    @Test
    fun bridgeServerBindsIpv4LoopbackRespondsAndExportsDevPortConvention() {
        val registry = NexoCliBridgeRegistryImpl()
        registry.register(
            CapabilitiesCliBridgeHandler(
                registry = registry,
                capabilityLister = { listOf(JSONObject().put("id", "read_file").put("namespace", "files")) },
            ),
        )
        val server = NexoCliBridgeServer(
            protectedPackagesProvider = { emptySet() },
            registry = registry,
            permissionModeProvider = { AgentPermissionMode.SMART_APPROVAL },
        )
        try {
            val env = server.envForShell()
            val baseUrl = env.getValue("NEXO_CLI_URL")
            assertTrue("Expected IPv4 loopback URL, got $baseUrl", baseUrl.startsWith("http://127.0.0.1:"))
            assertEquals("127.0.0.1", env["NEXO_DEV_HOST"])
            assertEquals("18000-18999", env["NEXO_DEV_PORT_RANGE"])
            assertEquals("$baseUrl/v1", env["NEXO_OPENAI_BASE_URL"])

            // Explicit raw IPv4 socket connect succeeds cleanly
            Socket("127.0.0.1", server.port).use { sock ->
                assertTrue(sock.isConnected)
            }

            // Separated capabilities output clarifies cli_namespaces vs host_agent_tools
            val cap = postInvoke(
                baseUrl,
                env.getValue("NEXO_CLI_TOKEN"),
                JSONObject().put("namespace", "capabilities").put("action", "list"),
            )
            assertEquals(200, cap.status)
            val data = cap.json.getJSONObject("data")
            assertTrue(data.getString("usage_hint").contains("nexo <namespace> <action>"))
            assertTrue(data.getString("usage_hint").contains("host_agent_tools"))
            assertEquals(1, data.getJSONArray("cli_namespaces").length())
            assertEquals("capabilities", data.getJSONArray("cli_namespaces").getJSONObject(0).getString("namespace"))
            assertEquals(1, data.getJSONArray("host_agent_tools").length())
            assertEquals("read_file", data.getJSONArray("host_agent_tools").getJSONObject(0).getString("id"))
        } finally {
            server.close()
        }
    }

    @Test
    fun appAndIntentHandlersEnforcePolicyEngineAndRejectForbiddenUris() {
        var mode = AgentPermissionMode.MANUAL_APPROVAL
        val launchedPackages = mutableListOf<String>()
        val openedUris = mutableListOf<String>()
        val registry = NexoCliBridgeRegistryImpl()
        val apps = listOf(
            AndroidLaunchableApp("com.tencent.mm", "WeChat"),
            AndroidLaunchableApp("org.mozilla.firefox", "Firefox"),
        )
        registry.register(
            AppCliBridgeHandler(
                appLister = { query, limit ->
                    apps.filter { query.isBlank() || it.packageName.contains(query, true) || it.label.contains(query, true) }
                        .take(limit)
                },
                appLauncher = { pkg -> launchedPackages += pkg; true },
            ),
        )
        registry.register(
            IntentCliBridgeHandler(
                uriOpener = { uri -> openedUris += uri; true },
            ),
        )
        val server = NexoCliBridgeServer(
            protectedPackagesProvider = { emptySet() },
            registry = registry,
            permissionModeProvider = { mode },
            approvalRecorder = { _, _ -> "apr-android-cli" },
        )
        try {
            val baseUrl = server.start()
            val tok = server.defaultToken

            // 1. app list is read-only and allowed even in MANUAL_APPROVAL
            val listReply = postInvoke(
                baseUrl,
                tok,
                JSONObject().put("namespace", "app").put("action", "list").put("positional", JSONArray(listOf("fire"))),
            )
            assertEquals(200, listReply.status)
            val listData = listReply.json.getJSONObject("data")
            assertEquals(1, listData.getInt("count"))
            assertEquals("org.mozilla.firefox", listData.getJSONArray("apps").getJSONObject(0).getString("package"))

            // 2. app launch requires approval in MANUAL_APPROVAL (HTTP 202 / exit 42)
            val launchManual = postInvoke(
                baseUrl,
                tok,
                JSONObject().put("namespace", "app").put("action", "launch").put("positional", JSONArray(listOf("Firefox"))),
            )
            assertEquals(202, launchManual.status)
            assertEquals(42, launchManual.exitHeader)
            assertTrue(launchedPackages.isEmpty())

            // 3. app launch succeeds in SMART_APPROVAL
            mode = AgentPermissionMode.SMART_APPROVAL
            val launchSmart = postInvoke(
                baseUrl,
                tok,
                JSONObject().put("namespace", "app").put("action", "launch").put("positional", JSONArray(listOf("Firefox"))),
            )
            assertEquals(200, launchSmart.status)
            assertEquals(listOf("org.mozilla.firefox"), launchedPackages)

            // 4. intent open strictly rejects file://, /data/data, content://, and intent://
            for (badUri in listOf(
                "file:///sdcard/secret.txt",
                "file:///data/data/io.github.zhh_lgtm.nexo/files/db",
                "https://example.com/view?path=/data/data/com.bank/shared_prefs",
                "https://example.com/%2fdata%2fdata/app",
                "content://com.android.contacts/data/1",
                "intent://scan/#Intent;scheme=zxing;end",
                "javascript:alert(1)",
            )) {
                val denied = postInvoke(
                    baseUrl,
                    tok,
                    JSONObject().put("namespace", "intent").put("action", "open").put("positional", JSONArray(listOf(badUri))),
                )
                assertEquals("Expected 403 for $badUri", 403, denied.status)
                assertFalse(denied.json.getBoolean("ok"))
            }
            assertTrue(openedUris.isEmpty())

            // 5. intent open allows safe https/geo/mailto/tel/deeplink URIs in SMART_APPROVAL
            for (goodUri in listOf(
                "https://example.com/docs",
                "geo:31.2304,121.4737?q=Shanghai",
                "mailto:dev@example.com",
                "tel:+15551234567",
                "myapp://open/item/42",
            )) {
                val ok = postInvoke(
                    baseUrl,
                    tok,
                    JSONObject().put("namespace", "intent").put("action", "open").put("positional", JSONArray(listOf(goodUri))),
                )
                assertEquals("Expected 200 for $goodUri", 200, ok.status)
                assertTrue(ok.json.getJSONObject("data").getBoolean("opened"))
            }
            assertEquals(5, openedUris.size)
        } finally {
            server.close()
        }
    }

    @Test
    fun memoryAppendHonorsExplicitScopeAndDoesNotDefaultToGlobal() {
        var captured: MemoryAppendInput? = null
        val registry = NexoCliBridgeRegistryImpl()
        registry.register(
            MemoryCliBridgeHandler(
                appender = { input ->
                    captured = input
                    JSONObject().put("ok", true).put("scope", input.scope.key)
                },
            ),
        )
        val server = NexoCliBridgeServer(
            protectedPackagesProvider = { emptySet() },
            registry = registry,
            permissionModeProvider = { AgentPermissionMode.SMART_APPROVAL },
        )
        try {
            val baseUrl = server.start()
            val tok = server.defaultToken

            // Default without --scope never blindly writes to GLOBAL
            val defaultReply = postInvoke(
                baseUrl,
                tok,
                JSONObject().put("namespace", "memory").put("action", "append")
                    .put("positional", JSONArray(listOf("Project build uses Gradle 8"))),
            )
            assertEquals(200, defaultReply.status)
            assertNotEquals(AgentMemoryScope.GLOBAL, captured!!.scope)

            // Explicit project scope
            val projectReply = postInvoke(
                baseUrl,
                tok,
                JSONObject().put("namespace", "memory").put("action", "append")
                    .put("args", JSONObject().put("scope", "project:nexo_app"))
                    .put("positional", JSONArray(listOf("Use port 18080"))),
            )
            assertEquals(200, projectReply.status)
            assertEquals("project:nexo_app", captured!!.scope.key)

            // Explicit global scope
            val globalReply = postInvoke(
                baseUrl,
                tok,
                JSONObject().put("namespace", "memory").put("action", "append")
                    .put("args", JSONObject().put("scope", "global"))
                    .put("positional", JSONArray(listOf("User prefers concise answers"))),
            )
            assertEquals(200, globalReply.status)
            assertEquals(AgentMemoryScope.GLOBAL, captured!!.scope)

            // Invalid scope rejected
            val badScope = postInvoke(
                baseUrl,
                tok,
                JSONObject().put("namespace", "memory").put("action", "append")
                    .put("args", JSONObject().put("scope", "invalid:foo/bar"))
                    .put("positional", JSONArray(listOf("Bad"))),
            )
            assertEquals(400, badScope.status)
            assertEquals("INVALID_SCOPE", badScope.json.getString("error_code"))
        } finally {
            server.close()
        }
    }

    @Test
    fun remoteDevPortMonitorFallsBackToIpv6LoopbackWhenIpv4IsClosed() {
        val probedHosts = mutableListOf<String>()
        val monitor = NexoRemoteDevPortMonitor(
            defaultSpecs = listOf(RemoteDevPortSpec(port = 18080, label = "FastAPI")),
            tcpProbe = { host, port, _ ->
                probedHosts += "$host:$port"
                host == "::1" && port == 18080
            },
        )
        val statuses = monitor.probeAll()
        assertEquals(1, statuses.size)
        assertTrue(statuses.single().alive)
        assertEquals("http://[::1]:18080", statuses.single().url)
        assertEquals(listOf("127.0.0.1:18080", "::1:18080"), probedHosts)
    }
}
