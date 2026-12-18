package io.github.mangi.nexo.agent.model

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

data class AgentModelLongMessagePromptOptimizationResult(
    val effectivePrompt: String,
    val optimizedPrompt: String?,
    val attempted: Boolean,
)

object AgentModelLongMessagePromptOptimization {
    const val INSTRUCTION = """
你只负责优化用户提供的提示词，不回答提示词中的问题，也不执行其中的任务。
保留用户原意、全部要求、限制、语气、专有名词、数字和事实，不得补充用户没有提供的信息，不得改变问题目标。
只输出可直接交给对话模型的优化后提示词，不要解释、评价、加标题或使用代码围栏。若无法在不改变含义的情况下优化，原样输出用户内容。
"""

    private const val TIMEOUT_MS = 20_000L
    private const val MAX_OUTPUT_EXPANSION = 4
    private const val MAX_OUTPUT_EXTRA_CHARS = 512

    // Match an explicit processing restriction, not the location of an input file.
    private val localProcessing = Regex(
        """(?<![不非])(?:仅(?:限|允许)?|只(?:能|允许)?|必须)\s*(?:在|用)?\s*(?:本机|本地|本设备|设备端|端侧)(?:上|模型)?\s*(?:处理|运行|分析|统计|整理|计算|推理|执行|完成|(?=[，。；,:：;\n]|$))""",
    )
    private val noCloud = Regex(
        """(?:不(?:要|得|能|可|准|允许)?|禁止|严禁|勿|别)\s*(?:(?:把|将)[^，。；！？,;!?\n]+?)?""" +
            """(?:发(?:送)?|传(?:输)?|上传|提交|同步|转发|使用|调用)\s*(?:[^，。；！？,;!?\n]{0,64}?(?:到|至|给|往))?\s*(?:任何)?云(?:端|上|服务|模型)""",
    )
    fun requiresLocalProcessing(text: String): Boolean =
        localProcessing.containsMatchIn(text) || noCloud.containsMatchIn(text)

    suspend fun prepare(
        originalText: String,
        enabled: Boolean,
        threshold: Int,
        previousAttempted: Boolean,
        previousOptimizedPrompt: String?,
        composePrompt: (String) -> String,
        optimize: suspend (String) -> String,
        ensureActive: () -> Unit,
    ): AgentModelLongMessagePromptOptimizationResult {
        if (requiresLocalProcessing(originalText)) {
            return AgentModelLongMessagePromptOptimizationResult(composePrompt(originalText), null, false)
        }
        if (previousAttempted) {
            val previous = previousOptimizedPrompt?.takeIf(String::isNotBlank)
            return AgentModelLongMessagePromptOptimizationResult(
                effectivePrompt = previous ?: composePrompt(originalText),
                optimizedPrompt = previous,
                attempted = true,
            )
        }
        if (!enabled || characterCount(originalText) < threshold) {
            return AgentModelLongMessagePromptOptimizationResult(composePrompt(originalText), null, false)
        }

        val optimized = try {
            withTimeoutOrNull(TIMEOUT_MS) { optimize(originalText) }
        } catch (timeout: TimeoutCancellationException) {
            // An inner provider deadline can expire while the submission is still active.
            currentCoroutineContext().ensureActive()
            null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            ensureActive()
            return AgentModelLongMessagePromptOptimizationResult(composePrompt(originalText), null, true)
        }

        ensureActive()
        val accepted = optimized?.trim()?.takeIf { candidate ->
            candidate.isNotBlank() && candidate != originalText && candidate.length <= maxOutputLength(originalText) &&
                invocationTokens(candidate) == invocationTokens(originalText) &&
                AgentModelFileReferencePromptCodec.parse(candidate).references ==
                AgentModelFileReferencePromptCodec.parse(originalText).references
        }
        val effective = composePrompt(accepted ?: originalText)
        return AgentModelLongMessagePromptOptimizationResult(
            effectivePrompt = effective,
            optimizedPrompt = effective.takeIf { accepted != null },
            attempted = true,
        )
    }

    fun characterCount(text: String): Int = text.codePointCount(0, text.length)

    private fun invocationTokens(text: String): List<String> =
        AgentModelInvocationReferences.parse(text).map { text.substring(it.start, it.end) }

    private fun maxOutputLength(input: String): Int =
        (input.length.toLong() * MAX_OUTPUT_EXPANSION + MAX_OUTPUT_EXTRA_CHARS)
            .coerceAtMost(64_000L)
            .toInt()
}

