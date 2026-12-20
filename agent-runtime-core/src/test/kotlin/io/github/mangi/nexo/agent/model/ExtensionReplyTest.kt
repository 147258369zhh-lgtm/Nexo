package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.runtime.AgentEvent
import io.github.mangi.nexo.agent.runtime.RunLifecycle
import io.github.zhh_lgtm.nexo.kernel.api.RunMode
import io.github.zhh_lgtm.nexo.run.AgentRunBudgets
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

class ExtensionReplyTest {
    private val events = mutableListOf<AgentEvent>()
    private val outcomes = mutableListOf<Boolean>()
    private val extensions = object : AgentRunExtensions {
        var match = true
        override fun processStreaming(
            messages: JSONArray, systemCount: Int, maxTokens: Int?, onDelta: (String) -> Unit,
        ): AgentExtensionCompletion? {
            onDelta("part")
            return if (match) AgentExtensionCompletion(listOf("part", "ial")) else null
        }
        override fun finished(success: Boolean) { outcomes += success }
    }

    private fun process(mode: RunMode) = extensions.processDirectReply(
        mode, JSONArray(), 0, null, 3, "op", RunLifecycle(), AgentRunBudgetGuard(AgentRunBudgets.default()),
        onEvent = { events += it }, emitEvent = { events += it }, onTranscript = {},
    )

    @Test fun directReplyReconcilesStreamedPrefixWithoutDuplicatingOutput() {
        val result = requireNotNull(process(RunMode.CHAT))
        assertEquals("partial", result.content)
        assertEquals("op", result.transcript.single().historyRunId)
        assertEquals(listOf("part", "ial"), events.filterIsInstance<AgentEvent.AssistantBlockDelta>().map { it.delta })
        assertEquals(listOf(true), outcomes)
    }

    @Test fun partialOutputCannotFallThroughToAnotherProvider() {
        extensions.match = false
        val failure = assertThrows(AgentModelExecutionException::class.java) { process(RunMode.SIMPLE) }
        assertEquals("part", failure.transcript.single().content)
        assertEquals(listOf(false), outcomes)
    }

    @Test fun workflowCannotBeSettledByDirectReply() {
        RunMode.entries.filter { it != RunMode.CHAT && it != RunMode.SIMPLE }.forEach { assertNull(process(it)) }
        assertTrue(events.isEmpty())
        assertTrue(outcomes.isEmpty())
    }
}
