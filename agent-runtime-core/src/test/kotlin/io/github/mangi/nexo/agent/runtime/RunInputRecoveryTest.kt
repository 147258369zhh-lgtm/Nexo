package io.github.mangi.nexo.agent.runtime

import io.github.zhh_lgtm.nexo.kernel.api.RunSource
import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RunInputRecoveryTest {
    @Test fun unknownAndMalformedOriginsDoNotTurnIntoChat() {
        assertEquals(RunSource.CHAT, recoverySource(JSONObject()))
        assertNull(recoverySource(JSONObject().put("source", "UNKNOWN")))
        assertNull(recoverySource(JSONObject().put("source", "CHAT").put("recovery_surface", "OTHER")))
        assertNull(recoverySource(JSONObject().put("source", "CHAT").put("recovery_surface", JSONObject.NULL)))
        assertEquals(RunSource.GOAL, recoverySource(
            JSONObject().put("source", "SUBAGENT").put("recovery_surface", "GOAL"),
        ))
    }

    @Test fun interruptedRecoveryDoesNotTreatCancellationAsCorruption() {
        for (signal in listOf(CancellationException(), AgentRunCancelledException(), InterruptedException())) {
            val failure = runCatching { recoverRow<Unit> { throw signal } }.exceptionOrNull()
            assertSame(signal, failure)
        }
    }
}
