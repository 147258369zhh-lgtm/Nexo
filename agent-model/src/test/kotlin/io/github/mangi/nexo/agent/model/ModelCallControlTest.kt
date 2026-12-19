package io.github.mangi.nexo.agent.model

import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ModelCallControlTest {
    @Test fun aClosedBindingCannotRemoveAnotherRegistrationOfTheSameCallback() {
        val control = SimpleModelCallControl("fixture")
        var calls = 0
        val callback: () -> Unit = { calls++ }
        val first = control.registerCancel(callback)
        control.registerCancel(callback)
        first.close()
        first.close()
        control.cancel()
        control.cancel()
        assertEquals(1, calls)
        control.registerCancel(callback)
        assertEquals(2, calls)
        assertEquals("fixture", assertThrows(CancellationException::class.java) { control.throwIfCancelled() }.message)
    }
}
