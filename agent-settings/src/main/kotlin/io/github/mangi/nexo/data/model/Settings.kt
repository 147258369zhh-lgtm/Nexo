package io.github.mangi.nexo.data.model

import io.github.zhh_lgtm.nexo.application.api.AppearanceSettings
import kotlinx.serialization.Serializable

@Serializable
data class Settings(
    val selectedProviderId: String? = null,
    val selectedModelId: String? = null,
    val memoryEnabled: Boolean = true,
    val appearance: AppearanceSettings = AppearanceSettings(),
)
