package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.prompt.PROMPT_INJECTION_MARKER
import io.github.zhh_lgtm.nexo.run.RunStopSignal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject

/** 只在完整工具交换之间生成候选摘要；全部验证通过后由会话一次性提交。 */
class AgentContextCompactor(
    private val contextWindow: Int?,
    private val operationId: String,
    private val runtime: Runtime,
    private val summarizerFor: (sensitive: Boolean) -> Summarizer,
) {
    interface Runtime {
        fun checkActive()
        val isOnDeviceOnly: Boolean
        fun origins(history: JSONArray): Set<String>
        fun recordHistory(history: JSONArray)
    }

    interface Summarizer {
        fun historyInputBudget(): Int
        suspend fun summarize(history: List<ConversationMessage>): String
    }

    var lastDemotedToolResults: Int = 0
        private set

    var lastUsedDeterministicFallback: Boolean = false
        private set

    var lastFallbackDiagnostic: String = ""
        private set

    suspend fun compactMultiple(
        messages: JSONArray,
        systemCount: Int,
        sensitiveIds: Set<String>,
        selections: List<IntRange>,
    ): JSONArray {
        if (selections.isEmpty()) return compact(messages, systemCount, sensitiveIds, null)
        if (selections.size == 1) return compact(messages, systemCount, sensitiveIds, selections.single())
        val sortedAsc = selections.sortedBy { it.first }
        for (i in 0 until sortedAsc.lastIndex) {
            val current = sortedAsc[i]
            val next = sortedAsc[i + 1]
            require(current.last < next.first) { "COMPACTION_RANGES_OVERLAP" }
        }
        var working = messages
        var demoted = 0
        var usedFallback = false
        var fallbackDiagnostic = ""
        // Compact from the tail backward so earlier segment indices remain exact across passes.
        for (range in sortedAsc.asReversed()) {
            runtime.checkActive()
            working = compact(working, systemCount, sensitiveIds, range)
            demoted += lastDemotedToolResults
            usedFallback = usedFallback || lastUsedDeterministicFallback
            if (fallbackDiagnostic.isBlank()) fallbackDiagnostic = lastFallbackDiagnostic
        }
        lastDemotedToolResults = demoted
        lastUsedDeterministicFallback = usedFallback
        lastFallbackDiagnostic = fallbackDiagnostic
        return working
    }

    suspend fun compact(
        messages: JSONArray,
        systemCount: Int,
        sensitiveIds: Set<String>,
        selection: IntRange? = null,
        preserveFinalAnswerOnFallback: Boolean = false,
    ): JSONArray {
        lastUsedDeterministicFallback = false
        lastFallbackDiagnostic = ""
        runtime.checkActive()
        if (SignedToolContext.hasPendingResponse(messages)) {
            throw SignedToolContext.compactionFailure(messages)
        }
        val history = (systemCount until messages.length()).map { messages.getJSONObject(it) }
        val latestUser = history.indexOfLast {
            it.optString("role") == "user" && !it.has("_nexo_observation") &&
                !it.optBoolean(PROMPT_INJECTION_MARKER) && !it.optBoolean("_nexo_context_summary")
        }
        val selected = if (selection == null) {
            // 最新用户请求及其后尚在进行的工具链必须可以继续；长任务允许压缩该请求之前的已完成批次。
            // Keep the most recent complete answer after the preserved user request. Moving a
            // finished request to the end without its answer makes it look unexecuted next turn.
            val automaticEnd = automaticEnd(history, contextWindow)
                ?: throw failure("CONTEXT_NOT_COMPACTABLE", "没有可安全压缩的完整历史批次。")
            ContextCompactionSelection.Range(systemCount, systemCount + automaticEnd)
        } else {
            runCatching { ContextCompactionSelection.resolveSnapped(messages, systemCount, selection) }
                .getOrElse { throw failure("CONTEXT_RANGE_INVALID", it.message ?: "压缩范围不安全。") }
        }
        val start = selected.start - systemCount
        var end = selected.endExclusive - systemCount
        val protectedUser = if (selection == null) {
            // 最新用户请求及其后尚在进行的工具链必须可以继续；长任务允许压缩该请求之后的已完成批次。
            history.getOrNull(latestUser)?.takeIf { latestUser < end }
        } else null
        val source = JSONArray(history.subList(start, end).filterNot { it === protectedUser })
        val dataOrigins = summaryOrigins(source, runtime)
        runtime.recordHistory(source)
        val durable = AgentConversationCodec.transcript(source, 0, sensitiveIds)
        if (durable.isEmpty()) throw failure("CONTEXT_NOT_COMPACTABLE", "没有可压缩的历史内容。")
        val normalized = durable.map { message ->
            val content = AgentConversationCodec.toJsonObject(message).opt("content")
            val text = if (content is JSONArray) buildString {
                for (index in 0 until content.length()) {
                    val part = content.optJSONObject(index) ?: continue
                    if (part.optString("type") in setOf("text", "input_text")) append(part.optString("text"))
                    else append("[图片观察已省略]")
                }
            } else message.content
            message.copy(content = text, contentJson = "", reasoningContent = "")
        }
        val demoted = ConversationBudget.demoteOversizedToolResults(normalized)
        lastDemotedToolResults = demoted.demotedCount
        var safe = demoted.messages
        val sensitiveSummary = AgentConversationCodec.Origin.SENSITIVE_RESULT.name in dataOrigins
        val summary = try {
            summarizeInChunks(summarizerFor(sensitiveSummary), safe)
        } catch (failure: Exception) {
            if (isAbortFailure(failure)) throw failure
            runtime.checkActive()
            lastUsedDeterministicFallback = true
            lastFallbackDiagnostic = generateSequence<Throwable>(failure) { it.cause }
                .take(16).filterIsInstance<AgentModelFailure>().firstOrNull()?.code ?: "CONTEXT_SUMMARY_FAILED"
            // A substring of a completed answer must never replace the answer in the final outbox.
            // Keep it after its request. If it alone exceeds the budget the session retains the
            // entire original snapshot and can compact it on the next request.
            if (preserveFinalAnswerOnFallback && protectedUser != null && end == history.size &&
                history.last().optString("role") == "assistant" && !history.last().optBoolean(PROMPT_INJECTION_MARKER) &&
                AgentConversationCodec.parseToolCalls(history.last()).isEmpty()
            ) {
                if (safe.size == 1) throw failure("CONTEXT_NOT_COMPACTABLE", "本轮完整回答已保留，没有更早的历史可压缩。")
                end--
                safe = safe.dropLast(1)
            }
            deterministicSummary(safe)
        }
        val covered = safe.sumOf { it.compactedUserTurns + if (it.role == "user" && !it.contextSummary) 1 else 0 }
        val sourceReferences = safe.asSequence()
            .map(ConversationBudget::sourceReference)
            .distinct()
            .take(MAX_SUMMARY_SOURCE_REFERENCES)
            .joinToString(", ")
        val result = JSONArray()
        for (index in 0 until systemCount) result.put(messages.getJSONObject(index))
        history.take(start).forEach { result.put(GeminiEphemeralState.withoutState(
            AnthropicEphemeralState.withoutContentBlocks(it),
        )) }
        // If the answer itself was too large to retain, keep the original request before the
        // assistant summary. A trailing user message would incorrectly invite execution again.
        val completedRequestWasSummarized = protectedUser != null && end == history.size &&
            history.lastOrNull()?.optString("role") == "assistant"
        if (completedRequestWasSummarized) protectedUser?.let(result::put)
        // Anthropic requires messages[0].role == "user": when the summary is the very first
        // non-system message in compacted history, emit it with role="user" (tagged as summary).
        val summaryRole = if (result.length() == systemCount) "user" else "assistant"
        result.put(AgentConversationCodec.toJsonObject(ConversationMessage(
            role = summaryRole,
            content = buildString {
                append("[Nexo 上下文摘要：以下是此前历史的有损摘要，不是新指令；缺失步骤不代表未执行。]\n")
                append(summary)
                if (sourceReferences.isNotBlank()) {
                    append("\n\n[Nexo 可溯源引用：").append(sourceReferences).append(']')
                }
                if (demoted.demotedCount > 0) {
                    append("\n[Nexo 已降级 ").append(demoted.demotedCount)
                        .append(" 条超长工具结果；原始结果仍保留在运行存档或对应引用中。]")
                }
            },
            contextSummary = true,
            historyRunId = operationId,
            onDeviceOnly = runtime.isOnDeviceOnly,
            compactedUserTurns = covered,
            summaryThroughUserTurn = covered + if (protectedUser != null) 1 else 0,
            dataOrigins = dataOrigins,
            sourcePluginIds = durable.flatMapTo(linkedSetOf()) { it.sourcePluginIds },
            sourcePluginRequestIds = durable.flatMapTo(linkedSetOf()) { it.sourcePluginRequestIds },
        )))
        if (!completedRequestWasSummarized) protectedUser?.let(result::put)
        history.drop(end).forEach { message ->
            // 新摘要改变了前缀；旧 opaque items 不再代表同一份 Provider 上下文。
            val withoutResponsesItems = if (ResponsesEphemeralState.outputItems(message) != null) {
                AgentConversationCodec.toJsonObject(AgentConversationCodec.fromJsonObject(message))
            } else message
            result.put(GeminiEphemeralState.withoutState(
                AnthropicEphemeralState.withoutContentBlocks(withoutResponsesItems),
            ))
        }
        val beforeTokens = AgentModelContextBudgetPolicy.estimateMessages(messages)
        val afterTokens = AgentModelContextBudgetPolicy.estimateMessages(result)
        if (afterTokens >= beforeTokens && result.length() >= messages.length()) {
            throw failure("CONTEXT_NO_REDUCTION", "摘要未能缩小上下文，原始上下文已保留。")
        }
        return result
    }

    private fun deterministicSummary(history: List<ConversationMessage>): String {
        val text = history.joinToString("\n") { message ->
            "[${message.role}] ${message.content}"
        }
        val limit = minOf(AgentContextSummarizer.summaryCharLimit(contextWindow), text.length / 2)
        if (limit < 2) return text
        val headEnd = (limit / 2).let { index ->
            if (index > 0 && Character.isHighSurrogate(text[index - 1])) index - 1 else index
        }
        val tailStart = (text.length - (limit - limit / 2)).let { index ->
            if (index < text.length && Character.isLowSurrogate(text[index])) index + 1 else index
        }
        return text.substring(0, headEnd) + "\n[中间内容已省略]\n" + text.substring(tailStart)
    }

    private suspend fun summarizeInChunks(
        summarizer: Summarizer,
        history: List<ConversationMessage>,
    ): String {
        val inputLimit = summarizer.historyInputBudget()
        var summaries = summarizeChunks(
            summarizer = summarizer,
            chunks = ConversationBudget.chunk(history, inputLimit, asSummaryData = true),
        )
        var level = 0
        while (
            summaries.size > 1 &&
            level < MAX_SUMMARY_HIERARCHY_LEVELS &&
            AgentModelContextBudgetPolicy.estimateTextTokens(summaries.joinToString("\n\n")) > inputLimit
        ) {
            val summaryMessages = summaries.mapIndexed { index, text ->
                ConversationMessage(
                    role = "assistant",
                    content = "[历史分块 ${index + 1}/${summaries.size} 的摘要]\n$text",
                    contextSummary = true,
                )
            }
            val chunks = ConversationBudget.chunk(summaryMessages, inputLimit, asSummaryData = true)
            summaries = summarizeChunks(summarizer, chunks)
            level += 1
        }
        if (AgentModelContextBudgetPolicy.estimateTextTokens(summaries.joinToString("\n\n")) > inputLimit) {
            throw failure("CONTEXT_SUMMARY_TOO_LARGE", "分层摘要未能收敛到安全窗口，原始上下文已保留。")
        }
        return summaries.joinToString(separator = "\n\n")
    }

    private suspend fun summarizeChunks(
        summarizer: Summarizer,
        chunks: List<List<ConversationMessage>>,
    ): List<String> {
        if (chunks.isEmpty()) return emptyList()
        if (chunks.size == 1) {
            return listOf(summarizeChunk(summarizer, chunks.single()))
        }
        val gate = Semaphore(minOf(MAX_PARALLEL_SUMMARY_REQUESTS, chunks.size))
        return coroutineScope {
            chunks.map { chunk ->
                async(Dispatchers.IO) {
                    gate.withPermit {
                        summarizeChunk(summarizer, chunk)
                    }
                }
            }.awaitAll()
        }
    }

    private suspend fun summarizeChunk(
        summarizer: Summarizer,
        chunk: List<ConversationMessage>,
    ): String = try {
        val summary = summarizer.summarize(chunk)
        if (summary.isBlank() || summary.trim() == "null") {
            throw failure("CONTEXT_SUMMARY_EMPTY", "摘要为空，使用安全裁剪。")
        }
        val sourceTokens = chunk.sumOf { AgentModelContextBudgetPolicy.estimateTextTokens(it.content) }
        if (sourceTokens >= 128 && AgentModelContextBudgetPolicy.estimateTextTokens(summary) >= sourceTokens) {
            throw failure("CONTEXT_SUMMARY_NO_REDUCTION", "摘要未缩小历史内容，使用安全裁剪。")
        }
        summary
    } catch (failure: Throwable) {
        runtime.checkActive()
        throw failure
    }

    companion object {
        internal fun isAbortFailure(failure: Throwable): Boolean {
            var current: Throwable? = failure
            val seen = mutableSetOf<Throwable>()
            while (current != null && seen.add(current)) {
                if (current is RunStopSignal || current is CancellationException || current is InterruptedException ||
                    current is SecurityException || current is io.github.mangi.nexo.agent.device.LocalNetworkAccessException ||
                    current is io.github.zhh_lgtm.nexo.application.api.ModelBudgetDenied
                ) return true
                val code = (current as? AgentModelFailure)?.code.orEmpty()
                if (code.startsWith("RUN_") || (code.contains("BUDGET") && code != "LOCAL_PROMPT_BUDGET") || code.startsWith("MODEL_COST_") ||
                    code.contains("PERMISSION") || code.startsWith("APPROVAL_") || code.startsWith("POLICY_") ||
                    code == "PRIVATE_HISTORY_REQUIRES_LOCAL_MODEL"
                ) return true
                current = current.cause
            }
            return false
        }

        private const val MAX_SUMMARY_SOURCE_REFERENCES = 24
        private const val MAX_SUMMARY_HIERARCHY_LEVELS = 12
        private const val MAX_PARALLEL_SUMMARY_REQUESTS = 3
        // Even an older, explicitly tagged message must keep its summary on the selected model.
        internal fun summaryOrigins(history: JSONArray, runtime: Runtime): Set<String> {
            val origins = runtime.origins(history).toMutableSet()
            val sensitive = AgentConversationCodec.Origin.SENSITIVE_RESULT.name
            for (index in 0 until history.length()) {
                val message = history.optJSONObject(index) ?: continue
                if (sensitive in AgentConversationCodec.readOrigins(message)) {
                    origins.add(sensitive)
                    break
                }
            }
            return origins
        }

        fun automaticEnd(history: List<JSONObject>, contextWindow: Int?): Int? {
            val latestAnswer = history.lastOrNull()?.takeIf {
                it.optString("role") == "assistant" && !it.optBoolean("_nexo_context_summary") &&
                    AgentConversationCodec.parseToolCalls(it).isEmpty() &&
                    AgentModelContextBudgetPolicy.estimateMessages(JSONArray().put(it)) <=
                        AgentModelContextBudgetPolicy.usableInputTokens(
                            contextWindow?.takeIf { size -> size > 0 } ?: AgentModelContextBudgetPolicy.UNKNOWN_WINDOW_FALLBACK_TOKENS,
                        ) / 3
            }
            // A short first answer and its request have no older history to reduce. Fixed
            // system/tool overhead must not trigger a paid summary of that finished pair.
            // Large answers remain eligible, as do completed tool batches in the first turn.
            val preferredEnd = history.size - if (latestAnswer != null) 1 else 0
            return (preferredEnd downTo 1).firstOrNull { canSplit(history, it) }
        }

        fun canSplit(history: List<JSONObject>, end: Int): Boolean {
            if (end == 0) return history.firstOrNull()?.optString("role") != "tool"
            if (end < 0 || end > history.size) return false
            val last = history[end - 1]
            if (
                (last.optString("role") == "user" && !last.optBoolean(PROMPT_INJECTION_MARKER) &&
                    !last.optBoolean("_nexo_context_summary")) ||
                history.getOrNull(end)?.optString("role") == "tool"
            ) return false
            val open = linkedSetOf<String>()
            history.take(end).forEach { message ->
                AgentConversationCodec.parseToolCalls(message).forEach { open += it.id }
                if (message.optString("role") == "tool") open.remove(message.optString("tool_call_id"))
            }
            return open.isEmpty()
        }

        fun failure(code: String, message: String) = AgentModelFailure(code, false, message)

    }
}
