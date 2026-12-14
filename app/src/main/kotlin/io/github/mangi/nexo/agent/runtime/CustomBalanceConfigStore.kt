package io.github.mangi.nexo.agent.runtime

import android.content.Context
import io.github.mangi.nexo.data.model.ProviderEndpoint
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject

/**
 * Optional per-provider custom balance endpoint configuration for self-hosted or niche relays
 * whose balance API does not match built-in vendor adapters.
 */
internal data class CustomBalanceConfig(
    val url: String = "",
    val jsonPath: String = "",
    val token: String = "",
    val unit: String = "",
) {
    val isConfigured: Boolean get() = url.isNotBlank() && jsonPath.isNotBlank()
}

internal object CustomBalanceConfigStore {
    private const val PREF_NAME = "nexo_custom_balance_configs"
    private const val KEY_PREFIX = "cfg_"
    private const val MAX_PATH_DEPTH = 16

    fun get(context: Context, providerId: String): CustomBalanceConfig? {
        if (providerId.isBlank()) return null
        val raw = runCatching {
            context.applicationContext
                .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .getString(KEY_PREFIX + providerId, null)
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: return null
        return runCatching {
            val obj = JSONObject(raw)
            CustomBalanceConfig(
                url = obj.optString("url").trim(),
                jsonPath = obj.optString("jsonPath").trim(),
                token = obj.optString("token").trim(),
                unit = obj.optString("unit").trim(),
            ).takeIf { it.isConfigured }
        }.getOrNull()
    }

    fun hasConfig(context: Context?, providerId: String): Boolean =
        context != null && get(context, providerId) != null

    fun save(context: Context, providerId: String, config: CustomBalanceConfig) {
        if (providerId.isBlank()) return
        val prefs = context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        if (!config.isConfigured) {
            prefs.edit().remove(KEY_PREFIX + providerId).apply()
            return
        }
        val payload = JSONObject()
            .put("url", config.url.trim().take(1024))
            .put("jsonPath", config.jsonPath.trim().take(256))
            .put("token", config.token.trim().take(4096))
            .put("unit", config.unit.trim().take(32))
            .toString()
        prefs.edit().putString(KEY_PREFIX + providerId, payload).apply()
    }

    fun clear(context: Context, providerId: String) {
        if (providerId.isBlank()) return
        context.applicationContext
            .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_PREFIX + providerId)
            .apply()
    }

    fun isAllowedUrl(rawUrl: String, allowInsecureHttp: Boolean): Boolean {
        val trimmed = rawUrl.trim()
        val parsed = trimmed.toHttpUrlOrNull() ?: return false
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty() || parsed.fragment != null) return false
        if (parsed.isHttps) return true
        return allowInsecureHttp && ProviderEndpoint.isLocalOrPrivate(trimmed)
    }

    /**
     * Pure lightweight JSON dot/index path extractor (e.g. `data.available_balance`,
     * `$.balance_infos[0].total_balance`, `credits.remaining`).
     */
    fun extractJsonPath(root: Any?, rawPath: String): String? {
        if (root == null) return null
        val cleaned = rawPath.trim().removePrefix("$").removePrefix(".")
        if (cleaned.isEmpty()) return null
        val tokens = parsePathTokens(cleaned)
        if (tokens.isEmpty() || tokens.size > MAX_PATH_DEPTH) return null
        var current: Any? = root
        for (token in tokens) {
            current = when (token) {
                is PathToken.Key -> (current as? JSONObject)?.takeIf { it.has(token.name) && !it.isNull(token.name) }?.opt(token.name)
                is PathToken.Index -> (current as? JSONArray)?.takeIf { token.index in 0 until it.length() && !it.isNull(token.index) }?.opt(token.index)
            } ?: return null
        }
        return when (current) {
            is JSONObject, is JSONArray -> null
            is Number -> current.toString()
            is String -> current.trim().takeIf { it.isNotBlank() }
            is Boolean -> current.toString()
            else -> current.toString().trim().takeIf { it.isNotBlank() }
        }
    }

    private sealed interface PathToken {
        data class Key(val name: String) : PathToken
        data class Index(val index: Int) : PathToken
    }

    private fun parsePathTokens(path: String): List<PathToken> {
        val result = mutableListOf<PathToken>()
        val segments = path.split('.')
        for (segment in segments) {
            if (segment.isBlank()) continue
            var cursor = 0
            while (cursor < segment.length) {
                val bracketStart = segment.indexOf('[', cursor)
                if (bracketStart < 0) {
                    val key = segment.substring(cursor).trim()
                    if (key.isNotEmpty()) result += PathToken.Key(key)
                    break
                }
                if (bracketStart > cursor) {
                    val key = segment.substring(cursor, bracketStart).trim()
                    if (key.isNotEmpty()) result += PathToken.Key(key)
                }
                val bracketEnd = segment.indexOf(']', bracketStart + 1)
                if (bracketEnd < 0) return emptyList()
                val idx = segment.substring(bracketStart + 1, bracketEnd).trim().toIntOrNull()
                    ?.takeIf { it >= 0 } ?: return emptyList()
                result += PathToken.Index(idx)
                cursor = bracketEnd + 1
            }
        }
        return result
    }
}
