package io.github.mangi.nexo.agent.plugin2

import io.github.mangi.nexo.agent.approval.pluginBridgeAudit
import io.github.mangi.nexo.data.datastore.SettingsDataStore
import android.app.Application
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
class MiniAppToolExportTest {
    @get:Rule val folder = TemporaryFolder()

    @Before fun initializePermissionSettings() {
        SettingsDataStore.init(RuntimeEnvironment.getApplication())
    }

    @Test fun crossPluginToolNeedsMatchingContractAndFreshApproval() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val store = Plugin2Store(context)
        val permissions = MiniAppPermissionStore(context)
        val caller = install(store, "export.caller", miniApp = true)
        val provider = install(store, "export.provider", exported = true)
        val privateProvider = install(store, "export.private")
        permissions.setGrant(caller.id, MiniAppPermissions.TOOLS_INVOKE, true)
        var invocationCount = 0
        val broker = MiniAppCapabilityBroker(context, store, MiniAppStorageEngine(folder.newFolder()), permissions,
            toolInvoker = { target, args, isolated ->
                assertEquals(provider.id, target.plugin.id)
                assertEquals("fixture", args.getString("label"))
                assertTrue(isolated)
                invocationCount++
                JSONObject().put("label", "answer").put("internal", "private").put("nested", JSONObject().put("x", "value"))
            })

        val name = Plugin2Store.qualifyToolName(provider.id, "fixture")
        val listed = broker.dispatch(caller.id, "tools.list").getJSONArray("tools").getJSONObject(0)
        assertEquals(name, listed.getString("name"))
        assertEquals(provider.id, listed.getString("providerId"))
        assertEquals(2, listed.getInt("contractVersion"))
        val call = JSONObject().put("name", name).put("providerId", provider.id)
            .put("providerVersion", provider.version).put("contractVersion", 2)
            .put("args", JSONObject().put("label", "fixture"))
        val check = JSONObject(call.toString()).put("target", name)
            .put("capability", MiniAppPermissions.TOOLS_INVOKE).put("action", "tools.invoke")
        suspend fun availabilityReason(params: JSONObject) =
            broker.dispatch(caller.id, "permissions.check", params).getString("reason")

        assertEquals("PLUGIN2_TOOL_APPROVAL_REQUIRED", availabilityReason(check))
        assertEquals("PLUGIN2_TOOL_CONTRACT_MISMATCH", availabilityReason(JSONObject(check.toString()).put("contractVersion", 1)))
        assertEquals("PLUGIN2_TOOL_ARGUMENT_INVALID", availabilityReason(JSONObject(check.toString()).put("args", JSONObject())))
        assertEquals(0, invocationCount)

        assertDenied("PLUGIN2_TOOL_NOT_EXPORTED") {
            broker.dispatch(caller.id, "tools.invoke", JSONObject()
                .put("name", Plugin2Store.qualifyToolName(privateProvider.id, "fixture")))
        }
        assertDenied("PLUGIN2_TOOL_CONTRACT_MISMATCH") {
            broker.dispatch(caller.id, "tools.invoke", JSONObject(call.toString()).put("contractVersion", 1),
                approveToolCall = { error("must reject before approval") })
        }
        assertDenied("PLUGIN2_TOOL_ARGUMENT_INVALID") {
            broker.dispatch(caller.id, "tools.invoke", JSONObject(call.toString()).put("args", JSONObject()),
                approveToolCall = { error("must reject before approval") })
        }
        assertDenied("PLUGIN2_TOOL_APPROVAL_REQUIRED") { broker.dispatch(caller.id, "tools.invoke", call) }
        assertDenied("PLUGIN2_PERMISSION_NOT_GRANTED") {
            broker.dispatch(caller.id, "tools.invoke", call, approveToolCall = {
                permissions.setGrant(caller.id, MiniAppPermissions.TOOLS_INVOKE, false)
                true
            })
        }
        assertEquals(0, invocationCount)
        permissions.setGrant(caller.id, MiniAppPermissions.TOOLS_INVOKE, true)

