package io.github.mangi.nexo.agent.runtime

import io.github.zhh_lgtm.nexo.kernel.api.RunArtifactReference

import io.github.mangi.nexo.core.toSafeLogToken
import io.github.mangi.nexo.agent.accessibility.AccessibilityWaitPhase

sealed interface AgentEvent {
    fun toLogLine(): String

    enum class AssistantBlockKind {
        TEXT,
        THINKING,
        TOOL_CALL,
    }

    data class AccessibilityWaiting(val outage: Int, val phase: AccessibilityWaitPhase) : AgentEvent {
        override fun toLogLine(): String = "accessibility_wait outage=$outage phase=${phase.wireValue}"
    }

    data class GuiControlChanged(val status: GuiControlStatus) : AgentEvent {
        override fun toLogLine(): String = "gui_control_changed status=${status.wireValue}"
    }

    data class ApprovalChanged(
        val approvalId: String,
        val toolName: String,
        val phase: RunApprovalPhase,
    ) : AgentEvent {
        override fun toLogLine(): String =
            "approval_changed id=${approvalId.toSafeLogToken()} tool=${toolName.toSafeLogToken()} phase=${phase.name.lowercase()}"
    }

    data class ContextCompaction(
        val operationId: String,
        val phase: String,
        val tokensBefore: Int? = null,
        val tokensAfter: Int? = null,
        val reasonCode: String = "",
        val summary: String = "",
        val diagnosticCode: String = "",
    ) : AgentEvent {
        val displayMessage: String get() = when (phase) {
            PHASE_STARTED -> RUNNING_DETAIL
            PHASE_COMPLETED -> if (reasonCode == "MICRO_COMPACTED") {
                "上下文已微压缩"
            } else if (reasonCode == "FALLBACK_TO_CHAT_MODEL") {
                "独立压缩模型不可用，已使用当前聊天模型完成压缩。"
            } else {
                "上下文已压缩，用量将在下一次模型响应后更新。"
            }
            else -> "上下文压缩失败，原始上下文已保留。"
        }
        override fun toLogLine(): String =
            "context_compaction phase=${phase.toSafeLogToken()}, before=$tokensBefore, after=$tokensAfter, code=${reasonCode.toSafeLogToken()}, diagnostic=${diagnosticCode.toSafeLogToken()}"

        override fun toString(): String = toLogLine()

        companion object {
            const val PHASE_STARTED = "started"
            const val PHASE_COMPLETED = "completed"
            /** 进行中的展示文案同时是 UI 判定运行态的依据，改动必须与 UI 侧同步。 */
            const val RUNNING_DETAIL = "正在压缩上下文…"
        }
    }

    data class RunStarted(
        val initialImages: Int,
        val initialImageBytes: Int,
        val toolCount: Int,
        val terminalTools: Boolean
    ) : AgentEvent {
        override fun toLogLine(): String =
            "run_started images=$initialImages, image_bytes=$initialImageBytes, tools=$toolCount, terminal=$terminalTools"
    }

    data class RoundStarted(
        val round: Int,
        val messageCount: Int
    ) : AgentEvent {
        override fun toLogLine(): String =
            "round_started round=$round, messages=$messageCount"
    }

    data class ModelRetryScheduled(
        val round: Int,
        val attempt: Int,
        val maxAttempts: Int,
        val delayMs: Int,
        val reasonCode: String,
        val fromProvider: String? = null,
        val fromModel: String? = null,
        val toProvider: String? = null,
        val toModel: String? = null,
        val switchBackAfterMs: Long? = null,
    ) : AgentEvent {
        val displayMessage: String
            get() = if (toModel != null) {
                "$fromModel 暂不可用（" + reasonCode.removePrefix("fallback_") + "），已切换到 $toModel。冷却后可切回。"
            } else if (reasonCode.startsWith("fallback_")) {
                "当前模型不可用，按全局顺序尝试后续模型（$attempt/$maxAttempts）。"
            } else "模型请求暂时中断，${delayMs / 1000} 秒后重试（$attempt/$maxAttempts）；此前工具结果已保留。"

        override fun toLogLine(): String =
            "model_retry_scheduled round=$round, attempt=$attempt, delay_ms=$delayMs, code=${reasonCode.toSafeLogToken()}"
    }

    data class ProviderRequestStarted(
        val round: Int
    ) : AgentEvent {
        override fun toLogLine(): String =
            "provider_request_started round=$round"
    }

