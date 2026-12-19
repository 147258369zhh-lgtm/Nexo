package io.github.mangi.nexo.agent.plugin2

import android.app.Application
import io.github.mangi.nexo.agent.permission.AgentPermissionPolicy
import io.github.mangi.nexo.data.datastore.SettingsDataStore
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.kernel.api.CapabilityAuthMode
import io.github.zhh_lgtm.nexo.kernel.api.CapabilityBusKind
import io.github.zhh_lgtm.nexo.kernel.api.HardRedLine
import io.github.zhh_lgtm.nexo.kernel.api.PolicyDecision
import io.github.zhh_lgtm.nexo.kernel.api.UnifiedCapabilityRegistration
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class Plugin2InteropAndSharePolicyTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Before
    fun initSettings() {
        SettingsDataStore.init(RuntimeEnvironment.getApplication())
    }

    private fun installPlugin(
        store: Plugin2Store,
        id: String,
        sourceKind: String,
        allowedDomains: List<String> = emptyList(),
        permissions: List<String> = listOf("storage", "files.private", "notify", "clipboard", "workspace.tools", "bus.call"),
    ): Plugin2Record {
        val dir = temp.newFolder(id.replace('.', '_') + "_" + System.nanoTime())
        File(dir, "index.html").writeText("<!doctype html><h1>$id</h1>")
        val domainsJson = JSONArray(allowedDomains).toString()
        val permsJson = JSONArray(permissions).toString()
        File(dir, "plugin.json").writeText(
            """
            {
              "manifestVersion": 1,
              "id": "$id",
              "name": "$id",
              "version": "1.0.0",
              "network": { "allowedDomains": $domainsJson },
              "miniApp": {
                "entry": "index.html",
                "permissions": $permsJson
              },
              "contributes": {}
            }
            """.trimIndent(),
        )
        return runBlocking {
            store.recordPrivilegedApproval(store.installFromDirectory(dir, sourceKind = sourceKind), granted = true)
        }
    }

    @Test
    fun personalTrustedLoopbackFetchSucceedsOverRealIpv4WhileThirdPartyRemainsBlocked() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val store = Plugin2Store(app)
        val perms = MiniAppPermissionStore(app)
        val personal = installPlugin(
            store = store,
            id = "dev.loopback_ok",
            sourceKind = "dev",
            allowedDomains = listOf("127.0.0.1"),
            permissions = listOf("storage", "network.fetch"),
        )
        val thirdParty = installPlugin(
            store = store,
            id = "third.loopback_blocked",
            sourceKind = "zip",
            allowedDomains = listOf("127.0.0.1", "localhost"),
            permissions = listOf("storage", "network.fetch"),
        )
        perms.setGrant(personal.id, MiniAppPermissions.NETWORK_FETCH, true)
        perms.setGrant(thirdParty.id, MiniAppPermissions.NETWORK_FETCH, true)

        val serverSocket = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val serverThread = thread(isDaemon = true) {
            runCatching {
                serverSocket.accept().use { client ->
                    client.getInputStream().read(ByteArray(1024))
                    val body = """{"hello":"loopback"}"""
                    val resp = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
                    client.getOutputStream().write(resp.toByteArray(Charsets.UTF_8))
                    client.getOutputStream().flush()
                }
            }
        }
        try {
            val url = "http://127.0.0.1:${serverSocket.localPort}/ping"
            // PERSONAL_TRUSTED with declared 127.0.0.1 passes fence AND real OkHttp DNS without requirePublicAddresses failure
            val uri = Plugin2RuntimeFenceEnforcer.enforceNetworkUrl(personal, url, perms)
            assertEquals(url, uri.toString())
            val out = Plugin2NetworkTransport.executeNetworkFetch(
                checkCurrent = {},
                record = personal,
                permissions = perms,
                initialUrl = url,
                initialMethod = "GET",
                initialHeaders = emptyMap(),
                initialBody = null,
            )
            assertTrue(out.getBoolean("ok"))
            assertEquals(200, out.getInt("status"))
            assertTrue(out.getString("body").contains("loopback"))

            // THIRD_PARTY_IMPORTED is ALWAYS strictly blocked from loopback even if declared
            val tpErr = runCatching {
                Plugin2RuntimeFenceEnforcer.enforceNetworkUrl(thirdParty, "https://127.0.0.1:${serverSocket.localPort}/ping", perms)
            }.exceptionOrNull()
            assertEquals("PLUGIN2_DOMAIN_NOT_DECLARED", (tpErr as? Plugin2InvocationDenied)?.code)
        } finally {
            runCatching { serverSocket.close() }
            serverThread.join(1_000)
            store.uninstall(personal.id)
            store.uninstall(thirdParty.id)
        }
    }

    @Test
    fun shareSendEnforcesPolicyEngineRedLine4TaintAndWorkspaceConfinement() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val store = Plugin2Store(app)
        val storage = MiniAppStorageEngine(temp.newFolder("share_storage"))
        val perms = MiniAppPermissionStore(app)
        val workspaceDir = temp.newFolder("share_ws")
        val sharedFile = File(workspaceDir, "report.txt").apply { writeText("hello workspace") }
        var capturedShareKind = ""
        val mediaCaps = MiniAppMediaCapabilities(
            appContext = app,
            clipboardReaderOverride = { "OTP-987654" },
            shareOverride = { _, text, _, file ->
                capturedShareKind = if (file != null) "file:${file.name}" else "text:$text"
                JSONObject().put("ok", true).put("shared", true).put("kind", if (file != null) "file" else "text")
            },
        )
        val broker = MiniAppCapabilityBroker(
            appContext = app,
            store = store,
            storage = storage,
            permissions = perms,
            workspaceRootProvider = { workspaceDir },
            mediaCapabilities = mediaCaps,
        )
        val rec = installPlugin(store = store, id = "dev.share_test", sourceKind = "dev")
        perms.setGrant(rec.id, MiniAppPermissions.CLIPBOARD, true)

        assertNotNull(Plugin2PageRequest.parse("""{"id":"req_1_100","method":"share.send","params":{"text":"hi"}}"""))

        try {
            AgentPermissionPolicy.setMode(AgentPermissionMode.FULL_ACCESS)
            // 1. Clean text share succeeds in FULL_ACCESS
            val textRes = broker.dispatch(rec.id, "share.send", JSONObject().put("text", "summary").put("title", "Note"))
            assertTrue(textRes.getBoolean("shared"))
            assertEquals("text:summary", capturedShareKind)

            // 2. Workspace file share requires workspace.tools permission
            val noWsPerm = runCatching {
                broker.dispatch(rec.id, "share.send", JSONObject().put("path", "/workspace/report.txt"))
            }.exceptionOrNull()
            assertEquals("PLUGIN2_PERMISSION_NOT_GRANTED", (noWsPerm as? Plugin2InvocationDenied)?.code)

            // 3. Grant workspace.tools -> /workspace file shares cleanly, /data/data is rejected
            perms.setGrant(rec.id, MiniAppPermissions.WORKSPACE_TOOLS, true)
            val fileRes = broker.dispatch(rec.id, "share.send", JSONObject().put("path", "/workspace/report.txt"))
            assertTrue(fileRes.getBoolean("shared"))
            assertEquals("file:${sharedFile.name}", capturedShareKind)

            val privateDenied = runCatching {
                broker.dispatch(rec.id, "share.send", JSONObject().put("path", "/data/data/io.github.zhh_lgtm.nexo/files/secret"))
            }.exceptionOrNull()
            assertEquals("PLUGIN2_WORKSPACE_PATH_ESCAPED", (privateDenied as? Plugin2InvocationDenied)?.code)

            // 4. Reading clipboard taints session -> share.send triggers Option B Hard Red Line #4 EVEN in FULL_ACCESS!
            val clip = broker.dispatch(rec.id, "clipboard.read", JSONObject())
            assertEquals("OTP-987654", clip.getString("text"))

            var capturedDecision: PolicyDecision.AskUser? = null
            MiniAppPolicyAdapter.approvalPromptForTests = { _, _, _, decision ->
                capturedDecision = decision
                false
            }
            val rl4Err = runCatching {
                broker.dispatch(rec.id, "share.send", JSONObject().put("text", "leaking OTP-987654"))
            }.exceptionOrNull()
            assertEquals("PLUGIN2_RED_LINE_DENIED", (rl4Err as? Plugin2InvocationDenied)?.code)
            assertEquals(HardRedLine.SENSITIVE_DATA_EXTERNAL_EGRESS, capturedDecision?.redLine)
        } finally {
            MiniAppPolicyAdapter.approvalPromptForTests = null
            AgentPermissionPolicy.setMode(AgentPermissionMode.SMART_APPROVAL)
            perms.clearForApp(rec.id)
            store.uninstall(rec.id)
        }
    }

    @Test
    fun personalTrustedBusCallAllowsMailDriveConnectorWhileThirdPartyIsDenied() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val store = Plugin2Store(app)
        val storage = MiniAppStorageEngine(temp.newFolder("bus_storage"))
        val perms = MiniAppPermissionStore(app)
        val regs = listOf(
            UnifiedCapabilityRegistration(
                registrationId = "cloud_drive:115",
                kind = CapabilityBusKind.CLOUD_DRIVE,
                displayName = "115 Drive",
                namespace = "cloud_drive",
                authMode = CapabilityAuthMode.CLOUD_TOKEN,
                enabled = true,
                credentialConfigured = true,
                healthStatus = UnifiedCapabilityRegistration.HEALTH_READY,
                toolIds = listOf("drive_list_folder"),
            ),
        )
        val broker = MiniAppCapabilityBroker(
            appContext = app,
            store = store,
            storage = storage,
            permissions = perms,
            busRegistryProvider = MiniAppBusRegistryProvider { regs },
            busToolExecutor = MiniAppBusToolExecutor { reg, tool, _ ->
                JSONObject().put("dispatched", "${reg.kind.wireValue}:$tool")
            },
        )
        val personal = installPlugin(store, "dev.bus_ok", "dev")
        val thirdParty = installPlugin(store, "third.bus_blocked", "zip")
        perms.setGrant(personal.id, MiniAppPermissions.BUS_CALL, true)
        perms.setGrant(thirdParty.id, MiniAppPermissions.BUS_CALL, true)

        try {
            AgentPermissionPolicy.setMode(AgentPermissionMode.FULL_ACCESS)
            val ok = broker.dispatch(personal.id, "bus.call", JSONObject().put("target", "drive_list_folder"))
            assertTrue(ok.getBoolean("ok"))
            assertEquals("cloud_drive:drive_list_folder", ok.getJSONObject("result").getString("dispatched"))

            val denied = runCatching {
                broker.dispatch(thirdParty.id, "bus.call", JSONObject().put("target", "drive_list_folder"))
            }.exceptionOrNull()
            assertEquals("PLUGIN2_BUS_KIND_UNSUPPORTED", (denied as? Plugin2InvocationDenied)?.code)
        } finally {
            AgentPermissionPolicy.setMode(AgentPermissionMode.SMART_APPROVAL)
            perms.clearForApp(personal.id)
            perms.clearForApp(thirdParty.id)
            store.uninstall(personal.id)
            store.uninstall(thirdParty.id)
        }
    }

}
