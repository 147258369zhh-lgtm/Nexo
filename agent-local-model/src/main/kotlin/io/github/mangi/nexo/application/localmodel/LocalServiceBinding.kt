package io.github.mangi.nexo.application.localmodel

import io.github.mangi.nexo.data.repository.LocalModelServiceDiscovery
import kotlinx.coroutines.CancellationException

val LocalServicePresets = listOf(
    "Ollama" to "http://127.0.0.1:11434/v1",
    "LM Studio" to "http://127.0.0.1:1234/v1",
    "llama.cpp" to "http://127.0.0.1:8080/v1",
)

internal suspend fun attachLocalService(
    displayName: String,
    discover: suspend (String) -> LocalModelServiceDiscovery,
    bind: suspend (endpoint: String, serverModelId: String) -> Unit,
): String {
    var lastFailure: Exception? = null
    for ((label, endpoint) in LocalServicePresets) {
        try {
            val discovery = discover(endpoint)
            if (discovery.modelIds.isEmpty()) continue
            val serverModelId = chooseLocalServerModelId(discovery.modelIds, displayName)
            bind(endpoint, serverModelId)
            return "$label · $serverModelId"
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            lastFailure = failure
        }
    }
    throw lastFailure ?: IllegalStateException("local service unavailable")
}

fun chooseLocalServerModelId(modelIds: List<String>, displayName: String): String {
    if (modelIds.isEmpty()) return ""
    val tokens = displayName.lowercase()
        .split(Regex("[^a-z0-9]+"))
        .filter { it.length >= 3 }
    val scores = modelIds.associateWith { id ->
        val lower = id.lowercase()
        tokens.count { token -> lower.contains(token) }
    }
    val best = scores.maxByOrNull { it.value }
    return if (best != null && best.value > 0) best.key else modelIds.first()
}
