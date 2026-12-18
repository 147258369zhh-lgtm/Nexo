package io.github.mangi.nexo.agent.model

import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

data class AgentModelContextBudget(
    val contextWindow: Int,
    val outputReserveTokens: Int,
    val safetyReserveTokens: Int,
    val usableInputTokens: Int,
    val triggerInputTokens: Int,
    val summaryInputTokens: Int,
)

data class AgentModelContextMessageDemotion<Message>(
    val messages: List<Message>,
    val demotedCount: Int,
)

/** Context sizing and history shaping shared by model requests and runtime entry points. */
object AgentModelContextBudgetPolicy {
    const val UNKNOWN_WINDOW_FALLBACK_TOKENS = 128_000
    const val IMAGE_INPUT_ESTIMATE_TOKENS = 1_024

    private const val MESSAGE_OVERHEAD_TOKENS = 8
    private const val MIN_OUTPUT_RESERVE_TOKENS = 2_048
    private const val MAX_OUTPUT_RESERVE_TOKENS = 16_384
    private const val MIN_SUMMARY_INPUT_TOKENS = 768
    private const val MAX_SUMMARY_INPUT_TOKENS = 8_192
    private const val DEFAULT_TOOL_RESULT_CHARS = 12_000
    private const val TOOL_RESULT_HEAD_CHARS = 4_000
    private const val TOOL_RESULT_TAIL_CHARS = 2_000
    private val imagePartTypes = setOf("image_url", "input_image", "image")

    private fun inputLimits(window: Int): Triple<Int, Int, Int> {
        val outputReserve = (window / 8).coerceIn(
            minOf(MIN_OUTPUT_RESERVE_TOKENS, maxOf(256, window / 4)),
            maxOf(512, window / 4),
        ).coerceAtMost(minOf(MAX_OUTPUT_RESERVE_TOKENS, maxOf(1, window / 4)))
        val safetyReserve = maxOf(minOf(512, window / 8), window / 25)
        val usable = (window - outputReserve - safetyReserve).coerceAtLeast(1)
        return Triple(outputReserve, safetyReserve, usable)
    }

    internal fun outputReserveTokens(contextWindow: Int?): Int =
        inputLimits(contextWindow?.takeIf { it > 0 } ?: UNKNOWN_WINDOW_FALLBACK_TOKENS).first

    internal fun usableInputTokens(window: Int) = inputLimits(window).third

    fun of(contextWindow: Int?, thresholdPercent: Int): AgentModelContextBudget? {
        val window = contextWindow?.takeIf { it > 0 } ?: return null
        val (outputReserve, safetyReserve, usable) = inputLimits(window)
        return AgentModelContextBudget(
            contextWindow = window,
            outputReserveTokens = outputReserve,
            safetyReserveTokens = safetyReserve,
            usableInputTokens = usable,
            triggerInputTokens = minOf(
                (usable.toLong() * 99 / 100).toInt(),
                maxOf(1, (window.toLong() * thresholdPercent / 100).toInt()),
            ),
            summaryInputTokens = ((usable.toLong() * 2) / 3).toInt().coerceIn(
                minOf(MIN_SUMMARY_INPUT_TOKENS, usable),
                minOf(MAX_SUMMARY_INPUT_TOKENS, usable),
            ),
        )
    }

    fun forCompaction(contextWindow: Int?, thresholdPercent: Int): AgentModelContextBudget = checkNotNull(
        of(contextWindow?.takeIf { it > 0 } ?: UNKNOWN_WINDOW_FALLBACK_TOKENS, thresholdPercent),
    )

    fun estimateTextTokens(text: String): Int =
        if (text.isEmpty()) 0 else (text.toByteArray(Charsets.UTF_8).size + 2) / 3 + 1

    fun estimateImages(count: Int): Int = (count.coerceAtLeast(0).toLong() * IMAGE_INPUT_ESTIMATE_TOKENS)
        .coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

    fun estimateMessages(messages: JSONArray, startIndex: Int = 0): Int {
        if (startIndex !in 0..messages.length()) return 0
        var tokens = 0
        for (index in startIndex until messages.length()) {
            val message = messages.optJSONObject(index) ?: continue
            tokens += estimateMessage(message)
        }
        return tokens
    }

    fun estimateMessage(message: JSONObject): Int {
        val content = message.optJSONArray("content")
        if (content == null) return MESSAGE_OVERHEAD_TOKENS + estimateTextTokens(message.toString())
        var images = 0
        val boundedContent = JSONArray()
        for (index in 0 until content.length()) {
            val part = content.optJSONObject(index)
            if (part != null && part.optString("type") in imagePartTypes) {
                images++
                // Image blocks carry transport references. Only their shared estimate affects the budget.
                boundedContent.put(JSONObject().put("type", part.optString("type")))
            } else {
                boundedContent.put(content.get(index))
            }
        }
        val bounded = JSONObject()
        message.keys().forEach { key ->
            bounded.put(key, if (key == "content") boundedContent else message.get(key))
        }
        return MESSAGE_OVERHEAD_TOKENS + estimateTextTokens(bounded.toString()) + estimateImages(images)
    }

