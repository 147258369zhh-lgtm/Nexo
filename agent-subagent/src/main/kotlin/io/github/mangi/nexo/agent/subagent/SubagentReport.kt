package io.github.mangi.nexo.agent.subagent

import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.prompt.PromptRunScope
import io.github.mangi.nexo.data.repository.ResolvedSubagentConfig
import io.github.zhh_lgtm.nexo.kernel.api.RunArtifactReference
import io.github.zhh_lgtm.nexo.run.artifacts.RunArtifactReferenceCodec
import org.json.JSONObject

/** Shared metadata for progress and the parent tool's completion or failure receipt. */
class SubagentReport(
    invocation: SubagentInvocation,
    private val profile: SubagentProfile,
    private val resolved: ResolvedSubagentConfig,
    defaultContextWindow: () -> Int,
) {
    private val subagentId = invocation.subagentId
    private val description = invocation.description
    private val readOnly = invocation.readOnly
    private val resolvedConfig = resolved.config.let { cfg ->
        if (cfg.contextWindow != null) cfg else cfg.copy(contextWindow = defaultContextWindow())
    }
    private val modelLabel = resolvedConfig.modelDisplayName.ifBlank { resolvedConfig.model }
    val initial = SubagentActivitySnapshot(
        subagentId = subagentId,
        subagentType = profile.name,
        description = description,
        prompt = invocation.prompt,
        model = modelLabel,
        provider = resolvedConfig.providerName,
        modelSource = resolved.modelSource.wireValue,
        reasoningEffort = resolvedConfig.effectiveReasoningEffort.wireValue,
        reasoningSource = resolved.reasoningSource.wireValue,
        toolsSummary = profile.toolHighlights.joinToString(", "),
        maxToolCalls = resolved.maxToolCalls,
        fallbackReason = resolved.fallbackReason,
        resumed = invocation.isResume,
    )

    fun modelConfig(promptScope: PromptRunScope, parentPrefix: String = ""): ModelConfig = resolvedConfig.copy(
        systemPrompt = listOf(parentPrefix, profile.buildSystemPrompt()).filter(String::isNotBlank).joinToString("\n\n") + SubagentProfile.buildHandoffContextSuffix(promptScope) +
            if (readOnly) "\n本次子任务仅可只读调研，向主助手汇报依据。需要写入或授权时请说明原因并停止。" else "",
        subagentTools = false,
        supportsSearchSuggestions = false,
    )

    private fun JSONObject.withMetadata(): JSONObject = this
        .put("subagent_id", subagentId)
        .put("subagent_type", profile.name)
        .put("description", description)
        .put("model", modelLabel)
        .put("provider_id", resolvedConfig.providerId)
        .put("provider", resolvedConfig.providerName)
        .put("model_id", resolvedConfig.model)
        .put("model_source", resolved.modelSource.wireValue)
        .put("reasoning_effort", resolvedConfig.effectiveReasoningEffort.wireValue)
        .put("reasoning_source", resolved.reasoningSource.wireValue)
        .put("context_window", resolvedConfig.contextWindow ?: JSONObject.NULL)
        .put("max_tool_calls", resolved.maxToolCalls ?: JSONObject.NULL)
        .apply { resolved.fallbackReason?.let { put("fallback_reason", it) } }

    fun success(content: String, count: Int, command: String?, artifacts: List<RunArtifactReference> = emptyList()): AgentToolProtocol.ToolResult =
        AgentToolProtocol.ToolResult(
            content = JSONObject().put("ok", true).withMetadata()
                .put("status", SubagentActivitySnapshot.STATUS_COMPLETED)
                .put("tool_calls", count)
                .put("summary", content)
                .apply { if (artifacts.isNotEmpty()) put("artifacts", RunArtifactReferenceCodec.encode(artifacts)) }
                .put(
                    "resume_hint",
                    "如需在此 Subagent 已有上下文基础上继续追问或深挖，可调用 subagent(resume=\"$subagentId\", prompt=\"...\", description=\"...\")。",
                )
                .toString(),
            command = command,
            artifacts = artifacts,
        )

    fun failure(
        cancelled: Boolean, errorMessage: String, partial: String, command: String?,
        artifacts: List<RunArtifactReference> = emptyList(),
    ): AgentToolProtocol.ToolResult =
        AgentToolProtocol.ToolResult(
            content = JSONObject()
                .put("ok", false)
                .put("code", if (cancelled) "SUBAGENT_CANCELLED" else "SUBAGENT_FAILED")
                .withMetadata()
                .put(
                    "status",
                    if (cancelled) {
                        SubagentActivitySnapshot.STATUS_CANCELLED
                    } else {
                        SubagentActivitySnapshot.STATUS_FAILED
                    },
                )
                .put("message", errorMessage.take(500))
                .apply {
                    if (partial.isNotBlank()) put("partial_output", partial.take(1000))
                    if (artifacts.isNotEmpty()) put("artifacts", RunArtifactReferenceCodec.encode(artifacts))
                    if (!cancelled) {
                        put(
                            "resume_hint",
                            "可调用 subagent(resume=\"$subagentId\", prompt=\"继续完成未完部分\", description=\"$description\") 恢复执行，或由主 Agent 直接接手。",
                        )
                    }
                }
                .toString(),
            command = command,
            artifacts = artifacts,
        )
}
