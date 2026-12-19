package io.github.mangi.nexo.agent.control

import io.github.mangi.nexo.application.model.ModelRoleRouter
import io.github.mangi.nexo.data.model.EntryTextModelRole
import io.github.mangi.nexo.data.model.ModelRoleSettings
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.model.enabledModel
import io.github.mangi.nexo.data.repository.LocalModelRecord
import org.json.JSONArray
import org.json.JSONObject

/**
 * Schema, serialization, and validation support for extended 5-role fields
 * (`visionFallbackProviderId`, `visionFallbackModelId`, `localVoiceModelId`) in `settings.model_roles`.
 */
internal object ModelRoleRoutingControlSupport {

    fun appendSchemaProperties(properties: JSONObject): JSONObject = properties
        .put("visionFallbackProviderId", nullableStringSchema())
        .put("visionFallbackModelId", nullableStringSchema())
        .put("localVoiceModelId", nullableStringSchema())

    fun toJson(settings: ModelRoleSettings): JSONObject = JSONObject()
        .put("auxiliaryProviderId", settings.auxiliaryProviderId ?: JSONObject.NULL)
        .put("auxiliaryModelId", settings.auxiliaryModelId ?: JSONObject.NULL)
        .put("compactionProviderId", settings.compactionProviderId ?: JSONObject.NULL)
        .put("compactionModelId", settings.compactionModelId ?: JSONObject.NULL)
        .put("memoryProviderId", settings.memoryProviderId ?: JSONObject.NULL)
        .put("memoryModelId", settings.memoryModelId ?: JSONObject.NULL)
        .put("learningProviderId", settings.learningProviderId ?: JSONObject.NULL)
        .put("learningModelId", settings.learningModelId ?: JSONObject.NULL)
        .put("transcriptProviderId", settings.transcriptProviderId ?: JSONObject.NULL)
        .put("transcriptModelId", settings.transcriptModelId ?: JSONObject.NULL)
        .put("promptOptimizationProviderId", settings.promptOptimizationProviderId ?: JSONObject.NULL)
        .put("promptOptimizationModelId", settings.promptOptimizationModelId ?: JSONObject.NULL)
        .put("longMessageOptimizationEnabled", settings.longMessageOptimizationEnabled)
        .put("longMessageOptimizationThreshold", settings.longMessageOptimizationThreshold)
        .put("floatingAssistantEffort", settings.floatingAssistantEffort ?: JSONObject.NULL)
        .put("visionFallbackProviderId", settings.visionFallbackProviderId ?: JSONObject.NULL)
        .put("visionFallbackModelId", settings.visionFallbackModelId ?: JSONObject.NULL)
        .put("localVoiceModelId", settings.localVoiceModelId ?: JSONObject.NULL)
        .apply {
            EntryTextModelRole.entries.forEach { role ->
                val binding = settings.entryBinding(role)
                put(role.providerKey, binding?.providerId ?: JSONObject.NULL)
                put(role.modelKey, binding?.modelId ?: JSONObject.NULL)
            }
        }

    fun fromJson(json: JSONObject): ModelRoleSettings = ModelRoleSettings(
        auxiliaryProviderId = json.optionalId("auxiliaryProviderId"),
        auxiliaryModelId = json.optionalId("auxiliaryModelId"),
        compactionProviderId = json.optionalId("compactionProviderId"),
        compactionModelId = json.optionalId("compactionModelId"),
        memoryProviderId = json.optionalId("memoryProviderId"),
        memoryModelId = json.optionalId("memoryModelId"),
        learningProviderId = json.optionalId("learningProviderId"),
        learningModelId = json.optionalId("learningModelId"),
        transcriptProviderId = json.optionalId("transcriptProviderId"),
        transcriptModelId = json.optionalId("transcriptModelId"),
        promptOptimizationProviderId = json.optionalId("promptOptimizationProviderId"),
        promptOptimizationModelId = json.optionalId("promptOptimizationModelId"),
        longMessageOptimizationEnabled = json.optBoolean("longMessageOptimizationEnabled", true),
        longMessageOptimizationThreshold = json.optInt(
            "longMessageOptimizationThreshold",
            ModelRoleSettings.DEFAULT_LONG_MESSAGE_THRESHOLD,
        ),
        notebookProviderId = json.optionalId(EntryTextModelRole.NOTEBOOK.providerKey),
        notebookModelId = json.optionalId(EntryTextModelRole.NOTEBOOK.modelKey),
        appManagerProviderId = json.optionalId(EntryTextModelRole.APP_MANAGER.providerKey),
        appManagerModelId = json.optionalId(EntryTextModelRole.APP_MANAGER.modelKey),
        floatingAssistantProviderId = json.optionalId(EntryTextModelRole.FLOATING_ASSISTANT.providerKey),
        floatingAssistantModelId = json.optionalId(EntryTextModelRole.FLOATING_ASSISTANT.modelKey),
        floatingAssistantEffort = json.optionalId("floatingAssistantEffort"),
        visionFallbackProviderId = json.optionalId("visionFallbackProviderId"),
        visionFallbackModelId = json.optionalId("visionFallbackModelId"),
        localVoiceModelId = json.optionalId("localVoiceModelId"),
    )

    fun validateExtendedRoles(
        settings: ModelRoleSettings,
        before: ModelRoleSettings,
        providers: List<ProviderSetting>,
        localModels: List<LocalModelRecord>,
    ) {
        val visionModelId = settings.visionFallbackModelId
        if (visionModelId != null &&
            (visionModelId != before.visionFallbackModelId ||
                settings.visionFallbackProviderId != before.visionFallbackProviderId)
        ) {
            val resolved = requireNotNull(
                providers.enabledModel(visionModelId, settings.visionFallbackProviderId),
            ) { "视觉补位模型不存在、已停用或不属于指定提供商" }
            require(resolved.model.supportsVision) { "视觉补位模型必须支持视觉输入" }
        }
        val voiceModelId = settings.localVoiceModelId
        if (voiceModelId != null && voiceModelId != before.localVoiceModelId && localModels.isNotEmpty()) {
            val record = requireNotNull(localModels.firstOrNull { it.id == voiceModelId }) {
                "本地语音模型不存在，请先安装语音模型"
            }
            require(ModelRoleRouter.isLocalSpeechRecord(record)) {
                "所选本地模型不是语音识别或语音合成模型"
            }
        }
    }

    private fun nullableStringSchema(): JSONObject =
        JSONObject().put("type", JSONArray().put("string").put("null"))

    private fun JSONObject.optionalId(name: String): String? =
        (opt(name) as? String)?.trim()?.takeIf(String::isNotEmpty)
}
