package io.github.mangi.nexo.agent.control

import io.github.mangi.nexo.storage.NexoMetricsDatabase
import android.content.Context
import io.github.mangi.nexo.agent.accessibility.AgentAccessibilityBridge
import io.github.mangi.nexo.agent.device.RootAccess
import io.github.mangi.nexo.agent.device.wirelessadb.WirelessAdbRuntime
import io.github.mangi.nexo.agent.runtime.AgentTokenPriceStore
import io.github.zhh_lgtm.nexo.metrics.CustomModelPriceRule
import io.github.mangi.nexo.agent.runtime.CustomPriceScheduleStore
import io.github.mangi.nexo.agent.terminal.TerminalRuntime
import io.github.mangi.nexo.data.model.AnthropicProviderSetting
import io.github.mangi.nexo.data.model.CustomProviderSetting
import io.github.mangi.nexo.data.model.GeminiProviderSetting
import io.github.mangi.nexo.data.model.OpenAiCompatibleProviderSetting
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.model.ProviderTypes
import io.github.mangi.nexo.data.datastore.SettingsDataStore
import io.github.mangi.nexo.data.repository.ModelRepository
import io.github.mangi.nexo.data.repository.ProviderCredentialRepository
import io.github.mangi.nexo.data.repository.newProviderModels
import io.github.mangi.nexo.data.provider.BuiltinProviders
import io.github.mangi.nexo.data.repository.LocalModelRepository
import io.github.mangi.nexo.data.repository.ProviderConnectionProbe
import io.github.mangi.nexo.data.repository.ProviderRepository
import io.github.mangi.nexo.data.repository.RuntimeConfigRepository
import io.github.mangi.nexo.data.repository.connectionHealthFailure
import io.github.zhh_lgtm.nexo.metrics.AgentTokenPrice
import java.net.URI
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Software Steward (软件管家) capabilities:
 * - Dynamic self-knowledge search & live app inspection (`nexo.guide.search`, `nexo.guide.inspect_app`)
 * - Controlled API provider onboarding, model fetching, health probing & default activation
 *   (`settings.provider.upsert_connection`, `settings.provider.fetch_models`, `settings.provider.probe_and_activate`)
 * - Controlled token pricing / free-tier / time-of-day schedule configuration (`settings.token_price.configure`)
 *
 * Strictly honors Option B approval policy and never exposes raw API keys in responses or audit logs.
 */
internal object StewardControlProvider : NexoControlProvider {
    override val providerId: String = "steward_suite"

    override fun capabilities(): List<NexoControlRegistration> = listOf(
        StewardGuideSearch.registration { query -> NexoAppControlRegistry.search(query) },
        guideInspectRegistration(),
        upsertProviderConnectionRegistration(),
        fetchProviderModelsRegistration(),
        probeAndActivateModelRegistration(
            ProviderRepository, ModelRepository, SettingsDataStore,
            ProviderCredentialRepository::binding, ProviderCredentialRepository::isCurrent,
            NexoControlPolicyAdapter::effectiveMode, ::connectionHealthFailure,
        ) { context, provider, model -> ProviderConnectionProbe.test(context, provider, model).map { it.message } },
        configureTokenPriceRegistration(),
    )

    private fun guideInspectRegistration(): NexoControlRegistration = NexoControlRegistration(
        info = NexoControlCapabilityInfo(
            id = "nexo.guide.inspect_app",
            title = "软件管家 · 应用全景状态体检",
            category = "软件管家",
            summary = "读取 Nexo 当前已配置服务商、激活默认模型、本地模型、权限状态、ADB/Linux 就绪度与计价覆盖（绝不暴露密钥）",
            danger = NexoControlDanger.SAFE,
            parameters = JSONObject().put("type", "object").put("properties", JSONObject()).put("additionalProperties", false),
            canRead = true,
        ),
        read = { context -> inspectAppSnapshot(context) },
        execute = { context, _ -> inspectAppSnapshot(context) },
    )

