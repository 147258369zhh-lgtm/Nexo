package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.prompt.PROMPT_INJECTION_MARKER
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.agent.runtime.RunDataBoundary
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

/**
 * L1 零成本微压缩与 L3 确定性兜底裁剪（对标 Hermes / Claude Code / Codex / Antigravity）。
 *
 * - L1 [microCompact]：在调用摘要模型前优先折叠旧轮次超长工具输出并剥离过期临时块，
 *   80% 工具密集型长会话可直接回落到安全窗口，零耗时、零 Token、零失败。
 * - L3 [emergencyFallback]：仅在自动压缩阶段摘要模型不可用或极端超窗时启用，
 *   通过微压缩 + 保留系统提示、首轮意图与近期安全原子轮次，避免长对话死锁。
 */
internal object AgentContextMicroCompactor {
    private const val DEFAULT_KEEP_RECENT_TOOL_ROUNDS = 2
    private const val DEFAULT_FOLD_THRESHOLD_CHARS = 2_400
    private const val DEFAULT_HEAD_CHARS = 800
    private const val DEFAULT_TAIL_CHARS = 400
    private const val AGGRESSIVE_FOLD_THRESHOLD_CHARS = 900
    private const val AGGRESSIVE_HEAD_CHARS = 320
    private const val AGGRESSIVE_TAIL_CHARS = 180
    private const val MICRO_COMPACT_MARKER = "[Nexo 微压缩："

    data class Result(
        val messages: JSONArray,
        val foldedToolResults: Int,
        val droppedMessages: Int,
        val tokensBefore: Int,
        val tokensAfter: Int,
    ) {
        val reduced: Boolean
            get() = (foldedToolResults > 0 || droppedMessages > 0) && tokensAfter < tokensBefore
    }

    /**
     * L1：折叠早于最近 [keepRecentToolRounds] 个已完成工具批次的超长 tool 输出。
     * 不改动系统消息、待响应的签名工具链、敏感已脱敏占位以及最新工具回执。
     */
    fun microCompact(
        messages: JSONArray,
        systemCount: Int,
        keepRecentToolRounds: Int = DEFAULT_KEEP_RECENT_TOOL_ROUNDS,
        foldThresholdChars: Int = DEFAULT_FOLD_THRESHOLD_CHARS,
        headChars: Int = DEFAULT_HEAD_CHARS,
        tailChars: Int = DEFAULT_TAIL_CHARS,
    ): Result {
        val tokensBefore = ContextBudgetPolicy.estimateMessages(AssistantScreenContextProjection.project(messages))
        if (systemCount !in 0..messages.length() || SignedToolContext.hasPendingResponse(messages)) {
            return Result(messages, 0, 0, tokensBefore, tokensBefore)
        }
        val protectedStartIndex = findProtectedToolStartIndex(messages, systemCount, keepRecentToolRounds)
        val out = JSONArray()
        var folded = 0
        for (index in 0 until messages.length()) {
            val original = messages.getJSONObject(index)
            if (index < systemCount || index >= protectedStartIndex) {
                out.put(original)
                continue
            }
            if (original.optString("role") == "tool") {
                val content = original.optString("content")
                if (content.length > foldThresholdChars && !content.startsWith(MICRO_COMPACT_MARKER)) {
                    val digest = sha256(content).take(16)
                    val head = content.take(headChars)
                    val tail = content.takeLast(tailChars)
                    val toolCallId = original.optString("tool_call_id").ifBlank { "unknown" }
                    val compactContent = buildString {
                        append(MICRO_COMPACT_MARKER)
                        append("已折叠旧工具输出；引用=").append(toolCallId)
                        append("；sha256=").append(digest)
                        append("；原长度=").append(content.length).append("]\n")
                        append(head)
                        append("\n…（已省略 ")
                        append((content.length - head.length - tail.length).coerceAtLeast(0))
                        append(" 字符）…\n")
                        append(tail)
                    }
                    val cloned = JSONObject(original.toString())
                    cloned.put("content", compactContent)
                    out.put(cloned)
                    folded += 1
                    continue
                }
            }
            // 折叠过旧历史后，早期已完成轮次的临时 provider 状态可以安全剥离以节约上下文
            val cleaned = if (folded > 0) stripEphemeralState(original) else original
            out.put(cleaned)
        }
        if (folded == 0) {
            return Result(messages, 0, 0, tokensBefore, tokensBefore)
        }
        // 已有早期消息被改写，后续已完成轮次的 provider 临时状态也应同步剥离避免前缀错位
        val normalized = JSONArray()
        for (index in 0 until out.length()) {
            val msg = out.getJSONObject(index)
            normalized.put(if (index < systemCount) msg else stripEphemeralState(msg))
        }
        val tokensAfter = ContextBudgetPolicy.estimateMessages(AssistantScreenContextProjection.project(normalized))
        return Result(normalized, folded, 0, tokensBefore, tokensAfter)
    }

