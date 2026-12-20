package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.data.model.ModelCandidateSettings
import io.github.mangi.nexo.data.model.ModelRoleSettings
import org.json.JSONArray
import org.json.JSONObject

internal fun candidateSettingsPayload(settings: ModelCandidateSettings): JSONObject {
    val normalized = settings.copy(globalOrder = true).normalized()
    val candidates = JSONArray().also { array ->
        normalized.candidates.forEach { candidate ->
            array.put(JSONObject()
                .put("providerId", candidate.providerId)
                .put("modelId", candidate.modelId)
                .put("enabled", candidate.enabled)
                .put("purpose", candidate.purpose.name)
                .put("requiredTools", candidate.requiredTools)
                .put("requiredVision", candidate.requiredVision)
                .put("minimumContextWindow", candidate.minimumContextWindow ?: JSONObject.NULL)
                .put("priority", candidate.priority))
        }
    }
    return JSONObject().put("enabled", normalized.enabled).put("globalOrder", true).put("candidates", candidates)
}

internal fun roleSettingsPayload(settings: ModelRoleSettings): JSONObject =
    JSONObject()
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
        .put("notebookProviderId", settings.notebookProviderId ?: JSONObject.NULL)
        .put("notebookModelId", settings.notebookModelId ?: JSONObject.NULL)
        .put("appManagerProviderId", settings.appManagerProviderId ?: JSONObject.NULL)
        .put("appManagerModelId", settings.appManagerModelId ?: JSONObject.NULL)
        .put("floatingAssistantProviderId", settings.floatingAssistantProviderId ?: JSONObject.NULL)
        .put("floatingAssistantModelId", settings.floatingAssistantModelId ?: JSONObject.NULL)
        .put("floatingAssistantEffort", settings.floatingAssistantEffort ?: JSONObject.NULL)
        .put("visionFallbackProviderId", settings.visionFallbackProviderId ?: JSONObject.NULL)
        .put("visionFallbackModelId", settings.visionFallbackModelId ?: JSONObject.NULL)
        .put("localVoiceModelId", settings.localVoiceModelId ?: JSONObject.NULL)