    private suspend fun inspectAppSnapshot(context: Context): JSONObject = withContext(Dispatchers.IO) {
        val providers = runCatching { ProviderRepository.allProviders() }.getOrDefault(emptyList())
        val selectedProvider = runCatching { RuntimeConfigRepository.selectedProvider() }.getOrNull()
        val currentConfig = runCatching { RuntimeConfigRepository.currentRuntimeConfig() }.getOrNull()
        val localCount = runCatching { LocalModelRepository.recordsForAbility().size }.getOrDefault(0)
        val priceCount = runCatching { NexoMetricsDatabase.get(context).dao().records().size }.getOrDefault(0)
        val adbReady = TerminalRuntime.nativeExecutable("libnexo_adb_exec.so") != null
        val prootReady = TerminalRuntime.nativeExecutable("libproot_exec.so") != null
        val wirelessAdb = runCatching { WirelessAdbRuntime.connectionSnapshot(context) }.getOrNull()

        JSONObject()
            .put("activeProviderId", selectedProvider?.id ?: JSONObject.NULL)
            .put("activeProviderName", selectedProvider?.name ?: JSONObject.NULL)
            .put("activeModelId", currentConfig?.model ?: JSONObject.NULL)
            .put("totalProviders", providers.size)
            .put("enabledProviders", providers.count { it.isEnabled })
            .put(
                "providers",
                JSONArray().apply {
                    providers.filter { it.isEnabled || it.apiKey.isNotBlank() }.take(20).forEach { p ->
                        put(
                            JSONObject()
                                .put("id", p.id)
                                .put("name", p.name)
                                .put("enabled", p.isEnabled)
                                .put("hasApiKey", p.apiKey.isNotBlank())
                                .put("modelCount", p.models.count { it.isEnabled })
                                .put("host", runCatching { URI(p.baseUrl).host }.getOrNull() ?: ""),
                        )
                    }
                },
            )
            .put("localModelCount", localCount)
            .put("retainedRunMetricCount", priceCount)
            .put(
                "environment",
                JSONObject()
                    .put("rootGranted", RootAccess.isGranted)
                    .put("accessibilityAvailable", runCatching { AgentAccessibilityBridge.isAvailable(context) }.getOrDefault(false))
                    .put("wirelessAdbPaired", wirelessAdb?.paired == true)
                    .put("wirelessAdbConnected", wirelessAdb?.connected == true)
                    .put("integratedAdbBinaryReady", adbReady)
                    .put("linuxProotReady", prootReady),
            )
            .put("totalRegisteredCapabilities", NexoAppControlRegistry.list().size)
    }

