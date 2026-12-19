package io.github.mangi.nexo.agent.subagent

import io.github.mangi.nexo.agent.runtime.AgentEvent

class SubagentStepTracker(
    private val subagentId: String,
    private val subagentType: String,
    private val description: String,
    private val prompt: String,
    private val model: String,
    private val provider: String,
    private val modelSource: String,
    private val reasoningEffort: String,
    private val reasoningSource: String,
    private val toolsSummary: String,
    private val maxToolCalls: Int?,
    private val fallbackReason: String?,
    private val resumed: Boolean,
) {
    private val lock = Any()
    private val steps = mutableListOf<SubagentStepSnapshot>()
    private var status = SubagentActivitySnapshot.STATUS_RUNNING
    private var currentAction = "正在思考…"
    private var textRound: Int? = null
    private var previousText = ""
    private val roundText = StringBuilder()
    private var toolCalls = 0
    private var toolRound: Int? = null
    private val roundToolIds = mutableSetOf<String>()
    private var finalOutput = ""
    private var errorText: String? = null

    fun onChildEvent(event: AgentEvent): Boolean = synchronized(lock) {
        if (status != SubagentActivitySnapshot.STATUS_RUNNING) return@synchronized false
        when (event) {
            is AgentEvent.RoundStarted -> {
                currentAction = if (event.round <= 1) "正在思考…" else "第 ${event.round} 轮思考…"
                true
            }

            is AgentEvent.AssistantBlockDelta -> when (event.kind) {
                AgentEvent.AssistantBlockKind.THINKING -> {
                    val stepId = "thinking-${event.round}-${event.index}"
                    val existingIndex = steps.indexOfFirst { it.id == stepId }
                    if (existingIndex >= 0) {
                        val current = steps[existingIndex]
                        steps[existingIndex] = current.copy(
                            detail = (current.detail + event.delta).takeLast(MAX_STEP_DETAIL_CHARS),
                            status = SubagentStepSnapshot.STATUS_RUNNING,
                        )
                    } else {
                        if (steps.size == MAX_STEPS) steps.removeAt(0)
                        steps += SubagentStepSnapshot(
                            id = stepId,
                            kind = SubagentStepSnapshot.KIND_THINKING,
                            title = "思考",
                            detail = event.delta.takeLast(MAX_STEP_DETAIL_CHARS),
                            status = SubagentStepSnapshot.STATUS_RUNNING,
                        )
                    }
                    currentAction = "正在思考…"
                    false
                }

                AgentEvent.AssistantBlockKind.TEXT -> {
                    recordText(event.round, event.delta, replace = false)
                    currentAction = "正在整理汇报…"
                    false
                }

                AgentEvent.AssistantBlockKind.TOOL_CALL -> false
            }

            is AgentEvent.AssistantBlockEnd -> when (event.kind) {
                AgentEvent.AssistantBlockKind.THINKING -> {
                    val stepId = "thinking-${event.round}-${event.index}"
                    val existingIndex = steps.indexOfFirst { it.id == stepId }
                    if (existingIndex >= 0) {
                        val current = steps[existingIndex]
                        steps[existingIndex] = current.copy(
                            detail = (event.replacementContent ?: current.detail)
                                .trim()
                                .takeLast(MAX_STEP_DETAIL_CHARS),
                            status = SubagentStepSnapshot.STATUS_SUCCESS,
                        )
                    }
                    true
                }

                AgentEvent.AssistantBlockKind.TEXT -> {
                    if (event.replacementContent != null) {
                        recordText(event.round, event.replacementContent, replace = true)
                    }
                    true
                }

                AgentEvent.AssistantBlockKind.TOOL_CALL -> false
            }

            is AgentEvent.ToolStarted -> {
                finishRunningThinkingSteps()
                val stepId = "tool-${event.round}-${event.toolCallId}"
                val title = event.argsPreview.ifBlank { event.name }
                val detail = event.command?.trim().orEmpty().take(MAX_STEP_DETAIL_CHARS)
                if (toolRound != event.round) {
                    roundToolIds.clear()
                    toolRound = event.round
                }
                if (roundToolIds.add(event.toolCallId)) {
                    toolCalls++
                    if (steps.size == MAX_STEPS) steps.removeAt(0)
                    steps += SubagentStepSnapshot(
                        id = stepId,
                        kind = SubagentStepSnapshot.KIND_TOOL,
                        title = title,
                        detail = detail,
                        status = SubagentStepSnapshot.STATUS_RUNNING,
                        toolName = event.name,
                    )
                }
                currentAction = title
                true
            }

            is AgentEvent.ToolFinished -> {
                val stepId = "tool-${event.round}-${event.toolCallId}"
                val existingIndex = steps.indexOfLast { it.id == stepId }
                val stepStatus = if (event.success == false) {
                    SubagentStepSnapshot.STATUS_FAILED
                } else {
                    SubagentStepSnapshot.STATUS_SUCCESS
                }
                if (existingIndex >= 0) {
                    val current = steps[existingIndex]
                    val combinedDetail = listOfNotNull(
                        current.detail.takeIf { it.isNotBlank() },
                        event.resultSummary.trim().takeIf { it.isNotBlank() },
                    ).joinToString("\n").take(MAX_STEP_DETAIL_CHARS)
                    steps[existingIndex] = current.copy(
                        status = stepStatus,
                        detail = combinedDetail,
                    )
                }
                currentAction = "正在分析结果…"
                true
            }

            else -> false
        }
    }

    fun markCompleted(content: String) = synchronized(lock) {
        finishRunningThinkingSteps()
        status = SubagentActivitySnapshot.STATUS_COMPLETED
        finalOutput = content.trim().take(MAX_OUTPUT_CHARS)
        val tools = toolCount()
        currentAction = if (tools > 0) "完成 · $tools 次工具调用" else "完成"
    }

    fun markFailed(error: String, partial: String) = synchronized(lock) {
        finishAllRunningSteps(SubagentStepSnapshot.STATUS_FAILED)
        status = SubagentActivitySnapshot.STATUS_FAILED
        errorText = error.take(1_000)
        if (partial.isNotBlank()) finalOutput = partial.take(MAX_OUTPUT_CHARS)
        currentAction = error.lineSequence().firstOrNull()?.take(80) ?: "执行失败"
    }

    fun markCancelled(partial: String) = synchronized(lock) {
        finishAllRunningSteps(SubagentStepSnapshot.STATUS_FAILED)
        status = SubagentActivitySnapshot.STATUS_CANCELLED
        errorText = "已停止"
        if (partial.isNotBlank()) finalOutput = partial.take(MAX_OUTPUT_CHARS)
        currentAction = "已停止"
    }

    // The loop streams a single round at a time. A final replacement replaces only that round.
    private fun recordText(round: Int, text: String, replace: Boolean) {
        if (textRound != round) {
            previousText = joinedOutput()
            textRound = round
            roundText.clear()
        }
        if (replace) roundText.clear()
        roundText.append(text.takeLast(MAX_OUTPUT_CHARS))
        // Batch evictions to avoid copying the full window on every streamed character.
        if (roundText.length > MAX_OUTPUT_CHARS * 2) {
            roundText.delete(0, roundText.length - MAX_OUTPUT_CHARS)
        }
    }

    private fun joinedOutput(): String =
        listOf(previousText, roundText.toString().trim()).filter(String::isNotEmpty)
            .joinToString("\n\n").takeLast(MAX_OUTPUT_CHARS)

    fun partialOutput(): String = synchronized(lock) {
        finalOutput.ifBlank { joinedOutput() }
    }

    fun toolCount(): Int = synchronized(lock) { toolCalls }

    fun snapshot(): SubagentActivitySnapshot = synchronized(lock) {
        val liveOutput = if (finalOutput.isNotBlank()) {
            finalOutput
        } else {
            roundText.toString().trim().takeLast(MAX_OUTPUT_CHARS)
        }
        SubagentActivitySnapshot(
            subagentId = subagentId,
            subagentType = subagentType,
            description = description,
            prompt = prompt,
            model = model,
            provider = provider,
            modelSource = modelSource,
            reasoningEffort = reasoningEffort,
            reasoningSource = reasoningSource,
            toolsSummary = toolsSummary,
            maxToolCalls = maxToolCalls,
            fallbackReason = fallbackReason,
            resumed = resumed,
            status = status,
            currentAction = currentAction,
            steps = steps.toList(),
            output = liveOutput,
            error = errorText,
        )
    }

    private fun finishRunningThinkingSteps() {
        for (index in steps.indices) {
            val step = steps[index]
            if (step.kind == SubagentStepSnapshot.KIND_THINKING &&
                step.status == SubagentStepSnapshot.STATUS_RUNNING
            ) {
                steps[index] = step.copy(status = SubagentStepSnapshot.STATUS_SUCCESS)
            }
        }
    }

    private fun finishAllRunningSteps(terminalStatus: String) {
        for (index in steps.indices) {
            val step = steps[index]
            if (step.status == SubagentStepSnapshot.STATUS_RUNNING) {
                steps[index] = step.copy(status = terminalStatus)
            }
        }
    }
}


private const val MAX_STEP_DETAIL_CHARS = 2_000
private const val MAX_OUTPUT_CHARS = 12_000
private const val MAX_STEPS = 48
