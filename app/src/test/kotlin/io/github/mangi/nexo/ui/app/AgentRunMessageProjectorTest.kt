package io.github.mangi.nexo.ui.app

import io.github.zhh_lgtm.nexo.kernel.api.RunArtifactReference

import io.github.mangi.nexo.agent.runtime.AgentEvent
import io.github.mangi.nexo.agent.runtime.AgentTokenUsage
import io.github.mangi.nexo.ui.model.AgentChatMessageUi
import io.github.mangi.nexo.ui.model.AgentMessageUi
import io.github.mangi.nexo.ui.model.SystemNoticeCode
import io.github.mangi.nexo.ui.model.SystemNoticeMessageUi
import io.github.mangi.nexo.ui.model.ThinkingMessageUi
import io.github.mangi.nexo.ui.model.TailOverlayList
import io.github.mangi.nexo.ui.model.ToolActivityMessageUi
import io.github.mangi.nexo.ui.model.ToolActivityStatusUi
import io.github.mangi.nexo.ui.model.UserMessageUi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentRunMessageProjectorTest {
    @Test
    fun longHistoryIsSharedAcrossDeltasButInterleavedBlocksUseTheFullTransition() {
        val projector = AgentRunMessageProjector { 1_000L }
        val history = List(4_096) { UserMessageUi("user-$it", "Question $it") }
        val first = projector.appendReasoningDelta("run", 1, 0, "a", history)
        var messages = first
        repeat(512) {
            messages = projector.appendReasoningDelta("run", 1, 0, "b", messages)
            assertSame((first as TailOverlayList).prefix, (messages as TailOverlayList).prefix)
        }
        assertEquals("a", (first.last() as ThinkingMessageUi).content)
        assertEquals("a" + "b".repeat(512), (messages.last() as ThinkingMessageUi).content)
        val answer = projector.appendTextDelta("run", 1, 1, "result  ", messages)
        assertFalse((answer[history.size] as ThinkingMessageUi).isStreaming)
        val lateReasoning = projector.appendReasoningDelta("run", 1, 0, " late", answer)
        assertTrue((lateReasoning[history.size] as ThinkingMessageUi).isStreaming)
        assertEquals("result", (lateReasoning.last() as AgentMessageUi).content)
        assertFalse((lateReasoning.last() as AgentMessageUi).isStreaming)
        assertSame(history[1024], lateReasoning[1024])
        assertEquals(lateReasoning.toList().hashCode(), lateReasoning.hashCode())
        assertEquals(lateReasoning.toList(), lateReasoning)
    }

    @Test
    fun everyProducedMediaAttachmentUsesItsMimeAndStableMessageIdAcrossReplay() {
        val projector = AgentRunMessageProjector { 1_000L }
        val artifacts = listOf(
            RunArtifactReference("image", "无后缀图片", "image/png"),
            RunArtifactReference("audio", "无后缀音频", "audio/mpeg"),
            RunArtifactReference("video", "无后缀视频", "video/mp4"),
        )
        val event = AgentEvent.ToolFinished(1, "call", "mcp_media", "已保存", 0, 0,
            success = true, artifacts = artifacts)
        val started = AgentEvent.ToolStarted(1, "call", "mcp_media", "{}")
        val projected = projector.applyEvent("run", event, projector.applyEvent("run", started, emptyList()))
        val files = projected.filterIsInstance<AgentMessageUi>()
        assertEquals(listOf("artifact-run-1-call", "artifact-run-1-call:audio", "artifact-run-1-call:video"), files.map { it.id })
        assertTrue(files[0].contentParts.single() is io.github.zhh_lgtm.nexo.kernel.api.ImagePart)
        assertTrue(files[1].contentParts.single() is io.github.zhh_lgtm.nexo.kernel.api.AudioPart)
        assertTrue(files[2].contentParts.single() is io.github.zhh_lgtm.nexo.kernel.api.VideoPart)
        val replayed = projector.replay("run", listOf(started, event), projected).messages
        assertEquals(projected, replayed)
        assertEquals(projected, projector.replay("run", listOf(started, event), replayed).messages)
        assertEquals(replayed.size, replayed.map { it.id }.distinct().size)
        val legacyMedia = AgentMessageUi("artifact-run-0-legacy", "旧附件")
        val otherRunMedia = AgentMessageUi("artifact-other-1-call", "其他运行的附件")
        val preserved = projector.replay("run", listOf(started, event), listOf(legacyMedia, otherRunMedia) + projected).messages
        assertEquals(listOf(legacyMedia, otherRunMedia) + projected, preserved)
        val partial = projector.replay("run", listOf(event), projected).messages
        assertEquals(files, partial.filterIsInstance<AgentMessageUi>())
        assertEquals(ToolActivityStatusUi.Success, (partial.first() as ToolActivityMessageUi).status)
        val unconfirmed = projector.replay("run", listOf(event.copy(effectUnknown = true)), emptyList()).messages
        assertEquals(ToolActivityStatusUi.Unknown, (unconfirmed.single() as ToolActivityMessageUi).status)
        val modelMedia = projector.applyEvent("run", AgentEvent.AssistantReceived(2, 0, "", emptyList(), artifacts), replayed)
            .filterIsInstance<AgentMessageUi>().filter { it.id.startsWith("artifact-run-2-model") }
        assertEquals(3, modelMedia.size)
        assertTrue(modelMedia.last().contentParts.single() is io.github.zhh_lgtm.nexo.kernel.api.VideoPart)
    }

    @Test
    fun searchSuggestionsBindToExactTextBlockAndDoNotPersistIntoAnotherRun() {
        val projector = AgentRunMessageProjector { 1_000L }
        var messages = projector.appendTextDelta("run", 1, 0, "第一段", emptyList())
        messages = projector.appendTextDelta("run", 1, 3, "带来源的回答", messages)
        val event = AgentEvent.SearchSuggestions(1, 3, "<div>搜索建议</div>")
        val attached = projector.applyEvent("run", event, messages)
        assertTrue((attached[0] as AgentMessageUi).searchSuggestionsHtml.isEmpty())
        assertEquals(listOf(event.html), (attached[1] as AgentMessageUi).searchSuggestionsHtml)
        assertSame(attached, projector.applyEvent("run", event, attached))
        assertSame(attached, projector.applyEvent("other", event, attached))
        assertSame(attached, projector.applyEvent("run", event.copy(index = 7), attached))
        val finalized = projector.finalizeRun("run", attached)
        assertEquals(listOf(event.html), (finalized[1] as AgentMessageUi).searchSuggestionsHtml)
        assertTrue(projector.resetForReplay("run", finalized).isEmpty())
    }

    @Test
    fun searchSuggestionsEnforcePerRoundBudgetAcrossMultipleAnswerBlocks() {
        val projector = AgentRunMessageProjector { 1_000L }
        var messages = projector.appendTextDelta("run", 1, 0, "第一段", emptyList())
        messages = projector.appendTextDelta("run", 1, 1, "第二段", messages)
        repeat(5) { index ->
            messages = projector.applyEvent("run", AgentEvent.SearchSuggestions(1, index % 2, "建议-$index"), messages)
        }
        assertEquals(5, messages.filterIsInstance<AgentMessageUi>().sumOf { it.searchSuggestionsHtml.size })
        assertSame(messages, projector.applyEvent("run", AgentEvent.SearchSuggestions(1, 0, "第六个"), messages))
    }

    @Test
    fun eventsWithoutVisibleChangeReturnSameListSoCallerSkipsTimestamp() {
        val projector = AgentRunMessageProjector { 1_000L }
        val messages = projector.appendTextDelta("run", 1, 0, "回答", emptyList())
        listOf(
            AgentEvent.RoundStarted(1, 2),
            AgentEvent.ProviderRequestStarted(1),
            AgentEvent.AssistantReceived(1, 2, "", emptyList()),
            AgentEvent.UsageReceived(1, AgentTokenUsage(null, null, null, null, null)),
            AgentEvent.UsageReceived(9, AgentTokenUsage(null, 10, 2, null, null)),
            AgentEvent.UserSupplementReceived(0, "补充"),
        ).forEach { event -> assertSame(event.toString(), messages, projector.applyEvent("run", event, messages)) }
    }

    @Test
    fun usageAttachesToRoundWithoutRestartingStreaming() {
        val projector = AgentRunMessageProjector { 1_000L }
        val streaming = projector.appendTextDelta("run", 1, 0, "回答", emptyList())
        val finished = projector.finalizeTextBlock("run", 1, 0, null, streaming)
        val withUsage = projector.applyEvent("run", AgentEvent.UsageReceived(1, AgentTokenUsage(100, 80, 20, null, null)), finished)
        val message = withUsage.filterIsInstance<AgentMessageUi>().single()
        assertEquals(100, message.usage?.contextTokens)
        assertFalse(message.isStreaming)
    }

    @Test
    fun applyResultFillsSingleBlockKeepsMultiBlockAndReplacesWithNotice() {
        val projector = AgentRunMessageProjector { 1_000L }
        val single = projector.appendTextDelta("run", 1, 0, "流式半截", emptyList())
        assertEquals("完整回答", AgentRunMessageProjector.applyResult("run", single, "完整回答", null)
            .filterIsInstance<AgentMessageUi>().single().content)

        val multi = projector.appendTextDelta("run", 1, 1, "第二段", projector.finalizeTextBlock("run", 1, 0, null, single))
        assertEquals(listOf("流式半截", "第二段"), AgentRunMessageProjector.applyResult("run", multi, "合并全文", null)
            .filterIsInstance<AgentMessageUi>().map { it.content })

        val failed = AgentRunMessageProjector.applyResult("run", single, "", SystemNoticeCode.RuntimeFailed, "错误")
        val notice = failed.single() as SystemNoticeMessageUi
        assertEquals(single.single().id, notice.id)
        assertEquals("错误", notice.detail)

        val empty = AgentRunMessageProjector.applyResult("other", emptyList(), "回答", null)
        assertEquals("assistant-other-1", empty.single().id)
    }

    @Test
    fun successfulAnswerRemovesEarlierRuntimeFailureForTheSameRun() {
        val failed = listOf(
            UserMessageUi("user-run", "继续"),
            SystemNoticeMessageUi(
                id = "assistant-run-1",
                code = SystemNoticeCode.RuntimeFailed,
                detail = "请先配置模型提供商和模型",
            ),
        )

        val recovered = AgentRunMessageProjector.applyResult(
            runId = "run",
            messages = failed,
            content = "会议室中的 Agent 已正常回复",
            notice = null,
        )

        assertTrue(recovered.none { it is SystemNoticeMessageUi && it.code == SystemNoticeCode.RuntimeFailed })
        assertEquals("会议室中的 Agent 已正常回复", recovered.filterIsInstance<AgentMessageUi>().single().content)
    }

    @Test
    fun retryRemovesFailedAttemptAndReplayClearsItsNotice() {
        val projector = AgentRunMessageProjector { 1_000L }
        val partial = projector.appendTextDelta("retry-run", 2, 0, "半截", emptyList())
        val event = AgentEvent.ModelRetryScheduled(2, 1, 3, 2_000, "MODEL_TIMEOUT")
        val retrying = projector.scheduleModelRetry("retry-run", event, partial)
        assertEquals(-1, AgentRunMessageProjector.resultTargetIndex("retry-run", retrying))
        assertEquals("assistant-retry-run-3-result", AgentRunMessageProjector.resultFallbackId("retry-run", retrying))
        val repeated = projector.scheduleModelRetry("retry-run", event, retrying)
        assertEquals(retrying, repeated)
        val resumed = projector.appendTextDelta("retry-run", 3, 0, "完整回答", retrying)
        assertEquals(listOf("完整回答"), resumed.filterIsInstance<AgentMessageUi>().map { it.content })
        assertTrue(resumed.filterIsInstance<AgentMessageUi>().single().isStreaming)
        assertEquals(SystemNoticeCode.ModelRetry, resumed.filterIsInstance<SystemNoticeMessageUi>().single().code)
        assertTrue(projector.resetForReplay("retry-run", resumed).isEmpty())
    }

    @Test
    fun runCompletionFinalizesUnclosedBlocksAndUnknownToolWithoutChangingOtherRuns() {
        val projector = AgentRunMessageProjector(nowElapsedRealtime = { 1_000L })
        val runId = "run-final"
        val knownTools = listOf(
            ToolActivityMessageUi(
                id = "$runId-tool-1-call-success",
                toolName = "observe_screen",
                status = ToolActivityStatusUi.Success,
                argumentsSummary = "{}",
                resultSummary = "完成",
            ),
            ToolActivityMessageUi(
                id = "$runId-tool-1-call-failed",
                toolName = "run_command",
                status = ToolActivityStatusUi.Failed,
                argumentsSummary = "{}",
                resultSummary = "执行失败",
            ),
        )
        val otherRunMessages = listOf(
            AgentMessageUi(id = "assistant-run-other-1-0", content = "仍在输出", isStreaming = true),
            ThinkingMessageUi(id = "run-other-thinking-1-0", content = "仍在思考", isStreaming = true),
            ToolActivityMessageUi(
                id = "run-other-tool-1-call-1",
                toolName = "observe_screen",
                status = ToolActivityStatusUi.Running,
                argumentsSummary = "{}",
            ),
        )
        val unfinishedTool = ToolActivityMessageUi(
            id = "$runId-tool-1-call-unknown",
            toolName = "run_command",
            status = ToolActivityStatusUi.Running,
            argumentsSummary = "{}",
        )
        val messages = otherRunMessages + knownTools + listOf(
            AgentMessageUi(id = "assistant-$runId", content = "", isStreaming = true),
            AgentMessageUi(id = "assistant-$runId-1-0", content = "回答\n\n", isStreaming = true),
            ThinkingMessageUi(id = "$runId-thinking-1-0", content = "思考", isStreaming = true),
            unfinishedTool,
        )

        val finalized = projector.finalizeRun(runId, messages)

        assertEquals(otherRunMessages + knownTools, finalized.take(otherRunMessages.size + knownTools.size))
        val assistantMessages = finalized.filterIsInstance<AgentMessageUi>()
            .filter { it.id.startsWith("assistant-$runId") }
        assertTrue(assistantMessages.all { !it.isStreaming && it.renderMarkdown })
        assertEquals("回答", assistantMessages.last().content)
        val thinking = finalized.filterIsInstance<ThinkingMessageUi>().single { it.id.startsWith(runId) }
        assertFalse(thinking.isStreaming)
        assertTrue(thinking.collapsed)
        assertEquals(unfinishedTool.copy(status = ToolActivityStatusUi.Unknown), finalized.last())
    }

    @Test
    fun replayResetRemovesOnlyRebuildableTraceAndExplicitlyReplayedSupplements() {
        val projector = AgentRunMessageProjector(nowElapsedRealtime = { 1_000L })
        val runId = "run-replay"
        val user = UserMessageUi(
            id = "user-$runId",
            content = "分析截图",
            images = listOf("image-preview"),
        )
        val legacySupplement = UserMessageUi(id = "user-$runId-supplement-1", content = "原始补充")
        val replayedSupplement = UserMessageUi(id = "user-$runId-supplement-2", content = "继续检查")
        val otherRunMessages = listOf(
            UserMessageUi(id = "user-other-run", content = "之前的问题"),
            AgentMessageUi(id = "assistant-other-run-1-0", content = "之前的回答"),
            ThinkingMessageUi(id = "other-run-thinking-1-0", content = "之前的思考", isStreaming = false),
            ToolActivityMessageUi(
                id = "other-run-tool-1-call-1",
                toolName = "observe_screen",
                status = ToolActivityStatusUi.Success,
                argumentsSummary = "{}",
            ),
            UserMessageUi(id = "user-other-run-supplement-2", content = "之前的补充"),
        )
        val messages = otherRunMessages + listOf(
            user,
            AgentMessageUi(id = "assistant-$runId", content = "", isStreaming = true),
            AgentMessageUi(id = "assistant-$runId-1-0", content = "半截回答", isStreaming = true),
            ThinkingMessageUi(id = "$runId-thinking-1-fallback", content = "半截思考", isStreaming = true),
            ToolActivityMessageUi(
                id = "$runId-tool-1-call-1",
                toolName = "observe_screen",
                status = ToolActivityStatusUi.Unknown,
                argumentsSummary = "{}",
            ),
            legacySupplement,
            replayedSupplement,
            SystemNoticeMessageUi(id = "assistant-$runId-2", code = SystemNoticeCode.RuntimeFailed),
            SystemNoticeMessageUi(id = "interrupted-$runId", code = SystemNoticeCode.Interrupted),
        )

        val reset = projector.resetForReplay(runId, messages, replaySupplementIndexes = setOf(2))

        assertEquals(otherRunMessages + listOf(user, legacySupplement), reset)
        assertEquals(reset, projector.resetForReplay(runId, reset, replaySupplementIndexes = setOf(2)))
    }

    @Test
    fun repeatedReplayRebuildsTextReasoningAndToolsWithoutAccumulatingContent() {
        val projector = AgentRunMessageProjector(nowElapsedRealtime = { 1_000L })
        val runId = "run-repeat"
        val user = UserMessageUi(id = "user-$runId", content = "看屏幕")
        val toolStart = AgentEvent.ToolStarted(
            round = 1,
            toolCallId = "call-1",
            name = "observe_screen",
            argsPreview = "{}",
        )
        val toolEnd = AgentEvent.ToolFinished(
            round = 1,
            toolCallId = "call-1",
            name = "observe_screen",
            resultSummary = "完成",
            imageCount = 0,
            imageBytes = 0,
            success = true,
        )
        var messages: List<AgentChatMessageUi> = listOf(user)

        repeat(3) {
            messages = projector.resetForReplay(runId, messages)
            messages = projector.appendReasoningDelta(runId, round = 1, index = 0, delta = "先检查", messages)
            messages = projector.finalizeThinking(runId, messages)
            messages = projector.startTool(runId, toolStart, messages)
            messages = projector.finishTool(runId, toolEnd, messages)
            messages = projector.appendTextDelta(runId, round = 2, index = 0, delta = "检查", messages)
            messages = projector.appendTextDelta(runId, round = 2, index = 0, delta = "完成", messages)
            messages = projector.finalizeText(runId, messages)

            assertEquals(4, messages.size)
            assertEquals(user, messages.first())
            assertEquals("先检查", messages.filterIsInstance<ThinkingMessageUi>().single().content)
            assertEquals("检查完成", messages.filterIsInstance<AgentMessageUi>().single().content)
            assertEquals(ToolActivityStatusUi.Success, messages.filterIsInstance<ToolActivityMessageUi>().single().status)
        }
    }

    @Test
    fun finishedArtifactsUseMediaPartsBySafeExtensionAndKeepUnknownFilesAsAttachments() {
        val projector = AgentRunMessageProjector(nowElapsedRealtime = { 1_000L })
        fun artifact(name: String, id: String): AgentMessageUi {
            val runId = "run-$id"
            val started = projector.startTool(runId,
                AgentEvent.ToolStarted(1, "write", "write_file", "write"), emptyList())
            return projector.finishTool(runId, AgentEvent.ToolFinished(
                round = 1, toolCallId = "write", name = "write_file", resultSummary = "done",
                imageCount = 0, imageBytes = 0, success = true, artifactId = id, artifactName = name,
            ), started).filterIsInstance<AgentMessageUi>().single()
        }
        assertTrue(artifact("photo.png", "img").contentParts.single() is io.github.zhh_lgtm.nexo.kernel.api.ImagePart)
        assertTrue(artifact("clip.mp4", "video").contentParts.single() is io.github.zhh_lgtm.nexo.kernel.api.VideoPart)
        assertTrue(artifact("voice.wav", "audio").contentParts.single() is io.github.zhh_lgtm.nexo.kernel.api.AudioPart)
        assertTrue(artifact("report.pdf", "file").contentParts.single() is io.github.zhh_lgtm.nexo.kernel.api.FilePart)
    }

    @Test
    fun mediaAttachmentSurvivesTextFinalizationAsASeparateMessage() {
        val projector = AgentRunMessageProjector(nowElapsedRealtime = { 1_000L })
        val runId = "run-media"
        var messages = projector.appendTextDelta(runId, round = 1, index = 0, delta = "生成视频", emptyList())
        messages = projector.startTool(runId,
            AgentEvent.ToolStarted(1, "clip", "write_file", "write"), messages)
        messages = projector.finishTool(runId, AgentEvent.ToolFinished(
            round = 1, toolCallId = "clip", name = "write_file", resultSummary = "done",
            imageCount = 0, imageBytes = 0, success = true,
            artifactId = "clip-artifact", artifactName = "clip.mp4",
        ), messages)
        messages = projector.finalizeText(runId, messages)
        val video = messages.filterIsInstance<AgentMessageUi>().single { it.id.startsWith("artifact-") }
        assertTrue(video.contentParts.single() is io.github.zhh_lgtm.nexo.kernel.api.VideoPart)
        assertEquals("生成视频", messages.filterIsInstance<AgentMessageUi>()
            .single { it.id.startsWith("assistant-") }.content)
    }

    @Test
    fun replayResetClearsOnlyThatRunsThinkingClockAndKeepsUnreplayedUserInputs() {
        var now = 1_000L
        val projector = AgentRunMessageProjector(nowElapsedRealtime = { now })
        val supplement = UserMessageUi(id = "user-run-reset-supplement-1", content = "保留这条补充")
        var messages: List<AgentChatMessageUi> = listOf(supplement)
        messages = projector.appendReasoningDelta("run-reset", round = 1, index = 0, delta = "先前思考", messages)
        messages = projector.appendReasoningDelta("run-other", round = 1, index = 0, delta = "其他思考", messages)
        now = 9_000L

        messages = projector.resetForReplay("run-reset", messages)
        messages = projector.appendReasoningDelta("run-reset", round = 1, index = 0, delta = "恢复思考", messages)
        now = 11_000L
        messages = projector.finalizeThinking("run-reset", messages)
        messages = projector.finalizeThinking("run-other", messages)

        assertTrue(messages.contains(supplement))
        assertEquals(2, messages.filterIsInstance<ThinkingMessageUi>().single { it.id.startsWith("run-reset-") }.elapsedSeconds)
        assertEquals(10, messages.filterIsInstance<ThinkingMessageUi>().single { it.id.startsWith("run-other-") }.elapsedSeconds)
    }

    @Test
    fun projectsReasoningAndToolsByRoundAndToolCallId() {
        var now = 1_000L
        val projector = AgentRunMessageProjector(nowElapsedRealtime = { now })
        val runId = "run-1"
        var messages: List<AgentChatMessageUi> = listOf(UserMessageUi(id = "user-$runId", content = "看屏幕"))

        messages = projector.appendReasoningDelta(runId, round = 1, index = 0, delta = "先观察", messages)
        now = 4_000L
        messages = projector.startTool(
            runId,
            AgentEvent.ToolStarted(
                round = 1,
                toolCallId = "call_observe_1",
                name = "observe_screen",
                argsPreview = "{}",
            ),
            projector.finalizeThinkingRound(runId, round = 1, messages)
        )
        messages = projector.finishTool(
            runId,
            AgentEvent.ToolFinished(
                round = 1,
                toolCallId = "call_observe_1",
                name = "observe_screen",
                resultSummary = "ok=true, chars=10",
                imageCount = 1,
                imageBytes = 200,
            ),
            messages
        )

        now = 5_000L
        messages = projector.appendReasoningDelta(runId, round = 2, index = 0, delta = "再确认", messages)
        messages = projector.startTool(
            runId,
            AgentEvent.ToolStarted(
                round = 2,
                toolCallId = "call_observe_2",
                name = "run_command",
                argsPreview = "执行命令 · Android · root",
                command = "pm list packages | head",
            ),
            projector.finalizeThinkingRound(runId, round = 2, messages)
        )

        assertEquals(
            listOf(
                "user-$runId",
                "$runId-thinking-1-0",
                "$runId-tool-1-call_observe_1",
                "$runId-thinking-2-0",
                "$runId-tool-2-call_observe_2",
            ),
            messages.map { it.id }
        )

        val firstThinking = messages[1] as ThinkingMessageUi
        assertFalse(firstThinking.isStreaming)
        assertEquals(3, firstThinking.elapsedSeconds)

        val firstTool = messages[2] as ToolActivityMessageUi
        assertEquals(ToolActivityStatusUi.Success, firstTool.status)
        assertEquals(1, firstTool.imageCount)

        val secondTool = messages[4] as ToolActivityMessageUi
        assertEquals(ToolActivityStatusUi.Running, secondTool.status)
        assertEquals("执行命令 · Android · root", secondTool.argumentsSummary)
        assertEquals("pm list packages | head", secondTool.command)
    }

    @Test
    fun keepsAssistantTextSeparatedByRound() {
        val projector = AgentRunMessageProjector(nowElapsedRealtime = { 1_000L })
        val runId = "run-text"
        var messages: List<AgentChatMessageUi> = listOf(
            UserMessageUi(id = "user-$runId", content = "分析一下"),
            AgentMessageUi(id = "assistant-$runId-1", content = "第一轮", isStreaming = false),
        )

        messages = projector.appendReasoningDelta(runId, round = 2, index = 0, delta = "继续推理", messages)
        messages = projector.startTool(
            runId,
            AgentEvent.ToolStarted(
                round = 2,
                toolCallId = "call_2",
                name = "observe_screen",
                argsPreview = "{}",
            ),
            projector.finalizeThinkingRound(runId, round = 2, messages)
        )
        messages = projector.appendTextDelta(runId, round = 2, index = 1, delta = "第二轮", messages)
        messages = projector.appendTextDelta(runId, round = 2, index = 1, delta = "回答", messages)

        assertEquals(
            listOf(
                "user-$runId",
                "assistant-$runId-1",
                "$runId-thinking-2-0",
                "$runId-tool-2-call_2",
                "assistant-$runId-2-1",
            ),
            messages.map { it.id }
        )
        val roundTwoAssistant = messages.last() as AgentMessageUi
        assertEquals("第二轮回答", roundTwoAssistant.content)
        assertTrue(roundTwoAssistant.isStreaming)
    }

    @Test
    fun keepsFallbackToolCallIdsDistinctAcrossRounds() {
        val projector = AgentRunMessageProjector(nowElapsedRealtime = { 1_000L })
        val runId = "run-fallback"
        var messages: List<AgentChatMessageUi> = listOf(UserMessageUi(id = "user-$runId", content = "操作手机"))

        messages = projector.startTool(
            runId,
            AgentEvent.ToolStarted(
                round = 1,
                toolCallId = "tool_call_0",
                name = "search_apps",
                argsPreview = """{"query":"相机"}""",
            ),
            messages
        )
        messages = projector.finishTool(
            runId,
            AgentEvent.ToolFinished(
                round = 1,
                toolCallId = "tool_call_0",
                name = "search_apps",
                resultSummary = "ok=true",
                imageCount = 0,
                imageBytes = 0,
            ),
            messages
        )
        messages = projector.startTool(
            runId,
            AgentEvent.ToolStarted(
                round = 2,
                toolCallId = "tool_call_0",
                name = "observe_screen",
                argsPreview = """{"include_screenshot":true}""",
            ),
            messages
        )

        val tools = messages.filterIsInstance<ToolActivityMessageUi>()
        assertEquals(2, tools.size)
        assertEquals("search_apps", tools[0].toolName)
        assertEquals(ToolActivityStatusUi.Success, tools[0].status)
        assertEquals("observe_screen", tools[1].toolName)
        assertEquals(ToolActivityStatusUi.Running, tools[1].status)
    }

    @Test
    fun toolActivityFollowsAssistantTextStreamedInSameRound() {
        val projector = AgentRunMessageProjector(nowElapsedRealtime = { 1_000L })
        val runId = "run-order"
        var messages: List<AgentChatMessageUi> = listOf(
            UserMessageUi(id = "user-$runId", content = "搜一下")
        )

        messages = projector.appendTextDelta(runId, round = 1, index = 0, delta = "先查找应用", messages)
        messages = projector.startTool(
            runId,
            AgentEvent.ToolStarted(
                round = 1,
                toolCallId = "call_1",
                name = "search_apps",
                argsPreview = "{}",
            ),
            messages
        )

        assertEquals(
            listOf(
                "user-$runId",
                "assistant-$runId-1-0",
                "$runId-tool-1-call_1",
            ),
            messages.map { it.id }
        )
    }

    @Test
    fun finalizingTextTrimsTrailingWhitespace() {
        val projector = AgentRunMessageProjector(nowElapsedRealtime = { 1_000L })
        val runId = "run-trim"
        var messages: List<AgentChatMessageUi> = listOf(
            UserMessageUi(id = "user-$runId", content = "你好")
        )

        messages = projector.appendTextDelta(runId, round = 1, index = 0, delta = "回答。\n\n", messages)
        messages = projector.finalizeTextRound(runId, round = 1, messages)

        val assistant = messages.last() as AgentMessageUi
        assertEquals("回答。", assistant.content)
        assertFalse(assistant.isStreaming)
    }

    @Test
    fun interruptedToolBecomesUnknownInsteadOfFailed() {
        val projector = AgentRunMessageProjector(nowElapsedRealtime = { 1_000L })
        val runId = "run-interrupted"
        val running = projector.startTool(
            runId,
            AgentEvent.ToolStarted(
                round = 1,
                toolCallId = "call-1",
                name = "run_command",
                argsPreview = "执行命令",
            ),
            listOf(UserMessageUi(id = "user-$runId", content = "重启设备")),
        )

        val interrupted = projector.interruptRunningTools("任务中断", running)
        val tool = interrupted.filterIsInstance<ToolActivityMessageUi>().single()

        assertEquals(ToolActivityStatusUi.Unknown, tool.status)
        assertEquals("任务中断", tool.resultSummary)
    }

    @Test
    fun keepsInterleavedReasoningTextAndHostedToolInEventOrder() {
        val projector = AgentRunMessageProjector(nowElapsedRealtime = { 1_000L })
        val runId = "run-interleaved"
        var messages: List<AgentChatMessageUi> = listOf(
            UserMessageUi(id = "user-$runId", content = "搜索最新消息"),
        )

        messages = projector.appendReasoningDelta(
            runId,
            round = 1,
            index = 0,
            delta = "先判断需要搜索",
            messages,
        )
        messages = projector.appendTextDelta(
            runId,
            round = 1,
            index = 1,
            delta = "我先查一下。",
            messages,
        )
        messages = projector.startHostedTool(
            runId,
            AgentEvent.HostedToolStarted(round = 1, toolCallId = "ws_1", name = "网页搜索"),
            projector.finalizeTextRound(runId, round = 1, messages),
        )
        messages = projector.finishHostedTool(
            runId,
            AgentEvent.HostedToolFinished(
                round = 1,
                toolCallId = "ws_1",
                name = "网页搜索",
                success = true,
            ),
            messages,
        )
        messages = projector.appendReasoningDelta(
            runId,
            round = 1,
            index = 2,
            delta = "整理搜索结果",
            messages,
        )
        messages = projector.appendTextDelta(
            runId,
            round = 1,
            index = 3,
            delta = "这是最终答案。",
            messages,
        )

        assertEquals(
            listOf(
                "user-$runId",
                "$runId-thinking-1-0",
                "assistant-$runId-1-1",
                "$runId-tool-1-ws_1",
                "$runId-thinking-1-2",
                "assistant-$runId-1-3",
            ),
            messages.map { it.id },
        )
        assertFalse((messages[1] as ThinkingMessageUi).isStreaming)
        assertFalse((messages[2] as AgentMessageUi).isStreaming)
        assertEquals(ToolActivityStatusUi.Success, (messages[3] as ToolActivityMessageUi).status)
        assertFalse((messages[4] as ThinkingMessageUi).isStreaming)
        assertTrue((messages[5] as AgentMessageUi).isStreaming)
    }

    @Test
    fun completedCompactionSummaryIsScopedToOperationAndNotReplacedByFinalRunStatus() {
        val projector = AgentRunMessageProjector()
        val runId = "run-compact"
        val a = AgentEvent.ContextCompaction("op-a", "completed", summary = "甲")
        val b = AgentEvent.ContextCompaction("op-b", "completed", summary = "乙")
        val one = projector.applyEvent(runId, a, emptyList())
        val two = projector.applyEvent(runId, b, one)
        val final = AgentRunMessageProjector.mergeCompactionResultNotice(runId, two, true, "已完成")
        assertEquals(listOf("甲", "乙"), final.filterIsInstance<SystemNoticeMessageUi>().map { it.compactionSummary })
        assertEquals(-1, AgentRunMessageProjector.resultTargetIndex(runId, final, includeNotices = true))
        val reply = AgentMessageUi("assistant-$runId-1", "回答", isStreaming = false)
        assertEquals(0, AgentRunMessageProjector.resultTargetIndex(runId, listOf(reply) + final, includeNotices = true))
    }

    @Test
    fun compactionResultMergesIntoExistingMarkerInsteadOfAppending() {
        val projector = AgentRunMessageProjector(nowElapsedRealtime = { 1_000L })
        val runId = "run-compact"
        val started = SystemNoticeMessageUi(
            id = "assistant-$runId-compaction-op-1",
            code = SystemNoticeCode.ContextCompaction,
            detail = AgentEvent.ContextCompaction.RUNNING_DETAIL,
            running = true,
        )
        val completed = started.copy(
            detail = "上下文已压缩：约 45,312 → 25,768 tokens",
            contextTokens = 25_768,
            running = false,
        )
        val base = listOf(UserMessageUi(id = "user-$runId", content = "整理上下文"))

        // 成功的结果保留事件标记里的 token 信息，不再追加第二条结果通知。
        val success = AgentRunMessageProjector.mergeCompactionResultNotice(
            runId, base + completed, ok = true, detail = "上下文压缩完成",
        )
        assertEquals(base + completed, success)

        // 失败结果把同一条标记改写为失败原因。
        val failed = AgentRunMessageProjector.mergeCompactionResultNotice(
            runId, base + completed, ok = false, detail = "上下文压缩失败",
        )
        assertEquals("上下文压缩失败", failed.filterIsInstance<SystemNoticeMessageUi>().single().detail)

        // 事件标记缺失时（如断连恢复路径）才补一条结果标记。
        val appended = AgentRunMessageProjector.mergeCompactionResultNotice(
            runId, base, ok = true, detail = "上下文压缩完成",
        )
        assertEquals(
            "assistant-$runId-compaction-result",
            appended.filterIsInstance<SystemNoticeMessageUi>().single().id,
        )

        // 仍在进行中的标记被结果收尾，不停留在运行态。
        val finalized = AgentRunMessageProjector.mergeCompactionResultNotice(
            runId, base + started, ok = true, detail = "上下文压缩完成",
        )
        val finishedNotice = finalized.filterIsInstance<SystemNoticeMessageUi>().single()
        assertEquals("上下文压缩完成", finishedNotice.detail)
        assertFalse(finishedNotice.running)

        // finishContextCompaction 只收尾仍在运行的标记，已完成标记保持 token 信息。
        val interrupted = projector.finishContextCompaction(runId, base + started, "上下文压缩已中断")
        val interruptedNotice = interrupted.filterIsInstance<SystemNoticeMessageUi>().single()
        assertEquals("上下文压缩已中断", interruptedNotice.detail)
        assertFalse(interruptedNotice.running)
        assertEquals(base + completed, projector.finishContextCompaction(runId, base + completed, "上下文压缩已中断"))
    }

    @Test
    fun stampsDurationFirstTextAndComputesTokensPerSecondOnFinalizedAssistantReply() {
        var now = 1_000L
        val projector = AgentRunMessageProjector(nowElapsedRealtime = { now })
        val runId = "run-telemetry"
        var messages: List<AgentChatMessageUi> = listOf(UserMessageUi(id = "user-$runId", content = "测试速度"))

        messages = projector.applyEvent(runId, AgentEvent.RunStarted(0, 0, 0, false), messages)
        now = 1_200L
        messages = projector.applyEvent(runId, AgentEvent.ProviderRequestStarted(1), messages)
        now = 2_000L
        messages = projector.applyEvent(
            runId,
            AgentEvent.AssistantBlockDelta(1, AgentEvent.AssistantBlockKind.TEXT, 0, 2, "你好"),
            messages,
        )
        now = 4_400L
        messages = projector.applyEvent(
            runId,
            AgentEvent.AssistantBlockDelta(1, AgentEvent.AssistantBlockKind.TEXT, 0, 2, "世界"),
            messages,
        )
        messages = projector.applyEvent(
            runId,
            AgentEvent.AssistantBlockEnd(1, AgentEvent.AssistantBlockKind.TEXT, 0, contentChars = 4),
            messages,
        )
        messages = projector.applyEvent(runId, AgentEvent.UsageReceived(
            1, AgentTokenUsage(100, 20, 120, null, null), generationTokensPerSecond = 50.0,
        ), messages)
        now = 5_000L
        messages = projector.applyEvent(runId, AgentEvent.RunFinished(1, 4), messages)

        val reply = messages.filterIsInstance<AgentMessageUi>().single()
        assertEquals(3_200L, reply.durationMs)
        assertEquals(800L, reply.firstTextMs)
        assertEquals(50.0, reply.tokensPerSec!!, 0.05)
        val shortTail = reply.copy(durationMs = 2_000L, firstTextMs = 1_950L)
        assertEquals(50.0, shortTail.tokensPerSec!!, 0.05)
        assertEquals(null, shortTail.copy(tokensPerSec = null).tokensPerSec)
        val sparse = projector.applyEvent(runId, AgentEvent.UsageReceived(1, AgentTokenUsage(inputTokens = 40)), messages)
        assertEquals(50.0, sparse.filterIsInstance<AgentMessageUi>().single().tokensPerSec!!, 0.05)
    }
}