    data class ProviderResponseStarted(
        val round: Int,
        val httpCode: Int,
        val upstreamProvider: String? = null,
        val upstreamAccount: String? = null,
        val upstreamModel: String? = null,
        val routeFallback: String? = null,
    ) : AgentEvent {
        fun formatUpstreamRouteLabel(): String? {
            val provider = io.github.mangi.nexo.data.model.UpstreamProviderDisplayNames.format(upstreamProvider)
                ?: upstreamProvider?.trim()?.takeIf { it.isNotBlank() }
                ?: return null
            val account = upstreamAccount?.trim()?.takeIf { it.isNotBlank() && !it.equals(provider, ignoreCase = true) }
            val base = if (account != null) "$provider($account)" else provider
            return if (!routeFallback.isNullOrBlank()) "$base·容灾" else base
        }

        override fun toLogLine(): String = buildString {
            append("provider_response_started round=$round, http_code=$httpCode")
            upstreamProvider?.takeIf { it.isNotBlank() }?.let { append(", upstream=${it.toSafeLogToken()}") }
            upstreamAccount?.takeIf { it.isNotBlank() }?.let { append(", account=${it.toSafeLogToken()}") }
            routeFallback?.takeIf { it.isNotBlank() }?.let { append(", fallback=${it.toSafeLogToken()}") }
        }
    }

    data class AssistantBlockStart(
        val round: Int,
        val kind: AssistantBlockKind,
        val index: Int,
        val blockId: String? = null,
        val name: String? = null,
    ) : AgentEvent {
        override fun toLogLine(): String =
            "assistant_block_start round=$round, kind=$kind, index=$index, " +
                "name=${name.toSafeLogToken()}"
    }

    data class AssistantBlockDelta(
        val round: Int,
        val kind: AssistantBlockKind,
        val index: Int,
        val deltaChars: Int,
        val delta: String,
    ) : AgentEvent {
        override fun toLogLine(): String =
            "assistant_block_delta round=$round, kind=$kind, index=$index, chars=$deltaChars"
    }

    data class AssistantBlockEnd(
        val round: Int,
        val kind: AssistantBlockKind,
        val index: Int,
        val blockId: String? = null,
        val name: String? = null,
        val contentChars: Int,
        val replacementContent: String? = null,
    ) : AgentEvent {
        override fun toLogLine(): String =
            "assistant_block_end round=$round, kind=$kind, index=$index, " +
                "name=${name.toSafeLogToken()}, chars=$contentChars"
    }

    data class SearchSuggestions(
        val round: Int,
        val index: Int,
        val html: String,
    ) : AgentEvent {
        override fun toLogLine(): String =
            "search_suggestions round=$round, index=$index, chars=${html.length}"
    }

    data class AssistantReceived(
        val round: Int,
        val contentChars: Int,
        val reasoningContent: String,
        val toolNames: List<String>,
        val artifacts: List<RunArtifactReference> = emptyList(),
    ) : AgentEvent {
        override fun toLogLine(): String =
            "assistant_received round=$round, content_chars=$contentChars, " +
                "reasoning_chars=${reasoningContent.length}, tool_count=${toolNames.size}, " +
                "tools=${toolNames.take(MAX_LOGGED_TOOL_NAMES).map { it.toSafeLogToken() }}"
    }

    data class UsageReceived(
        val round: Int,
        val usage: AgentTokenUsage,
        val generationTokensPerSecond: Double? = null,
    ) : AgentEvent {
        override fun toLogLine(): String =
            "usage_received round=$round, ctx=${usage.contextTokens}, in=${usage.inputTokens}, out=${usage.outputTokens}, reasoning=${usage.reasoningTokens}, cache=${usage.cachedTokens}"
    }

    data class UserSupplementReceived(
        val index: Int,
        val text: String,
        val queueId: String? = null,
    ) : AgentEvent {
        override fun toLogLine(): String =
            "user_supplement_received index=$index, chars=${text.length}"
    }

    data class ToolStarted(
        val round: Int,
        val toolCallId: String,
        val name: String,
        val argsPreview: String,
        val command: String? = null,
    ) : AgentEvent {
        override fun toLogLine(): String =
            "tool_started round=$round, name=${name.toSafeLogToken()}, " +
                "args_chars=${argsPreview.length}, command_chars=${command?.length ?: 0}"
    }

