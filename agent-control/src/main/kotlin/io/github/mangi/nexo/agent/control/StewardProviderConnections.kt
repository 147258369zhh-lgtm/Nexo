package io.github.mangi.nexo.agent.control

import io.github.mangi.nexo.data.model.AnthropicProviderSetting
import io.github.mangi.nexo.data.model.CustomProviderSetting
import io.github.mangi.nexo.data.model.GeminiProviderSetting
import io.github.mangi.nexo.data.model.OpenAiCompatibleProviderSetting
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.model.ProviderTypes
import io.github.mangi.nexo.data.provider.BuiltinProviders
import io.github.mangi.nexo.data.repository.ProviderModelStore
import io.github.mangi.nexo.data.repository.ProviderProbe
import io.github.mangi.nexo.data.repository.ProviderStore
import io.github.mangi.nexo.data.repository.connectionHealthFailure
import io.github.mangi.nexo.data.repository.newProviderModels
import java.net.URI
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

internal class StewardProviderConnections(
    private val providers: ProviderStore<*>,
    private val models: ProviderModelStore,
    private val probe: ProviderProbe<*>,
) {
    fun upsertProviderConnectionRegistration(): NexoControlRegistration = NexoControlRegistration(
        info = NexoControlCapabilityInfo(
            id = "settings.provider.upsert_connection",
            title = "软件管家 · 创建或更新模型服务商连接",
            category = "模型",
            summary = "保存用户提供的 API Key 与 Base URL（自动识别 OpenAI/Anthropic/Gemini/DeepSeek/OpenRouter），加密落盘且审计自动脱敏",
            danger = NexoControlDanger.CONFIRM,
            parameters = JSONObject()
                .put("type", "object")
                .put(
                    "properties",
                    JSONObject()
                        .put("providerId", JSONObject().put("type", "string").put("maxLength", 128))
                        .put("name", JSONObject().put("type", "string").put("minLength", 1).put("maxLength", 100))
                        .put("baseUrl", JSONObject().put("type", "string").put("minLength", 8).put("maxLength", 512))
                        .put("apiKey", JSONObject().put("type", "string").put("minLength", 1).put("maxLength", 2048))
                        .put(
                            "protocol",
                            JSONObject()
                                .put("type", "string")
                                .put("enum", JSONArray(listOf("auto", "openai", "anthropic", "gemini", "custom"))),
                        )
                        .put("isEnabled", JSONObject().put("type", "boolean"))
                        .put(
                            "models",
                            JSONObject()
                                .put("type", "array")
                                .put("maxItems", 40)
                                .put("items", JSONObject().put("type", "string").put("minLength", 1).put("maxLength", 200)),
                        ),
                )
                .put("additionalProperties", false),
            canRead = false,
        ),
        execute = { _, args ->
            val requestedId = args.optString("providerId").trim()
            val requestedName = args.optString("name").trim()
            val requestedUrl = args.optString("baseUrl").trim()
            val requestedKey = args.optString("apiKey").trim()
            val requestedProtocol = args.optString("protocol", "auto").trim().lowercase()
            val requestedEnabled = if (args.has("isEnabled")) args.getBoolean("isEnabled") else true
            val requestedModels = buildList {
                val arr = args.optJSONArray("models")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        arr.optString(i).trim().takeIf { it.isNotEmpty() }?.let(::add)
                    }
                }
            }

            if (requestedUrl.isNotEmpty()) {
                val parsed = runCatching { URI(requestedUrl) }.getOrNull()
                    ?: throw NexoControlException("INVALID_BASE_URL", "Base URL 格式无效")
                val scheme = parsed.scheme?.lowercase().orEmpty()
                val host = parsed.host?.lowercase().orEmpty()
                val isLocal = host == "localhost" || host == "127.0.0.1" || host.startsWith("192.168.") || host.startsWith("10.")
                if (host.isBlank() || parsed.rawUserInfo != null || parsed.port > 65535 || parsed.port == 0) {
                    throw NexoControlException("INVALID_BASE_URL", "Base URL 格式无效")
                }
                if (scheme != "https" && !(scheme == "http" && isLocal)) {
                    throw NexoControlException("INSECURE_BASE_URL", "非局域网地址必须使用 HTTPS")
                }
            }

            val allProviders = providers.allProviders()
            val matchedExisting = when {
                requestedId.isNotEmpty() -> allProviders.firstOrNull { it.id == requestedId }
                requestedUrl.isNotEmpty() -> matchProviderByUrlOrPreset(allProviders, requestedUrl, requestedName)
                requestedName.isNotEmpty() -> allProviders.firstOrNull {
                    it.name.equals(requestedName, ignoreCase = true) || it.id.equals(requestedName, ignoreCase = true)
                }
                else -> inferProviderFromKeyPrefix(allProviders, requestedKey)
            }

            val saved: ProviderSetting = if (matchedExisting != null) {
                val updated = applyConnectionPatch(
                    existing = matchedExisting,
                    name = requestedName.ifEmpty { matchedExisting.name },
                    baseUrl = requestedUrl.ifEmpty { matchedExisting.baseUrl },
                    apiKey = requestedKey.ifEmpty { matchedExisting.apiKey },
                    isEnabled = requestedEnabled,
                )
                providers.updateConnection(matchedExisting, updated, requestedModels)
            } else {
                val effectiveProtocol = detectProtocol(requestedProtocol, requestedUrl, requestedKey)
                val effectiveUrl = requestedUrl.ifEmpty { defaultBaseUrlFor(effectiveProtocol, requestedKey) }
                if (effectiveUrl.isBlank()) {
                    throw NexoControlException("MISSING_BASE_URL", "新建服务商需要提供 baseUrl 或指定已知平台")
                }
                val newId = requestedId.ifEmpty { "steward_${UUID.randomUUID().toString().take(8)}" }
                val newName = requestedName.ifEmpty { inferProviderDisplayName(effectiveUrl, effectiveProtocol) }
                val initialModels = newProviderModels(emptyList(), requestedModels)
                val created: ProviderSetting = when (effectiveProtocol) {
                    ProviderTypes.ANTHROPIC -> AnthropicProviderSetting(
                        id = newId,
                        name = newName,
                        baseUrl = effectiveUrl,
                        apiKey = requestedKey,
                        isEnabled = requestedEnabled,
                        models = initialModels,
                    )
                    ProviderTypes.GEMINI -> GeminiProviderSetting(
                        id = newId,
                        name = newName,
                        baseUrl = effectiveUrl,
                        apiKey = requestedKey,
                        isEnabled = requestedEnabled,
                        models = initialModels,
                    )
                    ProviderTypes.OPENAI_COMPATIBLE -> OpenAiCompatibleProviderSetting(
                        id = newId,
                        name = newName,
                        baseUrl = effectiveUrl,
                        apiKey = requestedKey,
                        isEnabled = requestedEnabled,
                        models = initialModels,
                    )
                    else -> CustomProviderSetting(
                        id = newId,
                        name = newName,
                        baseUrl = effectiveUrl,
                        apiKey = requestedKey,
                        isEnabled = requestedEnabled,
                        models = initialModels,
                    )
                }
                providers.addProvider(created)
            }

            JSONObject()
                .put("providerId", saved.id)
                .put("name", saved.name)
                .put("created", matchedExisting == null)
                .put("isEnabled", saved.isEnabled)
                .put("apiKeyConfigured", saved.apiKey.isNotBlank())
                .put("apiKeyPreview", maskApiKey(saved.apiKey))
                .put("host", runCatching { URI(saved.baseUrl).host }.getOrNull().orEmpty())
                .put("modelCount", saved.models.size)
                .put("nextStepHint", "可继续调用 settings.provider.fetch_models 拉取模型列表，再用 settings.provider.probe_and_activate 实测并激活默认模型。")
        },
    )

    fun fetchProviderModelsRegistration(): NexoControlRegistration = NexoControlRegistration(
        info = NexoControlCapabilityInfo(
            id = "settings.provider.fetch_models",
            title = "软件管家 · 拉取并导入服务商模型列表",
            category = "模型",
            summary = "调用服务商 /models 目录拉取最新模型并合并写入本地配置，支持按名称启用指定模型",
            danger = NexoControlDanger.WRITE,
            parameters = JSONObject()
                .put("type", "object")
                .put(
                    "properties",
                    JSONObject()
                        .put("providerId", JSONObject().put("type", "string").put("minLength", 1).put("maxLength", 128))
                        .put(
                            "enableModels",
                            JSONObject()
                                .put("type", "array")
                                .put("maxItems", 30)
                                .put("items", JSONObject().put("type", "string").put("minLength", 1).put("maxLength", 200)),
                        )
                        .put("maxAutoEnable", JSONObject().put("type", "integer").put("minimum", 0).put("maximum", 20)),
                )
                .put("required", JSONArray(listOf("providerId")))
                .put("additionalProperties", false),
            canRead = false,
        ),
        execute = { context, args ->
            val providerId = args.getString("providerId").trim()
            val provider = providers.providerById(providerId)
                ?: throw NexoControlException("PROVIDER_NOT_FOUND", "找不到服务商：$providerId")
            val requestedEnable = buildSet {
                val arr = args.optJSONArray("enableModels")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        arr.optString(i).trim().takeIf { it.isNotEmpty() }?.let(::add)
                    }
                }
            }
            val maxAutoEnable = args.optInt("maxAutoEnable", 6).coerceIn(0, 20)
            val catalogResult = probe.testCatalog(context, provider)
            val catalog = catalogResult.getOrElse { failure ->
                throw NexoControlException("CATALOG_FETCH_FAILED", connectionHealthFailure(failure))
            }
            val (finalModels, addedCount) = models.importCatalog(catalog, requestedEnable, maxAutoEnable)

            JSONObject()
                .put("providerId", providerId)
                .put("fetchedCount", catalog.models.size)
                .put("addedCount", addedCount)
                .put("enabledCount", finalModels.count { it.isEnabled })
                .put(
                    "sampleModels",
                    JSONArray().apply {
                        finalModels.sortedByDescending { it.isEnabled }.take(20).forEach { m ->
                            put(
                                JSONObject()
                                    .put("id", m.id)
                                    .put("modelId", m.modelId)
                                    .put("displayName", m.displayName)
                                    .put("enabled", m.isEnabled),
                            )
                        }
                    },
                )
        },
    )

    private fun matchProviderByUrlOrPreset(
        providers: List<ProviderSetting>,
        url: String,
        name: String,
    ): ProviderSetting? {
        val host = runCatching { URI(url).host?.lowercase() }.getOrNull().orEmpty()
        if (host.isEmpty()) return null
        return providers.firstOrNull {
            val existingHost = runCatching { URI(it.baseUrl).host?.lowercase() }.getOrNull().orEmpty()
            existingHost == host && (name.isEmpty() || it.name.equals(name, ignoreCase = true) || it.isBuiltIn)
        }
    }

    private fun inferProviderFromKeyPrefix(providers: List<ProviderSetting>, apiKey: String): ProviderSetting? = when {
        apiKey.startsWith("sk-ant-") -> providers.firstOrNull { it.id == BuiltinProviders.ANTHROPIC_ID || it is AnthropicProviderSetting }
        apiKey.startsWith("AIza") -> providers.firstOrNull { it.id == BuiltinProviders.GEMINI_ID || it is GeminiProviderSetting }
        apiKey.startsWith("sk-or-") -> providers.firstOrNull { it.baseUrl.contains("openrouter.ai", ignoreCase = true) }
        else -> null
    }

    private fun detectProtocol(requested: String, url: String, apiKey: String): String = when (requested) {
        "openai" -> ProviderTypes.OPENAI_COMPATIBLE
        "anthropic" -> ProviderTypes.ANTHROPIC
        "gemini" -> ProviderTypes.GEMINI
        "custom" -> ProviderTypes.CUSTOM
        else -> when {
            url.contains("anthropic.com", ignoreCase = true) || apiKey.startsWith("sk-ant-") -> ProviderTypes.ANTHROPIC
            url.contains("generativelanguage.googleapis.com", ignoreCase = true) || apiKey.startsWith("AIza") -> ProviderTypes.GEMINI
            else -> ProviderTypes.OPENAI_COMPATIBLE
        }
    }

    private fun defaultBaseUrlFor(protocol: String, apiKey: String): String = when {
        apiKey.startsWith("sk-or-") -> "https://openrouter.ai/api/v1"
        protocol == ProviderTypes.ANTHROPIC -> "https://api.anthropic.com/v1"
        protocol == ProviderTypes.GEMINI -> GeminiProviderSetting.DEFAULT_BASE_URL
        else -> "https://api.openai.com/v1"
    }

    private fun inferProviderDisplayName(url: String, protocol: String): String {
        val host = runCatching { URI(url).host?.lowercase() }.getOrNull().orEmpty()
        return when {
            host.contains("deepseek") -> "DeepSeek"
            host.contains("openrouter") -> "OpenRouter"
            host.contains("anthropic") -> "Anthropic"
            host.contains("googleapis") -> "Google Gemini"
            host.contains("openai.com") -> "OpenAI"
            host.contains("dashscope") -> "阿里云百炼"
            host.contains("siliconflow") -> "硅基流动"
            host.contains("bigmodel") -> "智谱 AI"
            host.contains("moonshot") -> "Moonshot"
            host.isNotBlank() -> host
            else -> protocol
        }
    }

    private fun applyConnectionPatch(
        existing: ProviderSetting,
        name: String,
        baseUrl: String,
        apiKey: String,
        isEnabled: Boolean,
    ): ProviderSetting = when (existing) {
        is OpenAiCompatibleProviderSetting -> existing.copy(name = name, baseUrl = baseUrl, apiKey = apiKey, isEnabled = isEnabled)
        is AnthropicProviderSetting -> existing.copy(name = name, baseUrl = baseUrl, apiKey = apiKey, isEnabled = isEnabled)
        is GeminiProviderSetting -> existing.copy(name = name, baseUrl = baseUrl, apiKey = apiKey, isEnabled = isEnabled)
        is CustomProviderSetting -> existing.copy(name = name, baseUrl = baseUrl, apiKey = apiKey, isEnabled = isEnabled)
    }

    private fun maskApiKey(key: String): String {
        if (key.isBlank()) return ""
        if (key.length <= 8) return "****"
        return key.take(4) + "****" + key.takeLast(4)
    }
}
