package io.github.mangi.nexo.agent.network

import org.junit.Assert.assertEquals
import org.junit.Test

class GoProcessEnvironmentTest {
    @Test fun overridesInheritedLimitsAndKeepsOtherEnvironment() {
        val env = mutableMapOf("GOMEMLIMIT" to "1GiB", "GOGC" to "off", "HOME" to "/work")
        GoProcessEnvironment.applyTo(env)
        assertEquals("64MiB", env["GOMEMLIMIT"])
        assertEquals("50", env["GOGC"])
        assertEquals("/work", env["HOME"])
    }
}
