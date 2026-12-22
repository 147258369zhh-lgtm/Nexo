package io.github.mangi.nexo.ui.app

import io.github.zhh_lgtm.nexo.ui.foundation.NexoNotice
import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.mangi.nexo.agent.model.ChatHistoryPrivacy
import io.github.mangi.nexo.agent.workflow.GoalPlanNotepadStore
import io.github.mangi.nexo.application.model.CatalogLoadState
import io.github.mangi.nexo.application.model.ModelCatalogSnapshot
import io.github.mangi.nexo.application.model.NexoModelCatalog
import io.github.mangi.nexo.config.Prefs
import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.ModelReasoningCapabilities
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.model.ReasoningEffort
import io.github.mangi.nexo.data.model.chatSelectionIssue
import io.github.mangi.nexo.data.model.enabledModel
import io.github.mangi.nexo.data.repository.RuntimeConfigRepository
import io.github.mangi.nexo.ui.model.AgentChatHomeUiState
import io.github.mangi.nexo.ui.model.AgentModelPickerProjector
import io.github.mangi.nexo.ui.model.AgentModelPickerUiState
import io.github.zhh_lgtm.nexo.application.api.WorkflowMode
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class ModelToolSelectionUiState(
    val providers: List<ProviderSetting> = emptyList(),
    val effectiveModelId: String? = null,
    val reasoningCapabilities: ModelReasoningCapabilities? = null,
    val thinkingEnabled: Boolean = false,
    val reasoningEffort: ReasoningEffort = ReasoningEffort.OFF,
    val availableReasoningEfforts: List<ReasoningEffort> = emptyList(),
    val workflowMode: WorkflowMode = WorkflowMode.CHAT,
    val selectedSkillIds: List<String> = emptyList(),
)

internal data class RunToolToggles(
    val terminalTools: Boolean,
    val browserTools: Boolean,
    val deviceDirectTools: Boolean,
    val deviceSensitiveReadTools: Boolean,
    val deviceSensitiveActionTools: Boolean,
    val subagentTools: Boolean,
    val thinkingEnabled: Boolean,
)

/**
 * Narrow StateFlow store owning runtime model catalog projection, effective per-conversation
 * model & reasoning effort normalization, workflow mode, pinned skill IDs (max 3), and tool toggles.
 */
