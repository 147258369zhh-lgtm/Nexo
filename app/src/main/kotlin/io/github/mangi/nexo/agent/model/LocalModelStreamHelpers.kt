package io.github.mangi.nexo.agent.model

import android.os.SystemClock
import io.github.mangi.nexo.data.repository.LocalModelRepository
import io.github.mangi.nexo.data.repository.LocalModelRuntimeSnapshot
import io.github.mangi.nexo.data.repository.LocalModelRuntimeState
import io.github.zhh_lgtm.nexo.metrics.LocalRuntimeBackend
import io.github.zhh_lgtm.nexo.metrics.LocalRuntimeMetrics
import kotlin.math.roundToInt

/**
 * Shared local-provider stream bridge:
 * - Bypasses tool-marker suffix holding when no tools are exposed so the very first token renders immediately.
 * - Splits `<think>...</think>` / `<thought>...</thought>` in real time into `AssistantBlockKind.THINKING`.
 * - Coalesces bursts into UI-friendly batches via [LocalStreamDeltaCoalescer].
 */
internal class LocalModelEventStreamBridge(
    private val exposedTools: Set<String>,
    private val onEvent: (ProviderEvent) -> Unit,
) {
    private val streamFilter = LocalTextToolProtocol.StreamingFilter()
    private var currentKind: AssistantBlockKind? = null
    private var currentIndex: Int = -1
    private val currentBlockText = StringBuilder()
    private var coalescer: LocalStreamDeltaCoalescer? = null

    private val thinkingSplitter = LocalThinkingStreamSplitter { kind, delta ->
        if (delta.isEmpty()) return@LocalThinkingStreamSplitter
        if (currentKind != kind) {
            closeActiveBlock(replacementContent = null)
            currentIndex += 1
            currentKind = kind
            currentBlockText.setLength(0)
            onEvent(ProviderEvent.BlockStart(kind, currentIndex))
            coalescer = LocalStreamDeltaCoalescer { batch ->
                onEvent(ProviderEvent.BlockDelta(kind, currentIndex, batch))
            }
        }
        currentBlockText.append(delta)
        coalescer?.accept(delta)
    }

    fun accept(delta: String) {
        if (delta.isEmpty()) return
        if (exposedTools.isEmpty()) {
            thinkingSplitter.accept(delta)
        } else {
            val visible = streamFilter.accept(delta)
            if (visible.isNotEmpty()) thinkingSplitter.accept(visible)
        }
    }

    private fun drainPendingDeltas() {
        if (exposedTools.isNotEmpty()) {
            streamFilter.finish().takeIf(String::isNotEmpty)?.let(thinkingSplitter::accept)
        }
        thinkingSplitter.finish()
        coalescer?.flush()
    }

    fun flushPartial() {
        drainPendingDeltas()
        closeActiveBlock(replacementContent = null)
    }

    fun finishWithDecoded(decoded: LocalTextToolProtocol.Decoded) {
        drainPendingDeltas()
        if (currentKind == AssistantBlockKind.TEXT) {
            closeActiveBlock(replacementContent = decoded.visibleText)
        } else {
            closeActiveBlock(replacementContent = null)
            if (decoded.visibleText.isNotEmpty() || decoded.calls.isEmpty()) {
                val idx = ++currentIndex
                onEvent(ProviderEvent.BlockStart(AssistantBlockKind.TEXT, idx))
                if (decoded.visibleText.isNotEmpty()) {
                    onEvent(ProviderEvent.BlockDelta(AssistantBlockKind.TEXT, idx, decoded.visibleText))
                }
                onEvent(ProviderEvent.BlockEnd(AssistantBlockKind.TEXT, idx, content = decoded.visibleText, replaceContent = true))
            }
        }
        decoded.calls.forEach { call ->
            val blockIndex = ++currentIndex
            onEvent(ProviderEvent.BlockStart(AssistantBlockKind.TOOL_CALL, blockIndex, call.id, call.name))
            onEvent(ProviderEvent.BlockDelta(AssistantBlockKind.TOOL_CALL, blockIndex, call.argumentsJson))
            onEvent(
                ProviderEvent.BlockEnd(
                    AssistantBlockKind.TOOL_CALL,
                    blockIndex,
                    blockId = call.id,
                    name = call.name,
                    content = call.argumentsJson,
                ),
            )
        }
    }

    private fun closeActiveBlock(replacementContent: String?) {
        coalescer?.flush()
        coalescer = null
        val kind = currentKind ?: return
        val content = replacementContent ?: currentBlockText.toString()
        onEvent(ProviderEvent.BlockEnd(kind, currentIndex, content = content, replaceContent = replacementContent != null))
        currentKind = null
        currentBlockText.setLength(0)
    }
}