    private fun upsertProviderConnectionRegistration(): NexoControlRegistration = NexoControlRegistration(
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

            val allProviders = ProviderRepository.allProviders()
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
                ProviderRepository.updateConnection(matchedExisting, updated, requestedModels)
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
                ProviderRepository.addProvider(created)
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

    private fun fetchProviderModelsRegistration(): NexoControlRegistration = NexoControlRegistration(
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
            val provider = ProviderRepository.providerById(providerId)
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
            val catalogResult = ProviderConnectionProbe.testCatalog(context, provider)
            val catalog = catalogResult.getOrElse { failure ->
                throw NexoControlException("CATALOG_FETCH_FAILED", connectionHealthFailure(failure))
            }
            val (finalModels, addedCount) = ModelRepository.importCatalog(catalog, requestedEnable, maxAutoEnable)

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

    private fun configureTokenPriceRegistration(): NexoControlRegistration = NexoControlRegistration(
        info = NexoControlCapabilityInfo(
            id = "settings.token_price.configure",
            title = "软件管家 · 写入模型计价/免费/分时规则",
            category = "模型",
            summary = "写入指定模型的每百万 Token 价格，或一键设为免费 (¥0)，或配置峰谷分时计价规则",
            danger = NexoControlDanger.WRITE,
            parameters = JSONObject()
                .put("type", "object")
                .put(
                    "properties",
                    JSONObject()
                        .put("providerId", JSONObject().put("type", "string").put("minLength", 1).put("maxLength", 128))
                        .put("modelId", JSONObject().put("type", "string").put("minLength", 1).put("maxLength", 200))
                        .put("isFree", JSONObject().put("type", "boolean"))
                        .put("currency", JSONObject().put("type", "string").put("minLength", 3).put("maxLength", 3))
                        .put("input", JSONObject().put("type", "string").put("maxLength", 24))
                        .put("output", JSONObject().put("type", "string").put("maxLength", 24))
                        .put("cacheRead", JSONObject().put("type", "string").put("maxLength", 24))
                        .put("cacheWrite", JSONObject().put("type", "string").put("maxLength", 24))
                        .put("scheduleEnabled", JSONObject().put("type", "boolean"))
                        .put("timezoneId", JSONObject().put("type", "string").put("maxLength", 64))
                        .put("discountStartHour", JSONObject().put("type", "integer").put("minimum", 0).put("maximum", 23))
                        .put("discountEndHour", JSONObject().put("type", "integer").put("minimum", 0).put("maximum", 23))
                        .put("discountInput", JSONObject().put("type", "string").put("maxLength", 24))
                        .put("discountOutput", JSONObject().put("type", "string").put("maxLength", 24))
                        .put("discountCacheRead", JSONObject().put("type", "string").put("maxLength", 24)),
                )
                .put("required", JSONArray(listOf("providerId", "modelId")))
                .put("additionalProperties", false),
            canRead = false,
        ),
        execute = { context, args ->
            val providerId = args.getString("providerId").trim()
            val modelId = args.getString("modelId").trim()
            val isFree = args.optBoolean("isFree", false)
            val scheduleEnabled = args.optBoolean("scheduleEnabled", false) && !isFree
            val currency = args.optString("currency", if (isFree) "CNY" else "USD").trim().uppercase()
            val input = if (isFree) "0" else args.optString("input").trim()
            val output = if (isFree) "0" else args.optString("output").trim()
            val cacheRead = if (isFree) "0" else args.optString("cacheRead").trim()
            val cacheWrite = if (isFree) "0" else args.optString("cacheWrite").trim()
            val price = runCatching {
                AgentTokenPrice.create(
                    currency = currency,
                    input = input,
                    output = output,
                    cacheRead = cacheRead,
                    cacheWrite = cacheWrite,
                    revision = if (isFree) CustomModelPriceRule.FREE_REVISION else "steward:v1",
                )
            }.getOrElse {
                throw NexoControlException("INVALID_PRICE", "价格参数无效，请提供合法的币种和数字单价（每百万 Token）")
            }
            if (isFree || scheduleEnabled) {
                CustomPriceScheduleStore.save(
                    context,
                    CustomModelPriceRule(
                        providerId = providerId,
                        modelId = modelId,
                        isFree = isFree,
                        scheduleEnabled = scheduleEnabled,
                        currency = currency,
                        timezoneId = args.optString("timezoneId", "Asia/Shanghai").ifBlank { "Asia/Shanghai" },
                        discountStartHour = args.optInt("discountStartHour", 0).coerceIn(0, 23),
                        discountEndHour = args.optInt("discountEndHour", 8).coerceIn(0, 23),
                        standardInput = input,
                        standardOutput = output,
                        standardCacheRead = cacheRead,
                        standardCacheWrite = cacheWrite,
                        discountInput = args.optString("discountInput", input).trim(),
                        discountOutput = args.optString("discountOutput", output).trim(),
                        discountCacheRead = args.optString("discountCacheRead", cacheRead).trim(),
                    ),
                )
            } else {
                CustomPriceScheduleStore.remove(context, providerId, modelId)
            }
            AgentTokenPriceStore(context).save(providerId, modelId, price)
            JSONObject()
                .put("providerId", providerId)
                .put("modelId", modelId)
                .put("isFree", isFree)
                .put("scheduleEnabled", scheduleEnabled)
                .put("currency", price.currency)
                .put("input", price.input)
                .put("output", price.output)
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
