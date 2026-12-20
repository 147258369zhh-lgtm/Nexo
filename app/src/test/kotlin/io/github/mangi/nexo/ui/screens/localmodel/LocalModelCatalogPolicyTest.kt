package io.github.mangi.nexo.ui.screens.localmodel

import io.github.mangi.nexo.application.localmodel.isPresetRecommendedForDevice
import io.github.mangi.nexo.data.repository.LocalModelFormat
import io.github.mangi.nexo.data.repository.LocalModelPreset
import io.github.mangi.nexo.data.repository.LocalModelRecord
import io.github.zhh_lgtm.nexo.ui.providers.LocalCatalogKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalModelCatalogPolicyTest {
    @Test
    fun visionModelKeepsOnePrimaryKindButAppearsInBothApplicableFilters() {
        val preset = LocalModelPreset.Qwen25Small.copy(inputModalities = listOf("text", "image"), outputModalities = listOf("text"))
        val record = LocalModelRecord(
            id = preset.id, displayName = "Vision", fileName = "vision.gguf", format = LocalModelFormat.GGUF,
            sizeBytes = 1L, sha256 = "fixture", inputModalities = preset.inputModalities, outputModalities = preset.outputModalities,
        )
        assertEquals(LocalCatalogKind.VISION, localPresetType(preset))
        assertEquals(localPresetType(preset), localModelType(record))
        assertEquals(setOf(LocalCatalogKind.TEXT, LocalCatalogKind.VISION), LocalCatalogKind.entries.filter { localModelMatchesType(record, it) }.toSet())
    }

    @Test
    fun deviceSpecificArtifactCanBeRecommendedEvenWithoutRamTelemetry() {
        val preset = LocalModelPreset.Qwen25Small.copy(url = "https://example.com/model-sm8650.litertlm")
        assertTrue(isPresetRecommendedForDevice(preset, 0L, "SM8650-AB"))
        assertFalse(isPresetRecommendedForDevice(preset, 0L, "SM8550"))
    }

    @Test
    fun fourBRecommendationStartsAtFourteenGiB() {
        val threshold = 14L * 1024 * 1024 * 1024
        assertFalse(isPresetRecommendedForDevice(LocalModelPreset.Qwen3FourB, threshold - 1L, null))
        assertTrue(isPresetRecommendedForDevice(LocalModelPreset.Qwen3FourB, threshold, null))
    }
}