/**
 * Splits local model deltas across `<think>...</think>` / `<thought>...</thought>` tags so users
 * see reasoning progress live instead of staring at a blank bubble until final answer generation.
 */
internal class LocalThinkingStreamSplitter(
    private val onBlock: (kind: AssistantBlockKind, delta: String) -> Unit,
) {
    private val openTags = listOf("<think>", "<thought>")
    private val closeTags = listOf("</think>", "</thought>")
    private val pending = StringBuilder()
    private var insideThinking = false
    private var activeCloseTag: String? = null

    fun accept(chunk: String) {
        if (chunk.isEmpty()) return
        if (pending.isEmpty() && '<' !in chunk) {
            onBlock(if (insideThinking) AssistantBlockKind.THINKING else AssistantBlockKind.TEXT, chunk)
            return
        }
        pending.append(chunk)
        drain(finalFlush = false)
    }

    fun finish() {
        drain(finalFlush = true)
    }

    private fun drain(finalFlush: Boolean) {
        while (pending.isNotEmpty()) {
            if (!insideThinking) {
                val match = openTags.mapNotNull { tag ->
                    val idx = pending.indexOf(tag)
                    if (idx >= 0) idx to tag else null
                }.minByOrNull { it.first }
                if (match != null) {
                    if (match.first > 0) {
                        onBlock(AssistantBlockKind.TEXT, pending.substring(0, match.first))
                    }
                    pending.delete(0, match.first + match.second.length)
                    insideThinking = true
                    activeCloseTag = if (match.second == "<think>") "</think>" else "</thought>"
                    continue
                }
                val hold = if (finalFlush) 0 else suffixHoldLength(openTags)
                val emitLen = pending.length - hold
                if (emitLen <= 0) break
                onBlock(AssistantBlockKind.TEXT, pending.substring(0, emitLen))
                pending.delete(0, emitLen)
            } else {
                val closeTag = activeCloseTag ?: "</think>"
                val idx = pending.indexOf(closeTag)
                if (idx >= 0) {
                    if (idx > 0) {
                        onBlock(AssistantBlockKind.THINKING, pending.substring(0, idx))
                    }
                    pending.delete(0, idx + closeTag.length)
                    insideThinking = false
                    activeCloseTag = null
                    continue
                }
                val hold = if (finalFlush) 0 else suffixHoldLength(closeTags)
                val emitLen = pending.length - hold
                if (emitLen <= 0) break
                onBlock(AssistantBlockKind.THINKING, pending.substring(0, emitLen))
                pending.delete(0, emitLen)
            }
        }
    }

    private fun suffixHoldLength(tags: List<String>): Int {
        var maxHold = 0
        for (tag in tags) {
            val check = minOf(pending.length, tag.length - 1)
            for (len in check downTo 1) {
                if (tag.startsWith(pending.substring(pending.length - len))) {
                    if (len > maxHold) maxHold = len
                    break
                }
            }
        }
        return maxHold
    }
}

/**
 * Shared local-runtime telemetry helper: estimates live generation rate for the monitor UI and fills
 * gaps when native backends do not report exact prefill/decode counts or TTFT.
 */
internal object LocalRuntimeMetricsEstimator {
    /** One counter per generation. All three runtime managers append to the same response buffer. */
    internal class AppendOnlyTokenEstimate {
        private var counted = 0
        private var cjk = 0
        private var other = 0

        fun count(buffer: CharSequence): Int {
            val end = buffer.length
            for (index in counted until end) {
                val ch = buffer[index]
                if (ch.code >= 0x4E00) cjk++ else if (!ch.isWhitespace()) other++
            }
            counted = end
            if (cjk == 0 && other == 0) return 0
            return (cjk * 0.72 + other * 0.28 + 0.5).roundToInt().coerceAtLeast(1)
        }
    }

    fun estimateTokens(text: CharSequence): Int = AppendOnlyTokenEstimate().count(text)

    fun computeRate(tokens: Int?, durationMs: Long?): Double? {
        val t = tokens?.takeIf { it > 0 } ?: return null
        val ms = durationMs?.takeIf { it > 0L } ?: return null
        return t * 1_000.0 / ms
    }

