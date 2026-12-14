package io.github.mangi.nexo.agent.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalTextModelStartPolicyTest {
    @Test
    fun inferenceRequiresTheRequestedModelToBeManuallyStarted() {
        val failure = runCatching { LocalTextModelStartPolicy.requireStarted(null, "model-a") }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        assertTrue(failure?.message.orEmpty().contains(LocalTextModelStartPolicy.NOT_STARTED))
    }

    @Test
    fun switchingToAnotherModelRequiresItsOwnManualStart() {
        val failure = runCatching { LocalTextModelStartPolicy.requireStarted("model-a", "model-b") }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
    }

    @Test
    fun manuallyStartedRequestedModelCanRun() {
        assertEquals(Unit, LocalTextModelStartPolicy.requireStarted("model-a", "model-a"))
    }
}
