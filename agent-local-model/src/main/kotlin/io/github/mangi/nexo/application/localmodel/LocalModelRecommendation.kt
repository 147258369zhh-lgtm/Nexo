package io.github.mangi.nexo.application.localmodel

import io.github.mangi.nexo.agent.model.NpuModelTargeting
import io.github.mangi.nexo.data.repository.LocalModelPreset

fun isPresetRecommendedForDevice(
    preset: LocalModelPreset,
    ramBytes: Long,
    deviceSoc: String?,
): Boolean {
    val gib = 1024L * 1024 * 1024
    val npuTarget = NpuModelTargeting.targetOf(preset.url)
    if (npuTarget != null && NpuModelTargeting.matches(npuTarget, deviceSoc)) return true
    if (ramBytes <= 0L) return false
    val size = preset.expectedSizeBytes ?: return false
    return when {
        ramBytes >= 14L * gib -> preset.id in setOf(
            LocalModelPreset.Gemma4E4B.id,
            LocalModelPreset.Qwen3FourB.id,
            LocalModelPreset.Gemma4E2B.id,
        )
        ramBytes >= 10L * gib -> preset.id in setOf(
            LocalModelPreset.Gemma4E2B.id,
            LocalModelPreset.Qwen3OnePointSevenB.id,
            LocalModelPreset.Qwen25ThreeB.id,
        )
        ramBytes >= 7L * gib -> size <= 1_400L * 1024 * 1024 && preset.id in setOf(
            LocalModelPreset.Gemma3OneBInt4.id,
            LocalModelPreset.Qwen3OnePointSevenB.id,
            LocalModelPreset.Qwen25OnePointFiveB.id,
        )
        else -> size <= 600L * 1024 * 1024
    }
}
