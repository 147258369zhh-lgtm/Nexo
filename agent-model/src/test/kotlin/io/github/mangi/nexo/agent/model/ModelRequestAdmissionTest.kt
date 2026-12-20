package io.github.mangi.nexo.agent.model

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class ModelRequestAdmissionTest {
    private val config = ModelConfig(
        baseUrl = "https://fixture.invalid", apiKey = "fixture", model = "fixture", systemPrompt = "",
        hostedWebSearchEnabled = true,
    )

    @Test fun compactionUsesExplicitClientBeforeMatchingTheConnection() {
        val main = Any()
        val explicit = Any()
        assertSame(explicit, config.compactionClient(main, config, explicit) { error("unexpected lookup") })
        assertSame(main, config.compactionClient(main, config.copy(systemPrompt = "other"), null) { error("lookup") })
        assertSame(explicit, config.compactionClient(main, config.copy(authMode = "other"), null) { explicit })
    }

    @Test fun missingCostOwnerFailsBeforeCheckingWebOrImages() {
        val failure = assertThrows(AgentModelFailure::class.java) {
            ModelRequestAdmission(config, true, { false }, true, { error("unexpected web query") }, null)
        }
        assertEquals("MODEL_COST_BUDGET_OWNER_REQUIRED", failure.code)
    }

    @Test fun deniedSearchSkipsBothFiltersAndImagesStillRequireSupport() {
        val admission = ModelRequestAdmission(config, false, { error("unexpected budget query") }, false, { false }) {
            error("unexpected policy filter")
        }
        assertFalse(admission.afterExtensions { error("unexpected extension") }.hostedWebSearchEnabled)
        val failure = assertThrows(AgentModelFailure::class.java) {
            ModelRequestAdmission(config.copy(supportsImageInput = false), false, { false }, true, { true }, null)
        }
        assertEquals("MODEL_IMAGE_INPUT_UNSUPPORTED", failure.code)
    }

    @Test fun extensionRechecksTheSameSearchSchemaAfterPreparation() {
        lateinit var seen: JSONArray
        val admission = ModelRequestAdmission(config, false, { false }, false, { true }) {
            seen = it
            it
        }
        assertEquals("web_search", seen.getJSONObject(0).getJSONObject("function").getString("name"))
        assertFalse(admission.afterExtensions { assertSame(seen, it); JSONArray() }.hostedWebSearchEnabled)
    }
}
