package io.github.mangi.nexo.application.model

import io.github.mangi.nexo.data.model.CatalogCapability
import io.github.mangi.nexo.data.repository.ModelHealthRecord
import java.text.DateFormat
import java.util.Date

private const val HEALTH_FRESHNESS_MS = 24L * 60 * 60 * 1000

fun healthIsStale(checkedAt: Long, now: Long = System.currentTimeMillis()): Boolean =
    checkedAt > now || now - checkedAt >= HEALTH_FRESHNESS_MS

fun healthCheckedAt(checkedAt: Long): String =
    DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(checkedAt))

fun modelHealthLabel(health: ModelHealthRecord?, now: Long = System.currentTimeMillis()): String = when {
    health == null -> "未验证"
    healthIsStale(health.checkedAt, now) -> if (health.verified) "曾验证文本 · 已过期" else "曾检测失败 · 已过期"
    health.verified -> "基础文本已验证"
    else -> "检测失败"
}

fun modelCatalogDetails(
    source: String,
    capabilities: List<CatalogCapability>,
    status: String,
    selectionIssue: String?,
): String = buildList {
    selectionIssue?.let(::add)
    add(source)
    add(status)
    if (capabilities.isEmpty()) add("能力未标注") else capabilities.forEach { add(it.label) }
}.joinToString(" · ")

private val MODEL_ID_ROUTING_PREFIXES = listOf("auto/", "models/")
private val MODEL_ID_SEPARATORS = Regex("[\\s\\-_.:]+")

/**
 * Returns `false` when [displayName] and [modelId] normalize to the same identifier after
 * lowercasing, stripping common routing prefixes (`auto/`, `models/`), and stripping separators
 * (whitespace, hyphens, underscores, dots, colons) — preventing duplicate model-name subtitles.
 */
fun shouldShowModelIdSubtitle(displayName: String, modelId: String): Boolean {
    val rawId = modelId.trim()
    if (rawId.isEmpty()) return false
    val normalizedName = normalizeModelIdentity(displayName)
    if (normalizedName.isEmpty()) return true
    return normalizedName != normalizeModelIdentity(rawId)
}

private fun normalizeModelIdentity(raw: String): String {
    var value = raw.trim().lowercase()
    var stripped = true
    while (stripped) {
        stripped = false
        for (prefix in MODEL_ID_ROUTING_PREFIXES) {
            if (value.startsWith(prefix)) {
                value = value.removePrefix(prefix)
                stripped = true
            }
        }
    }
    return value.replace(MODEL_ID_SEPARATORS, "")
}

fun modelChannelPrefix(displayName: String, modelId: String): String? {
    val rawId = modelId.trim()
    if ('/' !in rawId) return null
    val prefix = rawId.substringBeforeLast('/').trim()
    val leaf = rawId.substringAfterLast('/').trim()
    if (prefix.isEmpty() || leaf.isEmpty()) return null
    if (normalizeModelIdentity(displayName) != normalizeModelIdentity(leaf)) return null
    val lowerPrefix = prefix.lowercase()
    if (lowerPrefix == "auto" || lowerPrefix == "models") return null
    return prefix
}

fun modelIdSubtitleText(displayName: String, modelId: String): String? {
    if (!shouldShowModelIdSubtitle(displayName, modelId)) return null
    if (modelChannelPrefix(displayName, modelId) != null) return null
    return modelId.trim()
}