    data class ToolFinished(
        val round: Int,
        val toolCallId: String,
        val name: String,
        val resultSummary: String,
        val imageCount: Int,
        val imageBytes: Int,
        /** 可选：旧版本 Runtime 不发送，消费端缺省时回退到摘要文本判断。 */
        val success: Boolean? = null,
        val command: String? = null,
        val artifactId: String? = null,
        val artifactName: String? = null,
        val workflowReference: String? = null,
        /** The tool may have produced an external effect but its result could not be confirmed. */
        val effectUnknown: Boolean = false,
        val artifacts: List<RunArtifactReference> = emptyList(),
        val failureCode: String? = null,
        /** Locally derived and sanitized; not needed by the IPC presentation path. */
        val mediaTraceLabel: String? = null,
        val verifiedGuiDisplay: Int? = null,
        /** Runtime-local evidence for Skill usage. Older or replayed events carry no proof. */
        val confirmedForSkill: Boolean = false,
        val verifiedCsvTotals: Boolean = false,
        /** The settings mutation receipt, independent of display summary truncation. */
        val settingsAuditId: String? = null,
    ) : AgentEvent {
        override fun toLogLine(): String =
            "tool_finished round=$round, name=${name.toSafeLogToken()}, " +
                "${resultSummary.toSafeResultLogFields()}, images=$imageCount, image_bytes=$imageBytes"
    }

    data class SubagentProgress(
        val round: Int,
        val toolCallId: String,
        val subagentId: String,
        val subagentType: String,
        val snapshotJson: String,
    ) : AgentEvent {
        override fun toLogLine(): String =
            "subagent_progress round=$round, id=${subagentId.toSafeLogToken()}, " +
                "type=${subagentType.toSafeLogToken()}, chars=${snapshotJson.length}"
    }

    data class SubagentQueued(
        val round: Int,
        val toolCallId: String,
        val subagentType: String,
        val maxParallelAgents: Int,
        val queuePosition: Int,
    ) : AgentEvent {
        override fun toLogLine(): String =
            "subagent_queued round=$round, type=${subagentType.toSafeLogToken()}, limit=$maxParallelAgents, position=$queuePosition"
    }

    data class SubagentAdmitted(
        val round: Int,
        val toolCallId: String,
        val subagentType: String,
        val waitedMillis: Long,
    ) : AgentEvent {
        override fun toLogLine(): String =
            "subagent_admitted round=$round, type=${subagentType.toSafeLogToken()}, waited_ms=$waitedMillis"
    }

    data class HostedToolStarted(
        val round: Int,
        val toolCallId: String,
        val name: String,
    ) : AgentEvent {
        override fun toLogLine(): String =
            "hosted_tool_started round=$round, name=${name.toSafeLogToken()}"
    }

    data class HostedToolFinished(
        val round: Int,
        val toolCallId: String,
        val name: String,
        val success: Boolean,
    ) : AgentEvent {
        override fun toLogLine(): String =
            "hosted_tool_finished round=$round, name=${name.toSafeLogToken()}, success=$success"
    }

    data class ToolImagesAttached(
        val round: Int,
        val toolName: String,
        val imageCount: Int,
        val imageBytes: Int
    ) : AgentEvent {
        override fun toLogLine(): String =
            "tool_images_attached round=$round, name=${toolName.toSafeLogToken()}, " +
                "images=$imageCount, image_bytes=$imageBytes"
    }

    data class RunFinished(
        val round: Int,
        val contentChars: Int
    ) : AgentEvent {
        override fun toLogLine(): String =
            "run_finished round=$round, content_chars=$contentChars"
    }

    data class RunFailed(
        val reason: String
    ) : AgentEvent {
        override fun toLogLine(): String =
            "run_failed reason_chars=${reason.length}"
    }
}

private const val MAX_LOGGED_TOOL_NAMES = 8
private const val RESULT_CODE_MARKER = "code="

/** 摘要字段分隔符：旧格式用逗号，人文化摘要用间隔号。 */
private val RESULT_FIELD_SEPARATORS = listOf(", ", " · ")

private fun String.toSafeResultLogFields(): String = buildString {
    append("summary_chars=").append(this@toSafeResultLogFields.length)
    extractResultCode()?.let { resultCode ->
        append(", code=").append(resultCode.toSafeLogToken())
    }
}

private fun String.extractResultCode(): String? {
    val fieldStart = when {
        startsWith(RESULT_CODE_MARKER) -> 0
        else -> RESULT_FIELD_SEPARATORS
            .mapNotNull { separator ->
                indexOf(separator + RESULT_CODE_MARKER)
                    .takeIf { it >= 0 }
                    ?.plus(separator.length)
            }
            .minOrNull() ?: return null
    }
    val valueStart = fieldStart + RESULT_CODE_MARKER.length
    val valueEnd = RESULT_FIELD_SEPARATORS
        .mapNotNull { separator ->
            indexOf(separator, startIndex = valueStart).takeIf { it >= 0 }
        }
        .minOrNull() ?: length
    return substring(valueStart, valueEnd)
}
