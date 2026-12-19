package io.github.mangi.nexo.agent.plugin2

import io.github.mangi.nexo.agent.approval.pluginBridgeAudit
import android.Manifest
import android.app.Application
import io.github.mangi.nexo.data.datastore.SettingsDataStore
import java.io.File
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class Plugin2RuntimeApprovalTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun staleRevisionCannotUseAnApprovedReplacement() {
        val manifest = Plugin2ManifestParser.parse(manifestJson().toString())
        val record = Plugin2Record(
            id = manifest.id, version = manifest.version, enabled = true, approved = true,
            sourceKind = "dev", sourcePath = "source", installDir = "installed", installedAt = 1, updatedAt = 2,
            manifest = manifest,
        )
        assertSame(record, requirePlugin2InvocationRecord(record, record, safeMode = false))
        for (replacement in listOf(null, record.copy(installDir = "replacement"), record.copy(updatedAt = 3),
            record.copy(approved = false), record.copy(enabled = false), record.copy(trippedReason = "blocked"))) {
            assertThrows(Plugin2InvocationDenied::class.java) {
                requirePlugin2InvocationRecord(replacement, record, safeMode = false)
            }
        }
        assertThrows(Plugin2InvocationDenied::class.java) { requirePlugin2InvocationRecord(record, record, safeMode = true) }
    }

    @Test fun installationDoesNotAllowHandlerOrHostFileWritesBeforeApproval() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val manager = Plugin2RuntimeManager.get(app)
        val source = temp.newFolder()
        File(source, "plugin.json").writeText(manifestJson().toString())
        File(source, "index.js").writeText("function main() { return {}; }")
        val pending = manager.store.installFromDirectory(source)
        assertFalse(pending.approved)
        val handlerFailure = runCatching { manager.invokeHandler(pending.id, "main") }.exceptionOrNull()
        assertTrue(handlerFailure is Plugin2InvocationDenied)
        val writeFailure = runCatching {
            manager.invokeHostBridge(pending.id, "fs.write", JSONObject().put("uri", "data://proof").put("content", "unexpected"))
        }.exceptionOrNull()
        assertTrue(writeFailure is Plugin2InvocationDenied)
        assertFalse(File(manager.store.dataDirFor(pending.id), "proof").exists())
        assertEquals(0, manager.store.findRecord(pending.id)?.consecutiveFailures)
    }

    @Test fun privateFileBridgesHonorTheSameGrantAndRevocation() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        SettingsDataStore.init(app)
        val manager = Plugin2RuntimeManager.get(app)
        val source = temp.newFolder()
        File(source, "plugin.json").writeText(manifestJson().put("id", "fixture.file-grant").toString())
        File(source, "index.js").writeText("function main() { return {}; }")
        val record = manager.store.recordPrivilegedApproval(manager.store.installFromDirectory(source), true)
        val plainPath = JSONObject().put("uri", "data://proof.txt")
        val binaryPath = JSONObject().put("path", "proof.bin")
        val calls = listOf(
            "fs.write" to JSONObject(plainPath.toString()).put("content", "fixture"),
            "fs.read" to plainPath,
            "fs.exists" to plainPath,
            "fs.list" to JSONObject(),
            "fs.delete" to plainPath,
            "files.writeBase64" to JSONObject(binaryPath.toString()).put("base64", "Zml4dHVyZQ=="),
            "files.readBase64" to binaryPath,
        )
        MiniAppPolicyAdapter.approvalPromptForTests = { _, _, _, _ -> true }
        try {
            val stale = record.copy(updatedAt = record.updatedAt - 1)
            val staleResult = runCatching {
                manager.capabilityBroker.dispatch(record.id, "files.writeBase64", calls[5].second, stale)
            }.exceptionOrNull()
            assertEquals("PLUGIN2_INSTALLATION_CHANGED", (staleResult as? Plugin2InvocationDenied)?.code)

            // Older manifests receive their existing default private-file grant.
            for ((method, params) in calls) {
                assertTrue(manager.invokeHostBridge(record.id, method, params, record).getBoolean("ok"))
            }
            manager.invokeHostBridge(record.id, "fs.write", calls.first().second, record)
            manager.permissionStore.setGrant(record.id, MiniAppPermissions.FILES_PRIVATE, false)
            for ((method, params) in calls) {
                val failure = runCatching { manager.invokeHostBridge(record.id, method, params, record) }.exceptionOrNull()
                assertEquals(method, "PLUGIN2_PERMISSION_NOT_GRANTED", (failure as? Plugin2InvocationDenied)?.code)
            }
            assertEquals("fixture", File(manager.store.dataDirFor(record.id), "proof.txt").readText())
            manager.permissionStore.setGrant(record.id, MiniAppPermissions.FILES_PRIVATE, true)
            assertTrue(manager.invokeHostBridge(record.id, "fs.read", plainPath, record)
                .getJSONObject("result").getBoolean("exists"))
        } finally {
            MiniAppPolicyAdapter.approvalPromptForTests = null
        }
    }

    @Test fun miniAppMustDeclarePrivateFileAccess() = runBlocking {
        val manager = Plugin2RuntimeManager.get(RuntimeEnvironment.getApplication())
        val source = temp.newFolder()
        val manifest = manifestJson().put("id", "fixture.no-files")
            .put("miniApp", JSONObject().put("entry", "index.html")
                .put("permissions", org.json.JSONArray().put(MiniAppPermissions.STORAGE)))
        File(source, "plugin.json").writeText(manifest.toString())
        File(source, "index.js").writeText("function main() { return {}; }")
        File(source, "index.html").writeText("<!doctype html><title>Fixture</title>")
        val record = manager.store.recordPrivilegedApproval(manager.store.installFromDirectory(source), true)
        val failure = runCatching {
            manager.invokeHostBridge(record.id, "fs.write",
                JSONObject().put("uri", "data://proof").put("content", "fixture"), record)
        }.exceptionOrNull()
        assertEquals("PLUGIN2_PERMISSION_UNDECLARED", (failure as? Plugin2InvocationDenied)?.code)
        assertFalse(File(manager.store.dataDirFor(record.id), "proof").exists())
        val journal = pluginBridgeAudit(RuntimeEnvironment.getApplication())
        io.github.mangi.nexo.storage.NexoRunDatabase.closeForTests()
        val entry = journal.records().last()
        assertEquals(record.id, entry.getString("source_plugin_id"))
        assertEquals("fs.write", entry.getString("method"))
        assertEquals("PLUGIN2_PERMISSION_UNDECLARED", entry.getString("reason"))
        assertTrue(entry.getString("request_id").isNotBlank())
        assertFalse(entry.has("parameters"))
    }

    @Test fun pageDenialsCarryDistinctReasonCodesWithoutReturningResourceData() {
        for (reason in Plugin2PageAssetServer.RequestFailure.entries) {
            val response = Plugin2PageAssetServer.blockedPageRequest(reason)
            assertEquals(403, response.statusCode)
            assertEquals(reason.name, response.responseHeaders[Plugin2PageAssetServer.ERROR_CODE_HEADER])
            assertEquals(-1, response.data.use { it.read() })
        }
    }

    @Test fun actionQueryReportsBrowserAndRuntimePreconditionsWithoutInvokingTools() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val manager = Plugin2RuntimeManager.get(context)
        val source = temp.newFolder()
        val manifest = manifestJson().put("id", "fixture.capability-projection")
            .put("miniApp", JSONObject().put("entry", "index.html").put("permissions", JSONArray(listOf(
                MiniAppPermissions.CAMERA, MiniAppPermissions.FILES_IMPORT, MiniAppPermissions.TOOLS_INVOKE,
            ))))
            .put("contributes", JSONObject().put("tools", JSONArray().put(JSONObject()
                .put("id", "fixture").put("title", "Fixture").put("handler", "main").put("inputSchema", "schema.json"))))
        File(source, "plugin.json").writeText(manifest.toString())
        File(source, "index.js").writeText("function main() { throw new Error('Query must not run me'); }")
        File(source, "index.html").writeText("<!doctype html><title>Fixture</title>")
        File(source, "schema.json").writeText("""{"type":"object"}""")
        val record = manager.store.recordPrivilegedApproval(manager.store.installFromDirectory(source), true)
        suspend fun check(capability: String, action: String, fromPage: Boolean = true, target: String? = null): JSONObject =
            manager.invokeHostBridge(record.id, "permissions.check",
                JSONObject().put("capability", capability).put("action", action).put("target", target),
                expectedRecord = record, fromPage = fromPage).getJSONObject("result")

        val camera = MiniAppPermissions.CAMERA
        val cameraAction = "media.camera"
        assertEquals("PLUGIN2_PERMISSION_NOT_GRANTED", check(camera, cameraAction).getString("reason"))
        manager.permissionStore.setGrant(record.id, camera, true)
        shadowOf(context).denyPermissions(Manifest.permission.CAMERA)
        assertEquals("PLUGIN2_ANDROID_PERMISSION_REQUIRED", check(camera, cameraAction).getString("reason"))
        assertEquals("PLUGIN2_ACTION_UNSUPPORTED", check(camera, cameraAction, fromPage = false).getString("reason"))
        shadowOf(context).grantPermissions(Manifest.permission.CAMERA)
        assertTrue(check(camera, cameraAction).getBoolean("available"))
        assertEquals("PLUGIN2_PERMISSION_UNDECLARED",
            check(MiniAppPermissions.MICROPHONE, "media.microphone").getString("reason"))

        val files = MiniAppPermissions.FILES_IMPORT
        manager.permissionStore.setGrant(record.id, files, true)
        val fileCheck = check(files, "files.import")
        assertTrue(fileCheck.getBoolean("available"))
        assertTrue(fileCheck.getBoolean("requiresUserSelection"))
        assertEquals("PLUGIN2_ACTION_UNSUPPORTED", check(files, "files.import", fromPage = false).getString("reason"))

        val tools = MiniAppPermissions.TOOLS_INVOKE
        val name = Plugin2Store.qualifyToolName(record.id, "fixture")
        manager.permissionStore.setGrant(record.id, tools, true)
        assertTrue(check(tools, "tools.invoke", target = name).getBoolean("available"))
        assertTrue(record.resolveInstallFile("index.js").delete())
        assertEquals("PLUGIN2_TOOL_ENTRY_UNAVAILABLE", check(tools, "tools.invoke", target = name).getString("reason"))
        val denied = runCatching {
            manager.invokeHostBridge(record.id, "tools.invoke", JSONObject().put("name", name), record)
        }.exceptionOrNull()
        assertEquals("PLUGIN2_TOOL_ENTRY_UNAVAILABLE", (denied as? Plugin2InvocationDenied)?.code)
        assertEquals(0, manager.store.findRecord(record.id)?.consecutiveFailures)
    }

    private fun manifestJson() = JSONObject().put("manifestVersion", 1).put("id", "fixture.approval")
        .put("name", "Fixture").put("version", "1.0.0")
        .put("runtime", JSONObject().put("type", "quickjs").put("entry", "index.js"))
        .put("contributes", JSONObject().put("commands", org.json.JSONArray().put(JSONObject()
            .put("id", "fixture").put("name", "fixture").put("title", "Fixture").put("handler", "main"))))
}
