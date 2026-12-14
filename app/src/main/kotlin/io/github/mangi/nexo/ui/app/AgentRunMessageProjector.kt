package io.github.mangi.nexo.ui.app

import android.os.SystemClock
import io.github.mangi.nexo.agent.runtime.AgentEvent
import io.github.mangi.nexo.agent.runtime.AgentUiHandoffPayload
import io.github.mangi.nexo.agent.runtime.AgentTokenUsage
import io.github.mangi.nexo.agent.runtime.SearchSuggestionsBudget
import io.github.mangi.nexo.agent.subagent.SubagentActivitySnapshot
import io.github.mangi.nexo.ui.model.AgentChatMessageUi
import io.github.mangi.nexo.ui.model.AgentMessageUi
import io.github.mangi.nexo.ui.model.SystemNoticeCode
import io.github.mangi.nexo.ui.model.SystemNoticeMessageUi
import io.github.mangi.nexo.ui.model.ThinkingMessageUi
import io.github.mangi.nexo.ui.model.TailOverlayList
import io.github.mangi.nexo.ui.model.ToolActivityMessageUi
import io.github.mangi.nexo.ui.model.TokenUsageUi
import io.github.mangi.nexo.ui.model.ToolActivityStatusUi
import io.github.mangi.nexo.ui.model.UserMessageUi
import io.github.mangi.nexo.data.repository.NexoContentParts
import io.github.mangi.nexo.data.repository.NexoArtifactMedia
import io.github.zhh_lgtm.nexo.kernel.api.RunArtifactReference
import io.github.mangi.nexo.agent.runtime.AgentRuntimeWire
import io.github.mangi.nexo.agent.runtime.RuntimeDirectMediaActions
import io.github.zhh_lgtm.nexo.kernel.api.AudioPart
import io.github.zhh_lgtm.nexo.kernel.api.ContentPart
import io.github.zhh_lgtm.nexo.kernel.api.FilePart
import io.github.zhh_lgtm.nexo.kernel.api.ImagePart
import io.github.zhh_lgtm.nexo.kernel.api.MarkdownPart
import io.github.zhh_lgtm.nexo.kernel.api.TextPart
import io.github.zhh_lgtm.nexo.kernel.api.VideoPart

