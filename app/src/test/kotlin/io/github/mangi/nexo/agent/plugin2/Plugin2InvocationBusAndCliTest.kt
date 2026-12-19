package io.github.mangi.nexo.agent.plugin2

import android.app.Application
import io.github.mangi.nexo.agent.artifact.NexoArtifactBus
import io.github.mangi.nexo.data.datastore.SettingsDataStore
import io.github.zhh_lgtm.nexo.kernel.api.ArtifactHandleKind
import io.github.zhh_lgtm.nexo.kernel.api.ArtifactInspectionMethod
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeRequest
import io.github.zhh_lgtm.nexo.kernel.api.PluginInvocationPath
import io.github.zhh_lgtm.nexo.kernel.api.PolicyOrigin
import io.github.zhh_lgtm.nexo.kernel.api.UbuntuSubprocessRequest
import io.github.zhh_lgtm.nexo.kernel.api.UbuntuSubprocessResult
import io.github.zhh_lgtm.nexo.kernel.api.UbuntuSubprocessRunner
import java.io.File
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class Plugin2InvocationBusAndCliTest {

    @get:Rule
    val temp = TemporaryFolder()

    @org.junit.Before
    fun initSettings() {
        SettingsDataStore.init(RuntimeEnvironment.getApplication())
    }

    @Test
    fun allFiveInvocationPathsAndCliBridgeAndArtifactRegistrationWorkEndToEnd() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val manager = Plugin2RuntimeManager.get(app)
        val bus = NexoArtifactBus()
        val providerId = "dev.bus_provider"
        val callerId = "dev.bus_caller"
        val createdIds = listOf(providerId, callerId)

        try {
            // Bind fake Ubuntu runner so Python & Node plugins execute deterministically in Robolectric.
            manager.bindUbuntuSubprocessRunner {
                object : UbuntuSubprocessRunner {
                    override fun isAvailable(requireRootless: Boolean): Boolean = true
                    override suspend fun run(request: UbuntuSubprocessRequest): UbuntuSubprocessResult {
                        val rpc = JSONObject(request.env.getValue("NEXO_PLUGIN_RPC_REQUEST"))
                        val id = rpc.getInt("id")
                        val params = rpc.getJSONObject("params")
                        val handler = params.getString("handler")
                        val args = params.optJSONObject("args") ?: JSONObject()
                        val result = JSONObject()
                            .put("handler", handler)
                            .put("summary", "handled:${args.optString("messageId", args.optString("text", "ok"))}")
                            .put("event", args.optString("_event"))
                            .put("taskRunId", args.optString("_taskRunId"))
                            .put("secretInternal", "should_be_filtered_on_export")
                        val reply = JSONObject().put("jsonrpc", "2.0").put("id", id).put("result", result)
                        return UbuntuSubprocessResult(exitCode = 0, stdout = reply.toString() + "\n")
                    }
                }
            }

            // Provider plugin (Ubuntu Python runtime) with chat.message.footer slot, exported tool, page, and schedule trigger.
            val providerDir = temp.newFolder("bus_provider")
            File(providerDir, "backend/main.py").apply { parentFile?.mkdirs(); writeText("# py backend") }
            File(providerDir, "pages/index.html").apply { parentFile?.mkdirs(); writeText("<!doctype html><title>Provider</title><h1>Hi</h1>") }
            File(providerDir, "schema.json").writeText(
                """{"type":"object","properties":{"text":{"type":"string"}},"required":["text"]}""",
            )
            File(providerDir, "plugin.json").writeText(
                """
                {
                  "manifestVersion": 1,
                  "id": "$providerId",
                  "name": "Bus Provider",
                  "version": "1.0.0",
                  "runtime": { "type": "python", "entry": "backend/main.py" },
                  "triggers": [
                    { "id": "daily", "event": "schedule.fired", "handler": "triggers.daily" }
                  ],
                  "contributes": {
                    "tools": [
                      {
                        "id": "summarize",
                        "title": "Summarize",
                        "description": "Summarize text",
                        "inputSchema": "schema.json",
                        "handler": "tools.summarize",
                        "export": { "contractVersion": 1, "resultFields": ["summary", "handler"] }
                      }
                    ],
                    "uiEntries": [
                      {
                        "id": "footer_action",
                        "title": "存为卡片",
                        "slot": "chat.message.footer",
                        "handler": "ui.footerAction"
                      },
                      {
                        "id": "panel",
                        "title": "面板",
                        "slot": "chat.composer.bar",
                        "page": "pages/index.html"
                      }
                    ]
                  }
                }
                """.trimIndent(),
            )
            val provider = manager.store.recordPrivilegedApproval(manager.store.installFromDirectory(providerDir, "dev"), true)

            // Caller Mini App requesting storage & tools.invoke
            val callerDir = temp.newFolder("bus_caller")
            File(callerDir, "pages/index.html").apply { parentFile?.mkdirs(); writeText("<!doctype html><h1>Caller</h1>") }
            File(callerDir, "plugin.json").writeText(
                """
                {
                  "manifestVersion": 1,
                  "id": "$callerId",
                  "name": "Bus Caller",
                  "version": "1.0.0",
                  "miniApp": {
                    "entry": "pages/index.html",
                    "permissions": ["storage", "tools.invoke"]
                  },
                  "contributes": {}
                }
                """.trimIndent(),
            )
            val caller = manager.store.recordPrivilegedApproval(manager.store.installFromDirectory(callerDir, "dev"), true)
            manager.permissionStore.setGrant(caller.id, MiniAppPermissions.TOOLS_INVOKE, true)

            // Path #1: UI_DIRECT (0-token native Miuix chat.message.footer slot)
            assertEquals(1, manager.store.activeSlots(Plugin2UiSlots.CHAT_MESSAGE_FOOTER).size)
            val uiOut = manager.invocationBus.invokeUiDirect(
                pluginId = provider.id,
                handler = "ui.footerAction",
                args = JSONObject().put("messageId", "msg-42").put("messageText", "Hello Nexo"),
            )
            assertEquals("handled:msg-42", uiOut.getString("summary"))

            // Path #2: AGENT_TOOL_OR_CLI (activeTools + Plugin2CliBridgeHandler list/reload/inspect/audit/invoke)
            val cliHandler = Plugin2CliBridgeHandler(
                context = app,
                runtimeManagerProvider = { manager },
                artifactBus = bus,
                pageInspector = { _, args ->
                    JSONObject()
                        .put("ok", true)
                        .put("plugin_id", args.optString("plugin_id"))
                        .put("page_path", "pages/index.html")
                        .put("dom", JSONObject().put("title", "Provider Dashboard"))
                },
            )
            assertEquals("plugin", cliHandler.namespace)
            assertTrue(cliHandler.commands().map { it.action }.containsAll(listOf("list", "reload", "inspect", "audit", "invoke")))

            val invokeResp = cliHandler.handle(
                CliBridgeRequest(
                    namespace = "plugin",
                    action = "invoke",
                    args = mapOf(
                        "plugin_id" to provider.id,
                        "tool" to "summarize",
                        "args" to """{"text":"cli-hello"}""",
                    ),
                    origin = PolicyOrigin.LOCAL_USER,
                ),
            )
            assertTrue(invokeResp.ok)
            assertEquals(
                "handled:cli-hello",
                JSONObject(invokeResp.payloadJson).getJSONObject("result").getString("summary"),
            )

            // nexo plugin reload
            val reloadResp = cliHandler.handle(
                CliBridgeRequest(namespace = "plugin", action = "reload", positional = listOf(provider.id)),
            )
            assertTrue(reloadResp.ok)

            // nexo plugin audit
            val auditResp = cliHandler.handle(
                CliBridgeRequest(namespace = "plugin", action = "audit", positional = listOf(provider.id)),
            )
            assertTrue(auditResp.ok)
            assertEquals(provider.id, JSONObject(auditResp.payloadJson).getString("plugin_id"))

            // nexo plugin inspect -> registers PLUGIN_PAGE handle on ArtifactBus
            val inspectResp = cliHandler.handle(
                CliBridgeRequest(namespace = "plugin", action = "inspect", positional = listOf(provider.id), runId = "run-9"),
            )
            assertTrue(inspectResp.ok)
            val handleId = JSONObject(inspectResp.payloadJson).getString("artifact_handle_id")
            val handle = bus.get(handleId)
            assertNotNull(handle)
            assertEquals(ArtifactHandleKind.PLUGIN_PAGE, handle!!.kind)
            assertEquals(ArtifactInspectionMethod.PLUGIN_INSPECTOR, handle.preferredInspection)
            assertEquals("run-9", handle.runId)

            // Path #3: PLUGIN_UI_BRIDGE (WebView UI -> MiniAppCapabilityBroker)
            val freshCaller = requireNotNull(manager.store.findRecord(caller.id))
            val setRes = manager.invocationBus.invokePluginUiBridge(
                pluginId = freshCaller.id,
                method = "storage.set",
                params = JSONObject().put("key", "k1").put("value", "v1"),
                expectedRecord = freshCaller,
            )
            assertTrue(setRes.getBoolean("ok"))
            val getRes = manager.invocationBus.invokePluginUiBridge(
                pluginId = freshCaller.id,
                method = "storage.get",
                params = JSONObject().put("key", "k1"),
                expectedRecord = freshCaller,
            )
            assertEquals("v1", getRes.getJSONObject("result").getString("value"))

            // Path #4: PLUGIN_TO_PLUGIN_EXPORT across Ubuntu Python runtime with contract field filtering
            val freshProvider = requireNotNull(manager.store.findRecord(provider.id))
            val exportRes = manager.invocationBus.invokePluginExport(
                requesterId = freshCaller.id,
                targetQualifiedName = Plugin2Store.qualifyToolName(freshProvider.id, "summarize"),
                providerId = freshProvider.id,
                providerVersion = freshProvider.version,
                contractVersion = 1,
                args = JSONObject().put("text", "cross-plugin"),
                approveToolCall = { true },
            ).getJSONObject("result")
            assertEquals("handled:cross-plugin", exportRes.getString("summary"))
            assertEquals("tools.summarize", exportRes.getString("handler"))
            assertTrue(!exportRes.has("secretInternal"))

            // Path #5: SYSTEM_EVENT_OR_SCHEDULE (0-token deterministic event & scheduled action)
            val eventOutcomes = manager.invocationBus.invokeSystemEvent(
                event = Plugin2HookEvents.SCHEDULE_FIRED,
                payload = JSONObject().put("text", "cron-tick"),
                recipientPluginId = freshProvider.id,
            )
            assertEquals(1, eventOutcomes.size)
            assertTrue(eventOutcomes.single().ok)
            assertEquals("schedule.fired", eventOutcomes.single().result?.getString("event"))

            val schedOut = manager.invocationBus.invokeScheduledAction(
                pluginId = freshProvider.id,
                handlerOrTool = "summarize",
                args = JSONObject().put("text", "nightly"),
                taskRunId = "task-run-77",
            )
            assertEquals("task-run-77", schedOut.getString("taskRunId"))

            // Verify all 5 PluginInvocationPath values were recorded in the invocation trace!
            val observedPaths = manager.invocationBus.traces.value.map { it.path }.toSet()
            assertEquals(PluginInvocationPath.entries.toSet(), observedPaths)

            manager.appendLog(callerId, "INFO", "old install")
            manager.appendLog(providerId, "INFO", "still installed")
            manager.uninstallApp(callerId)
            assertTrue(manager.logsFor(callerId).isEmpty())
            assertTrue(manager.logsFor(providerId).any { it.message == "still installed" })
        } finally {
            manager.resetUbuntuSubprocessRunner()
            createdIds.forEach { id -> manager.store.findRecord(id)?.let { manager.uninstallApp(id) } }
        }
    }
}
