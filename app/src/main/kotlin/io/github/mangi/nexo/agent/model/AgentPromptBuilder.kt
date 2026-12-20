package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.memory.AgentMemoryContext
import io.github.mangi.nexo.agent.prompt.ResolvedPromptInjection
import io.github.mangi.nexo.agent.skill.SkillContext
import io.github.mangi.nexo.agent.roleplay.RoleplayRunContext
import io.github.mangi.nexo.agent.terminal.TerminalExecutionContext
import org.json.JSONArray

/** 组装每次 run 的系统约束、历史与当前用户输入。 */
internal object AgentPromptBuilder {
    internal const val LOCAL_HINT_TOOL = LocalTextToolProtocol.LOCAL_HINT_TOOL

    fun buildSystemMessages(
        config: ModelConfig,
        skillContext: SkillContext,
        memoryContext: AgentMemoryContext,
        rootAvailable: Boolean,
        roleplayContext: RoleplayRunContext? = null,
        executionContext: TerminalExecutionContext? = null,
        taskPrompt: String = "",
        promptInjection: ResolvedPromptInjection = ResolvedPromptInjection(),
        lazyToolDiscovery: Boolean = false,
        workflowModeInstruction: String? = null,
        simpleChat: Boolean = false,
        runtimeSummary: PromptPlatformSummary? = null,
    ): JSONArray = PromptSystemAssembler.buildSystemMessages(
        config = config,
        skillPrompt = InstalledSkillPromptProvider(skillContext),
        builtInSubagentProfileNames = io.github.mangi.nexo.agent.subagent.SubagentProfile.BUILTIN_PROFILES.map { it.name },
        memoryContext = memoryContext,
        rootAvailable = rootAvailable,
        roleplayContext = roleplayContext,
        executionContext = executionContext,
        taskPrompt = taskPrompt,
        promptInjection = promptInjection,
        lazyToolDiscovery = lazyToolDiscovery,
        workflowModeInstruction = workflowModeInstruction,
        simpleChat = simpleChat,
        runtimeSummary = runtimeSummary,
        resolvePlatformSummary = { AgentPromptRuntimeSummaryProvider.resolvePreview(executionContext?.linuxReady) },
    )

    fun buildInitialMessages(
        config: ModelConfig,
        prompt: String,
        images: List<AgentToolProtocol.ModelImage>,
        history: List<ConversationMessage>,
        skillContext: SkillContext,
        memoryContext: AgentMemoryContext = AgentMemoryContext.DISABLED,
        rootAvailable: Boolean = false,
        roleplayContext: RoleplayRunContext? = null,
        executionContext: TerminalExecutionContext? = null,
        promptInjection: ResolvedPromptInjection = ResolvedPromptInjection(),
        lazyToolDiscovery: Boolean = false,
        workflowModeInstruction: String? = null,
        resumeToolResult: Boolean = false,
        simpleChat: Boolean = false,
        runtimeSummary: PromptPlatformSummary? = null,
        hydrateHistoricalImage: ((String) -> String?)? = null,
    ): PromptInitialMessages = PromptConversationBuilder.buildInitialMessages(
        config = config,
        prompt = prompt,
        images = images,
        history = history,
        skillPrompt = InstalledSkillPromptProvider(skillContext),
        memoryContext = memoryContext,
        rootAvailable = rootAvailable,
        roleplayContext = roleplayContext,
        executionContext = executionContext,
        promptInjection = promptInjection,
        lazyToolDiscovery = lazyToolDiscovery,
        workflowModeInstruction = workflowModeInstruction,
        resumeToolResult = resumeToolResult,
        simpleChat = simpleChat,
        runtimeSummary = runtimeSummary,
        hydrateHistoricalImage = hydrateHistoricalImage,
        builtInSubagentProfileNames = io.github.mangi.nexo.agent.subagent.SubagentProfile.BUILTIN_PROFILES.map { it.name },
        resolvePlatformSummary = { AgentPromptRuntimeSummaryProvider.resolvePreview(executionContext?.linuxReady) },
    )
}