    fun createLivePublisher(
        recordId: String,
        backendName: String,
        loadedAt: Long?,
        generationStartedAt: Long,
    ): (renderedText: CharSequence, firstTokenAt: Long?) -> Unit {
        var lastPublishAt = 0L
        val tokensSoFar = AppendOnlyTokenEstimate()
        return { renderedText, firstTokenAt ->
            val now = SystemClock.elapsedRealtime()
            if (firstTokenAt != null && (lastPublishAt == 0L || now - lastPublishAt >= 350L)) {
                lastPublishAt = now
                val tokens = tokensSoFar.count(renderedText)
                val decodeElapsed = (now - firstTokenAt).coerceAtLeast(1L)
                val rate = if (decodeElapsed >= 120L) tokens * 1_000.0 / decodeElapsed else null
                LocalModelRuntimeStateHost.publishRuntimeSnapshot(
                    LocalModelRuntimeSnapshot(
                        recordId = recordId,
                        state = LocalModelRuntimeState.GENERATING,
                        backend = backendName,
                        message = rate?.let { "生成中 · ${String.format(java.util.Locale.US, "%.1f", it)} tok/s" } ?: "正在生成",
                        loadedAt = loadedAt,
                        liveTokensPerSecond = rate,
                        liveFirstTokenMs = (firstTokenAt - generationStartedAt).coerceAtLeast(1L),
                        liveGeneratedTokens = tokens,
                    ),
                )
            }
        }
    }

    fun buildMetrics(
        backend: LocalRuntimeBackend,
        modelFormat: String,
        modelId: String,
        backendDetail: String,
        loadMs: Long?,
        generationStartedAt: Long,
        firstTokenAt: Long?,
        nativeFirstTokenMs: Long?,
        nativePromptTokens: Int?,
        nativeGeneratedTokens: Int?,
        nativeDecodeRate: Double?,
        nativePrefillMs: Long?,
        nativeDecodeMs: Long?,
        promptChars: Int,
        visibleOutput: String,
        promptCacheHitTokens: Int?,
        promptCacheReusedTokens: Int?,
        kvCacheUsedTokens: Int?,
        contextWindow: Int,
        finishReason: String,
    ): LocalRuntimeMetrics {
        val completedAt = System.currentTimeMillis()
        val totalMs = (SystemClock.elapsedRealtime() - generationStartedAt).coerceAtLeast(1L)
        val measuredFirstTokenMs = firstTokenAt?.let { (it - generationStartedAt).coerceAtLeast(1L) }
        val firstTokenMs = nativeFirstTokenMs?.takeIf { it > 0L } ?: measuredFirstTokenMs
        val generatedTokens = nativeGeneratedTokens?.takeIf { it > 0 }
            ?: estimateTokens(visibleOutput).takeIf { it > 0 }
        val promptTokens = nativePromptTokens?.takeIf { it >= 0 }
            ?: (promptChars / 2).takeIf { it > 0 }
        val decodeMs = nativeDecodeMs?.takeIf { it > 0L }
            ?: firstTokenMs?.let { (totalMs - it).coerceAtLeast(1L) }
            ?: totalMs
        val prefillMs = nativePrefillMs?.takeIf { it > 0L } ?: firstTokenMs
        val engineRate = nativeDecodeRate?.takeIf { it.isFinite() && it > 0.0 }
        val rate = engineRate ?: computeRate(generatedTokens, decodeMs)
        return LocalRuntimeMetrics(
            backend = backend,
            modelFormat = modelFormat,
            modelId = modelId,
            backendDetail = backendDetail,
            loadMs = loadMs,
            firstTokenMs = firstTokenMs,
            observedFirstTokenMs = measuredFirstTokenMs,
            engineFirstTokenMs = nativeFirstTokenMs?.takeIf { it > 0L },
            decodeRateSource = when {
                rate == null -> null
                engineRate != null -> "engine"
                else -> "estimated"
            },
            promptTokens = promptTokens,
            generatedTokens = generatedTokens,
            tokensPerSecond = rate,
            promptCacheHitTokens = promptCacheHitTokens,
            promptCacheReusedTokens = promptCacheReusedTokens,
            kvCacheUsedTokens = kvCacheUsedTokens ?: ((promptTokens ?: 0) + (generatedTokens ?: 0)).takeIf { it > 0 },
            kvCacheCapacityTokens = contextWindow,
            contextWindow = contextWindow,
            prefillMs = prefillMs,
            decodeMs = decodeMs,
            totalMs = totalMs,
            finishReason = finishReason,
            startedAt = completedAt - totalMs,
            completedAt = completedAt,
        )
    }
}