    /**
     * L3：当摘要模型不可用时执行确定性裁剪，保留系统消息、摘要检查点提示、首轮用户目标与
     * 最近可安全切分的完整交互，确保对话永远不会因压缩故障而死锁。
     */
    fun emergencyFallback(
        messages: JSONArray,
        systemCount: Int,
        sensitiveIds: Set<String>,
        targetInputTokens: Int,
        controller: AgentRunController,
        operationId: String,
    ): Result {
        val tokensBefore = ContextBudgetPolicy.estimateMessages(AssistantScreenContextProjection.project(messages))
        if (systemCount !in 0..messages.length() || SignedToolContext.hasPendingResponse(messages)) {
            return Result(messages, 0, 0, tokensBefore, tokensBefore)
        }
        // 第一步：先尝试更激进的 L1 微压缩
        val aggressive = microCompact(
            messages = messages,
            systemCount = systemCount,
            keepRecentToolRounds = 1,
            foldThresholdChars = AGGRESSIVE_FOLD_THRESHOLD_CHARS,
            headChars = AGGRESSIVE_HEAD_CHARS,
            tailChars = AGGRESSIVE_TAIL_CHARS,
        )
        if (aggressive.reduced && aggressive.tokensAfter <= targetInputTokens) {
            return aggressive
        }
        val working = if (aggressive.reduced) aggressive.messages else messages
        val history = (systemCount until working.length()).map { working.getJSONObject(it) }
        if (history.size < 2) {
            return aggressive
        }
        val latestUser = history.indexOfLast {
            it.optString("role") == "user" && !it.has("_nexo_observation") &&
                !it.optBoolean(PROMPT_INJECTION_MARKER) && !it.optBoolean("_nexo_context_summary")
        }
        // 找到尽可能靠前、同时让剩余后缀能放进 targetInputTokens 的安全切分点
        val splitCandidates = (1 until history.size).filter { AgentContextCompactor.canSplit(history, it) }
        if (splitCandidates.isEmpty()) {
            return aggressive
        }
        val systemOverhead = ContextBudgetPolicy.estimateMessages(JSONArray().apply {
            for (i in 0 until systemCount) put(working.getJSONObject(i))
        })
        val budgetForTail = (targetInputTokens - systemOverhead - 320).coerceAtLeast(256)
        var chosenSplit = splitCandidates.last()
        for (split in splitCandidates) {
            val tailArray = JSONArray()
            history.drop(split).forEach { tailArray.put(it) }
            if (ContextBudgetPolicy.estimateMessages(AssistantScreenContextProjection.project(tailArray)) <= budgetForTail) {
                chosenSplit = split
                break
            }
        }
        val protectedUser = history.getOrNull(latestUser)?.takeIf { latestUser < chosenSplit }
        val dropped = history.subList(0, chosenSplit).filterNot { it === protectedUser }
        if (dropped.isEmpty()) return aggressive

        val droppedArray = JSONArray(dropped)
        val dataOrigins = RunDataBoundary().apply { recordHistory(droppedArray) }.originNames().toMutableSet().apply {
            for (i in 0 until droppedArray.length()) {
                val msg = droppedArray.optJSONObject(i) ?: continue
                if (RunDataBoundary.Origin.SENSITIVE_RESULT.name in RunDataBoundary.readOrigins(msg)) {
                    add(RunDataBoundary.Origin.SENSITIVE_RESULT.name)
                }
            }
        }
        val durableDropped = AgentConversationCodec.transcript(droppedArray, 0, sensitiveIds)
        val coveredTurns = durableDropped.sumOf {
            it.compactedUserTurns + if (it.role == "user" && !it.contextSummary) 1 else 0
        }
        val firstGoalSnippet = durableDropped.firstOrNull { it.role == "user" && !it.contextSummary && it.content.isNotBlank() }
            ?.content?.trim()?.replace(Regex("\\s+"), " ")?.take(220)
        val existingSummarySnippet = durableDropped.lastOrNull { it.contextSummary && it.content.isNotBlank() }
            ?.content?.trim()?.take(600)

        val result = JSONArray()
        for (index in 0 until systemCount) result.put(working.getJSONObject(index))
        val summaryRole = if (result.length() == systemCount) "user" else "assistant"
        val noteContent = buildString {
            append("[Nexo 上下文摘要（快速裁剪兜底）：摘要模型暂不可用或上下文极度紧张，已自动折叠早期 ")
            append(dropped.size).append(" 条历史以维持会话连续；原始记录仍保留在运行存档中。]")
            if (!firstGoalSnippet.isNullOrBlank()) {
                append("\n\n### 初始目标摘录\n- ").append(firstGoalSnippet)
            }
            if (!existingSummarySnippet.isNullOrBlank()) {
                append("\n\n### 继承的较早摘要\n").append(existingSummarySnippet)
            }
        }
        result.put(AgentConversationCodec.toJsonObject(AgentModelClient.ConversationMessage(
            role = summaryRole,
            content = noteContent,
            contextSummary = true,
            historyRunId = operationId,
            onDeviceOnly = controller.isOnDeviceOnly,
            compactedUserTurns = coveredTurns,
            summaryThroughUserTurn = coveredTurns + if (protectedUser != null) 1 else 0,
            dataOrigins = dataOrigins,
            sourcePluginIds = durableDropped.flatMapTo(linkedSetOf()) { it.sourcePluginIds },
            sourcePluginRequestIds = durableDropped.flatMapTo(linkedSetOf()) { it.sourcePluginRequestIds },
        )))
        protectedUser?.let { result.put(stripEphemeralState(it)) }
        history.drop(chosenSplit).forEach { result.put(stripEphemeralState(it)) }

        val tokensAfter = ContextBudgetPolicy.estimateMessages(AssistantScreenContextProjection.project(result))
        return Result(
            messages = result,
            foldedToolResults = aggressive.foldedToolResults,
            droppedMessages = dropped.size,
            tokensBefore = tokensBefore,
            tokensAfter = tokensAfter,
        )
    }

