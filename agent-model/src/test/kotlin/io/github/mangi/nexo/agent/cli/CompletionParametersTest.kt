package io.github.mangi.nexo.agent.cli

import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.data.model.CustomBody
import kotlinx.serialization.json.JsonPrimitive
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class CompletionParametersTest {
    @Test fun clampsFiniteOverridesAndKeepsUnrelatedFieldsAndObjectToolChoice() {
        val base = ModelConfig(baseUrl = "", apiKey = "", model = "test", systemPrompt = "",
            customBody = listOf(CustomBody("keep", JsonPrimitive(1)), CustomBody("temperature", JsonPrimitive(0))))
        assertEquals(base, base.withCompletionParameters(Double.NaN, Double.POSITIVE_INFINITY, -1, 42))
        val result = base.withCompletionParameters(5.0, -1.0, 40000, JSONObject().put("type", "function"))
        val entries = result.customBody.associate { it.key to it.value.toString() }
        assertEquals(5, result.customBody.size)
        assertEquals("1", entries["keep"])
        assertEquals("2.0", entries["temperature"])
        assertEquals("0.0", entries["top_p"])
        assertEquals("32768", entries["max_tokens"])
        assertEquals("""{"type":"function"}""", entries["tool_choice"])
    }
}
