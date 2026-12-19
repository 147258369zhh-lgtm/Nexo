package io.github.mangi.nexo.agent.plugin2

import io.github.mangi.nexo.agent.terminal.ProotCommandBuilder
import io.github.zhh_lgtm.nexo.kernel.api.PluginTrustTier
import io.github.zhh_lgtm.nexo.kernel.api.UbuntuSubprocessRequest
import io.github.zhh_lgtm.nexo.kernel.api.UbuntuSubprocessResult
import io.github.zhh_lgtm.nexo.kernel.api.UbuntuSubprocessRunner
import java.io.File
import java.net.HttpURLConnection
import java.net.Socket
import java.net.URL
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UbuntuPluginSubprocessBackendTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun fixtureRecord(
        id: String,
        runtimeType: String,
        entry: String,
        sourceKind: String,
    ): Pair<Plugin2Record, Plugin2RuntimeRef> {
        val dir = temp.newFolder(id.replace('.', '_'))
        File(dir, entry).apply {
            parentFile?.mkdirs()
            writeText("# fixture plugin code\n")
        }
        File(dir, "schema.json").writeText("""{"type":"object"}""")
        val manifestJson = """
            {
              "manifestVersion": 1,
              "id": "$id",
              "name": "$id",
              "version": "1.0.0",
              "runtime": { "type": "$runtimeType", "entry": "$entry" },
              "contributes": {
                "tools": [
                  { "id": "run", "title": "Run", "description": "run", "inputSchema": "schema.json", "handler": "tools.run" }
                ]
              }
            }
        """.trimIndent()
        File(dir, "plugin.json").writeText(manifestJson)
        val manifest = Plugin2ManifestParser.parse(manifestJson)
        val record = Plugin2Record(
            id = id,
            version = "1.0.0",
            enabled = true,
            approved = true,
            sourceKind = sourceKind,
            sourcePath = dir.absolutePath,
            installDir = dir.absolutePath,
            installedAt = 1L,
            updatedAt = 1L,
            manifest = manifest,
            trustTier = PluginTrustTier.resolveFromSourceKind(sourceKind),
        )
        return record to requireNotNull(manifest.runtime)
    }

    @Test
    fun pythonAndNodeJsonRpcRoundTripAndReadOnlyCodeMountIsolation() = runBlocking {
        val cacheDir = temp.newFolder("cache")
        val dataRoot = temp.newFolder("data")
        val capturedRequests = mutableListOf<UbuntuSubprocessRequest>()

        val fakeRunner = object : UbuntuSubprocessRunner {
            override fun isAvailable(requireRootless: Boolean): Boolean = true
            override suspend fun run(request: UbuntuSubprocessRequest): UbuntuSubprocessResult {
                capturedRequests += request
                val req = JSONObject(request.env.getValue("NEXO_PLUGIN_RPC_REQUEST"))
                val rpcId = req.getInt("id")
                val params = req.getJSONObject("params")
                val handler = params.getString("handler")
                val inputVal = params.getJSONObject("args").optString("msg")
                val reply = JSONObject()
                    .put("jsonrpc", "2.0")
                    .put("id", rpcId)
                    .put("result", JSONObject().put("echo", "$handler:$inputVal"))
                return UbuntuSubprocessResult(
                    exitCode = 0,
                    stdout = "non-json diagnostic line\n${reply}\n",
                    stderr = "minor stderr note\n",
                )
            }
        }

        val logs = mutableListOf<String>()
        val backend = UbuntuPluginSubprocessBackend(
            cacheRootProvider = { cacheDir },
            dataDirProvider = { id -> File(dataRoot, id).apply { mkdirs() } },
            preferencesProvider = { _, _ -> JSONObject().put("lang", "zh") },
            runnerProvider = { fakeRunner },
            appendLog = { _, level, msg -> logs += "$level:$msg" },
            defaultRootlessForTrusted = false,
        )

        val (pyRecord, pyRuntime) = fixtureRecord("dev.pytool", "python", "backend/main.py", "dev")
        val pyOut = backend.invoke(
            Plugin2BackendInvocation(pyRecord, pyRuntime, "tools.run", JSONObject().put("msg", "hello-py")),
        ) { _, _ -> JSONObject().put("ok", true) }
        assertEquals("tools.run:hello-py", pyOut.getString("echo"))

        val (nodeRecord, nodeRuntime) = fixtureRecord("third.nodetool", "node", "backend/main.js", "zip")
        val nodeOut = backend.invoke(
            Plugin2BackendInvocation(nodeRecord, nodeRuntime, "tools.run", JSONObject().put("msg", "hello-node")),
        ) { _, _ -> JSONObject().put("ok", true) }
        assertEquals("tools.run:hello-node", nodeOut.getString("echo"))

        assertEquals(2, capturedRequests.size)
        val pyReq = capturedRequests[0]
        val nodeReq = capturedRequests[1]

        // Python & Node commands invoke respective interpreters in read-only code mount.
        assertTrue(pyReq.command.joinToString(" ").contains("python3"))
        assertTrue(nodeReq.command.joinToString(" ").contains("node"))
        assertEquals(UbuntuPluginSubprocessBackend.GUEST_CODE_MOUNT, pyReq.workDir)

        // Third-party imported plugin MUST ALWAYS force requireRootless = true, isolate host storage, and restrict direct network.
        assertFalse(pyReq.requireRootless)
        assertFalse(pyReq.isolateFromHostStorage)
        assertFalse(pyReq.restrictDirectNetwork)
        assertTrue(nodeReq.requireRootless)
        assertTrue(nodeReq.isolateFromHostStorage)
        assertTrue(nodeReq.restrictDirectNetwork)

        // Both Python & Node plugins mount private data dir to /nexo-plugin-data (never an unmounted host path).
        assertEquals(UbuntuPluginSubprocessBackend.GUEST_DATA_MOUNT, pyReq.env["NEXO_PLUGIN_DATA_DIR"])
        assertEquals(UbuntuPluginSubprocessBackend.GUEST_DATA_MOUNT, nodeReq.env["NEXO_PLUGIN_DATA_DIR"])
        assertEquals(
            UbuntuPluginSubprocessBackend.GUEST_DATA_MOUNT,
            pyReq.extraWritableMounts[File(dataRoot, pyRecord.id).absolutePath],
        )
        assertEquals(
            UbuntuPluginSubprocessBackend.GUEST_DATA_MOUNT,
            nodeReq.extraWritableMounts[File(dataRoot, nodeRecord.id).absolutePath],
        )
        assertTrue(nodeReq.env["HTTP_PROXY"].orEmpty().startsWith("http://127.0.0.1:"))
        assertEquals(nodeReq.env["HTTP_PROXY"], nodeReq.env["HTTPS_PROXY"])
        assertEquals("1", nodeReq.env["NODE_USE_ENV_PROXY"])
        assertFalse(pyReq.env.containsKey("HTTP_PROXY"))

        // Read-only code mount uses staged temp copy (never raw installDir or /sdcard).
        val mountedHostPath = nodeReq.extraReadOnlyMounts.entries.single().key
        assertEquals(UbuntuPluginSubprocessBackend.GUEST_CODE_MOUNT, nodeReq.extraReadOnlyMounts.entries.single().value)
        assertNotEquals(File(nodeRecord.installDir).canonicalPath, File(mountedHostPath).canonicalPath)
        assertFalse(mountedHostPath.contains("/sdcard"))
        assertTrue(logs.any { it.contains("non-json diagnostic line") })
        assertTrue(logs.any { it.contains("minor stderr note") })
    }

    @Test
    fun thirdPartyProotOmitsHostStorageAndReverseBridgeProxyEnforcesDomainWhitelist() = runBlocking {
        val isolatedPayload = ProotCommandBuilder.payload(
            rootfsPath = "/data/nexo/rootfs",
            command = "python3 main.py",
            nativeDirectory = temp.newFolder("fake_native"),
            workspace = "/data/nexo/workspace",
            inputsWorkspace = "/data/nexo/inputs",
            tempDirectory = temp.newFolder("fake_tmp"),
            publicStorageGranted = true,
            extraReadOnlyMounts = mapOf("/data/nexo/staged-code" to UbuntuPluginSubprocessBackend.GUEST_CODE_MOUNT),
            extraWritableMounts = mapOf("/data/nexo/plugin-data" to UbuntuPluginSubprocessBackend.GUEST_DATA_MOUNT),
            isolateFromHostStorage = true,
            restrictDirectNetwork = true,
        )
        assertTrue(isolatedPayload.contains("/data/nexo/plugin-data:/nexo-plugin-data"))
        assertTrue(isolatedPayload.contains("/data/nexo/staged-code:/nexo-plugin-code"))
        assertTrue(isolatedPayload.contains("NEXO_NETWORK_ISOLATED=1"))
        assertFalse("Third-party isolated PRoot must NOT mount /workspace", isolatedPayload.contains(":/workspace"))
        assertFalse("Third-party isolated PRoot must NOT mount /nexo-inputs", isolatedPayload.contains(":/nexo-inputs"))
        assertFalse("Third-party isolated PRoot must NOT mount /storage/emulated/0", isolatedPayload.contains("/storage/emulated/0"))

        val forwardedUrls = mutableListOf<String>()
        Plugin2ReverseHostBridge(
            isolatedExport = false,
            networkUrlValidator = { rawUrl ->
                if (!rawUrl.startsWith("http://api.allowed.example/") && !rawUrl.startsWith("https://api.allowed.example/")) {
                    throw Plugin2InvocationDenied("domain not declared", "PLUGIN2_DOMAIN_NOT_DECLARED")
                }
            },
            hostBridge = { method, params ->
                assertEquals("network.fetch", method)
                forwardedUrls += params.getString("url")
                JSONObject().put("ok", true).put(
                    "result",
                    JSONObject().put("status", 200).put("contentType", "application/json").put("body", """{"proxied":true}"""),
                )
            },
        ).use { bridge ->
            val port = URL(bridge.proxyUrl).port

            fun rawProxyExchange(requestLine: String): String {
                Socket("127.0.0.1", port).use { sock ->
                    sock.soTimeout = 5_000
                    sock.getOutputStream().write("$requestLine\r\nHost: test\r\nConnection: close\r\n\r\n".toByteArray(Charsets.UTF_8))
                    sock.getOutputStream().flush()
                    return sock.getInputStream().bufferedReader(Charsets.UTF_8).readText()
                }
            }

            // 1. Raw CONNECT tunnel is blocked with 403
            val connectResp = rawProxyExchange("CONNECT api.allowed.example:443 HTTP/1.1")
            assertTrue(connectResp.startsWith("HTTP/1.1 403"))
            assertTrue(connectResp.contains("PLUGIN2_USE_HOST_BRIDGE_FETCH"))

            // 2. Undeclared domain is blocked with 403
            val blockedResp = rawProxyExchange("GET http://evil.example/steal HTTP/1.1")
            assertTrue(blockedResp.startsWith("HTTP/1.1 403"))
            assertTrue(blockedResp.contains("PLUGIN2_DOMAIN_NOT_DECLARED"))

            // 3. Whitelisted URL forwards through hostBridge("network.fetch", ...)
            val okResp = rawProxyExchange("GET http://api.allowed.example/ping HTTP/1.1")
            assertTrue(okResp.startsWith("HTTP/1.1 200"))
            assertTrue(okResp.contains("""{"proxied":true}"""))
            assertEquals(listOf("http://api.allowed.example/ping"), forwardedUrls)
        }
    }

    @Test
    fun reverseHostBridgeEnforcesTokenAuthAndIsolatedExportLock() = runBlocking {
        val bridge = Plugin2ReverseHostBridge(
            isolatedExport = false,
            hostBridge = { method, params ->
                JSONObject().put("ok", true).put("result", JSONObject().put("called", method).put("key", params.optString("key")))
            },
        )
        bridge.use { server ->
            // 1. Missing/bad token -> 401
            val badConn = (URL(server.url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("X-Nexo-Plugin-Token", "wrong-token")
            }
            badConn.outputStream.use { it.write("""{"jsonrpc":"2.0","id":1,"method":"storage.get","params":{"key":"k"}}""".toByteArray()) }
            assertEquals(401, badConn.responseCode)

            // 2. Valid token -> 200 JSON-RPC 2.0 response
            val okConn = (URL(server.url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("X-Nexo-Plugin-Token", server.token)
            }
            okConn.outputStream.use { it.write("""{"jsonrpc":"2.0","id":7,"method":"storage.get","params":{"key":"theme"}}""".toByteArray()) }
            assertEquals(200, okConn.responseCode)
            val body = JSONObject(okConn.inputStream.bufferedReader().readText())
            assertTrue(body.getBoolean("ok"))
            assertEquals(7, body.getInt("id"))
            assertEquals("storage.get", body.getJSONObject("result").getString("called"))
            assertEquals("theme", body.getJSONObject("result").getString("key"))
        }

        // 3. Isolated export rejects reverse bridge calls with 403 even with valid token
        Plugin2ReverseHostBridge(
            isolatedExport = true,
            hostBridge = { _, _ -> JSONObject().put("ok", true) },
        ).use { isolated ->
            val conn = (URL(isolated.url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("X-Nexo-Plugin-Token", isolated.token)
            }
            conn.outputStream.use { it.write("""{"jsonrpc":"2.0","id":1,"method":"storage.get","params":{}}""".toByteArray()) }
            assertEquals(403, conn.responseCode)
        }
    }

    @Test
    fun timeoutNonZeroExitAndUnavailableRunnerSurfaceStructuredErrors() = runBlocking {
        val cacheDir = temp.newFolder("cache_err")
        val dataRoot = temp.newFolder("data_err")
        val (record, runtime) = fixtureRecord("dev.errtool", "python", "main.py", "dev")

        // Timeout -> PLUGIN2_TIMEOUT
        val timeoutBackend = UbuntuPluginSubprocessBackend(
            cacheRootProvider = { cacheDir },
            dataDirProvider = { File(dataRoot, it).apply { mkdirs() } },
            preferencesProvider = { _, _ -> JSONObject() },
            runnerProvider = {
                object : UbuntuSubprocessRunner {
                    override fun isAvailable(requireRootless: Boolean): Boolean = true
                    override suspend fun run(request: UbuntuSubprocessRequest) =
                        UbuntuSubprocessResult(exitCode = -2, timedOut = true, stderr = "killed")
                }
            },
        )
        val timeoutErr = runCatching {
            timeoutBackend.invoke(Plugin2BackendInvocation(record, runtime, "tools.run", timeoutMs = 2_000L)) { _, _ ->
                JSONObject().put("ok", true)
            }
        }.exceptionOrNull()
        assertEquals("PLUGIN2_TIMEOUT", (timeoutErr as? Plugin2InvocationDenied)?.code)

        // Non-zero exit -> failure message includes stderr
        val crashBackend = UbuntuPluginSubprocessBackend(
            cacheRootProvider = { cacheDir },
            dataDirProvider = { File(dataRoot, it).apply { mkdirs() } },
            preferencesProvider = { _, _ -> JSONObject() },
            runnerProvider = {
                object : UbuntuSubprocessRunner {
                    override fun isAvailable(requireRootless: Boolean): Boolean = true
                    override suspend fun run(request: UbuntuSubprocessRequest) =
                        UbuntuSubprocessResult(exitCode = 1, stderr = "ZeroDivisionError: division by zero")
                }
            },
        )
        val crashErr = runCatching {
            crashBackend.invoke(Plugin2BackendInvocation(record, runtime, "tools.run")) { _, _ ->
                JSONObject().put("ok", true)
            }
        }.exceptionOrNull()
        assertTrue(crashErr?.message.orEmpty().contains("ZeroDivisionError"))
    }
}
