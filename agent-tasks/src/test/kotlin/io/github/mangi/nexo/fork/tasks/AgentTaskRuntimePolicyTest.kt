package io.github.mangi.nexo.fork.tasks

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentTaskRuntimePolicyTest {
    @Test fun stoppedAndUnconfirmedAreNeverTransient() {
        assertFalse(isTransientRuntimeFailure("RUNTIME_STOPPED", "HTTP 503"))
        assertFalse(isTransientRuntimeFailure(RUNTIME_RESULT_UNCONFIRMED, "timed out"))
    }

    @Test fun networkFailuresAreRecognized() {
        assertTrue(isTransientRuntimeFailure("NETWORK_ERROR", ""))
        assertTrue(isTransientRuntimeFailure("OTHER", "HTTP 503"))
        assertFalse(isTransientRuntimeFailure("OTHER", "permanent failure"))
    }
}
