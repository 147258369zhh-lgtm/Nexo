package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.config.Prefs
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Test

class ModelConfigCompatibilityTest {
    @Test
    fun omittedCompactionAndSubagentFlagsMatchPreferenceDefaults() {
        val decoded = Json.decodeFromString<ModelConfig>(legacyPayload)
        val constructed = ModelConfig(
            baseUrl = decoded.baseUrl,
            apiKey = decoded.apiKey,
            model = decoded.model,
            systemPrompt = decoded.systemPrompt,
        )
        val defaults = Prefs.Keys.BOOLEAN_DEFAULTS
        for (config in listOf(constructed, decoded)) {
            assertEquals(defaults.getValue(Prefs.Keys.AGENT_AUTO_COMPACTION_ENABLED), config.autoCompactionEnabled)
            assertEquals(defaults.getValue(Prefs.Keys.AGENT_SUBAGENT_ENABLED), config.subagentTools)
        }
    }

    private val legacyPayload = """
        {
          "baseUrl": "https://legacy.invalid/v1",
          "apiKey": "dummy-legacy",
          "model": "legacy-model",
          "systemPrompt": "Legacy prompt"
        }
    """.trimIndent()
}
