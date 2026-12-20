package io.github.mangi.nexo.agent.model

import io.github.zhh_lgtm.nexo.kernel.api.RunArtifactReference
import io.github.zhh_lgtm.nexo.run.AgentRunBudgets
import io.github.mangi.nexo.agent.runtime.AgentEvent
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.agent.memory.AgentMemoryContext
import io.github.mangi.nexo.agent.skill.SkillContext
import io.github.mangi.nexo.agent.roleplay.RoleplayRunContext
import io.github.mangi.nexo.agent.prompt.PromptRunScope
import io.github.mangi.nexo.agent.tool.AgentToolCapabilities
import io.github.mangi.nexo.agent.capability.NexoLazyToolCatalog
import io.github.zhh_lgtm.nexo.kernel.api.RunBudget
import io.github.mangi.nexo.agent.terminal.TerminalExecutionContext
import org.json.JSONArray

/** Keep synchronous fixtures on the same invocation scope as the production coroutine. */
internal fun AgentModelClient.complete(
    config: ModelConfig,
    prompt: String,
    toolExecutor: AgentToolProtocol.ToolExecutor,
    images: List<AgentToolProtocol.ModelImage> = emptyList(),
    history: List<ConversationMessage> = emptyList(),
    provider: AgentProviderClient = ProviderClientFactory.getClient(config),
    compactionConfig: ModelConfig? = config,
    compactionProvider: AgentProviderClient? = null,
    runController: AgentRunController = AgentRunController(),
    skillContext: SkillContext = SkillContext.EMPTY,
    memoryContext: AgentMemoryContext = AgentMemoryContext.DISABLED,
    additionalTools: JSONArray = JSONArray(),
    executionContext: TerminalExecutionContext? = null,
    capabilitiesProvider: () -> AgentToolCapabilities = { AgentToolCapabilities(rootAvailable = false) },
    lazyToolCatalog: NexoLazyToolCatalog? = null,
    workflowModeInstruction: String? = null,
    sessionId: String = java.util.UUID.randomUUID().toString(),
    compactOnly: Boolean = false,
    compactionSelection: IntRange? = null,
    compactionSelections: List<IntRange> = emptyList(),
    operationId: String = sessionId,
    initialUserMessageId: String = "user-$operationId",
    initialSourcePluginIds: Set<String> = emptySet(),
    initialSourcePluginRequestIds: Set<String> = emptySet(),
    initialSupplementIndex: Int = 0,
    roleplayContext: RoleplayRunContext? = null,
    rewriteReply: Boolean = false,
    assistantScreenContext: String = "",
    toolFilter: ((JSONArray) -> JSONArray)? = null,
    onContextSnapshot: (AgentContextSnapshot) -> Unit = {},
    onTranscript: (List<ConversationMessage>) -> Unit = {},
    initialRound: Int = 1,
    textOnlyFallback: Boolean = false,
    resumeToolResult: Boolean = false,
    simpleChat: Boolean = false,
    metricsScope: io.github.mangi.nexo.agent.runtime.AgentMetricScope? = null,
    promptScope: PromptRunScope = PromptRunScope(),
    runBudget: RunBudget = AgentRunBudgets.default(),
    budgetGuard: AgentRunBudgetGuard = AgentRunBudgetGuard(runBudget, initialRound,
        approveSoftLimit = { io.github.mangi.nexo.agent.runtime.RunBudgetConfirmation.await(runController, it) },
        approveHardLimit = { io.github.mangi.nexo.agent.runtime.RunBudgetConfirmation.await(runController, it) }),
    extensions: AgentRunExtensions = AgentRunExtensions.NONE,
    maxParallelAgents: Int = io.github.mangi.nexo.data.model.SubagentSettings.DEFAULT_MAX_PARALLEL_AGENTS,
    captureModelMedia: (Int, List<AgentToolProtocol.ToolFile>) -> List<RunArtifactReference> = { _, _ -> emptyList() },
    hydrateHistoricalImage: ((String) -> String?)? = null,
    onEvent: (AgentEvent) -> Unit = {},
): AgentModelResponse.Text = kotlinx.coroutines.runBlocking(io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope.coroutineContext(runController)) {
    completeSuspend(
        config = config,
        prompt = prompt,
        toolExecutor = toolExecutor,
        images = images,
        history = history,
        provider = provider,
        compactionConfig = compactionConfig,
        compactionProvider = compactionProvider,
        runController = runController,
        skillContext = skillContext,
        memoryContext = memoryContext,
        additionalTools = additionalTools,
        executionContext = executionContext,
        capabilitiesProvider = capabilitiesProvider,
        lazyToolCatalog = lazyToolCatalog,
        workflowModeInstruction = workflowModeInstruction,
        sessionId = sessionId,
        compactOnly = compactOnly,
        compactionSelection = compactionSelection,
        compactionSelections = compactionSelections,
        operationId = operationId,
        initialUserMessageId = initialUserMessageId,
        initialSourcePluginIds = initialSourcePluginIds,
        initialSourcePluginRequestIds = initialSourcePluginRequestIds,
        initialSupplementIndex = initialSupplementIndex,
        roleplayContext = roleplayContext,
        rewriteReply = rewriteReply,
        assistantScreenContext = assistantScreenContext,
        toolFilter = toolFilter,
        onContextSnapshot = onContextSnapshot,
        onTranscript = onTranscript,
        initialRound = initialRound,
        textOnlyFallback = textOnlyFallback,
        resumeToolResult = resumeToolResult,
        simpleChat = simpleChat,
        metricsScope = metricsScope,
        promptScope = promptScope,
        runBudget = runBudget,
        budgetGuard = budgetGuard,
        extensions = extensions,
        maxParallelAgents = maxParallelAgents,
        captureModelMedia = captureModelMedia,
        hydrateHistoricalImage = hydrateHistoricalImage,
        onEvent = onEvent,
    )
}
