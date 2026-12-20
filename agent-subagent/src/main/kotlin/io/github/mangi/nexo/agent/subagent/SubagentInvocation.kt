package io.github.mangi.nexo.agent.subagent

import io.github.mangi.nexo.agent.model.AgentConversationCodec
import io.github.mangi.nexo.agent.model.ChatHistoryPrivacy
import io.github.mangi.nexo.agent.model.ContextBudgetPolicy
import io.github.mangi.nexo.agent.model.ConversationMessage
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.data.model.ReasoningEffort
import io.github.mangi.nexo.data.repository.ResolvedSubagentConfig
import org.json.JSONObject

/** One claimed attempt. Resume requests can narrow the stored profile for this attempt only. */
class SubagentInvocation internal constructor(
    private val sessions: SubagentSessionStore,
    private val conversationKey: String,
    private val entry: SubagentSessionStore.Entry,
    val prompt: String,
    val description: String,
    val isResume: Boolean,
    val readOnly: Boolean,
    private val explicitProviderId: String?,
    private val explicitModelId: String?,
    private val explicitReasoningEffort: ReasoningEffort?,
    private val requestedTools: List<String>?,
) {
    val subagentId: String get() = entry.subagentId
    private val priorHistory = entry.history

    /** Child output returns to the parent even when the child happens to use a local model. */
    fun replayHistory(onDeviceOnly: Boolean): List<ConversationMessage> =
        if (onDeviceOnly) priorHistory else ChatHistoryPrivacy.cloudHistory(priorHistory)

    fun configFailure(throwable: Throwable): AgentToolProtocol.ToolResult =
        errorResult("SUBAGENT_CONFIG_ERROR", throwable.message ?: "无法加载 Subagent 模型配置")

    suspend fun resolve(
        replayHistory: List<ConversationMessage>,
        configProvider: suspend (String, String?, String?, ReasoningEffort?, Int) -> ResolvedSubagentConfig,
    ): ResolvedSubagentConfig {
        val baseProfile = entry.profile
        // 子 Agent 的请求由 prompt、续接历史与 Profile 系统提示组成；在选出模型前
        // 已可完整估算，因此与主聊天使用同一份输入预算。
        val estimatedInputTokens = ContextBudgetPolicy.estimateTextTokens(prompt) +
            ContextBudgetPolicy.estimateMessages(replayHistory) +
            ContextBudgetPolicy.estimateTextTokens(baseProfile.buildSystemPrompt())
        return configProvider(
            baseProfile.name,
            // The raw Profile name is stable across resume and setting changes.
            explicitProviderId,
            explicitModelId,
            explicitReasoningEffort,
            estimatedInputTokens,
        )
    }

    fun profile(resolved: ResolvedSubagentConfig, readOnlyToolIds: () -> List<String>): SubagentProfile {
        val readOnlyToolsForSubagent = if (readOnly) {
            readOnlyToolIds() +
                listOf("browser_use", "nexo_control", "plugin", "automation_manage", "terminal_job", "terminal_daemon", "cloud_document", "cloud_media", "connector_call", "skills_inspect_github")
        } else null
        return entry.profile.withRuntimeToolPolicy(
            toolsOverride = resolved.toolsOverride,
            additionalDisallowedTools = resolved.disallowedTools,
        ).withRequestedTools(requestedTools)
            .withRequestedTools(readOnlyToolsForSubagent)
    }

    fun complete(operationId: String, onDeviceOnly: Boolean, transcript: List<ConversationMessage>) {
        val history = priorHistory + AgentConversationCodec.durableUserMessage(prompt, emptyList()).copy(
            historyRunId = operationId, onDeviceOnly = onDeviceOnly,
        ) + transcript
        sessions.complete(conversationKey, entry, history)
    }
}

