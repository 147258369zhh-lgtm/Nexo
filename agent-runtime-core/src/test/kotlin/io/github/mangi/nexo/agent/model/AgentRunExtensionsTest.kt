package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.runtime.AgentEvent
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentRunExtensionsTest {
    @Test
    fun streamDeltasCommitFallbackProgress() {
        val progress = ModelFallbackProgress()
        progress.accept(AgentEvent.RoundStarted(3, 1))
        assertTrue(progress.canRestart)
        val event = ProviderEvent.BlockDelta(AssistantBlockKind.TEXT, 0, "ok")
        progress.accept(requireNotNull(event.toAgentEvent(3)))
        assertFalse(progress.canRestart)
        assertEquals(3, progress.lastRound)
    }

    @Test
    fun hookFailurePreservesTheOriginalToolFailureOnBothPaths() {
        val call = AgentToolProtocol.ToolCall("id", "name", "{}")
        val hookFailure = IllegalStateException("hook")
        val extensions = object : AgentRunExtensions {
            override fun toolFailed(call: AgentToolProtocol.ToolCall) = throw hookFailure
        }
        val original = IllegalArgumentException("tool")
        val thrown = assertThrows(IllegalArgumentException::class.java) {
            extensions.executeTool(call) { throw original }
        }
        assertSame(original, thrown)
        assertSame(hookFailure, thrown.suppressed.single())
        val cancelled = kotlinx.coroutines.CancellationException("cancelled")
        val actual = assertThrows(kotlinx.coroutines.CancellationException::class.java) {
            runBlocking { extensions.executeToolSuspend(call) { throw cancelled } }
        }
        assertSame(cancelled, actual)
        assertSame(hookFailure, actual.suppressed.single())
    }
}