internal class AgentRunMessageProjector(
    private val nowElapsedRealtime: () -> Long = {
        try {
            SystemClock.elapsedRealtime()
        } catch (_: RuntimeException) {
            System.nanoTime() / 1_000_000L
        }
    },
) {
    private val thinkingStartedAt = mutableMapOf<String, Long>()
    private val runStartedAt = mutableMapOf<String, Long>()
    private val roundStartedAt = mutableMapOf<String, Long>()
    private val blockFirstTextAt = mutableMapOf<String, Long>()
    private val roundUpstreamRoute = mutableMapOf<String, String>()

    data class ReplayProjection(val messages: List<AgentChatMessageUi>, val updateTimestamp: Boolean)

    /** Rebuild into local immutable lists and publish once; adjacent deltas share one projection. */
    fun replay(runId: String, events: List<AgentEvent>, previous: List<AgentChatMessageUi>): ReplayProjection {
        val replayArtifactIds = buildSet {
            events.forEach { event ->
                val baseId: String
                val artifacts: List<RunArtifactReference>
                when (event) {
                    is AgentEvent.ToolFinished -> {
                        if (event.success != true || event.effectUnknown) return@forEach
                        baseId = "artifact-$runId-${event.round}-${event.toolCallId}"
                        artifacts = event.artifactReferences()
                    }
                    is AgentEvent.AssistantReceived -> {
                        baseId = "artifact-$runId-${event.round}-model"
                        artifacts = event.artifacts
                    }
                    else -> return@forEach
                }
                artifacts.distinctBy { it.id }.forEachIndexed { index, artifact ->
                    add(artifactMessageId(baseId, index, artifact.id))
                }
            }
        }
        // Rebuild only attachments whose events are present, so partial legacy handoffs keep
        // their files while complete replays preserve the original tool/attachment order.
        val replayBase = previous.filterNot { it is AgentMessageUi && it.id in replayArtifactIds }
        var messages = resetForReplay(runId, replayBase, events.filterIsInstance<AgentEvent.UserSupplementReceived>()
            .mapTo(mutableSetOf()) { it.index })
        var updateTimestamp = false
        val deltas = AgentRunEventCoalescer()
        fun apply(event: AgentEvent) {
            val next = if (event is AgentEvent.UserSupplementReceived) {
                AgentPendingResultRecovery.mergeSupplements(runId, listOf(AgentUiHandoffPayload.Supplement(
                    index = event.index, text = event.text, createdAt = System.currentTimeMillis(),
                )), messages)
            } else applyEvent(runId, event, messages)
            if (next !== messages && event !is AgentEvent.AssistantBlockDelta && event !is AgentEvent.SubagentProgress) {
                updateTimestamp = true
            }
            messages = next
        }
        events.forEach { event ->
            if (event is AgentEvent.AssistantBlockDelta) {
                deltas.append(runId, event)?.let(::apply)
            } else {
                deltas.flush(runId)?.let(::apply)
                apply(event)
            }
        }
        deltas.flush(runId)?.let(::apply)
        return ReplayProjection(messages, updateTimestamp)
    }

    /**
     * App 与系统助手浮层共用的事件到消息投影。无可见变化的事件原样返回同一列表，
     * 调用方据此跳过保存与时间戳更新；补充输入的插入位置与持久化由调用方决定，这里不处理。
     */
    fun applyEvent(
        runId: String,
        event: AgentEvent,
        messages: List<AgentChatMessageUi>,
    ): List<AgentChatMessageUi> = when (event) {
        is AgentEvent.AccessibilityWaiting -> {
            val id = "assistant-$runId-accessibility-${event.outage}"
            val notice = SystemNoticeMessageUi(
                id = id, code = SystemNoticeCode.AccessibilityWaiting, detail = event.phase.wireValue,
                running = event.phase == io.github.mangi.nexo.agent.accessibility.AccessibilityWaitPhase.WAITING,
            )
            if (messages.any { it.id == id }) messages.map { if (it.id == id) notice else it } else messages + notice
        }
        is AgentEvent.GuiControlChanged -> messages
        is AgentEvent.ApprovalChanged -> messages
        is AgentEvent.AssistantBlockStart -> startAssistantBlock(runId, event, messages)
        is AgentEvent.AssistantBlockDelta -> when (event.kind) {
            AgentEvent.AssistantBlockKind.TEXT ->
                appendTextDelta(runId, event.round, event.index, event.delta, messages)
            AgentEvent.AssistantBlockKind.THINKING ->
                appendReasoningDelta(runId, event.round, event.index, event.delta, messages)
            AgentEvent.AssistantBlockKind.TOOL_CALL -> messages
        }
        is AgentEvent.AssistantBlockEnd -> when (event.kind) {
            AgentEvent.AssistantBlockKind.TEXT ->
                finalizeTextBlock(runId, event.round, event.index, event.replacementContent, messages)
            AgentEvent.AssistantBlockKind.THINKING ->
                finalizeThinkingBlock(runId, event.round, event.index, event.replacementContent, messages)
            AgentEvent.AssistantBlockKind.TOOL_CALL -> messages
        }
        is AgentEvent.SearchSuggestions -> attachSearchSuggestions(runId, event, messages)
        is AgentEvent.UsageReceived -> attachUsage(runId, event.round, event.usage.toUi(), messages)
        is AgentEvent.ToolStarted ->
            startTool(runId, event, finalizeTextRound(runId, event.round, finalizeThinkingRound(runId, event.round, messages)))
        is AgentEvent.ToolFinished -> finishTool(runId, event, messages)
        is AgentEvent.SubagentProgress -> updateSubagentProgress(runId, event, messages)
        is AgentEvent.SubagentQueued -> updateSubagentQueue(runId, event, messages)
        is AgentEvent.SubagentAdmitted -> updateSubagentAdmitted(runId, event, messages)
        is AgentEvent.HostedToolStarted ->
            startHostedTool(runId, event, finalizeTextRound(runId, event.round, finalizeThinkingRound(runId, event.round, messages)))
        is AgentEvent.HostedToolFinished -> finishHostedTool(runId, event, messages)
        is AgentEvent.ContextCompaction -> {
            val id = "assistant-$runId-compaction-${event.operationId}"
            messages.filterNot { it.id == id } + SystemNoticeMessageUi(
                id = id, code = SystemNoticeCode.ContextCompaction, detail = event.displayMessage,
                contextTokens = event.tokensAfter,
                running = event.phase == AgentEvent.ContextCompaction.PHASE_STARTED,
            )
        }
        is AgentEvent.ModelRetryScheduled -> scheduleModelRetry(runId, event, messages)
        is AgentEvent.RunFailed -> {
            val settled = failRunningTools(event.reason, finalizeText(runId, finalizeThinking(runId, finishAccessibilityWaiting(runId, messages))))
            val failedId = "assistant-$runId-failed"
            val hasFailureNotice = settled.any {
                it is SystemNoticeMessageUi &&
                    it.code == SystemNoticeCode.RuntimeFailed &&
                    isAssistantMessageForRun(it.id, runId)
            }
            if (hasFailureNotice) settled else settled + SystemNoticeMessageUi(
                id = failedId,
                code = SystemNoticeCode.RuntimeFailed,
                detail = event.reason.takeIf { it.isNotBlank() },
            )
        }
        is AgentEvent.AssistantReceived -> {
            val withThinking = if (event.reasoningContent.isBlank()) messages else
                ensureCompletedThinking(runId, event.round, event.reasoningContent, messages)
            appendArtifacts("artifact-$runId-${event.round}-model", event.artifacts, withThinking)
        }
        is AgentEvent.RunFinished -> finalizeText(runId, finalizeThinking(runId, finishAccessibilityWaiting(runId, messages)))
        is AgentEvent.RunStarted -> {
            runStartedAt.putIfAbsent(runId, nowElapsedRealtime())
            messages
        }
        is AgentEvent.RoundStarted -> {
            val now = nowElapsedRealtime()
            runStartedAt.putIfAbsent(runId, now)
            roundStartedAt.putIfAbsent("$runId:${event.round}", now)
            messages
        }
        is AgentEvent.ProviderRequestStarted -> {
            val now = nowElapsedRealtime()
            runStartedAt.putIfAbsent(runId, now)
            roundStartedAt["$runId:${event.round}"] = now
            messages
        }
        is AgentEvent.ProviderResponseStarted -> {
            event.formatUpstreamRouteLabel()?.let { label ->
                roundUpstreamRoute["$runId:${event.round}"] = label
            }
            messages
        }
        is AgentEvent.UserSupplementReceived,
        is AgentEvent.ToolImagesAttached,
        -> messages
    }

    private fun attachSearchSuggestions(
        runId: String,
        event: AgentEvent.SearchSuggestions,
        messages: List<AgentChatMessageUi>,
    ): List<AgentChatMessageUi> {
        val targetId = assistantMessageId(runId, event.round, event.index)
        val target = messages.filterIsInstance<AgentMessageUi>().firstOrNull { it.id == targetId } ?: return messages
        if (event.html in target.searchSuggestionsHtml) return messages
        val budget = SearchSuggestionsBudget()
        messages.filterIsInstance<AgentMessageUi>()
            .filter { isAssistantMessageForRound(it.id, runId, event.round) }
            .forEachIndexed { ordinal, message ->
                message.searchSuggestionsHtml.forEach { budget.accept(event.round, ordinal, it) }
            }
        if (!budget.accept(event.round, messages.size, event.html)) return messages
        return messages.map { message ->
            if (message === target) target.copy(searchSuggestionsHtml = target.searchSuggestionsHtml + event.html) else message
        }
    }

    /**
     * 只补充 token 用量，不触碰 isStreaming：用量事件紧跟文本块结束，
     * 改回流式会让渲染在流式/静态视图间反复切换并整段重渲染。
     */
    private fun attachUsage(
        runId: String,
        round: Int,
        usage: TokenUsageUi,
        messages: List<AgentChatMessageUi>,
    ): List<AgentChatMessageUi> {
        if (usage.isEmpty) return messages
        val targetIndex = messages.indexOfLast { message ->
            message is AgentMessageUi && isAssistantMessageForRound(message.id, runId, round)
        }
        if (targetIndex < 0) return messages
        return messages.mapIndexed { index, message ->
            if (index == targetIndex && message is AgentMessageUi) message.copy(usage = usage) else message
        }
    }

    /** 回放从该 run 的空轨迹重建；仅重排有回放事件的补充输入，旧 handoff 独有的输入必须保留。 */
    fun resetForReplay(
        runId: String,
        messages: List<AgentChatMessageUi>,
        replaySupplementIndexes: Set<Int> = emptySet(),
    ): List<AgentChatMessageUi> {
        if (runId.isBlank()) return messages
        clearRun(runId)
        val replaySupplementIds = replaySupplementIndexes.mapTo(mutableSetOf()) { index ->
            AgentPendingResultRecovery.supplementMessageId(runId, index)
        }
        return messages.filterNot { message ->
            when (message) {
                is AgentMessageUi -> isAssistantMessageForRun(message.id, runId)
                is ThinkingMessageUi -> message.id.startsWith("$runId-thinking-")
                is ToolActivityMessageUi -> message.id.startsWith("$runId-tool-")
                is SystemNoticeMessageUi ->
                    isAssistantMessageForRun(message.id, runId) || message.id == "interrupted-$runId"
                is UserMessageUi -> message.id in replaySupplementIds
                else -> false
            }
        }
    }

    fun finishContextCompaction(
        runId: String,
        messages: List<AgentChatMessageUi>,
        detail: String,
    ): List<AgentChatMessageUi> = messages.map { message ->
        if (message is SystemNoticeMessageUi && message.code == SystemNoticeCode.ContextCompaction &&
            message.id.startsWith("assistant-$runId-compaction-") && message.running) {
            message.copy(detail = detail, running = false)
        } else message
    }

    fun scheduleModelRetry(
        runId: String,
        event: AgentEvent.ModelRetryScheduled,
        messages: List<AgentChatMessageUi>,
    ): List<AgentChatMessageUi> {
        // Remove the failed streaming attempt before retrying. Keeping its partial answer in the
        // timeline makes the later successful response look like one response duplicated.
        val withoutFailedAttempt = messages.filterNot { message ->
            (message is AgentMessageUi && isAssistantMessageForRound(message.id, runId, event.round)) ||
                (message is ThinkingMessageUi && isThinkingMessageForRound(message.id, runId, event.round))
        }
        val notice = SystemNoticeMessageUi(
            id = "assistant-$runId-retry-${event.round}",
            code = SystemNoticeCode.ModelRetry,
            detail = event.displayMessage,
        )
        return withoutFailedAttempt.filterNot { it.id == notice.id } + notice
    }

    fun startAssistantBlock(
        runId: String,
        event: AgentEvent.AssistantBlockStart,
        messages: List<AgentChatMessageUi>,
    ): List<AgentChatMessageUi> = transitionVisibleBlock(
        runId = runId,
        round = event.round,
        kind = event.kind,
        index = event.index,
        messages = messages,
    )

    fun appendTextDelta(
        runId: String,
        round: Int,
        index: Int,
        delta: String,
        messages: List<AgentChatMessageUi>,
    ): List<AgentChatMessageUi> {
        if (delta.isEmpty()) return messages

        val assistantId = assistantMessageId(runId, round, index)
        val now = nowElapsedRealtime()
        runStartedAt.putIfAbsent(runId, now)
        roundStartedAt.putIfAbsent("$runId:$round", now)
        blockFirstTextAt.putIfAbsent(assistantId, now)
        val route = roundUpstreamRoute["$runId:$round"]
        return appendVisibleDelta(runId, round, index, AgentEvent.AssistantBlockKind.TEXT, messages,
            newMessage = {
                AgentMessageUi(
                    id = assistantId,
                    content = delta,
                    isStreaming = true,
                    renderMarkdown = false,
                    upstreamRoute = route,
                )
            },
        ) { message ->
            (message as? AgentMessageUi)?.takeIf { it.id == assistantId }?.let {
                it.copy(
                    content = it.content + delta,
                    isStreaming = true,
                    renderMarkdown = false,
                    upstreamRoute = it.upstreamRoute ?: route,
                )
            }
        }
    }

    fun appendReasoningDelta(
        runId: String,
        round: Int,
        index: Int,
        delta: String,
        messages: List<AgentChatMessageUi>,
    ): List<AgentChatMessageUi> {
        if (delta.isEmpty()) return messages

        val thinkingId = thinkingMessageId(runId, round, index)
        val elapsedSeconds = elapsedSeconds(thinkingId)
        return appendVisibleDelta(runId, round, index, AgentEvent.AssistantBlockKind.THINKING, messages,
            newMessage = { ThinkingMessageUi(thinkingId, delta, isStreaming = true, elapsedSeconds = elapsedSeconds, collapsed = false) },
        ) { message ->
            (message as? ThinkingMessageUi)?.takeIf { it.id == thinkingId }?.let {
                it.copy(content = it.content + delta, isStreaming = true, elapsedSeconds = elapsedSeconds, collapsed = false)
            }
        }
    }

    // Only the projector can certify a prefix: transitioning a new block still closes competing
    // blocks and a late delta can still target a non-tail message. No cache indexed by run ID.
    private class ProjectedStreamingMessages(prefix: List<AgentChatMessageUi>, tail: AgentChatMessageUi) :
        TailOverlayList<AgentChatMessageUi>(prefix, tail)

    private inline fun appendVisibleDelta(
        runId: String,
        round: Int,
        index: Int,
        kind: AgentEvent.AssistantBlockKind,
        messages: List<AgentChatMessageUi>,
        newMessage: () -> AgentChatMessageUi,
        update: (AgentChatMessageUi) -> AgentChatMessageUi?,
    ): List<AgentChatMessageUi> {
        if (messages is ProjectedStreamingMessages) {
            update(messages.tail)?.let { return ProjectedStreamingMessages(messages.prefix, it) }
        }
        val transitioned = transitionVisibleBlock(runId, round, kind, index, messages)
        var matched = false
        val prefix = ArrayList<AgentChatMessageUi>(transitioned.size)
        transitioned.forEachIndexed { position, message ->
            val updated = update(message)
            if (!matched && updated != null && position == transitioned.lastIndex) {
                return ProjectedStreamingMessages(prefix, updated)
            }
            matched = matched || updated != null
            prefix.add(updated ?: message)
        }
        return if (matched) prefix else ProjectedStreamingMessages(prefix, newMessage())
    }

    fun ensureCompletedThinking(
        runId: String,
        round: Int,
        content: String,
        messages: List<AgentChatMessageUi>,
    ): List<AgentChatMessageUi> {
        if (messages.any {
                it is ThinkingMessageUi && isThinkingMessageForRound(it.id, runId, round)
            }
        ) {
            return finalizeThinkingRound(runId, round, messages)
        }

        val thinkingId = thinkingFallbackMessageId(runId, round)
        return messages.insertBeforeFirstAssistant(
            runId = runId,
            round = round,
            message = ThinkingMessageUi(
                id = thinkingId,
                content = content,
                isStreaming = false,
                elapsedSeconds = elapsedSeconds(thinkingId),
                collapsed = true,
            )
        )
    }

    fun finalizeThinking(runId: String, messages: List<AgentChatMessageUi>): List<AgentChatMessageUi> =
        messages.map { message ->
            if (message is ThinkingMessageUi && message.id.startsWith("$runId-thinking-")) {
                message.finished()
            } else {
                message
            }
        }

    /** 终态不依赖各块结束事件全部到齐；缺少工具结果时只能标为未知，不能推断执行成功。 */
    fun finalizeRun(runId: String, messages: List<AgentChatMessageUi>): List<AgentChatMessageUi> =
        finalizeText(runId, finalizeThinking(runId, messages)).map { message ->
            if (
                message is ToolActivityMessageUi &&
                message.id.startsWith("$runId-tool-") &&
                message.status == ToolActivityStatusUi.Running
            ) {
                message.copy(status = ToolActivityStatusUi.Unknown)
            } else {
                message
            }
        }

    fun finalizeThinkingRound(
        runId: String,
        round: Int,
        messages: List<AgentChatMessageUi>,
    ): List<AgentChatMessageUi> {
        return messages.map { message ->
            if (message is ThinkingMessageUi && isThinkingMessageForRound(message.id, runId, round)) {
                message.finished()
            } else {
                message
            }
        }
    }

    fun finalizeThinkingBlock(
        runId: String,
        round: Int,
        index: Int,
        replacementContent: String?,
        messages: List<AgentChatMessageUi>,
    ): List<AgentChatMessageUi> {
        val thinkingId = thinkingMessageId(runId, round, index)
        return messages.map { message ->
            if (message is ThinkingMessageUi && message.id == thinkingId) {
                message.finished(replacementContent)
            } else {
                message
            }
        }
    }

    fun finalizeText(
        runId: String,
        messages: List<AgentChatMessageUi>,
    ): List<AgentChatMessageUi> =
        messages.map { message ->
            if (message is AgentMessageUi && isAssistantMessageForRun(message.id, runId)) {
                message.finalizeWithTiming(runId, message.content)
            } else {
                message
            }
        }

    fun finalizeTextRound(
        runId: String,
        round: Int,
        messages: List<AgentChatMessageUi>,
    ): List<AgentChatMessageUi> {
        // 定稿时裁掉尾部空白：模型输出常以换行收尾，Markdown 渲染会把每个尾部
        // 换行节点变成一段固定间距，在正文与后续工具卡片之间形成莫名的空行。
        return messages.map { message ->
            if (message is AgentMessageUi && isAssistantMessageForRound(message.id, runId, round)) {
                message.finalizeWithTiming(runId, message.content)
            } else {
                message
            }
        }
    }

    fun finalizeTextBlock(
        runId: String,
        round: Int,
        index: Int,
        replacementContent: String?,
        messages: List<AgentChatMessageUi>,
    ): List<AgentChatMessageUi> {
        val assistantId = assistantMessageId(runId, round, index)
        return messages.map { message ->
            if (message is AgentMessageUi && message.id == assistantId) {
                message.finalizeWithTiming(runId, replacementContent ?: message.content)
            } else {
                message
            }
        }
    }

    fun startTool(
        runId: String,
        event: AgentEvent.ToolStarted,
        messages: List<AgentChatMessageUi>,
    ): List<AgentChatMessageUi> {
        // 工具执行发生在对应 assistant 工具块完整返回之后；此时直接追加即可保留
        // 工具前说明、工具活动与下一轮结果的真实时间顺序。
        val message = ToolActivityMessageUi(
            id = toolActivityMessageId(runId, event.round, event.toolCallId),
            toolName = event.name,
            status = ToolActivityStatusUi.Running,
            argumentsSummary = event.argsPreview,
            command = event.command,
            executionItemId = io.github.mangi.nexo.agent.runtime.NexoExecutionIds.tool(runId, event.round, event.toolCallId),
        )
        if (messages.any { it.id == message.id }) return messages
        return messages + message
    }

    fun finishTool(
        runId: String,
        event: AgentEvent.ToolFinished,
        messages: List<AgentChatMessageUi>,
    ): List<AgentChatMessageUi> {
        val targetId = toolActivityMessageId(runId, event.round, event.toolCallId)
        // success 字段优先；旧版本 Runtime/归档事件缺省时回退到摘要文本判断
        val status = when {
            event.effectUnknown -> ToolActivityStatusUi.Unknown
            event.success == true -> ToolActivityStatusUi.Success
            event.success == false -> ToolActivityStatusUi.Failed
            event.resultSummary.contains("ok=false", ignoreCase = true) -> ToolActivityStatusUi.Failed
            event.resultSummary.contains("未确认") || event.resultSummary.contains("待核对") ->
                ToolActivityStatusUi.Unknown
            else -> ToolActivityStatusUi.Success
        }
        val targetIndex = messages.indexOfLast { it is ToolActivityMessageUi && it.id == targetId }
        val updated = if (targetIndex < 0) {
            messages + ToolActivityMessageUi(
                id = targetId,
                toolName = event.name,
                status = status,
                argumentsSummary = "",
                command = event.command,
                resultSummary = event.resultSummary,
                imageCount = event.imageCount,
                executionItemId = io.github.mangi.nexo.agent.runtime.NexoExecutionIds.tool(runId, event.round, event.toolCallId),
            )
        } else messages.mapIndexed { index, message ->
            if (index == targetIndex && message is ToolActivityMessageUi) {
                message.copy(
                    status = status,
                    command = event.command ?: message.command,
                    resultSummary = event.resultSummary,
                    imageCount = event.imageCount,
                )
            } else {
                message
            }
        }
        if (status != ToolActivityStatusUi.Success || event.success != true) return updated
        val artifacts = event.artifactReferences()
        return appendArtifacts("artifact-$runId-${event.round}-${event.toolCallId}", artifacts, updated)
    }

    private fun AgentEvent.ToolFinished.artifactReferences(): List<RunArtifactReference> = artifacts.ifEmpty {
        artifactId?.let { listOf(RunArtifactReference(it, artifactName?.takeIf(String::isNotBlank) ?: "文件")) }.orEmpty()
    }

    fun updateSubagentProgress(
        runId: String,
        event: AgentEvent.SubagentProgress,
        messages: List<AgentChatMessageUi>,
    ): List<AgentChatMessageUi> {
        val targetId = toolActivityMessageId(runId, event.round, event.toolCallId)
        val targetIndex = messages.indexOfLast { it is ToolActivityMessageUi && it.id == targetId }
        if (targetIndex < 0) return messages
        return messages.mapIndexed { index, message ->
            if (index == targetIndex && message is ToolActivityMessageUi) {
                message.copy(command = event.snapshotJson)
            } else {
                message
            }
        }
    }

    fun updateSubagentQueue(
        runId: String,
        event: AgentEvent.SubagentQueued,
        messages: List<AgentChatMessageUi>,
    ): List<AgentChatMessageUi> {
        val targetId = toolActivityMessageId(runId, event.round, event.toolCallId)
        return messages.map { message ->
            if (message is ToolActivityMessageUi && message.id == targetId) {
                val snapshot = SubagentActivitySnapshot.decode(message.command) ?: SubagentActivitySnapshot(
                    subagentType = event.subagentType,
                    description = message.argumentsSummary.substringAfter(" · ", message.argumentsSummary),
                )
                message.copy(command = snapshot.copy(
                    status = SubagentActivitySnapshot.STATUS_QUEUED,
                    currentAction = "等待并发名额 ${event.queuePosition}/${event.maxParallelAgents}",
                ).encode())
            } else message
        }
    }

    fun updateSubagentAdmitted(
        runId: String,
        event: AgentEvent.SubagentAdmitted,
        messages: List<AgentChatMessageUi>,
    ): List<AgentChatMessageUi> {
        val targetId = toolActivityMessageId(runId, event.round, event.toolCallId)
        return messages.map { message ->
            if (message is ToolActivityMessageUi && message.id == targetId) {
                val snapshot = SubagentActivitySnapshot.decode(message.command) ?: SubagentActivitySnapshot(
                    subagentType = event.subagentType,
                    description = message.argumentsSummary.substringAfter(" · ", message.argumentsSummary),
                )
                message.copy(command = snapshot.copy(
                    status = SubagentActivitySnapshot.STATUS_RUNNING,
                    currentAction = if (event.waitedMillis >= 1_000) {
                        "开始执行（排队 ${event.waitedMillis / 1000} 秒）"
                    } else "开始执行…",
                ).encode())
            } else message
        }
    }

    fun startHostedTool(
        runId: String,
        event: AgentEvent.HostedToolStarted,
        messages: List<AgentChatMessageUi>,
    ): List<AgentChatMessageUi> {
        val message = ToolActivityMessageUi(
            id = toolActivityMessageId(runId, event.round, event.toolCallId),
            toolName = event.name,
            status = ToolActivityStatusUi.Running,
            argumentsSummary = "",
            executionItemId = io.github.mangi.nexo.agent.runtime.NexoExecutionIds.tool(runId, event.round, event.toolCallId, hosted = true),
        )
        return if (messages.any { it.id == message.id }) messages else messages + message
    }

    fun finishHostedTool(
        runId: String,
        event: AgentEvent.HostedToolFinished,
        messages: List<AgentChatMessageUi>,
    ): List<AgentChatMessageUi> {
        val targetId = toolActivityMessageId(runId, event.round, event.toolCallId)
        return messages.map { message ->
            if (message is ToolActivityMessageUi && message.id == targetId) {
                message.copy(
                    status = if (event.success) ToolActivityStatusUi.Success else ToolActivityStatusUi.Failed,
                    resultSummary = null,
                )
            } else {
                message
            }
        }
    }

    fun failRunningTools(
        reason: String,
        messages: List<AgentChatMessageUi>,
    ): List<AgentChatMessageUi> =
        messages.map { message ->
            if (message is ToolActivityMessageUi && message.status == ToolActivityStatusUi.Running) {
                message.copy(
                    status = ToolActivityStatusUi.Failed,
                    resultSummary = reason.take(MAX_TOOL_RESULT_PREVIEW_CHARS),
                )
            } else {
                message
            }
        }

    fun interruptRunningTools(
        reason: String,
        messages: List<AgentChatMessageUi>,
    ): List<AgentChatMessageUi> =
        messages.map { message ->
            if (message is ToolActivityMessageUi && message.status == ToolActivityStatusUi.Running) {
                message.copy(
                    status = ToolActivityStatusUi.Unknown,
                    resultSummary = reason.take(MAX_TOOL_RESULT_PREVIEW_CHARS),
                )
            } else {
                message
            }
        }

    fun clearRun(runId: String) {
        thinkingStartedAt.keys.removeAll { it.startsWith("$runId-thinking-") }
        runStartedAt.remove(runId)
        roundStartedAt.keys.removeAll { it.startsWith("$runId:") }
        blockFirstTextAt.keys.removeAll { isAssistantMessageForRun(it, runId) }
        roundUpstreamRoute.keys.removeAll { it.startsWith("$runId:") }
    }

    private fun AgentMessageUi.finalizeWithTiming(runId: String, body: String): AgentMessageUi {
        val trimmed = body.trimEnd()
        val round = id.assistantRound(runId)
        val (computedDuration, computedFirstText) = if (durationMs != null) {
            durationMs to firstTextMs
        } else {
            val started = round?.let { roundStartedAt["$runId:$it"] } ?: runStartedAt[runId] ?: blockFirstTextAt[id]
            val now = nowElapsedRealtime()
            val dur = started?.let { (now - it).takeIf { elapsed -> elapsed > 0L } }
            val ttft = if (started != null && dur != null) {
                blockFirstTextAt[id]?.let { first -> (first - started).takeIf { offset -> offset in 1L until dur } }
            } else null
            dur to ttft
        }
        return copy(
            content = trimmed,
            contentParts = contentParts.withBody(id, trimmed),
            isStreaming = false,
            renderMarkdown = true,
            durationMs = computedDuration,
            firstTextMs = computedFirstText,
            upstreamRoute = upstreamRoute ?: round?.let { roundUpstreamRoute["$runId:$it"] },
        )
    }

    private fun ThinkingMessageUi.finished(authoritativeContent: String? = null): ThinkingMessageUi =
        copy(
            content = authoritativeContent ?: content,
            isStreaming = false,
            elapsedSeconds = thinkingStartedAt[id]?.let { startedAt ->
                ((nowElapsedRealtime() - startedAt) / 1000).toInt().coerceAtLeast(0)
            } ?: elapsedSeconds,
            collapsed = true,
        )

    private fun elapsedSeconds(thinkingId: String): Int {
        val startedAt = thinkingStartedAt.getOrPut(thinkingId, nowElapsedRealtime)
        return ((nowElapsedRealtime() - startedAt) / 1000).toInt().coerceAtLeast(0)
    }

    private fun transitionVisibleBlock(
        runId: String,
        round: Int,
        kind: AgentEvent.AssistantBlockKind,
        index: Int,
        messages: List<AgentChatMessageUi>,
    ): List<AgentChatMessageUi> {
        val activeAssistantId = if (kind == AgentEvent.AssistantBlockKind.TEXT) {
            assistantMessageId(runId, round, index)
        } else {
            null
        }
        val activeThinkingId = if (kind == AgentEvent.AssistantBlockKind.THINKING) {
            thinkingMessageId(runId, round, index)
        } else {
            null
        }
        return messages.map { message ->
            when {
                message is AgentMessageUi &&
                    message.isStreaming &&
                    isAssistantMessageForRound(message.id, runId, round) &&
                    message.id != activeAssistantId ->
                    message.finalizeWithTiming(runId, message.content)

                message is ThinkingMessageUi &&
                    message.isStreaming &&
                    isThinkingMessageForRound(message.id, runId, round) &&
                    message.id != activeThinkingId ->
                    message.finished()

                else -> message
            }
        }
    }

    private fun List<AgentChatMessageUi>.insertBeforeFirstAssistant(
        runId: String,
        round: Int,
        message: AgentChatMessageUi,
    ): List<AgentChatMessageUi> {
        val assistantIndex = indexOfFirst {
            it is AgentMessageUi && isAssistantMessageForRound(it.id, runId, round)
        }
        return if (assistantIndex >= 0) {
            toMutableList().apply { add(assistantIndex, message) }
        } else {
            this + message
        }
    }

    private fun assistantMessageId(runId: String, round: Int, index: Int): String =
        "${assistantMessagePrefix(runId)}$round-$index"

    private fun thinkingMessageId(runId: String, round: Int, index: Int): String =
        "$runId-thinking-$round-$index"

    private fun thinkingFallbackMessageId(runId: String, round: Int): String =
        "$runId-thinking-$round-fallback"

    private fun isAssistantMessageForRound(messageId: String, runId: String, round: Int): Boolean {
        val legacyId = "${assistantMessagePrefix(runId)}$round"
        return messageId == legacyId || messageId.startsWith("$legacyId-")
    }

    private fun isThinkingMessageForRound(messageId: String, runId: String, round: Int): Boolean {
        val prefix = "$runId-thinking-$round"
        return messageId == prefix || messageId.startsWith("$prefix-")
    }

    private fun toolActivityMessageId(runId: String, round: Int, toolCallId: String): String =
        "$runId-tool-$round-${toolCallId.ifBlank { "unknown" }}"

    companion object {
        fun applyDirectMediaArtifacts(runId: String, result: AgentRuntimeWire.RunResult,
            messages: List<AgentChatMessageUi>): List<AgentChatMessageUi> {
            val direct = RuntimeDirectMediaActions
            return appendArtifacts("artifact-$runId-${direct.CALL_ROUND}-${direct.CALL_ID}", direct.resultArtifacts(result), messages)
        }

        private fun appendArtifacts(baseId: String, artifacts: List<RunArtifactReference>, messages: List<AgentChatMessageUi>): List<AgentChatMessageUi> {
            if (artifacts.isEmpty()) return messages
            val additions = artifacts.distinctBy { it.id }.mapIndexedNotNull { index, artifact ->
                // Keep the first attachment's historical message ID, including old persisted conversations.
                val id = artifactMessageId(baseId, index, artifact.id)
                if (messages.any { it.id == id }) null else AgentMessageUi(id, artifact.name,
                    contentParts = listOf(nexoArtifactContentPart(id, artifact.id, artifact.name, artifact.mediaType)))
            }
            return if (additions.isEmpty()) messages else messages + additions
        }

        private fun artifactMessageId(baseId: String, index: Int, artifactId: String): String =
            if (index == 0) baseId else "$baseId:$artifactId"

        /**
         * 手动压缩 run 的结果与压缩事件共用同一条时间线标记：事件标记已携带压缩前后的
         * token 信息，成功时原样保留；仍在进行中、失败或事件缺失时才改写或补写。
         */
        fun mergeCompactionResultNotice(
            runId: String,
            messages: List<AgentChatMessageUi>,
            ok: Boolean,
            detail: String,
        ): List<AgentChatMessageUi> {
            val index = messages.indexOfLast {
                it is SystemNoticeMessageUi && it.code == SystemNoticeCode.ContextCompaction &&
                    it.id.startsWith("assistant-$runId-compaction-")
            }
            if (index < 0) {
                return messages + SystemNoticeMessageUi(
                    id = "assistant-$runId-compaction-result",
                    code = SystemNoticeCode.ContextCompaction,
                    detail = detail,
                )
            }
            val notice = messages[index] as SystemNoticeMessageUi
            if (ok && !notice.running) return messages
            return messages.mapIndexed { i, message ->
                if (i == index && message is SystemNoticeMessageUi) {
                    message.copy(detail = detail, running = false)
                } else {
                    message
                }
            }
        }

        /** 终态只能补全最后一次重试之后的回答，不能覆盖已标记失败的半截输出。 */
        fun resultTargetIndex(
            runId: String,
            messages: List<AgentChatMessageUi>,
            includeNotices: Boolean = false,
        ): Int {
            val retryIndex = lastRetryIndex(runId, messages)
            return messages.indices.lastOrNull { index ->
                val message = messages[index]
                index > retryIndex &&
                    (message is AgentMessageUi || includeNotices && message is SystemNoticeMessageUi) &&
                    isAssistantMessageForRun(message.id, runId)
            } ?: -1
        }

        fun resultFallbackId(runId: String, messages: List<AgentChatMessageUi>): String {
            val retry = messages.getOrNull(lastRetryIndex(runId, messages))
            if (retry == null) return "assistant-$runId-1"
            val round = retry.id.substringAfterLast('-').toIntOrNull()?.plus(1) ?: 1
            return "assistant-$runId-$round-result"
        }

        /**
         * 用终态补全最后一条回答：notice 为 null 时写入正文，否则替换为系统提示。
         * 同一轮已有多个文本块时，流式内容已完整，终态正文只在当前块为空时补写。
         */
        fun finishAccessibilityWaiting(runId: String, messages: List<AgentChatMessageUi>): List<AgentChatMessageUi> =
            messages.map { message ->
                if (message is SystemNoticeMessageUi && message.code == SystemNoticeCode.AccessibilityWaiting &&
                    message.running && isAssistantMessageForRun(message.id, runId)) {
                    message.copy(running = false, detail = "cancelled")
                } else message
            }

        fun applyResult(
            runId: String,
            messages: List<AgentChatMessageUi>,
            content: String,
            notice: SystemNoticeCode?,
            detail: String? = null,
        ): List<AgentChatMessageUi> {
            // A retry can succeed after an earlier terminal result had already rendered a
            // runtime-failure notice. A successful answer supersedes that stale notice.
            val visibleMessages = finishAccessibilityWaiting(runId, messages).filterNot { message ->
                message is SystemNoticeMessageUi &&
                    message.code == SystemNoticeCode.RuntimeFailed &&
                    isAssistantMessageForRun(message.id, runId)
            }
            val targetIndex = resultTargetIndex(runId, visibleMessages)
            if (targetIndex < 0) {
                val id = resultFallbackId(runId, visibleMessages)
                return visibleMessages + if (notice == null) {
                    AgentMessageUi(id = id, content = content, isStreaming = false, renderMarkdown = true,
                        contentParts = NexoContentParts.text(id, content))
                } else {
                    SystemNoticeMessageUi(id, notice, detail)
                }
            }
            val target = visibleMessages[targetIndex] as AgentMessageUi
            val replacement: AgentChatMessageUi = if (notice != null) SystemNoticeMessageUi(target.id, notice, detail) else {
                val round = target.id.assistantRound(runId)
                val sameRoundBlocks = round?.let {
                    visibleMessages.count { message -> message is AgentMessageUi && message.id.assistantRound(runId) == it }
                } ?: 0
                target.copy(
                    content = if (sameRoundBlocks <= 1) content else target.content.ifBlank { content },
                    contentParts = target.contentParts.withBody(
                        target.id, if (sameRoundBlocks <= 1) content else target.content.ifBlank { content }),
                    isStreaming = false,
                    renderMarkdown = true,
                )
            }
            return visibleMessages.mapIndexed { index, message -> if (index == targetIndex) replacement else message }
        }

        private fun String.assistantRound(runId: String): Int? =
            removePrefix(assistantMessagePrefix(runId))
                .takeIf { it != this }
                ?.substringBefore('-')
                ?.toIntOrNull()

        private fun List<ContentPart>.withBody(messageId: String, body: String): List<ContentPart> =
            NexoContentParts.text(messageId, body) + filterNot { it is MarkdownPart || it is TextPart }

        private fun lastRetryIndex(runId: String, messages: List<AgentChatMessageUi>): Int =
            messages.indexOfLast {
                it is SystemNoticeMessageUi && it.code == SystemNoticeCode.ModelRetry &&
                    it.id.startsWith("assistant-$runId-retry-")
            }

        private fun assistantMessagePrefix(runId: String): String =
            "assistant-$runId-"

        private fun isAssistantMessageForRun(messageId: String, runId: String): Boolean =
            messageId == "assistant-$runId" ||
                messageId.startsWith(assistantMessagePrefix(runId))
    }

}

/** Shared by chat and meeting projections so produced media stays native in both surfaces. */
internal fun nexoArtifactContentPart(messageId: String, artifactId: String, name: String, mediaType: String? = null, path: String? = null): ContentPart {
    val artifact = io.github.zhh_lgtm.nexo.kernel.api.ArtifactId(artifactId)
    val mime = NexoArtifactMedia.mimeType(mediaType, name, path)
    return when (NexoArtifactMedia.kind(mime, name, path)) {
        NexoArtifactMedia.Kind.IMAGE -> ImagePart("$messageId:image", artifact, mime)
        NexoArtifactMedia.Kind.AUDIO -> AudioPart("$messageId:audio", artifact, mime, null)
        NexoArtifactMedia.Kind.VIDEO -> VideoPart("$messageId:video", artifact, mime, null)
        else -> FilePart("$messageId:file", artifact, name)
    }
}

private const val MAX_TOOL_RESULT_PREVIEW_CHARS = 48

internal fun AgentTokenUsage.toUi(): TokenUsageUi =
    TokenUsageUi(
        contextTokens = contextTokens,
        inputTokens = inputTokens,
        outputTokens = outputTokens,
        reasoningTokens = reasoningTokens,
        cachedTokens = cachedTokens,
    )
