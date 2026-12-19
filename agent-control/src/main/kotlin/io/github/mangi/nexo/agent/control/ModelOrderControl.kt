package io.github.mangi.nexo.agent.control

import io.github.mangi.nexo.data.datastore.ModelOrderSnapshot
import io.github.mangi.nexo.data.datastore.SettingsStorage
import io.github.mangi.nexo.data.model.ModelCandidateBinding
import io.github.mangi.nexo.data.model.ModelCandidatePurpose
import io.github.mangi.nexo.data.model.ModelCandidateSettings
import org.json.JSONArray
import org.json.JSONObject

internal fun ModelCandidateSettings.toJson(): JSONObject = JSONObject()
    .put("globalOrder", globalOrder)
    .put("enabled", enabled)
    .put("candidates", JSONArray().also { array ->
        candidates.forEach { candidate ->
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
    })

internal fun JSONObject.toModelCandidateSettings(): ModelCandidateSettings {
    val candidates = optJSONArray("candidates") ?: JSONArray()
    return ModelCandidateSettings(
        enabled = optBoolean("enabled", false),
        globalOrder = optBoolean("globalOrder", false),
        candidates = (0 until candidates.length()).mapNotNull { index ->
            val candidate = candidates.optJSONObject(index) ?: return@mapNotNull null
            ModelCandidateBinding(
                providerId = candidate.optString("providerId"),
                modelId = candidate.optString("modelId"),
                enabled = candidate.optBoolean("enabled", true),
                purpose = runCatching {
                    ModelCandidatePurpose.valueOf(candidate.optString("purpose").trim().uppercase())
                }.getOrDefault(ModelCandidatePurpose.CHAT),
                requiredTools = candidate.optBoolean("requiredTools", false),
                requiredVision = candidate.optBoolean("requiredVision", false),
                minimumContextWindow = (candidate.opt("minimumContextWindow") as? Number)?.toInt()
                    ?: candidate.optString("minimumContextWindow").toIntOrNull(),
                priority = candidate.optInt("priority", 0),
            ).normalized()
        },
    ).normalized()
}

/** Older receipts contain only the order. Record the selection separately when the head cannot reconstruct it. */
internal fun ModelOrderSnapshot.auditJson(): JSONObject = order.toJson().apply {
    if (remembered.isNotEmpty()) {
        put("providerSelections", JSONArray().also { values ->
            remembered.toSortedMap().forEach { (id, model) ->
                values.put(JSONObject().put("providerId", id).put("modelId", model ?: JSONObject.NULL))
            }
        })
    }
    val first = order.candidates.firstOrNull { it.enabled }
    if (first?.providerId != selectedProviderId || first?.modelId != selectedModelId) {
        put("selectedProviderId", selectedProviderId ?: JSONObject.NULL)
        put("selectedModelId", selectedModelId ?: JSONObject.NULL)
    }
}

internal suspend fun SettingsStorage.prepareRestore(before: JSONObject): PreparedControlMutation {
    // Legacy receipts have no per-provider history. Leave those unrelated keys untouched.
    val memory = before.optJSONArray("providerSelections")?.let { values ->
        (0 until values.length()).associate { index ->
            val selection = values.getJSONObject(index)
            selection.getString("providerId") to (selection.opt("modelId") as? String)
        }
    }.orEmpty()
    val observed = modelOrderSnapshot(memory.keys)
    check(before.has("candidates")) { "旧快照缺少可恢复的模型顺序" }
    val order = before.toModelCandidateSettings()
    val first = order.candidates.firstOrNull { it.enabled }
    fun selection(key: String, fallback: String?): String? =
        if (before.has(key)) before.opt(key) as? String else fallback
    return PreparedControlMutation(observed.auditJson()) {
        val restored = checkNotNull(commitModelOrder(
            observed, order,
            selection("selectedProviderId", first?.providerId),
            selection("selectedModelId", first?.modelId),
            restoreMemory = memory,
        )) { "SETTINGS_CHANGED_SINCE_AUDIT" }
        ControlCommit(order.toJson().put("rolledBack", true), restored.auditJson())
    }
}
