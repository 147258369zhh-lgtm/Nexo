package io.github.mangi.nexo.data.repository

import android.content.SharedPreferences
import io.github.mangi.nexo.agent.model.ModelConfig
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Legacy cleanup and replacement share the same lock so stale credentials cannot be restored. */
internal class RuntimeConfigSnapshotStore(private val key: String) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @Synchronized
    fun scrubLegacyHookSnapshot(prefs: SharedPreferences): Boolean = runCatching {
        if (!prefs.contains(key)) return@runCatching true
        val raw = runCatching { prefs.getString(key, null) }.getOrNull()
            ?: return@runCatching clearRuntimeConfig(prefs)
        val parsed = runCatching { json.decodeFromString<ModelConfig>(raw) }.getOrNull()
        val sanitized = parsed?.let(::runtimeConfigJson)
        when {
            sanitized == null -> clearRuntimeConfig(prefs)
            sanitized == raw -> true
            else -> prefs.edit().putString(key, sanitized).commit()
        }
    }.getOrDefault(false)

    fun runtimeConfigJson(config: ModelConfig): String =
        json.encodeToString(config.forHookSnapshot())

    @Synchronized
    fun writeRuntimeConfig(
        prefs: SharedPreferences,
        config: ModelConfig,
    ): Boolean =
        runCatching {
            prefs.edit()
                .putString(key, runtimeConfigJson(config))
                .commit()
        }.getOrDefault(false)

    @Synchronized
    fun clearRuntimeConfig(prefs: SharedPreferences): Boolean =
        runCatching {
            prefs.edit()
                .remove(key)
                .commit()
        }.getOrDefault(false)
}
