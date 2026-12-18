package io.github.mangi.nexo.agent.plugin2

import android.app.Application
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.model.AgentModelFailure
import io.github.mangi.nexo.agent.model.AgentProviderClient
import io.github.mangi.nexo.agent.model.BudgetedAgentProvider
import io.github.mangi.nexo.agent.model.EndpointKind
import io.github.mangi.nexo.agent.model.ProviderCapabilities
import io.github.mangi.nexo.agent.model.ProviderEvent
import io.github.mangi.nexo.agent.model.ProviderRequest
import io.github.mangi.nexo.agent.model.ProviderResponse
import io.github.mangi.nexo.agent.runtime.AgentEvent
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.agent.runtime.NexoExecutionRecorder
import io.github.mangi.nexo.agent.runtime.RunModelBudgetCoordinator
import io.github.mangi.nexo.agent.tool.ToolPreconditionException
import io.github.mangi.nexo.data.repository.NexoExecutionStore
import io.github.zhh_lgtm.nexo.application.api.ExecutionFact
import io.github.zhh_lgtm.nexo.kernel.api.HostId
import io.github.zhh_lgtm.nexo.kernel.api.RunBudget
import io.github.zhh_lgtm.nexo.kernel.api.RunEventType
import io.github.zhh_lgtm.nexo.kernel.api.RunId
import io.github.zhh_lgtm.nexo.kernel.api.RunMode
import io.github.zhh_lgtm.nexo.kernel.api.RunRequest
import io.github.zhh_lgtm.nexo.kernel.api.RunSource
import io.github.zhh_lgtm.nexo.kernel.api.RunState
import java.io.File
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class Plugin2AndBudgetBatch1Test {
    private val context get() = RuntimeEnvironment.getApplication()

    @After
    fun tearDown() {
        org.robolectric.util.ReflectionHelpers.setStaticField(Plugin2RuntimeManager::class.java, "instance", null)
        NexoExecutionStore.closeForTests()
    }

    @Test
    fun microphoneAndCameraPermissionsAreValidAndRequireExplicitConsent() {
        val dir = File(context.filesDir, "plugin2_mic_test").apply {
            deleteRecursively()
            mkdirs()
        }
        File(dir, "pages").mkdirs()
        File(dir, "pages/index.html").writeText("<html><body>Mic</body></html>")
        File(dir, "plugin.json").writeText(
            """
            {
              "manifestVersion": 1,
              "id": "dev.micparticles",
              "name": "声动粒子",
              "version": "1.0.0",
              "appType": "mini_app",
              "contributes": {},
              "miniApp": {
                "entry": "pages/index.html",
                "displayMode": "immersive",
                "permissions": ["storage", "microphone", "camera"]
              }
            }
            """.trimIndent(),
        )
        val report = Plugin2Validator.validateDirectory(dir)
        assertTrue("Expected valid manifest, got: ${report.errors}", report.ok)
        val permStore = MiniAppPermissionStore(context)
        val rec = Plugin2Record(
            id = "dev.micparticles",
            version = "1.0.0",
            enabled = true,
            approved = true,
            sourceKind = "dev",
            sourcePath = dir.absolutePath,
            installDir = dir.absolutePath,
            installedAt = 1L,
            updatedAt = 1L,
            manifest = report.manifest!!,
        )
        assertTrue(permStore.isGranted(rec, MiniAppPermissions.STORAGE))
        assertFalse(permStore.isGranted(rec, MiniAppPermissions.MICROPHONE))
        assertFalse(permStore.isGranted(rec, MiniAppPermissions.CAMERA))
        permStore.setGrant(rec.id, MiniAppPermissions.MICROPHONE, true)
        assertTrue(permStore.isGranted(rec, MiniAppPermissions.MICROPHONE))
        dir.deleteRecursively()
    }

    @Test
    fun pluginToolPreconditionsReportSpecificCodesAndExpectedEntryPaths() = runBlocking {
        val scaffoldOut = JSONObject(
            Plugin2AgentTool.execute(
                context,
                JSONObject()
                    .put("action", "scaffold")
                    .put("plugin_id", "dev.voicebox")
                    .put("title", "语音盒子"),
            ),
        )
        assertTrue(scaffoldOut.optBoolean("ok"))
        val entryFiles = scaffoldOut.getJSONArray("entry_files")
        assertTrue((0 until entryFiles.length()).any { entryFiles.getString(it) == "pages/index.html" })

        val starterError = runCatching {
            Plugin2AgentTool.execute(
                context,
                JSONObject().put("action", "install").put("plugin_id", "dev.voicebox"),
            )
        }.exceptionOrNull() as ToolPreconditionException
        assertEquals("PLUGIN2_STARTER_ONLY", starterError.code)
        assertTrue(starterError.message!!.contains("pages/index.html"))
        assertNotEquals("TOOL_ERROR", starterError.code)

        val logsError = JSONObject(
            Plugin2AgentTool.execute(
                context,
                JSONObject().put("action", "logs").put("plugin_id", "dev.missing_app"),
            ),
        )
        assertFalse(logsError.getBoolean("ok"))
        assertEquals("PLUGIN2_NOT_FOUND", logsError.getString("code"))

        val uninstallDraftError = runCatching {
            Plugin2AgentTool.execute(
                context,
                JSONObject().put("action", "uninstall").put("plugin_id", "dev.voicebox"),
            )
        }.exceptionOrNull() as ToolPreconditionException
        assertEquals("PLUGIN2_NOT_INSTALLED", uninstallDraftError.code)
        assertTrue(uninstallDraftError.message!!.contains("草稿"))
    }

    @Test
    fun verifyingStateDoesNotAbortModelBudgetAndCancelledStateMapsToClearCode() {
        NexoExecutionStore(context).use { store ->
            val request = RunRequest(RunId("verifying-budget-run"), RunSource.CHAT, RunMode.CHAT, HostId("native-android"))
            val controller = AgentRunController()
            val recorder = NexoExecutionRecorder(store, request)
            recorder.bindController(controller)
            recorder.start()
            RunModelBudgetCoordinator(store, { null }) { _, failure -> controller.abort(failure) }
                .bind(controller, request.runId)

            recorder.record(AgentEvent.ToolStarted(1, "call-1", "write_file", ""))
            recorder.record(
                AgentEvent.ToolFinished(
                    round = 1,
                    toolCallId = "call-1",
                    name = "write_file",
                    resultSummary = "未确认",
                    imageCount = 0,
                    imageBytes = 0,
                    success = false,
                    effectUnknown = true,
                ),
            )
            assertEquals(RunState.VERIFYING, store.find(request.runId)?.state)

            val client = BudgetedAgentProvider.wrap(object : AgentProviderClient {
                override val id = "fixture"
                override val capabilities = ProviderCapabilities(EndpointKind.CHAT_COMPLETIONS, true, true, false, false, false, false)
                override fun complete(
                    request: ProviderRequest,
                    runController: AgentRunController,
                    onEvent: (ProviderEvent) -> Unit,
                ): ProviderResponse {
                    onEvent(ProviderEvent.RequestStarted)
                    return ProviderResponse(JSONObject().put("role", "assistant").put("content", "已检查").put("finish_reason", "stop"))
                }
            })
            val cfg = ModelConfig(
                providerId = "fixture",
                baseUrl = "https://fixture.invalid",
                apiKey = "key",
                model = "m",
                systemPrompt = "s",
                contextWindow = 128,
                autoCompactionEnabled = false,
            )
            val req = ProviderRequest(cfg, JSONArray().put(JSONObject().put("role", "user").put("content", "hi")), JSONArray())
            val response = client.complete(req, controller) {}
            assertEquals("已检查", response.assistantMessage.getString("content"))

            store.append(request.runId, ExecutionFact("cancel", RunEventType.RUN_CANCELLED, 100L, state = RunState.CANCELLED))
            val failure = org.junit.Assert.assertThrows(AgentModelFailure::class.java) {
                client.complete(req, controller) {}
            }
            assertEquals("MODEL_RUN_NOT_ACTIVE", failure.code)
        }
    }
}
