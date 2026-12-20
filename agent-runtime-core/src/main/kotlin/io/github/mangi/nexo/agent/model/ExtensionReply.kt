package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.runtime.AgentEvent
import io.github.mangi.nexo.agent.runtime.RunLifecycle
import io.github.zhh_lgtm.nexo.kernel.api.RunMode
import org.json.JSONArray

/** A direct extension reply skips the loop and cannot settle a checklist or a goal. */
fun AgentRunExtensions.processDirectReply(
    mode: RunMode?,
    messages: JSONArray,
    systemCount: Int,
    contextWindow: Int?,
    initialRound: Int,
    operationId: String,
    runController: RunLifecycle,
    budgetGuard: AgentRunBudgetGuard,
    onEvent: (AgentEvent) -> Unit,
    emitEvent: (AgentEvent) -> Unit,
    onTranscript: (List<ConversationMessage>) -> Unit,
): AgentModelResponse.Text? {
    if (mode != null && mode != RunMode.CHAT && mode != RunMode.SIMPLE) return null
    var processedTranscript = emptyList<ConversationMessage>()
    val processedStream = StringBuilder()
    var processorBlockStarted = false
    fun processorDelta(chunk: String) {
        if (chunk.isEmpty()) return
        budgetGuard.checkDuration()
        runController.throwIfStopped()
        require(processedStream.length.toLong() + chunk.length <= 256_000) { "PACKAGE_MESSAGE_OUTPUT_LIMIT" }
        if (!processorBlockStarted) {
            // Isolated processor output arrives on a Binder callback thread. Do not reenter its locked hook chain here.
            onEvent(AgentEvent.RoundStarted(initialRound, messages.length()))
            onEvent(AgentEvent.AssistantBlockStart(initialRound, AgentEvent.AssistantBlockKind.TEXT, 0))
            processorBlockStarted = true
        }
        processedStream.append(chunk)
        onEvent(AgentEvent.AssistantBlockDelta(initialRound, AgentEvent.AssistantBlockKind.TEXT, 0, chunk.length, chunk))
    }
    try {
        val processed = budgetGuard.watch(runController).use {
            processStreaming(messages, systemCount, contextWindow, ::processorDelta).also {
                budgetGuard.checkDuration()
                runController.throwIfCancelled()
            }
        }
        if (processed != null) {
            val text = processed.text
            if (!processorBlockStarted) processed.chunks.forEach(::processorDelta)
            else if (text.startsWith(processedStream.toString())) processorDelta(text.substring(processedStream.length))
            event(AgentEvent.AssistantBlockStart(initialRound, AgentEvent.AssistantBlockKind.TEXT, 0))
            val completed = listOf(ConversationMessage(role = "assistant", content = text,
                historyRunId = operationId, onDeviceOnly = runController.isOnDeviceOnly))
            processedTranscript = completed
            onTranscript(completed)
            emitEvent(AgentEvent.AssistantBlockEnd(initialRound, AgentEvent.AssistantBlockKind.TEXT, 0, contentChars = text.length,
                replacementContent = text.takeIf { it != processedStream.toString() }))
            emitEvent(AgentEvent.AssistantReceived(initialRound, text.length, "", emptyList()))
            finished(true)
            budgetGuard.checkDuration()
            runController.throwIfCancelled()
            return AgentModelResponse.Text(content = text, transcript = completed)
        }
        check(!processorBlockStarted) { "消息处理插件输出后不能撤销匹配" }
    } catch (failure: Throwable) {
        if (processedTranscript.isEmpty() && processedStream.isNotEmpty()) processedTranscript = listOf(
            ConversationMessage("assistant", processedStream.toString(), historyRunId = operationId, onDeviceOnly = runController.isOnDeviceOnly))
        finished(false)
        throw AgentModelExecutionException(cause = runController.abortFailure ?: failure, contextSnapshot = null,
            reasoningContent = "", transcript = processedTranscript)
    }
    return null
}
