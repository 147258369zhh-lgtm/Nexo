package io.github.zhh_lgtm.nexo.application.api

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelCandidateSettingsTest {
    @Test
    fun bindingNormalizationRetainsExistingBoundsAndInvalidEntryRules() {
        val normalized = ModelCandidateBinding(
            providerId = " provider ",
            modelId = " model ",
            minimumContextWindow = Int.MAX_VALUE,
            priority = Int.MAX_VALUE,
        ).normalized()

        assertEquals("provider", normalized?.providerId)
        assertEquals("model", normalized?.modelId)
        assertEquals(ModelCandidateBinding.MAX_CONTEXT_WINDOW, normalized?.minimumContextWindow)
        assertEquals(10_000, normalized?.priority)
        assertEquals(null, ModelCandidateBinding(providerId = "provider").normalized())
        assertEquals(null, ModelCandidateBinding(providerId = "p".repeat(129), modelId = "m").normalized())
    }

    @Test
    fun globalOrderNormalizationEnablesThePoolDeduplicatesAndReindexes() {
        val settings = ModelCandidateSettings(
            enabled = false,
            globalOrder = true,
            candidates = listOf(
                ModelCandidateBinding("p", "first", purpose = ModelCandidatePurpose.CHAT, priority = 8),
                ModelCandidateBinding("p", "first", purpose = ModelCandidatePurpose.MEETING, priority = 9),
                ModelCandidateBinding("q", "second", purpose = ModelCandidatePurpose.AUTOMATION, priority = 3),
            ),
        ).normalized()

        assertTrue(settings.enabled)
        assertEquals(listOf("first", "second"), settings.candidates.map { it.modelId })
        assertTrue(settings.candidates.all { it.purpose == ModelCandidatePurpose.ALL })
        assertEquals(listOf(0, 1), settings.candidates.map { it.priority })
        assertFalse(ModelCandidateSettings(enabled = false).normalized().enabled)
    }

    @Test
    fun serializationKeepsExistingEnumWireNamesAndFieldNames() {
        val value = ModelCandidateSettings(
            enabled = true,
            candidates = listOf(
                ModelCandidateBinding(
                    providerId = "provider",
                    modelId = "model",
                    purpose = ModelCandidatePurpose.SUBAGENT,
                    requiredTools = true,
                    minimumContextWindow = 32_000,
                    priority = 2,
                ),
            ),
        )

        val encoded = Json.encodeToString(ModelCandidateSettings.serializer(), value)
        assertTrue(encoded.contains("\"purpose\":\"SUBAGENT\""))
        assertTrue(encoded.contains("\"providerId\":\"provider\""))
        assertEquals(value, Json.decodeFromString(ModelCandidateSettings.serializer(), encoded))
    }
}
