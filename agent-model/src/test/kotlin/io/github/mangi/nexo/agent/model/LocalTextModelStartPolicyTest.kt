package io.github.mangi.nexo.agent.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalTextModelStartPolicyTest {
    @Test
    fun rejectsAnUnstartedOrDifferentLocalModelWithTheExistingDiagnosis() {
        val missing = runCatching { AgentModelLocalTextModelStartPolicy.requireStarted(null, "model-a") }.exceptionOrNull()
        assertTrue(missing is IllegalStateException)
        assertTrue(missing?.message.orEmpty().contains(AgentModelLocalTextModelStartPolicy.NOT_STARTED))
        assertTrue(missing?.message.orEmpty().contains(AgentModelLocalTextModelStartPolicy.START_REQUIRED))

        val different = runCatching { AgentModelLocalTextModelStartPolicy.requireStarted("model-a", "model-b") }.exceptionOrNull()
        assertTrue(different is IllegalStateException)
    }

    @Test
    fun allowsTheRequestedModelWhenItIsAlreadyActive() {
        assertEquals(Unit, AgentModelLocalTextModelStartPolicy.requireStarted("model-a", "model-a"))
    }
}
