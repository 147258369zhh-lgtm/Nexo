package io.github.mangi.nexo.ui.app

import io.github.mangi.nexo.application.model.CatalogLoadState
import io.github.mangi.nexo.application.model.ModelCatalogSnapshot
import io.github.mangi.nexo.application.model.ResolvedModelTarget
import io.github.mangi.nexo.config.Prefs
import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.ModelReasoningCapabilities
import io.github.mangi.nexo.data.model.OpenAiCompatibleProviderSetting
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.model.ReasoningEffort
import io.github.mangi.nexo.ui.model.AgentChatHomeUiState
import io.github.zhh_lgtm.nexo.application.api.WorkflowMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelToolSelectionStoreTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun catalogSnapshotProjectsGroupsAndUsesPinnedModelWithFallback() {
        val primaryModel = Model(id = "primary-m", modelId = "gpt-primary", displayName = "Primary")
        val pinnedModel = Model(id = "pinned-m", modelId = "gpt-pinned", displayName = "Pinned")
        val provider = OpenAiCompatibleProviderSetting(
            id = "prov-1",
            name = "TestProvider",
            baseUrl = "https://example.invalid/v1",
            apiKey = "sk-test",
            models = listOf(primaryModel, pinnedModel),
        )
        var home = AgentChatHomeUiState(
            messages = emptyList(),
            input = "",
            isStreaming = false,
            thinkingEnabled = false,
            modelId = pinnedModel.id,
        )
        val store = createStore(
            readHome = { home },
            writeHome = { home = it },
            capabilitiesOf = { _, m ->
                if (m.id == pinnedModel.id) {
                    ModelReasoningCapabilities(
                        supportedEfforts = listOf(ReasoningEffort.LOW, ReasoningEffort.HIGH),
                        canDisable = true,
                    )
                } else {
                    ModelReasoningCapabilities(supportedEfforts = listOf(ReasoningEffort.MEDIUM), canDisable = false)
                }
            },
        )

        // LOADING snapshots must be ignored.
        val flow = MutableStateFlow(ModelCatalogSnapshot(loadState = CatalogLoadState.LOADING))
        store.startObservingCatalog(flow)
        assertTrue(store.modelPickerStateFlow.value.providerGroups.isEmpty())

        // LOADED snapshot binds the conversation's pinned model without starting its runtime.
        flow.value = ModelCatalogSnapshot(
            loadState = CatalogLoadState.LOADED,
            providers = listOf(provider),
            primaryChat = ResolvedModelTarget(provider, primaryModel, source = "primary"),
        )
        assertEquals(pinnedModel.id, store.modelPickerState.selectedModel?.id)
        assertEquals(pinnedModel.id, store.modelPickerStateFlow.value.selectedModel?.id)
        assertEquals(pinnedModel.id, store.selectionState.value.effectiveModelId)

        // When pinned model becomes disabled/removed, display falls back to default primary
        // without erasing the conversation's bound modelId.
        val providerWithoutPinned = provider.copy(models = listOf(primaryModel))
        flow.value = ModelCatalogSnapshot(
            loadState = CatalogLoadState.LOADED,
            providers = listOf(providerWithoutPinned),
            primaryChat = ResolvedModelTarget(providerWithoutPinned, primaryModel, source = "primary"),
        )
        assertEquals(primaryModel.id, store.modelPickerState.selectedModel?.id)
        assertEquals(primaryModel.id, store.selectionState.value.effectiveModelId)
        assertEquals(pinnedModel.id, home.modelId)
        assertNull(store.catalogBoundModel(pinnedModel.id))
    }

    @Test
    fun reasoningEffortNormalizationSelectModelAndRunEffortRespectPreferences() {
        val modelA = Model(id = "model-a", modelId = "a", displayName = "Model A")
        val modelB = Model(id = "model-b", modelId = "b", displayName = "Model B")
        val provider = OpenAiCompatibleProviderSetting(
            id = "prov-1",
            name = "Provider",
            baseUrl = "https://example.invalid/v1",
            apiKey = "sk-test",
            models = listOf(modelA, modelB),
        )
        var home = AgentChatHomeUiState(
            messages = emptyList(),
            input = "",
            isStreaming = false,
            thinkingEnabled = false,
            reasoningEffort = ReasoningEffort.OFF,
        )
        var persistedCount = 0
        var thinkingPref = true
        val store = createStore(
            selectedId = { "conv-1" },
            readHome = { home },
            writeHome = { home = it },
            onPersist = { persistedCount++ },
            capabilitiesOf = { _, m ->
                if (m.id == modelA.id) {
                    ModelReasoningCapabilities(
                        supportedEfforts = listOf(ReasoningEffort.LOW, ReasoningEffort.MEDIUM),
                        canDisable = true,
                    )
                } else {
                    ModelReasoningCapabilities(
                        supportedEfforts = listOf(ReasoningEffort.HIGH),
                        canDisable = false,
                        mandatory = true,
                    )
                }
            },
            readPref = { key -> if (key == Prefs.Keys.AGENT_THINKING_ENABLED) thinkingPref else false },
        )
        store.applyCatalogSnapshot(
            ModelCatalogSnapshot(
                loadState = CatalogLoadState.LOADED,
                providers = listOf(provider),
                primaryChat = ResolvedModelTarget(provider, modelA, source = "primary"),
            ),
        )

        // Requesting HIGH on modelA normalizes down to highest supported <= HIGH (MEDIUM).
        store.updateReasoningEffort(ReasoningEffort.HIGH)
        assertEquals(ReasoningEffort.MEDIUM, home.reasoningEffort)
        assertTrue(home.thinkingEnabled)
        assertEquals(ReasoningEffort.MEDIUM, store.selectionState.value.reasoningEffort)
        assertEquals(1, persistedCount)

        // Switching model re-normalizes capabilities and persists.
        store.selectModel(modelB.id)
        assertEquals(modelB.id, home.modelId)
        assertEquals(modelB.id, store.modelPickerState.selectedModel?.id)
        assertEquals(ReasoningEffort.DEFAULT, home.reasoningEffort)
        assertEquals(2, persistedCount)

        // Run effort respects global thinking toggle.
        assertEquals(ReasoningEffort.HIGH, store.resolveRunReasoningEffort(modelB.id, ReasoningEffort.HIGH))
        thinkingPref = false
        assertEquals(ReasoningEffort.OFF, store.resolveRunReasoningEffort(modelB.id, ReasoningEffort.HIGH))
    }

    @Test
    fun workflowModeSkillCapAndToolTogglesMatchSpec() {
        var home = AgentChatHomeUiState(
            messages = emptyList(),
            input = "",
            isStreaming = false,
            thinkingEnabled = false,
        )
        val persistedModes = mutableListOf<Pair<String, WorkflowMode>>()
        val prefs = mutableMapOf(
            Prefs.Keys.AGENT_TERMINAL_TOOLS to true,
            Prefs.Keys.AGENT_BROWSER_TOOLS to false,
            Prefs.Keys.AGENT_DEVICE_DIRECT_TOOLS to true,
            Prefs.Keys.AGENT_DEVICE_SENSITIVE_READ_TOOLS to false,
            Prefs.Keys.AGENT_DEVICE_SENSITIVE_ACTION_TOOLS to true,
            Prefs.Keys.AGENT_SUBAGENT_ENABLED to true,
            Prefs.Keys.AGENT_THINKING_ENABLED to false,
        )
        val store = createStore(
            selectedId = { "conv-42" },
            readHome = { home },
            writeHome = { home = it },
            persistMode = { id, mode -> persistedModes += id to mode },
            readPref = { key -> prefs[key] == true },
        )

        // Workflow mode updates and persists when idle.
        store.updateWorkflowMode(WorkflowMode.PLAN)
        assertEquals(WorkflowMode.PLAN, home.workflowMode)
        assertEquals(WorkflowMode.PLAN, store.selectionState.value.workflowMode)
        assertEquals(listOf("conv-42" to WorkflowMode.PLAN), persistedModes)

        // Blocked while streaming.
        home = home.copy(isStreaming = true)
        store.updateWorkflowMode(WorkflowMode.GOAL)
        assertEquals(WorkflowMode.PLAN, home.workflowMode)

        // Skill IDs trim, deduplicate, drop blanks, and cap at 3.
        store.updateSelectedSkillIds(listOf("  alpha ", "", "beta", "alpha", "gamma", "delta"))
        assertEquals(listOf("alpha", "beta", "gamma"), home.selectedSkillIds)
        assertEquals(listOf("alpha", "beta", "gamma"), store.selectionState.value.selectedSkillIds)

        // Tool toggles read exact preferences.
        val toggles = store.readToolTogglesForRun()
        assertTrue(toggles.terminalTools)
        assertFalse(toggles.browserTools)
        assertTrue(toggles.deviceDirectTools)
        assertFalse(toggles.deviceSensitiveReadTools)
        assertTrue(toggles.deviceSensitiveActionTools)
        assertTrue(toggles.subagentTools)
        assertFalse(toggles.thinkingEnabled)
    }

    private fun createStore(
        selectedId: () -> String? = { "conv-1" },
        readHome: () -> AgentChatHomeUiState,
        writeHome: (AgentChatHomeUiState) -> Unit,
        onPersist: () -> Unit = {},
        capabilitiesOf: (ProviderSetting, Model) -> ModelReasoningCapabilities? = { _, _ -> null },
        persistMode: suspend (String, WorkflowMode) -> Unit = { _, _ -> },
        readPref: (String) -> Boolean = { true },
    ): ModelToolSelectionStore = ModelToolSelectionStore(
        scope = scope,
        defaultThinkingEnabled = false,
        readHomeState = readHome,
        readSelectedConversationId = selectedId,
        updateCurrentConversation = { next, _ -> writeHome(next) },
        updateConversation = { _, next, _ -> writeHome(next) },
        replaceUnboundHomeState = writeHome,
        persistConversations = onPersist,
        reasoningCapabilitiesOf = capabilitiesOf,
        persistWorkflowMode = persistMode,
        readPreference = readPref,
        ioDispatcher = Dispatchers.Unconfined,
        mainDispatcher = Dispatchers.Unconfined,
    )
}