        assertDenied("PLUGIN2_SESSION_CHANGED") {
            broker.dispatch(caller.id, "tools.invoke", call, approveToolCall = {
                broker.clearPluginSessionState(caller.id)
                true
            })
        }
        assertEquals(0, invocationCount)
        var requestId = ""
        val result = broker.dispatch(caller.id, "tools.invoke", call, approveToolCall = { request ->
            assertEquals(caller.id, request.requesterId)
            assertEquals(provider.id, request.providerId)
            assertEquals(64, request.argumentsDigest.length)
            assertEquals(64, request.schemaDigest.length)
            requestId = request.id
            true
        }).getJSONObject("result")
        assertEquals(1, invocationCount)
        assertEquals("answer", result.getString("label"))
        assertFalse(result.has("internal"))
        assertFalse(result.has("nested"))
        val audit = pluginBridgeAudit(context).records().filter { it.optString("request_id") == requestId }
        assertEquals(listOf("admitted", "result_ready"), audit.map { it.getString("stage") })
        assertTrue(audit.all { it.getString("target_plugin_id") == provider.id && !it.has("parameters") })
        assertDenied("PLUGIN2_TOOL_APPROVAL_REQUIRED") { broker.dispatch(caller.id, "tools.invoke", call) }
        assertEquals(1, invocationCount)
    }

    @Test fun regrantDoesNotRestoreAPendingApprovalOrReleaseAnInFlightResult() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val store = Plugin2Store(context)
        val permissions = MiniAppPermissionStore(context)
        val caller = install(store, "renewal.caller", miniApp = true)
        val provider = install(store, "renewal.provider", exported = true)
        val capability = MiniAppPermissions.TOOLS_INVOKE
        permissions.setGrant(caller.id, capability, true)
        fun renewGrant() {
            permissions.setGrant(caller.id, capability, false)
            permissions.setGrant(caller.id, capability, true)
        }

        var invocations = 0
        var renewDuringExecution = true
        val broker = MiniAppCapabilityBroker(context, store, MiniAppStorageEngine(folder.newFolder()), permissions,
            toolInvoker = { _, _, _ ->
                invocations++
                if (renewDuringExecution) renewGrant()
                JSONObject().put("label", "fixture result")
            })
        val call = JSONObject().put("name", Plugin2Store.qualifyToolName(provider.id, "fixture"))
            .put("providerId", provider.id).put("providerVersion", provider.version).put("contractVersion", 2)
            .put("args", JSONObject().put("label", "fixture"))
        var pendingId = ""
        assertDenied("PLUGIN2_TOOL_GRANT_CHANGED") {
            broker.dispatch(caller.id, "tools.invoke", call, approveToolCall = { request ->
                pendingId = request.id
                renewGrant()
                true
            })
        }
        assertEquals(0, invocations)

        var inFlightId = ""
        assertDenied("PLUGIN2_TOOL_GRANT_CHANGED") {
            broker.dispatch(caller.id, "tools.invoke", call, approveToolCall = { request ->
                inFlightId = request.id
                true
            })
        }
        assertEquals(1, invocations)
        val journal = pluginBridgeAudit(context)
        io.github.mangi.nexo.storage.NexoRunDatabase.closeForTests()
        val events = journal.records()
        val pending = events.single { it.optString("request_id") == pendingId }
        assertEquals("denied", pending.getString("stage"))
        assertEquals("PLUGIN2_TOOL_GRANT_CHANGED", pending.getString("reason"))
        val inFlight = events.filter { it.optString("request_id") == inFlightId }
        assertEquals(listOf("admitted", "result_withheld"), inFlight.map { it.getString("stage") })
        assertEquals("PLUGIN2_TOOL_GRANT_CHANGED", inFlight.last().getString("reason"))

        renewDuringExecution = false
        val result = broker.dispatch(caller.id, "tools.invoke", call, approveToolCall = { true })
        assertEquals("fixture result", result.getJSONObject("result").getString("label"))
        assertEquals(2, invocations)
    }

    @Test fun revocationEndsUnansweredToolApprovalAndRecordsDenial() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val store = Plugin2Store(context)
        val perms = MiniAppPermissionStore(context)
        val caller = install(store, "pending.caller", miniApp = true)
        val provider = install(store, "pending.provider", exported = true)
        perms.setGrant(caller.id, MiniAppPermissions.TOOLS_INVOKE, true)
        var invoked = 0
        val broker = MiniAppCapabilityBroker(context, store, MiniAppStorageEngine(folder.newFolder()), perms,
            toolInvoker = { _, _, _ -> invoked++; JSONObject() })
        val args = JSONObject().put("name", Plugin2Store.qualifyToolName(provider.id, "fixture"))
            .put("providerId", provider.id).put("providerVersion", provider.version).put("contractVersion", 2)
            .put("args", JSONObject().put("label", "fixture"))
        val opened = CompletableDeferred<String>()
        val closed = CompletableDeferred<Unit>()
        val pending = async {
            assertDenied("PLUGIN2_PERMISSION_NOT_GRANTED") {
                broker.dispatch(caller.id, "tools.invoke", args, approveToolCall = {
                    opened.complete(it.id)
                    try { awaitCancellation() } finally { closed.complete(Unit) }
                })
            }
        }
        val requestId = withTimeout(5_000) { opened.await() }
        perms.setGrant(caller.id, MiniAppPermissions.TOOLS_INVOKE, false)
        withTimeout(5_000) { pending.await() }
        assertTrue(closed.isCompleted)
        assertEquals(0, invoked)
        val row = pluginBridgeAudit(context).records().single { it.optString("request_id") == requestId }
        assertEquals("denied", row.getString("stage"))
        assertEquals("PLUGIN2_PERMISSION_NOT_GRANTED", row.getString("reason"))
    }

    private suspend fun assertDenied(code: String, call: suspend () -> Any) {
        assertEquals(code, (runCatching { call() }.exceptionOrNull() as? Plugin2InvocationDenied)?.code)
    }

    private suspend fun install(store: Plugin2Store, id: String, miniApp: Boolean = false, exported: Boolean = false): Plugin2Record {
        val dir = folder.newFolder()
        val manifest = JSONObject().put("manifestVersion", 1).put("id", id).put("name", id).put("version", "1.0.0")
        if (miniApp) {
            manifest.put("miniApp", JSONObject().put("entry", "index.html")
                .put("permissions", JSONArray().put(MiniAppPermissions.TOOLS_INVOKE)))
            manifest.put("contributes", JSONObject())
            File(dir, "index.html").writeText("<!doctype html><title>Fixture</title>")
        } else {
            val tool = JSONObject().put("id", "fixture").put("title", "Fixture").put("description", "Test fixture")
                .put("inputSchema", "schema.json").put("handler", "main")
            if (exported) tool.put("export", JSONObject().put("contractVersion", 2)
                .put("resultFields", JSONArray().put("label").put("nested")))
            manifest.put("runtime", JSONObject().put("type", "quickjs").put("entry", "index.js"))
                .put("contributes", JSONObject().put("tools", JSONArray().put(tool)))
            File(dir, "index.js").writeText("function main() { return {}; }")
            File(dir, "schema.json").writeText(
                """{"type":"object","additionalProperties":false,"required":["label"],"properties":{"label":{"type":"string"}}}""",
            )
        }
        File(dir, "plugin.json").writeText(manifest.toString())
        return store.recordPrivilegedApproval(store.installFromDirectory(dir), true)
    }
}