    private fun findProtectedToolStartIndex(
        messages: JSONArray,
        systemCount: Int,
        keepRecentToolRounds: Int,
    ): Int {
        if (keepRecentToolRounds <= 0) return messages.length()
        var remainingRounds = keepRecentToolRounds
        var protectedStart = messages.length()
        var index = messages.length() - 1
        while (index >= systemCount && remainingRounds > 0) {
            val msg = messages.getJSONObject(index)
            if (msg.optString("role") == "tool") {
                // 向前回溯覆盖整组连续 tool 及其对应的 assistant(tool_calls)
                while (index > systemCount && messages.getJSONObject(index - 1).optString("role") == "tool") {
                    index--
                }
                if (index > systemCount &&
                    AgentConversationCodec.parseToolCalls(messages.getJSONObject(index - 1)).isNotEmpty()
                ) {
                    index--
                }
                protectedStart = index
                remainingRounds--
            }
            index--
        }
        return protectedStart
    }

    private fun stripEphemeralState(message: JSONObject): JSONObject {
        val withoutResponsesItems = if (ResponsesEphemeralState.outputItems(message) != null) {
            AgentConversationCodec.toJsonObject(AgentConversationCodec.fromJsonObject(message))
        } else {
            message
        }
        return GeminiEphemeralState.withoutState(
            AnthropicEphemeralState.withoutContentBlocks(withoutResponsesItems),
        )
    }

    private fun sha256(text: String): String = MessageDigest.getInstance("SHA-256")
        .digest(text.toByteArray(Charsets.UTF_8))
        .joinToString(separator = "") { byte -> (byte.toInt() and 0xff).toString(16).padStart(2, '0') }
}