suspend fun SubagentSessionStore.withInvocation(
    conversationKey: String,
    toolCall: AgentToolProtocol.ToolCall,
    requiresReadOnly: () -> Boolean,
    catalog: () -> List<SubagentProfile>,
    execute: suspend (SubagentInvocation) -> AgentToolProtocol.ToolResult,
): AgentToolProtocol.ToolResult {
    val args = runCatching { JSONObject(toolCall.argumentsJson) }.getOrNull()
        ?: return errorResult("INVALID_ARGUMENTS", "subagent 参数必须是合法的 JSON 对象")

    val prompt = args.optString("prompt").trim()
    val description = args.optString("description").trim()
        .replace(Regex("\\s+"), " ")
        .take(120)
    if (prompt.isEmpty()) {
        return errorResult("INVALID_ARGUMENTS", "prompt 不能为空")
    }
    if (description.isEmpty()) {
        return errorResult("INVALID_ARGUMENTS", "description 不能为空")
    }

    val explicitProviderId = args.optString("provider_id").trim()
        .takeUnless { it.isEmpty() || it.equals("null", ignoreCase = true) }
    val explicitModelId = args.optString("model_id").trim()
        .takeUnless { it.isEmpty() || it.equals("null", ignoreCase = true) }
    if (explicitProviderId != null && explicitProviderId.length > 128) {
        return errorResult("INVALID_ARGUMENTS", "provider_id 不能超过 128 个字符")
    }
    if (explicitModelId != null && explicitModelId.length > 256) {
        return errorResult("INVALID_ARGUMENTS", "model_id 不能超过 256 个字符")
    }
    val reasoningValue = args.optString("reasoning_effort").trim()
        .takeUnless { it.isEmpty() || it.equals("null", ignoreCase = true) }
    val explicitReasoningEffort = reasoningValue?.let { value ->
        ReasoningEffort.fromWireValue(value)
            ?: return errorResult(
                "INVALID_ARGUMENTS",
                "reasoning_effort 不是受支持的思考强度：$value",
            )
    }

    val resumeId = args.optString("resume").trim()
    val requestedType = args.optString("subagent_type").trim().lowercase()
    val isResume = resumeId.isNotEmpty()
    if (args.has("tools") && !args.isNull("tools") && args.optJSONArray("tools") == null) {
        return errorResult("INVALID_ARGUMENTS", "tools 必须是字符串数组")
    }
    val hasExplicitTools = args.has("tools") && !args.isNull("tools")
    val explicitTools = if (hasExplicitTools) args.getJSONArray("tools").toStringList() else emptyList()

    if (isResume && requestedType.isNotEmpty()) {
        return errorResult(
            "RESUME_WITH_TYPE_UNAVAILABLE",
            "resume 续接已有 Subagent 时不得同时指定 subagent_type；请仅传递 resume 与 prompt。",
        )
    }

    // Capture before config resolution or any suspension. Approval later in this run cannot
    // promote an already delegated research task into an executor.
    val readOnly = requiresReadOnly()
    val entry: SubagentSessionStore.Entry
    if (isResume) {
        val existing = get(conversationKey, resumeId)
            ?: return errorResult(
                "SUBAGENT_NOT_FOUND",
                "未找到可续接的 Subagent：$resumeId（可能已过期或不属于当前会话）",
            )
        entry = resume(conversationKey, existing)
            ?: return errorResult(
                "SUBAGENT_ALREADY_RUNNING",
                "Subagent $resumeId 当前正在运行中，无法并发续接",
            )
    } else {
        val profiles = catalog()
        val customRole = args.optString("role").trim()
        val profile = SubagentProfile.resolve(
            name = requestedType,
            catalog = profiles,
            customRole = customRole,
            customTools = explicitTools.takeIf { hasExplicitTools },
        )
        entry = create(conversationKey, profile)
    }

    return try {
        execute(
            SubagentInvocation(
                this, conversationKey, entry, prompt, description, isResume, readOnly,
                explicitProviderId, explicitModelId, explicitReasoningEffort,
                explicitTools.takeIf { isResume && hasExplicitTools },
            ),
        )
    } finally {
        // A late finally must never release an already resumed attempt.
        releaseRunning(conversationKey, entry)
    }
}
