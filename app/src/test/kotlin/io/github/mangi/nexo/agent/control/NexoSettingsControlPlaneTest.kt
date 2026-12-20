package io.github.mangi.nexo.agent.control

import android.app.Application
import io.github.mangi.nexo.agent.model.AgentModelClient
import io.github.mangi.nexo.agent.runtime.*
import io.github.mangi.nexo.data.datastore.SettingsDataStore
import io.github.mangi.nexo.data.model.AppearanceThemeMode
import io.github.mangi.nexo.data.model.SpeechSettings
import io.github.mangi.nexo.data.repository.AgentMemoryRepository
import io.github.mangi.nexo.data.repository.AppearanceSettingsRepository
import io.github.mangi.nexo.data.repository.SpeechSettingsRepository
import io.github.mangi.nexo.data.repository.NexoExecutionStore
import io.github.zhh_lgtm.nexo.application.api.SettingsActorKind
import io.github.zhh_lgtm.nexo.kernel.api.*
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class NexoSettingsControlPlaneTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val plane get() = NexoSettingsControlPlane.get(context)
    @Before fun prepare() = runBlocking {
        SettingsDataStore.init(context)
        SettingsDataStore.updateSettings { io.github.mangi.nexo.data.model.Settings() }
        SettingsDataStore.setSpeechSettings(SpeechSettings())
    }

    @Test fun actualButlerToolReadsAndUpdatesArchiveWithoutCreatingDirectoryAuthorization() = runBlocking {
        val id = FileArchiveSettingsControlProvider.ID
        val prefs = context.getSharedPreferences("generated_files_archive", android.content.Context.MODE_PRIVATE)
        // Model an existing directory setting whose system grant has been revoked.
        prefs.edit().putString("tree", "content://com.android.externalstorage.documents/tree/primary%3APrivate")
            .putBoolean("enabled", true).commit()
        suspend fun tool(action: String, enabled: Boolean? = null) = JSONObject(NexoAppControlRegistry.tool.execute(context,
            JSONObject().put("action", action).put("id", id).apply {
                if (enabled != null) put("parameters", JSONObject().put("enabled", enabled))
            }))
        val before = tool("get")
        assertTrue(before.toString(), before.getBoolean("enabled"))
        assertTrue(before.getBoolean("configured"))
        assertFalse(before.getBoolean("writable"))
        assertFalse(before.toString().contains("Private"))
        val disabled = tool("execute", false)
        assertTrue(disabled.toString(), disabled.getBoolean("ok"))
        assertTrue(disabled.getBoolean("changed"))
        assertFalse(disabled.getJSONObject("after").getBoolean("enabled"))
        assertFalse(io.github.mangi.nexo.data.repository.GeneratedFilesArchiveSettingsStore.read(context).enabled)
        assertFalse(tool("get").getBoolean("enabled"))
        val denied = tool("execute", true)
        assertFalse(denied.getBoolean("ok"))
        assertEquals("GENERATED_FILES_ROOT_WRITE_PERMISSION_REQUIRED", denied.getString("code"))
        assertFalse(tool("get").getBoolean("enabled"))
    }

    @Test fun actualMemoryUiRepositorySharesTheAgentControlPlaneAndRollback() = runBlocking {
        AgentMemoryRepository.setEnabled(false)
        assertFalse(SettingsDataStore.settings().memoryEnabled)
        val original = plane.audit().single { it.optString("operation") == "execute" }
        assertEquals(SettingsActorKind.LOCAL_USER.name, original.getString("actor"))
        assertEquals("APPLIED", original.getString("phase"))
        assertTrue(original.getJSONObject("before").getBoolean("enabled"))
        assertFalse(original.getJSONObject("after").getBoolean("enabled"))
        assertTrue(original.getBoolean("rollbackSafe"))
        val restored = plane.rollback(original.getString("id"), SettingsActorKind.LOCAL_USER)
        assertTrue(restored.changed)
        assertTrue(SettingsDataStore.settings().memoryEnabled)
        assertTrue(NexoAppControlAuditStore(context).find(original.getString("id"))!!.getBoolean("undone"))
    }

    @Test fun laterUiChangesPreventAnOlderRollbackFromOverwritingThem() = runBlocking {
        AppearanceSettingsRepository.update { it.copy(themeMode = AppearanceThemeMode.DARK) }
        val first = plane.audit().last { it.getString("operation") == "execute" }
        AppearanceSettingsRepository.update { it.copy(themeMode = AppearanceThemeMode.LIGHT) }
        val failure = runCatching { plane.rollback(first.getString("id"), SettingsActorKind.LOCAL_USER) }.exceptionOrNull()
        assertEquals("SETTINGS_CHANGED_SINCE_AUDIT", failure?.message)
        assertEquals(AppearanceThemeMode.LIGHT, SettingsDataStore.settings().appearance.themeMode)
    }

    @Test fun concurrentUiAppearanceEditsPreserveBothFieldsAndHaveSeparateAuditIds() = runBlocking {
        coroutineScope {
            val one = async(Dispatchers.IO) { AppearanceSettingsRepository.update { it.copy(themeMode = AppearanceThemeMode.DARK) } }
            val two = async(Dispatchers.IO) { AppearanceSettingsRepository.update { it.copy(pureBlackEnabled = true) } }
            one.await(); two.await()
        }
        val actual = SettingsDataStore.settings().appearance
        assertEquals(AppearanceThemeMode.DARK, actual.themeMode)
        assertTrue(actual.pureBlackEnabled)
        assertEquals(2, plane.audit().count { it.getString("operation") == "execute" })
    }

    @Test fun actualAgentToolCarriesItsRunIdentityAndCanUndoItsOwnChange() = runBlocking {
        NexoExecutionStore(context).use { store ->
            val request = RunRequest(RunId("settings-agent"), RunSource.CHAT, RunMode.CHAT, HostId("native-android"))
            val recorder = NexoExecutionRecorder(store, request); val controller = AgentRunController()
            recorder.bindController(controller); recorder.start()
            val changed = RuntimeInvocationScope.withControllerSuspend(controller) {
                JSONObject(NexoAppControlRegistry.tool.execute(context, JSONObject().put("action", "execute")
                    .put("id", "settings.memory.enabled").put("parameters", JSONObject().put("enabled", false))))
            }
            assertTrue(changed.toString(), changed.getBoolean("ok"))
            val audit = NexoAppControlAuditStore(context).find(changed.getString("auditId"))!!
            val args = JSONObject().put("action", "execute").put("id", "settings.memory.enabled")
            val receipt = io.github.mangi.nexo.agent.model.ToolReceiptEvidence.settingsReceipt(args.toString(), changed.toString())
            assertEquals(changed.getString("auditId"), receipt)
            assertNull(io.github.mangi.nexo.agent.model.ToolReceiptEvidence.settingsReceipt(args.put("action", "get").toString(), changed.toString()))
            val event = AgentEvent.ToolFinished(1, "call", "nexo_control", "truncated", 0, 0, success = true, settingsAuditId = receipt)
            val received = AgentEventBundleCodec.eventFromBundle(AgentEventBundleCodec.eventToBundle(event)) as AgentEvent.ToolFinished
            assertEquals(receipt, received.settingsAuditId)
            assertEquals(listOf(receipt), plane.butlerReceipts("settings-agent", listOfNotNull(received.settingsAuditId)))
            val uncertain = AgentEventBundleCodec.eventFromBundle(AgentEventBundleCodec.eventToBundle(event.copy(effectUnknown = true)))
            assertNull((uncertain as AgentEvent.ToolFinished).settingsAuditId)
            assertEquals("settings-agent", audit.getString("sourceRunId"))
            assertEquals(SettingsActorKind.LOCAL_AGENT.name, audit.getString("actor"))
            val undo = RuntimeInvocationScope.withControllerSuspend(controller) {
                JSONObject(NexoAppControlRegistry.tool.execute(context, JSONObject().put("action", "undo").put("auditId", changed.getString("auditId"))))
            }
            assertTrue(undo.toString(), undo.getBoolean("ok"))
            recorder.finish(AgentRuntimeWire.RunResult("settings-agent", true, "fixture"), false)
        }
    }

    @Test fun butlerUndoExcludesManualChangesEvenWithSameRunIdAndOtherAgentRuns() = runBlocking {
        AgentMemoryRepository.setEnabled(false)
        val manual = plane.audit().single().getString("id")
        assertTrue(plane.butlerReceipts("run-a", listOf(manual)).isEmpty())
        assertTrue(runCatching { plane.rollbackButlerReceipt("run-a", manual) }.isFailure)
        assertFalse(SettingsDataStore.settings().memoryEnabled)
        val rawId = "任务 A"
        val mapped = NexoRunMapper.canonicalRunId(rawId)
        val sameRunUser = plane.applyJson("settings.memory.enabled", JSONObject().put("enabled", true),
            SettingsActorKind.LOCAL_USER, "agent", mapped).getString("auditId")
        val one = plane.applyJson("settings.memory.enabled", JSONObject().put("enabled", false),
            SettingsActorKind.LOCAL_AGENT, "agent", mapped).getString("auditId")
        val store = NexoAppControlAuditStore(context)
        repeat(25) { store.append("tool", "tool:example", JSONObject(), true, durationMs = 0) }
        val other = plane.applyJson("settings.memory.enabled", JSONObject().put("enabled", true),
            SettingsActorKind.LOCAL_AGENT, "agent", RunId("run-b")).getString("auditId")
        val background = plane.applyJson("settings.memory.enabled", JSONObject().put("enabled", false),
            SettingsActorKind.LOCAL_AGENT, "background", mapped).getString("auditId")
        val receipts = listOf(other, one, sameRunUser, background, manual, one)
        assertEquals(listOf(one), plane.butlerReceipts(rawId, receipts))
        assertEquals(listOf(one), plane.butlerReceipts(mapped.value, receipts))
        assertEquals(listOf(other), plane.butlerReceipts("run-b", receipts))
        assertTrue(plane.butlerReceipts(rawId, listOf(other, sameRunUser, background, manual)).isEmpty())
        assertTrue(runCatching { plane.rollbackButlerReceipt(rawId, sameRunUser) }.isFailure)
        assertTrue(runCatching { plane.rollbackButlerReceipt(rawId, other) }.isFailure)
        assertTrue(runCatching { plane.rollbackButlerReceipt(rawId, background) }.isFailure)
        assertFalse(SettingsDataStore.settings().memoryEnabled)
    }

    @Test fun butlerRechecksSubsequentManualEditsEvenIfTheValueReturnsToTheOriginalResult() = runBlocking {
        val receipt = plane.applyJson("settings.memory.enabled", JSONObject().put("enabled", false),
            SettingsActorKind.LOCAL_AGENT, "agent", RunId("run-a")).getString("auditId")
        assertEquals(listOf(receipt), plane.butlerReceipts("run-a", listOf(receipt)))
        AgentMemoryRepository.setEnabled(true)
        AgentMemoryRepository.setEnabled(false)
        val error = runCatching { plane.rollbackButlerReceipt("run-a", receipt) }.exceptionOrNull()
        assertEquals("SETTINGS_CHANGED_SINCE_AUDIT", error?.message)
        assertFalse(SettingsDataStore.settings().memoryEnabled)
    }

    @Test fun butlerUndoUsesReverseMutationOrderRegardlessOfDeliveryOrder() = runBlocking {
        val run = RunId("run-a")
        suspend fun write(enabled: Boolean) = plane.applyJson("settings.memory.enabled", JSONObject().put("enabled", enabled),
            SettingsActorKind.LOCAL_AGENT, "agent", run).getString("auditId")
        val first = write(false)
        val second = write(true)
        val unchanged = write(true)
        val receipts = plane.butlerReceipts(run.value, listOf(second, unchanged, first))
        assertEquals(listOf(first, second), receipts)
        assertTrue(runCatching { plane.rollbackButlerReceipt(run.value, first) }.isFailure)
        plane.rollbackButlerReceipt(run.value, second)
        assertFalse(SettingsDataStore.settings().memoryEnabled)
        plane.rollbackButlerReceipt(run.value, first)
        assertTrue(SettingsDataStore.settings().memoryEnabled)
        assertTrue(plane.butlerReceipts(run.value, receipts).isEmpty())
        assertTrue(runCatching { plane.rollbackButlerReceipt(run.value, first) }.isFailure)
    }

    @Test fun remoteActorCannotChangeReadOrUndoLocalSettingsEvenWithForgedConfirmation() = runBlocking {
        assertTrue(runCatching { plane.read("settings.memory.enabled", SettingsActorKind.REMOTE_AGENT) }.exceptionOrNull() is NexoControlException)
        assertTrue(runCatching {
            plane.applyJson("settings.memory.enabled", JSONObject().put("enabled", false).put("confirmed", true), SettingsActorKind.REMOTE_AGENT)
        }.exceptionOrNull() is NexoControlException)
        assertTrue(SettingsDataStore.settings().memoryEnabled)
        assertNull(NexoAppControlConfirmation.pending.value)
        assertTrue(plane.list().all { it.id.startsWith("settings.") })
        assertNull(plane.describe("navigation.models"))
    }

    @Test fun speechUiWritesRemainUsableAndCanBeReadAndRolledBackThroughTheSamePlane() = runBlocking {
        SpeechSettingsRepository.save(SpeechSettings(chatAutoSpeak = true, localTtsVoiceId = "fixture-voice"))
        val original = plane.audit().single { it.optString("operation") == "execute" }
        assertEquals("settings.speech", original.getString("capabilityId"))
        assertTrue(plane.readJson("settings.speech", SettingsActorKind.LOCAL_USER).getBoolean("chatAutoSpeak"))
        plane.rollback(original.getString("id"), SettingsActorKind.LOCAL_USER)
        assertFalse(SettingsDataStore.speechSettings().chatAutoSpeak)
    }

    @Test fun unreadableAuditStoragePreventsWritingASetting() = runBlocking {
        val audit = File(context.filesDir, "nexo_app_control/audit.json")
        audit.parentFile!!.mkdirs(); audit.writeText("corrupt fixture")
        assertTrue(runCatching { AgentMemoryRepository.setEnabled(false) }.isFailure)
        assertTrue(SettingsDataStore.settings().memoryEnabled)
        assertEquals("corrupt fixture", audit.readText())
    }

    @Test fun localMemoryPolicyResetsDefaultsAndRemainsUndoable() = runBlocking {
        val manager = runCatching { androidx.work.WorkManager.getInstance(context) }.getOrElse {
            androidx.work.WorkManager.initialize(context, androidx.work.Configuration.Builder().build())
            androidx.work.WorkManager.getInstance(context)
        }
        fun policy() = io.github.mangi.nexo.agent.memory.MemoryAutomationSettingsStore.read(context)
        val before = policy()
        val custom = before.copy(idleEnabled = false, dailyLimit = 9, capturePreferences = false)
        try {
            val first = plane.applyLocalMemoryPolicy(custom)
            assertEquals(custom, policy())
            val defaults = io.github.mangi.nexo.agent.memory.MemoryAutomationSettings()
            val second = plane.applyLocalMemoryPolicy(defaults)
            assertEquals(defaults, policy())
            plane.rollbackJson(second.getString("auditId"), SettingsActorKind.LOCAL_USER)
            assertEquals(custom, policy())
            plane.rollbackJson(first.getString("auditId"), SettingsActorKind.LOCAL_USER)
            assertEquals(before, policy())
        } finally {
            manager.cancelAllWork()
        }
    }

    @Test fun memoryPolicyUsesExistingStoreAndRejectsInvalidValuesBeforeChangingIt() = runBlocking {
        val manager = runCatching { androidx.work.WorkManager.getInstance(context) }.getOrElse {
            androidx.work.WorkManager.initialize(context, androidx.work.Configuration.Builder().build())
            androidx.work.WorkManager.getInstance(context)
        }
        fun policy() = io.github.mangi.nexo.agent.memory.MemoryAutomationSettingsStore.read(context)
        val originalPolicy = policy()
        val original = JSONObject(kotlinx.serialization.json.Json { encodeDefaults = true }.encodeToString(originalPolicy))
        val next = JSONObject(original.toString()).put("dailyLimit", 12).put("idleEnabled", false)
        val applied = plane.applyJson("settings.memory.automation", JSONObject().put("value", next), SettingsActorKind.LOCAL_USER)
        assertEquals(12, io.github.mangi.nexo.agent.memory.MemoryAutomationSettingsStore.read(context).dailyLimit)
        val invalid = JSONObject(next.toString()).put("dailyLimit", 0)
        assertTrue(runCatching { plane.applyJson("settings.memory.automation", JSONObject().put("value", invalid), SettingsActorKind.LOCAL_USER) }.isFailure)
        assertEquals(originalPolicy.copy(dailyLimit = 12, idleEnabled = false), policy())
        assertEquals(12, plane.readJson("settings.memory.automation", SettingsActorKind.LOCAL_USER).getInt("dailyLimit"))
        plane.rollbackJson(applied.getString("auditId"), SettingsActorKind.LOCAL_USER)
        assertEquals(originalPolicy, policy())
        manager.cancelAllWork()
        Unit
    }

    @Test fun mcpSettingUndoDoesNotReplaceCredentialsOrOtherServerFields() = runBlocking {
        val repository = io.github.mangi.nexo.data.repository.McpServerRepository
        repository.init(context)
        repository.addUnconfigured(io.github.mangi.nexo.data.model.McpServerSetting("test-server", "Fixture", "https://example.com/mcp",
            tools = listOf(io.github.mangi.nexo.data.model.McpToolDefinition("read", inputSchemaJson = "{}"))))
        val parameters = JSONObject().put("serverId", "test-server").put("toolName", "read").put("enabled", true)
        val applied = plane.applyJson("settings.mcp_tool", parameters, SettingsActorKind.LOCAL_USER)
        assertTrue(repository.serverById("test-server")!!.enabledToolNames.contains("read"))
        plane.rollbackJson(applied.getString("auditId"), SettingsActorKind.LOCAL_USER)
        val server = repository.serverById("test-server")!!
        assertTrue(server.enabledToolNames.isEmpty())
        assertEquals("https://example.com/mcp", server.url)
        assertEquals("read", server.tools.single().name)
    }

    @Test fun apiConnectorSwitchesUseExistingServiceAndRejectStaleOperations() = runBlocking {
        val store = io.github.mangi.nexo.agent.capability.ApiConnectorStore(context)
        val original = store.load()
        val connector = io.github.mangi.nexo.agent.capability.ApiConnectorDefinition(
            id = "control-api-test", name = "Reports", baseUrl = "https://example.com",
            actions = listOf(io.github.mangi.nexo.agent.capability.ApiConnectorAction(
                name = "read_report", description = "Read", method = "GET", path = "/reports",
                inputSchemaJson = "{\"type\":\"object\"}", enabled = false,
            )),
        )
        try {
            store.save(listOf(connector))
            val state = NexoAppControlRegistry.get(context, "state.api_connectors")
                .getJSONArray("connectors").getJSONObject(0)
            val action = state.getJSONArray("actions").getJSONObject(0)
            val args = JSONObject().put("connectorId", connector.id).put("actionName", "read_report")
                .put("enabled", true).put("expectedEnabled", action.getBoolean("enabled"))
                .put("expectedBinding", action.getString("binding"))
            val applied = plane.applyJson("settings.api_connector.action", args, SettingsActorKind.LOCAL_USER)
            assertTrue(store.load().single().actions.single().enabled)
            assertFalse(applied.toString().contains("example.com"))
            assertTrue(runCatching { plane.applyJson("settings.api_connector.action", args, SettingsActorKind.LOCAL_USER) }.isFailure)
            plane.rollbackJson(applied.getString("auditId"), SettingsActorKind.LOCAL_USER)
            assertFalse(store.load().single().actions.single().enabled)

            val latest = NexoAppControlRegistry.get(context, "state.api_connectors")
                .getJSONArray("connectors").getJSONObject(0)
            val disable = JSONObject().put("connectorId", connector.id).put("enabled", false)
                .put("expectedEnabled", latest.getBoolean("enabled")).put("expectedBinding", latest.getString("binding"))
            val disabled = plane.applyJson("settings.api_connector.enabled", disable, SettingsActorKind.LOCAL_USER)
            assertFalse(store.load().single().enabled)
            store.upsert(store.load().single().copy(name = "Changed elsewhere"))
            assertEquals("SETTINGS_CHANGED_SINCE_AUDIT", runCatching {
                plane.rollbackJson(disabled.getString("auditId"), SettingsActorKind.LOCAL_USER)
            }.exceptionOrNull()?.message)
            assertFalse(store.load().single().enabled)
        } finally {
            store.save(original)
        }
    }
}
