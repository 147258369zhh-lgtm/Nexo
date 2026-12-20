package io.github.mangi.nexo.agent.memory

import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.data.model.ModelRoleSettings
import io.github.mangi.nexo.data.model.ProviderSetting

suspend fun resolveMemoryExtractionModelLabel(
    roles: ModelRoleSettings,
    providers: List<ProviderSetting>,
    resolve: suspend () -> ModelConfig?,
): String {
    val config = runCatching { resolve() }.getOrNull()
        ?: return "未配置"
    val provider = providers.firstOrNull { it.id == config.providerId }
    val model = provider?.models?.firstOrNull { it.modelId == config.model || it.id == config.model }
    val modelName = model?.displayName?.ifBlank { model.modelId } ?: config.model.ifBlank { "默认模型" }
    val roleHint = when {
        !roles.memoryModelId.isNullOrBlank() -> "专属"
        !roles.auxiliaryModelId.isNullOrBlank() -> "辅助"
        else -> "主模型"
    }
    return "$modelName · $roleHint"
}
