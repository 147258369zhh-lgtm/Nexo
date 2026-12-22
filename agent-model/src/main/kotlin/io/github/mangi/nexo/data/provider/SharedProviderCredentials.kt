package io.github.mangi.nexo.data.provider

import io.github.mangi.nexo.data.model.GeminiEndpointMode
import io.github.mangi.nexo.data.model.GeminiProviderSetting
import io.github.mangi.nexo.data.model.ProviderAuthModes
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.model.ProviderSourceTypes
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import io.github.mangi.nexo.data.model.OpenAiCompatibleProviderSetting

/** Effective keys only, never copies into settings. New implicit bindings are limited to known HTTPS endpoints. */
object SharedProviderCredentials {
    fun realtimeSource(provider: ProviderSetting): String? {
        // The display catalog deliberately strips credentials. Validate the actual key only at call time.
        if (!provider.isEnabled || provider.authMode != ProviderAuthModes.API_KEY) return null
        val source = ProviderSourceRegistry.resolve(provider)
        val (host, paths) = when (source) {
            ProviderSourceTypes.OPENAI -> {
                if (provider !is OpenAiCompatibleProviderSetting) return null
                "api.openai.com" to setOf("/", "/v1")
            }
            ProviderSourceTypes.GEMINI -> {
                if (provider !is GeminiProviderSetting || provider.geminiEndpointMode != GeminiEndpointMode.AI_STUDIO) return null
                "generativelanguage.googleapis.com" to setOf("/", "/v1beta")
            }
            else -> return null
        }
        return source.takeIf { matches(provider.baseUrl, host, paths) }
    }

    fun realtimeKey(provider: ProviderSetting, expectedSource: String): String? {
        if (realtimeSource(provider) != expectedSource || provider.apiKey.any(Char::isISOControl)) return null
        return provider.apiKey.trim().takeIf { it.isNotEmpty() && '*' !in it && it.none(Char::isWhitespace) }
    }

    fun accountScope(providers: List<ProviderSetting>, accountId: String?): List<ProviderSetting> =
        if (accountId == null) providers else providers.filter { it.id == accountId }

    fun deepSeek(target: String, providers: List<ProviderSetting>): String? = select(
        target, providers, ProviderSourceTypes.DEEPSEEK, "api.deepseek.com", setOf("/", "/v1"), setOf("/", "/v1"),
    )

    fun geminiSpeech(target: String, providers: List<ProviderSetting>): String? = select(
        target, providers, ProviderSourceTypes.GEMINI, "generativelanguage.googleapis.com", setOf("/"), setOf("/", "/v1beta"),
    ) { it is GeminiProviderSetting && it.geminiEndpointMode == GeminiEndpointMode.AI_STUDIO }

    fun bailianCloud(target: String, providers: List<ProviderSetting>): String? = select(
        target, providers, ProviderSourceTypes.BAILIAN, "dashscope.aliyuncs.com", setOf("/"), setOf("/compatible-mode/v1"),
    )

    fun bailianSpeech(target: String, providers: List<ProviderSetting>): String? {
        val host = sameKnownHost(target, setOf("dashscope.aliyuncs.com", "dashscope-intl.aliyuncs.com")) ?: return null
        return select(target, providers, ProviderSourceTypes.BAILIAN, host, setOf("/"), setOf("/compatible-mode/v1"))
    }

    fun mimoSpeech(providers: List<ProviderSetting>): String? = select(
        "https://api.xiaomimimo.com/v1", providers, ProviderSourceTypes.MIMO, "api.xiaomimimo.com", setOf("/v1"), setOf("/v1"),
    )

    private fun sameKnownHost(target: String, hosts: Set<String>): String? =
        target.trim().toHttpUrlOrNull()?.host?.takeIf(hosts::contains)

    private fun select(
        target: String,
        providers: List<ProviderSetting>,
        sourceType: String,
        host: String,
        targetPaths: Set<String>,
        providerPaths: Set<String>,
        eligible: (ProviderSetting) -> Boolean = { true },
    ): String? {
        if (!matches(target, host, targetPaths)) return null
        // Do not silently pick an account. Multiple configured matches need an explicit binding.
        return providers.singleOrNull {
            it.isEnabled && it.authMode == ProviderAuthModes.API_KEY &&
                it.apiKey.isNotBlank() && it.apiKey.none(Char::isISOControl) &&
                ProviderSourceRegistry.resolve(it) == sourceType && eligible(it) &&
                matches(it.baseUrl, host, providerPaths)
        }?.apiKey?.trim()
    }

    private fun matches(value: String, host: String, paths: Set<String>): Boolean {
        val raw = value.trim()
        if (raw.any { it.isISOControl() || it == '\\' } || '@' in raw || '%' in raw) return false
        val url = raw.toHttpUrlOrNull() ?: return false
        return url.isHttps && url.port == 443 && url.host == host && url.username.isEmpty() &&
            url.password.isEmpty() && url.query == null && url.fragment == null &&
            url.encodedPath.trimEnd('/').ifEmpty { "/" } in paths
    }
}
