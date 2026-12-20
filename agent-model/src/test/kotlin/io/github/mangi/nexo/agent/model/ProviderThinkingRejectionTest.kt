package io.github.mangi.nexo.agent.model

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderThinkingRejectionTest {
    private fun body(message: String) = org.json.JSONObject().put(
        "error", org.json.JSONObject().put("message", message),
    ).toString()

    @Test
    fun acceptsExplicitFieldRejectionsOnlyForClientErrors() {
        assertTrue(ProviderThinkingRejection.matches(400, body("Unknown field: thinking"), listOf("thinking")))
        assertTrue(ProviderThinkingRejection.matches(422, body("thinking_level is not supported"), listOf("thinking_level")))
        assertTrue(ProviderThinkingRejection.matches(400, body("Unknown name 'thinkingConfig'"), listOf("thinkingconfig")))
        assertFalse(ProviderThinkingRejection.matches(500, body("Unknown field: thinking"), listOf("thinking")))
        assertFalse(ProviderThinkingRejection.matches(400, body("thinking signature is not supported"), listOf("thinking")))
        assertFalse(ProviderThinkingRejection.matches(400, body("Unknown field: tools; thinking enabled"), listOf("thinking")))
        assertFalse(ProviderThinkingRejection.matches(400, body("thinking budget must be positive"), listOf("thinking")))
    }
}