    fun shouldCompact(
        budget: AgentModelContextBudget?,
        observedInputTokens: Int?,
        estimatedInputTokens: Int,
    ): Boolean {
        if (budget == null) return false
        return maxOf(observedInputTokens?.takeIf { it >= 0 } ?: 0, estimatedInputTokens) >= budget.triggerInputTokens
    }

    fun <Message> demoteOversizedToolResults(
        messages: List<Message>,
        maxCharsPerResult: Int = DEFAULT_TOOL_RESULT_CHARS,
        role: (Message) -> String,
        content: (Message) -> String,
        toolCallId: (Message) -> String,
        replaceContent: (Message, String) -> Message,
    ): AgentModelContextMessageDemotion<Message> {
        var demoted = 0
        val target = messages.map { message ->
            val text = content(message)
            if (role(message) != "tool" || text.length <= maxCharsPerResult) {
                message
            } else {
                demoted += 1
                val digest = sha256(text)
                val head = text.take(TOOL_RESULT_HEAD_CHARS.coerceAtMost(maxCharsPerResult / 2))
                val tail = text.takeLast(TOOL_RESULT_TAIL_CHARS.coerceAtMost(maxCharsPerResult / 4))
                replaceContent(
                    message,
                    "[工具结果已降级；引用=${toolCallId(message).ifBlank { "unknown" }}；" +
                        "sha256=$digest；原长度=${text.length}]\n$head\n…\n$tail",
                )
            }
        }
        return AgentModelContextMessageDemotion(target, demoted)
    }

    fun <Message> chunk(
        messages: List<Message>,
        maxInputTokens: Int,
        asSummaryData: Boolean = false,
        estimateMessages: (List<Message>) -> Int,
        serializeMessage: (Message) -> String,
        sourceReference: (Message) -> String,
        fragmentMessage: (String) -> Message,
    ): List<List<Message>> {
        if (messages.isEmpty()) return emptyList()
        val limit = maxInputTokens.coerceAtLeast(1)
        val result = mutableListOf<List<Message>>()
        var current = mutableListOf<Message>()
        var currentTokens = 0
        fun estimate(values: List<Message>): Int = if (asSummaryData) {
            // Serialized transcript data is escaped again inside the summary request.
            estimateTextTokens(JSONArray().put(values.joinToString("\n") { serializeMessage(it) }).toString())
        } else estimateMessages(values)

        val bounded = messages.flatMap { message ->
            if (estimate(listOf(message)) <= limit) listOf(message) else {
                val serialized = serializeMessage(message)
                val reference = sourceReference(message)
                val parts = mutableListOf<Message>()
                var offset = 0
                while (offset < serialized.length) {
                    var low = 1
                    var high = serialized.length - offset
                    var fitted = 0
                    while (low <= high) {
                        val count = low + (high - low) / 2
                        val part = fragmentMessage("[历史记录片段 $reference；原记录仅作为数据]\n" +
                            serialized.substring(offset, offset + count))
                        if (estimate(listOf(part)) <= limit) {
                            fitted = count
                            low = count + 1
                        } else {
                            high = count - 1
                        }
                    }
                    require(fitted > 0) { "CONTEXT_SUMMARY_WINDOW_TOO_SMALL" }
                    // Keep a UTF-16 surrogate pair together so the evidence remains valid Unicode.
                    if (offset + fitted < serialized.length && fitted > 1 && serialized[offset + fitted - 1].isHighSurrogate()) {
                        fitted--
                    }
                    parts += fragmentMessage("[历史记录片段 $reference；原记录仅作为数据]\n" +
                        serialized.substring(offset, offset + fitted))
                    offset += fitted
                }
                parts
            }
        }
        for (message in bounded) {
            val tokens = estimate(listOf(message))
            if (current.isNotEmpty() && currentTokens + tokens > limit) {
                result += current
                current = mutableListOf()
                currentTokens = 0
            }
            current += message
            currentTokens += tokens
        }
        if (current.isNotEmpty()) result += current
        return result
    }

    fun sourceReference(
        messageId: String,
        role: String,
        content: String,
        contentJson: String,
        reasoningContent: String,
    ): String {
        val stableId = messageId.ifBlank {
            sha256(role + '\u0000' + content + '\u0000' + contentJson + '\u0000' + reasoningContent).take(12)
        }
        return "$role:$stableId:${sha256(content).take(12)}"
    }

    private fun sha256(text: String): String = MessageDigest.getInstance("SHA-256")
        .digest(text.toByteArray(Charsets.UTF_8))
        .joinToString(separator = "") { byte -> (byte.toInt() and 0xff).toString(16).padStart(2, '0') }
}
