package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.ProviderAuthModes
import io.github.mangi.nexo.data.model.ProviderSetting
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import io.github.mangi.nexo.data.model.isChatModel
import java.util.UUID

/** Local row IDs are global across providers, unlike remote model names. */
fun newProviderModels(existing: List<Model>, requestedIds: List<String>): List<Model> {
    val known = existing.mapTo(mutableSetOf()) { it.modelId.normalizedModelId() }
    val rows = existing.mapTo(mutableSetOf()) { it.id }
    val next = (existing.maxOfOrNull { it.sortOrder } ?: -1) + 1
    return buildList {
        for (raw in requestedIds) {
            val wire = raw.trim()
            if (wire.isEmpty() || wire in rows || !known.add(wire.normalizedModelId())) continue
            add(Model(id = UUID.randomUUID().toString(), modelId = wire, displayName = wire, sortOrder = next + size))
        }
    }
}

/** A row ID takes precedence over a coincidentally identical API model name. */
internal fun selectedModelRows(existing: List<Model>, requested: Set<String>): Set<String> {
    val rows = existing.mapTo(mutableSetOf()) { it.id }
    val selected = mutableSetOf<String>()
    val names = mutableSetOf<String>()
    for (raw in requested) {
        val key = raw.trim()
        if (raw in rows) selected += raw
        else if (key in rows) selected += key
        else if (key.isNotEmpty()) names += key.normalizedModelId()
    }
    existing.filter { it.modelId.normalizedModelId() in names }.mapTo(selected) { it.id }
    return selected
}

internal fun mergeDiscoveredModels(
    current: List<Model>,
    remote: List<Model>,
    requestedEnable: Set<String>,
    maxAutoEnable: Int,
): List<Model> {
    val known = current.mapTo(mutableSetOf()) { it.modelId.normalizedModelId() }
    var enabled = current.count { it.isEnabled }
    fun requested(model: Model) = model.modelId in requestedEnable || model.displayName in requestedEnable
    val merged = current.mapTo(mutableListOf()) { if (requested(it)) it.copy(isEnabled = true) else it }
    var next = (current.maxOfOrNull { it.sortOrder } ?: -1) + 1
    for (model in remote) {
        if (model.modelId.isBlank() || !known.add(model.modelId.normalizedModelId())) continue
        val enable = if (requestedEnable.isNotEmpty()) requested(model) else enabled < maxAutoEnable && model.isChatModel()
        if (enable) enabled++
        merged += model.copy(id = UUID.randomUUID().toString(), isEnabled = enable, sortOrder = next++)
    }
    return merged
}

/** Steward can replace a key explicitly, but cannot move stored secrets to a different origin.
 * Check the latest model overrides under the same mutation lock as the provider update. */
internal fun requireSafeConnectionUpdate(current: ProviderSetting, updated: ProviderSetting) {
    if (current.baseUrl == updated.baseUrl) return
    val before = current.baseUrl.toHttpUrlOrNull()
    val after = requireNotNull(updated.baseUrl.toHttpUrlOrNull()) { "Base URL 格式无效" }
    require(after.username.isEmpty() && after.password.isEmpty()) { "服务商地址不能包含凭据" }
    if (before != null && before.scheme == after.scheme && before.host == after.host && before.port == after.port) return
    val carriesPrivateValues = current.customHeaders.isNotEmpty() || current.customBody.isNotEmpty() ||
        !current.systemPrompt.isNullOrBlank() || current.models.any {
            it.customHeaders.isNotEmpty() || it.customBody.isNotEmpty() || it.upstreamAccountPins.isNotEmpty()
        }
    require(current.authMode == ProviderAuthModes.API_KEY && !carriesPrivateValues &&
        (current.apiKey.isBlank() || current.apiKey.trim() != updated.apiKey.trim())) {
        "不能将已有凭据或私有配置转移至其他服务商地址，请新建连接"
    }
}