internal class ModelToolSelectionStore(
    private val scope: CoroutineScope,
    val defaultThinkingEnabled: Boolean,
    private val readHomeState: () -> AgentChatHomeUiState,
    private val readSelectedConversationId: () -> String?,
    private val updateCurrentConversation: (AgentChatHomeUiState, Boolean) -> Unit,
    private val updateConversation: (String, AgentChatHomeUiState, Boolean) -> Unit,
    private val replaceUnboundHomeState: (AgentChatHomeUiState) -> Unit,
    private val persistConversations: () -> Unit,
    private val reasoningCapabilitiesOf: (ProviderSetting, Model) -> ModelReasoningCapabilities? =
        RuntimeConfigRepository::reasoningCapabilities,
    private val persistWorkflowMode: suspend (String, WorkflowMode) -> Unit = { _, _ -> },
    private val clearConversationContextWindowOverride: suspend (String) -> Unit = {},
    private val readPreference: (String) -> Boolean = ::agentBooleanForUi,
    private val onSwitchNotice: (String) -> Unit = {},
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main,
) {
    private var providers: List<ProviderSetting> = emptyList()
    private var defaultPickerState = AgentModelPickerUiState()
    private var syncedModelId: String? = null
    private var selectionInitialized = false
    private var currentReasoningCapabilities: ModelReasoningCapabilities? = null
    private var observeJob: Job? = null

    private val _modelPickerState = MutableStateFlow(AgentModelPickerUiState())
    val modelPickerStateFlow: StateFlow<AgentModelPickerUiState> = _modelPickerState.asStateFlow()

    var modelPickerState by mutableStateOf(AgentModelPickerUiState())
        private set

    private val _selectionState = MutableStateFlow(
        ModelToolSelectionUiState(thinkingEnabled = defaultThinkingEnabled),
    )
    val selectionState: StateFlow<ModelToolSelectionUiState> = _selectionState.asStateFlow()

    fun startObservingCatalog(snapshotFlow: Flow<ModelCatalogSnapshot> = NexoModelCatalog.snapshot) {
        observeJob?.cancel()
        observeJob = scope.launch(ioDispatcher) {
            snapshotFlow.collectLatest { snap ->
                if (snap.loadState != CatalogLoadState.LOADED) return@collectLatest
                val groups = AgentModelPickerProjector.projectGroups(snap.providers, snap.modelHealth)
                val primary = snap.primaryChat
                val chosen = primary?.let { target ->
                    groups.firstOrNull { it.providerId == target.providerId }
                        ?.models
                        ?.firstOrNull { it.id == target.modelId && it.canSelect }
                }
                val nextDefaultPicker = AgentModelPickerUiState(providerGroups = groups, selectedModel = chosen)
                withContext(mainDispatcher) {
                    applyProjectedCatalog(snap.providers, nextDefaultPicker)
                }
            }
        }
    }

    internal fun applyCatalogSnapshot(snap: ModelCatalogSnapshot) {
        if (snap.loadState != CatalogLoadState.LOADED) return
        val groups = AgentModelPickerProjector.projectGroups(snap.providers, snap.modelHealth)
        val primary = snap.primaryChat
        val chosen = primary?.let { target ->
            groups.firstOrNull { it.providerId == target.providerId }
                ?.models
                ?.firstOrNull { it.id == target.modelId && it.canSelect }
        }
        applyProjectedCatalog(
            snap.providers,
            AgentModelPickerUiState(providerGroups = groups, selectedModel = chosen),
        )
    }

    private fun applyProjectedCatalog(
        nextProviders: List<ProviderSetting>,
        nextDefaultPicker: AgentModelPickerUiState,
    ) {
        providers = nextProviders
        defaultPickerState = nextDefaultPicker
        selectionInitialized = false
        refreshConversationModel()
    }

    /**
     * 选择器、思考强度与上下文窗口统一投影自当前会话的有效模型：
     * 会话绑定的模型仍可用时用它，否则用默认模型。回落只影响显示与发送，不改写会话绑定，
     * 模型重新启用后会话自动回到原模型；本轮回退不会改写会话绑定。
     */
    fun refreshConversationModel() {
        val current = readHomeState()
        val bound = catalogBoundModel(current.modelId)
        val pickerState = if (bound != null) {
            AgentModelPickerProjector.select(defaultPickerState.providerGroups, bound.provider.id, bound.model.id)
        } else {
            defaultPickerState
        }
        publishPickerState(pickerState.copy(isChanging = modelPickerState.isChanging))
        val effective = bound ?: providers.enabledModel(pickerState.selectedModel?.id)
        currentReasoningCapabilities = effective?.let { (provider, model) ->
            reasoningCapabilitiesOf(provider, model)
        }
        if (!current.isConversationLoaded) {
            syncFromActiveConversation(current)
            return
        }
        val resolved = withCurrentReasoningCapabilities(current)
        val conversationId = readSelectedConversationId()
        if (conversationId == null) replaceUnboundHomeState(resolved)
        else updateConversation(conversationId, resolved, false)
        syncFromActiveConversation(resolved)
    }

    fun syncFromActiveConversation(state: AgentChatHomeUiState) {
        // Streaming deltas also reach this path. Re-resolve the model only when its binding or catalog changes.
        val previous = _selectionState.value
        val effectiveId = if (selectionInitialized && syncedModelId == state.modelId) {
            previous.effectiveModelId
        } else {
            effectiveModelId(state)
        }
        syncedModelId = state.modelId
        selectionInitialized = true
        _selectionState.value = ModelToolSelectionUiState(
            providers = providers,
            effectiveModelId = effectiveId,
            reasoningCapabilities = currentReasoningCapabilities,
            thinkingEnabled = state.thinkingEnabled,
            reasoningEffort = state.reasoningEffort,
            availableReasoningEfforts = state.availableReasoningEfforts,
            workflowMode = state.workflowMode,
            selectedSkillIds = state.selectedSkillIds,
        )
    }

    fun withCurrentReasoningCapabilities(state: AgentChatHomeUiState): AgentChatHomeUiState {
        val normalized = currentReasoningCapabilities?.normalize(state.reasoningEffort) ?: ReasoningEffort.OFF
        return state.copy(
            thinkingEnabled = normalized.enablesReasoning,
            reasoningEffort = normalized,
            availableReasoningEfforts = currentReasoningCapabilities?.selectableEfforts.orEmpty(),
        )
    }

    fun catalogBoundModel(modelId: String?) =
        providers.enabledModel(modelId)?.takeIf { (provider, model) -> provider.chatSelectionIssue(model) == null }

    fun effectiveModelId(state: AgentChatHomeUiState): String? =
        catalogBoundModel(state.modelId)?.model?.id ?: defaultPickerState.selectedModel?.id

    fun currentProviders(): List<ProviderSetting> = providers

    fun availableReasoningEfforts(): List<ReasoningEffort> =
        currentReasoningCapabilities?.selectableEfforts.orEmpty()

    fun updateThinkingEnabled(enabled: Boolean) {
        updateReasoningEffort(ReasoningEffort.fromLegacy(enabled))
    }

    fun updateReasoningEffort(effort: ReasoningEffort) {
        val current = readHomeState()
        if (!current.isConversationLoaded) return
        val normalized = currentReasoningCapabilities?.normalize(effort) ?: ReasoningEffort.OFF
        val updated = current.copy(
            thinkingEnabled = normalized.enablesReasoning,
            reasoningEffort = normalized,
        )
        updateCurrentConversation(updated, true)
        syncFromActiveConversation(updated)
        if (readSelectedConversationId() != null) persistConversations()
    }

    fun updateWorkflowMode(mode: WorkflowMode) {
        val current = readHomeState()
        if (!current.isConversationLoaded || current.isStreaming) return
        val updated = current.copy(workflowMode = mode)
        updateCurrentConversation(updated, false)
        syncFromActiveConversation(updated)
        readSelectedConversationId()?.let { conversationId ->
            scope.launch(ioDispatcher) { persistWorkflowMode(conversationId, mode) }
        }
    }

    suspend fun persistConversationWorkflowMode(conversationId: String, mode: WorkflowMode) {
        withContext(ioDispatcher) { persistWorkflowMode(conversationId, mode) }
    }

    fun updateSelectedSkillIds(skillIds: List<String>) {
        val current = readHomeState()
        if (!current.isConversationLoaded) return
        val normalized = skillIds.map(String::trim).filter(String::isNotBlank).distinct().take(MAX_SELECTED_SKILLS)
        if (normalized == current.selectedSkillIds) return
        val updated = current.copy(selectedSkillIds = normalized)
        updateCurrentConversation(updated, false)
        syncFromActiveConversation(updated)
    }

    /** 聊天内切换只修改当前会话绑定，不重排全局模型。 */
    fun selectModel(modelId: String) {
        val current = readHomeState()
        if (modelPickerState.providerGroups.none { group -> group.models.any { it.id == modelId && it.canSelect } }) return
        if (
            !current.isConversationLoaded ||
            current.isStreaming ||
            modelPickerState.isChanging ||
            modelPickerState.selectedModel?.id == modelId
        ) {
            return
        }
        updateCurrentConversation(current.copy(modelId = modelId), true)
        refreshConversationModel()
        val chosenPair = providers.enabledModel(modelId)
        val isEmbeddedLocal = chosenPair?.provider?.id in setOf(
            "nexo-local-model-runtime-builtin",
            "nexo-local-model-runtime-gguf",
            "nexo-local-model-runtime-mnn",
        )
        if (!isEmbeddedLocal && current.history.isNotEmpty()) {
            val omittedCount = current.history.size - ChatHistoryPrivacy.cloudHistory(current.history).size
            if (omittedCount > 0) {
                onSwitchNotice("已切换模型；当前会话有 $omittedCount 条仅本地隐私记录不会发给云端模型")
            }
        }
        readSelectedConversationId()?.let { conversationId ->
            // 临时切换会话模型时立即同步为新模型的上下文窗口，清除此前针对旧模型设置的会话覆盖值。
            scope.launch(ioDispatcher) {
                runCatching { clearConversationContextWindowOverride(conversationId) }
            }
            persistConversations()
        }
    }

    fun resolveRunReasoningEffort(runModelId: String?, requestedEffort: ReasoningEffort): ReasoningEffort {
        val modelNormalized = providers.enabledModel(runModelId)?.let { (provider, model) ->
            reasoningCapabilitiesOf(provider, model)?.normalize(requestedEffort)
        } ?: ReasoningEffort.OFF
        return if (readPreference(Prefs.Keys.AGENT_THINKING_ENABLED)) modelNormalized else ReasoningEffort.OFF
    }

    fun readToolTogglesForRun(): RunToolToggles = RunToolToggles(
        terminalTools = readPreference(Prefs.Keys.AGENT_TERMINAL_TOOLS),
        browserTools = readPreference(Prefs.Keys.AGENT_BROWSER_TOOLS),
        deviceDirectTools = readPreference(Prefs.Keys.AGENT_DEVICE_DIRECT_TOOLS),
        deviceSensitiveReadTools = readPreference(Prefs.Keys.AGENT_DEVICE_SENSITIVE_READ_TOOLS),
        deviceSensitiveActionTools = readPreference(Prefs.Keys.AGENT_DEVICE_SENSITIVE_ACTION_TOOLS),
        subagentTools = readPreference(Prefs.Keys.AGENT_SUBAGENT_ENABLED),
        thinkingEnabled = readPreference(Prefs.Keys.AGENT_THINKING_ENABLED),
    )

    private fun publishPickerState(next: AgentModelPickerUiState) {
        modelPickerState = next
        _modelPickerState.value = next
    }

    companion object {
        const val MAX_SELECTED_SKILLS = 3

        fun create(
            appContext: Context,
            scope: CoroutineScope,
            defaultThinkingEnabled: Boolean,
            readHomeState: () -> AgentChatHomeUiState,
            readSelectedConversationId: () -> String?,
            updateCurrentConversation: (AgentChatHomeUiState, Boolean) -> Unit,
            updateConversation: (String, AgentChatHomeUiState, Boolean) -> Unit,
            replaceUnboundHomeState: (AgentChatHomeUiState) -> Unit,
            persistConversations: () -> Unit,
        ): ModelToolSelectionStore = ModelToolSelectionStore(
            scope = scope,
            defaultThinkingEnabled = defaultThinkingEnabled,
            readHomeState = readHomeState,
            readSelectedConversationId = readSelectedConversationId,
            updateCurrentConversation = updateCurrentConversation,
            updateConversation = updateConversation,
            replaceUnboundHomeState = replaceUnboundHomeState,
            persistConversations = persistConversations,
            persistWorkflowMode = { conversationId, mode ->
                GoalPlanNotepadStore.get(appContext).setMode(conversationId, mode)
            },
            clearConversationContextWindowOverride = { conversationId ->
                io.github.mangi.nexo.fork.conversations.ConversationExtensionRepository
                    .clearContextWindowOverrideIfPresent(appContext, conversationId)
            },
            onSwitchNotice = { notice ->
                NexoNotice.show(appContext, notice, NexoNotice.LONG)
            },
        )
    }
}
