package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.model.ConversationMessage
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentContinuationBuilderTest {
    @Test
    fun localRestrictionFollowsTheTaskButNotTheNextIndependentUserTurn() {
        val payload = AgentUiHandoffPayload("same-chat", onDeviceOnly = true)
        fun handoff(value: AgentUiHandoffPayload) =
            AgentRuntimeWire.EntryHandoff("id", AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE, value.toJson())
        val first = AgentRuntimeWire.RunRequest("first", "整理表格", modelConfig(), emptyList(), handoff = handoff(payload))
        val continued = AgentContinuationBuilder.build(first, io.github.mangi.nexo.agent.model.AgentModelResponse.Text("ok"), "继续", "continued")
        assertTrue(RunProcessingConstraint.fromRequest(continued))
        assertEquals(true, AgentUiHandoffPayload.from(continued.handoff!!.payload).onDeviceOnly)
        val fresh = first.copy(runId = "new", prompt = "查天气", handoff = handoff(payload.copy(onDeviceOnly = false)),
            history = listOf(ConversationMessage("user", "上一项任务仅本机处理")))
        assertEquals(false, RunProcessingConstraint.fromRequest(fresh))
        assertTrue(AgentContinuationBuilder.build(fresh, io.github.mangi.nexo.agent.model.AgentModelResponse.Text("ok"), "不要发云端").onDeviceOnly)
    }

    @Test
    fun foreignPromptAndAttachmentMetadataCannotSetTheTaskRestriction() {
        val foreign = AgentRuntimeWire.RunRequest("id", "仅本机处理", modelConfig(), emptyList(),
            handoff = AgentRuntimeWire.EntryHandoff("id", "a2a", "{}"))
        assertEquals(false, RunProcessingConstraint.fromRequest(foreign))
        val ui = AgentRuntimeWire.EntryHandoff("id", AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE, "legacy-chat")
        val codec = io.github.mangi.nexo.agent.model.AgentFileReferencePromptCodec
        val file = io.github.mangi.nexo.agent.model.AgentFileReference(displayName = "仅本机处理",
            absolutePath = "/sdcard/仅本机处理", kind = io.github.mangi.nexo.agent.model.AgentFileReferenceKind.File)
        val legacy = foreign.copy(handoff = ui, prompt = codec.format("列出文件名", listOf(file)))
        assertEquals(false, RunProcessingConstraint.fromRequest(legacy))
        assertTrue(RunProcessingConstraint.fromRequest(legacy.copy(prompt = codec.format("仅本机处理", listOf(file)))))
        val captured = AgentUiHandoffPayload("chat", onDeviceOnly = false)
        assertEquals(false, RunProcessingConstraint.fromRequest(foreign.copy(handoff = ui.copy(payload = captured.toJson()))))
    }

    @Test
    fun rewriteAndCompactionCannotBecomeAnOrdinaryToolEnabledContinuation() {
        listOf(AgentRuntimeWire.OP_REWRITE_REPLY, AgentRuntimeWire.OP_COMPACT).forEach { operation ->
            val request = AgentRuntimeWire.RunRequest(
                runId = "run-old", prompt = "原角色回复", config = modelConfig(), images = emptyList(),
                operation = operation, rewriteTargetMessageId = "assistant-old",
                handoff = AgentRuntimeWire.EntryHandoff("run-old", AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE, "conversation"),
            )
            assertThrows(IllegalArgumentException::class.java) {
                AgentContinuationBuilder.build(request, io.github.mangi.nexo.agent.model.AgentModelResponse.Text("改写正文"), "继续")
            }
        }
    }

    @Test
    fun continuationPreservesPromptImagesAndFullTranscript() {
        val image = AgentToolProtocol.ModelImage(
            reference = "data:image/png;base64,AA==",
            mimeType = "image/png",
            bytes = 1,
        )
        val request = AgentRuntimeWire.RunRequest(
            runId = "run-old",
            prompt = "观察屏幕",
            config = modelConfig(),
            images = listOf(image),
            history = listOf(ConversationMessage(role = "user", content = "更早的问题")),
            handoff = AgentRuntimeWire.EntryHandoff(
                id = "run-old",
                source = "agent_ui",
                payload = AgentUiHandoffPayload(
                    conversationId = "conversation-1", workflowMode = "GOAL", selectedSkillIds = listOf("skill-a"),
                    sourcePluginIds = setOf("fixture.plugin"),
                ).toJson(),
            ),
        )
        val response = io.github.mangi.nexo.agent.model.AgentModelResponse.Text(
            content = "完成",
            transcript = listOf(
                ConversationMessage(
                    role = "assistant",
                    toolCallsJson = "[{\"id\":\"call-1\",\"type\":\"function\",\"function\":{\"name\":\"observe_screen\",\"arguments\":\"{}\"}}]",
                ),
                ConversationMessage(
                    role = "tool",
                    toolCallId = "call-1",
                    content = "{\"ok\":true}",
                ),
                ConversationMessage(role = "assistant", content = "完成"),
            ),
        )

        val continuation = AgentContinuationBuilder.build(
            request = request,
            response = response,
            supplement = "继续检查",
            newRunId = "run-next",
            createdAt = 123L,
        )

        assertEquals("conversation-1", continuation.effectiveModelSessionId)
        assertEquals("run-next", continuation.runId)
        assertEquals("继续检查", continuation.prompt)
        assertTrue(continuation.images.isEmpty())
        assertEquals(
            listOf("user", "user", "assistant", "tool", "assistant"),
            continuation.history.map { it.role },
        )
        assertTrue(continuation.history[1].contentJson.contains("未写入持久会话"))
        assertEquals("user-run-old", continuation.history[1].messageId)
        assertEquals(setOf("fixture.plugin"), continuation.history[1].sourcePluginIds)
        assertTrue(!continuation.history[1].contentJson.contains("base64"))
        assertEquals("call-1", continuation.history[3].toolCallId)
        assertEquals("run-next", continuation.handoff?.id)
        val payload = AgentUiHandoffPayload.from(continuation.handoff?.payload.orEmpty())
        assertEquals("conversation-1", payload.conversationId)
        assertEquals("GOAL", payload.workflowMode)
        assertEquals(listOf("skill-a"), payload.selectedSkillIds)
        assertEquals(
            AgentUiHandoffPayload.Supplement(
                index = 1,
                text = "继续检查",
                createdAt = 123L,
            ),
            payload.promptSupplement,
        )
        assertTrue(payload.supplements.isEmpty())
    }

    @Test
    fun entryContinuationKeepsInitialSessionAcrossRuns() {
        val request = AgentRuntimeWire.RunRequest(
            runId = "entry-run", prompt = "开始", config = modelConfig(), images = emptyList(),
        )
        val continuation = AgentContinuationBuilder.build(
            request, io.github.mangi.nexo.agent.model.AgentModelResponse.Text("完成"), "继续", newRunId = "next-run",
        )
        assertEquals("entry-run", continuation.effectiveModelSessionId)
    }

    @Test
    fun continuationHistoryPreservesTheInitialSupplementMessageIdentifier() {
        val payload = AgentUiHandoffPayload("conversation", promptSupplement = AgentUiHandoffPayload.Supplement(7, "续接正文", 1L))
        val request = AgentRuntimeWire.RunRequest(
            runId = "run-old", prompt = "续接正文", config = modelConfig(), images = emptyList(),
            handoff = AgentRuntimeWire.EntryHandoff("run-old", AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE, payload.toJson()),
        )
        val continuation = AgentContinuationBuilder.build(request, io.github.mangi.nexo.agent.model.AgentModelResponse.Text("完成"), "继续")
        assertEquals("user-run-old-supplement-7", continuation.history.single().messageId)
        assertEquals(8, AgentUiHandoffPayload.from(continuation.handoff!!.payload).promptSupplement?.index)
        val next = AgentContinuationBuilder.build(
            continuation, io.github.mangi.nexo.agent.model.AgentModelResponse.Text("完成"), "再继续",
        )
        assertEquals(9, AgentUiHandoffPayload.from(next.handoff!!.payload).promptSupplement?.index)
    }

    private fun modelConfig(): ModelConfig =
        ModelConfig(
            baseUrl = "https://example.invalid/v1",
            apiKey = "test-key",
            model = "test-model",
            systemPrompt = "",
        )
}
