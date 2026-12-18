package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.data.model.DedicatedMediaKind
import io.github.mangi.nexo.data.model.EmbeddedMagpieConnection
import io.github.mangi.nexo.data.model.usesEmbeddedMagpie
import io.github.mangi.nexo.data.model.usesMagpieGateway
import io.github.mangi.nexo.data.model.ProviderAuthException
import io.github.mangi.nexo.data.model.ProviderAuthModes
import io.github.mangi.nexo.data.model.ProviderCredentialBinding
import io.github.mangi.nexo.agent.cloud.OnlineImageGeneration
import io.github.mangi.nexo.agent.cloud.OnlineMusicGeneration
import io.github.mangi.nexo.agent.model.AgentHttpClient
import io.github.mangi.nexo.agent.model.ModelHttpTransport
import io.github.mangi.nexo.agent.model.AgentModelFailure
import io.github.mangi.nexo.agent.model.AuthorizedProviderHttp
import io.github.mangi.nexo.agent.model.ProviderRequestHeaders
import io.github.mangi.nexo.agent.model.ProviderUrls
import io.github.mangi.nexo.agent.runtime.AgentRunCancelledException
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.data.model.GeminiProviderSetting
import io.github.mangi.nexo.data.model.AnthropicProviderSetting
import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.ModelReasoningCapabilities
import io.github.mangi.nexo.data.model.ModelSource
import io.github.mangi.nexo.data.model.isDedicatedOpenAiImageModel
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.model.ProviderSourceTypes
import io.github.mangi.nexo.data.model.ReasoningEffort
import io.github.mangi.nexo.data.provider.OfficialModelCatalog
import io.github.mangi.nexo.data.provider.ProviderConnectionProfile
import io.github.mangi.nexo.data.provider.modelsUrl
import io.github.mangi.nexo.data.provider.GeminiModelCapabilities
import io.github.mangi.nexo.data.provider.ProviderSourceRegistry
import java.util.UUID
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

internal object RemoteModelFetcher {
    private const val MAX_CATALOG_BYTES = 4 * 1024 * 1024L
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun fetch(provider: ProviderSetting): Result<List<Model>> =
        fetchCatalog(provider).map(RemoteModelCatalog::models)

    suspend fun fetchCatalog(provider: ProviderSetting): Result<RemoteModelCatalog> {
        val client = if (provider.allowInsecureHttp) {
            AgentHttpClient.client
        } else {
            ModelHttpTransport.httpsOnly(AgentHttpClient.client.newBuilder()).build()
        }
        return fetchCatalog(provider, client, StoredCredentials)
    }

    internal suspend fun fetchCatalog(
        provider: ProviderSetting,
        client: OkHttpClient,
        credentials: Credentials,
    ): Result<RemoteModelCatalog> = withContext(Dispatchers.IO) {
        suspendCancellableCoroutine { continuation ->
            val controller = AgentRunController()
            continuation.invokeOnCancellation { controller.cancel() }
            try {
                controller.throwIfCancelled()
                if (provider.id.startsWith("plugin2_")) {
                    io.github.mangi.nexo.agent.plugin2.Plugin2Store.requireApprovedProvider(
                        io.github.mangi.nexo.data.datastore.SettingsDataStore.applicationContext(), provider.id, provider.baseUrl,
                    )
                }
                if (provider.id.startsWith("package-ai-")) {
                    error("旧插件模型服务商已移除，请切换至其他可用模型服务商")
                }
                if (provider.usesEmbeddedMagpie && (provider.authMode != ProviderAuthModes.API_KEY ||
                        !EmbeddedMagpieConnection.validEndpoint(provider.baseUrl) ||
                        !EmbeddedMagpieConnection.validKey(provider.apiKey.trim()) || provider.customHeaders.isNotEmpty())) {
                    error("内置网关目录需要公网 HTTPS API 地址和授权 API Key，不接受自定义请求头。")
                }
                val profile = ProviderConnectionProfile.forAuthMode(provider.authMode)
                val binding = profile?.let { credentials.binding(provider.id, provider.authMode) }
                val musicPresets = OnlineMusicGeneration.catalog(provider)
                val fetched = when {
                    provider.usesMagpieGateway -> OfficialModelCatalog.enrich(provider, fetchMagpieGatewayModels(controller))
                    musicPresets != null -> musicPresets
                    provider is GeminiProviderSetting && provider.geminiEndpointMode != "" ->
                        error("Vertex AI 请使用预设或手动添加模型 ID；验证请用「测试连接」。")
                    provider is GeminiProviderSetting -> {
                        val endpointClient = ModelHttpTransport.forEndpoint(client, provider.baseUrl, provider.allowInsecureHttp)
                        GeminiModelCatalog.fetch(
                            provider, controller, maxBytes = MAX_CATALOG_BYTES,
                        ) { request, maxBytes ->
                            executeJson(request, provider, controller, endpointClient, credentials, maxBytes)
                        }
                    }
                    profile == null && provider is AnthropicProviderSetting -> fetchAnthropic(provider, controller, client, credentials)
                    else -> fetchOpenAiCompatible(provider, controller, client, credentials)
                }
                val models = if (profile == ProviderConnectionProfile.OPENAI_CODEX) fetched else catalogModels(provider, fetched)
                controller.throwIfCancelled()
                if (binding != null && !credentials.isCurrent(binding)) {
                    throw ProviderAuthException("oauth_session_changed", "登录账号已变更，请重新拉取模型")
                }
                continuation.resume(Result.success(RemoteModelCatalog(models, provider, binding, publishedPresets = musicPresets != null)))
            } catch (cancelled: CancellationException) {
                continuation.cancel(cancelled)
            } catch (cancelled: AgentRunCancelledException) {
                continuation.cancel(CancellationException("模型目录读取已取消", cancelled))
            } catch (failure: Exception) {
                continuation.resume(Result.failure(failure))
            }
        }
    }

    internal interface Credentials {
        fun binding(providerId: String, authMode: String): ProviderCredentialBinding
        fun isCurrent(binding: ProviderCredentialBinding): Boolean
        fun accessToken(providerId: String, authMode: String, controller: AgentRunController, rejected: String?): String
    }

    private object StoredCredentials : Credentials {
        override fun binding(providerId: String, authMode: String) = ProviderCredentialRepository.binding(providerId, authMode)
        override fun isCurrent(binding: ProviderCredentialBinding) = ProviderCredentialRepository.isCurrent(binding)
        override fun accessToken(providerId: String, authMode: String, controller: AgentRunController, rejected: String?) =
            ProviderCredentialRepository.accessToken(providerId, authMode, controller, rejected)
    }

    internal fun parseOpenAiModels(body: String): List<Model> {
        val root = modelRoot(body)
        if (root.containsKey("data")) {
            val rows = root["data"]?.jsonArrayOrNull() ?: error("服务商模型目录缺少 data 列表")
            return rows.map { element ->
                element.jsonObjectOrNull()?.toModel(defaultOwnedBy = null)
                    ?: error("服务商模型目录包含无效模型项")
            }
        }
        // Some relays expose `models[].slug` or `models[].id` rather than `data[].id`.
        val rows = root["models"]?.jsonArrayOrNull() ?: error("服务商模型目录缺少 data 或 models 列表")
        val models = rows.mapNotNull { element ->
            val row = element.jsonObjectOrNull() ?: return@mapNotNull null
            val id = row.string("slug", "id")?.trim()?.takeIf { it.isNotBlank() && it.length <= 512 && it.none(Char::isISOControl) }
                ?: return@mapNotNull null
            JsonObject(row + ("id" to JsonPrimitive(id))).toModel(defaultOwnedBy = null)
        }
        require(rows.isEmpty() || models.isNotEmpty()) { "服务商模型目录包含无效模型项" }
        return models
    }

    internal fun parseCodexModels(body: String): List<Model> = CodexModelCatalog.parse(modelArray(body, "models"))

    internal fun parseGrokModels(body: String, onUnsupportedProtocols: (Int) -> Unit = {}): List<Model> =
        GrokModelCatalog.parse(
            entries = modelArray(body, "data"),
            decode = { requireNotNull(it.toModel(defaultOwnedBy = "xai")) },
            onUnsupportedProtocols = onUnsupportedProtocols,
        )

    internal fun parseAnthropicModels(body: String): List<Model> =
        modelArray(body, "data").map { element ->
            element.jsonObjectOrNull()?.toAnthropicModel()
                ?: error("Anthropic 模型目录包含无效模型项")
        }

    private fun modelArray(body: String, field: String): JsonArray =
        modelRoot(body)[field]?.jsonArrayOrNull() ?: error("服务商模型目录缺少 $field 列表")

    private fun modelRoot(body: String): JsonObject {
        val root = try {
            json.parseToJsonElement(body).jsonObjectOrNull()
        } catch (_: SerializationException) {
            error("服务商模型目录不是有效的 JSON")
        }
            ?: error("服务商模型目录格式无效")
        require(root["error"] == null || root["error"] == JsonNull) {
            "服务商返回了模型目录错误"
        }
        return root
    }

    private fun fetchMagpieGatewayModels(controller: AgentRunController): List<Model> {
        val session = io.github.mangi.nexo.agent.model.EmbeddedMagpieDaemon.ensureRunning()
        val httpClient = io.github.mangi.nexo.agent.model.EmbeddedMagpieDaemon.modelHttpClient(
            io.github.mangi.nexo.agent.model.ProviderRequestPurpose.CHAT,
            session,
        )
        val request = Request.Builder()
            .url(session.modelsUrl)
            .header("Authorization", "Bearer ${session.capability}")
            .header("Accept", "application/json")
            .get()
            .build()
        val call = httpClient.newCall(request)
        val binding = controller.register(call::cancel)
        val body = try {
            call.execute().use { response ->
                val text = response.body?.string().orEmpty()
                if (!response.isSuccessful) error("账号网关模型目录请求失败（HTTP ${response.code}）：${text.take(180)}")
                text
            }
        } finally {
            binding.close()
        }
        return parseOpenAiModels(body)
    }

    private fun fetchOpenAiCompatible(
        provider: ProviderSetting,
        controller: AgentRunController,
        client: OkHttpClient,
        credentials: Credentials,
    ): List<Model> {
        val profile = ProviderConnectionProfile.forAuthMode(provider.authMode)
        val baseUrl = profile?.baseUrl ?: provider.baseUrl
        val request = Request.Builder()
            .url(profile?.modelsUrl ?: ProviderUrls.openAiModelsUrl(baseUrl))
            .headers(
                okhttp3.Headers.Builder()
                    .add("Accept", "application/json")
                    .apply {
                        if (profile == null && provider.apiKey.isNotBlank()) {
                            add("Authorization", "Bearer ${provider.apiKey}")
                        }
                        ProviderRequestHeaders.mergeInto(
                            this, baseUrl, provider.customHeaders, authMode = provider.authMode,
                        )
                    }
                    .build()
            )
            .get()
            .build()
        val endpointClient = if (profile == null) ModelHttpTransport.forEndpoint(client, baseUrl, provider.allowInsecureHttp) else client
        val body = executeJson(request, provider, controller, endpointClient, credentials)
        return when (profile) {
            ProviderConnectionProfile.OPENAI_CODEX -> parseCodexModels(body)
            ProviderConnectionProfile.XAI_GROK -> OfficialModelCatalog.enrich(
                provider,
                parseGrokModels(body) { count ->
                    AndroidAgentLogger.info("Provider catalog skipped unsupported protocols: count=$count")
                },
            )
            else -> OfficialModelCatalog.enrich(provider, parseOpenAiModels(body))
        }
    }

    private fun fetchAnthropic(
        provider: AnthropicProviderSetting,
        controller: AgentRunController,
        client: OkHttpClient,
        credentials: Credentials,
    ): List<Model> {
        val request = Request.Builder()
            .url(ProviderUrls.anthropicModelsUrl(provider.baseUrl))
            .headers(
                okhttp3.Headers.Builder()
                    .add("Accept", "application/json")
                    .add("anthropic-version", provider.anthropicVersion)
                    .apply {
                        if (provider.apiKey.isNotBlank()) {
                            add("x-api-key", provider.apiKey)
                        }
                        ProviderRequestHeaders.mergeInto(this, provider.baseUrl, provider.customHeaders)
                    }
                    .build()
            )
            .get()
            .build()
        val endpointClient = ModelHttpTransport.forEndpoint(client, provider.baseUrl, provider.allowInsecureHttp)
        return OfficialModelCatalog.enrich(provider, executeJson(request, provider, controller, endpointClient, credentials).let(::parseAnthropicModels))
    }

    private fun executeJson(
        request: Request,
        provider: ProviderSetting,
        controller: AgentRunController,
        client: OkHttpClient,
        credentials: Credentials,
        maxBytes: Long = MAX_CATALOG_BYTES,
    ): String = AuthorizedProviderHttp.execute(
        client = client.newBuilder().callTimeout(20, java.util.concurrent.TimeUnit.SECONDS)
            .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false).build(),
        providerId = provider.id,
        authMode = provider.authMode,
        request = request,
        controller = controller,
        accessToken = credentials::accessToken,
    ) { response ->
        if (!response.isSuccessful) {
            throw AgentModelFailure.http(response.code, response.peekBody(16_384).string())
        }
        val body = response.peekBody(maxBytes + 1).bytes()
        require(body.size <= maxBytes) { "服务商模型目录超过大小限制" }
        body.toString(Charsets.UTF_8)
    }

    /**
     * 判断远端目录中的模型是否可用于 Agent 对话。
     *
     * OpenAI 兼容平台的 /models 会混入语音识别、语音合成、图像/视频生成、
     * embedding、rerank 等非对话模型（例如阿里百炼一次返回数百个）。这些模型
     * 无法参与 Agent 的文本工具调用循环。目录可保留已识别的媒体服务，但对话选择不使用它们。
     */
    internal fun isChatCapableModel(model: Model): Boolean {
        if (model.outputModalities.isNotEmpty() &&
            model.outputModalities.none { it.equals(Model.TEXT_MODALITY, ignoreCase = true) }
        ) {
            return false
        }
        val id = model.modelId.lowercase()
        return DedicatedMediaKind.fromId(id) == null && NON_CHAT_MODEL_ID_MARKERS.none { it in id }
    }

    internal fun catalogModels(provider: ProviderSetting, models: List<Model>): List<Model> {
        val source = ProviderSourceRegistry.resolve(provider)
        val openAiImages = OnlineImageGeneration.supportsOpenAiImageCatalog(provider)
        return models.mapNotNull { model ->
            val kind = DedicatedMediaKind.fromId(model.modelId)
            if (kind != null) return@mapNotNull model.copy(
                inputModalities = if (kind == DedicatedMediaKind.VIDEO &&
                    (model.modelId.contains("-i2v", ignoreCase = true) || model.modelId.contains("-ti2v", ignoreCase = true)))
                    (model.inputModalities + kind.input + Model.IMAGE_MODALITY).distinct() else kind.input,
                outputModalities = kind.output, toolCall = false, tryUnknownCapabilities = false,
            )
            // Keep explicit non-text media metadata even when the API offers no dedicated adapter.
            if (model.outputModalities.any { it.lowercase() in setOf("audio", "video", "music") } &&
                model.outputModalities.none { it.equals(Model.TEXT_MODALITY, true) }
            ) return@mapNotNull model.copy(toolCall = false, tryUnknownCapabilities = false)
            if (openAiImages) {
                when {
                    // These are dedicated Images API models, including manually mislabelled relay rows.
                    model.modelId.isDedicatedOpenAiImageModel() || isGenericDedicatedImageModel(model.modelId) ->
                        model.copy(outputModalities = listOf(Model.IMAGE_MODALITY), toolCall = false, tryUnknownCapabilities = false)
                    model.outputModalities.any { it.equals(Model.IMAGE_MODALITY, ignoreCase = true) } -> model
                    isChatCapableModel(model) -> model
                    else -> null
                }
            } else {
                val nativeImage = isProviderImageModel(provider, source, model.modelId) || isGenericDedicatedImageModel(model.modelId)
                when {
                    nativeImage && source != ProviderSourceTypes.GEMINI ->
                        model.copy(outputModalities = listOf(Model.IMAGE_MODALITY), toolCall = false, tryUnknownCapabilities = false)
                    nativeImage || isChatCapableModel(model) -> model
                    else -> null
                }
            }
        }
    }

    internal fun isProviderImageModel(provider: ProviderSetting, sourceType: String, modelId: String): Boolean {
        if (sourceType == ProviderSourceTypes.GEMINI) return GeminiModelCapabilities.supportsImageOutput(modelId)
        if (sourceType == ProviderSourceTypes.BAILIAN) return modelId in setOf("wan2.6-t2i", "wan2.6-image") || modelId.startsWith("qwen-image")
        if (provider.authMode != ProviderAuthModes.API_KEY) return false
        val url = provider.baseUrl.trim().toHttpUrlOrNull() ?: return false
        if (!url.isHttps || url.port != 443) return false
        return when (url.host) {
            "api.x.ai" -> modelId in setOf("grok-imagine-image", "grok-imagine-image-pro", "grok-imagine-image-2.0")
            "ark.cn-beijing.volces.com" -> modelId.startsWith("doubao-seedream-")
            "api.siliconflow.cn", "api.siliconflow.com" -> modelId in setOf("Qwen/Qwen-Image", "Qwen/Qwen-Image-Edit-2509",
                "Kwai-Kolors/Kolors", "black-forest-labs/FLUX.1-schnell")
            else -> false
        }
    }

    private fun isGenericDedicatedImageModel(modelId: String): Boolean {
        val id = modelId.trim().lowercase()
        return GENERIC_IMAGE_MODEL_MARKERS.any { marker ->
            id == marker || id.startsWith("$marker-") || id.startsWith("$marker.") ||
                id.contains("/$marker") || id.contains("-$marker")
        }
    }

    private val GENERIC_IMAGE_MODEL_MARKERS = listOf(
        "flux", "stable-diffusion", "sdxl", "sd3", "wanx", "hidream", "imagen",
        "midjourney", "ideogram", "recraft", "kolors", "qwen-image", "seedream", "dall-e",
    )

    private val NON_CHAT_MODEL_ID_MARKERS = listOf(
        // 语音识别
        "asr", "whisper", "paraformer", "sensevoice", "gummy",
        // 语音合成与声音模型
        "tts", "speech", "voice", "cosyvoice", "sambert",
        // 向量与排序
        "embedding", "rerank",
        // 图像生成与理解外的图像专用模型
        "image", "dall-e", "flux", "stable-diffusion", "wanx", "hidream",
        // 视频生成
        "video", "veo-",
        // 其他非对话专用模型
        "ocr", "music", "moderation",
    )

    private fun JsonObject.toModel(defaultOwnedBy: String?): Model? {
        val modelId = string("id")?.trim().orEmpty()
        if (modelId.isBlank()) return null
        val architecture = this["architecture"]?.jsonObjectOrNull()
        val supportedParameters = stringList("supported_parameters", "supportedParameters").orEmpty()
        val reasoningMetadata = this["reasoning"]?.jsonObjectOrNull()
        val upstreamProvider = string("x_nexo_upstream_provider", "owned_by", "ownedBy")
            ?.trim()?.takeUnless { it.isNullOrBlank() } ?: defaultOwnedBy
        val upstreamDisplayName = string("x_nexo_upstream_display_name")?.trim()?.takeUnless { it.isBlank() }
        val upstreamAccountCount = positiveInt("x_nexo_upstream_account_count")
        val singlePin = string("x_nexo_upstream_account_pin")?.trim()?.takeIf { it.isNotBlank() }
        val upstreamAccountPins = (this["x_nexo_upstream_accounts"]
            ?.jsonArrayOrNull()
            ?.mapNotNull { el -> el.jsonObjectOrNull()?.string("pin")?.trim()?.takeIf { it.isNotBlank() } }
            .orEmpty() + listOfNotNull(singlePin))
            .distinct()
        return Model(
            id = UUID.randomUUID().toString(),
            modelId = modelId,
            displayName = string("display_name", "displayName", "name")?.trim().takeUnless { it.isNullOrBlank() }
                ?: modelId,
            source = ModelSource.REMOTE,
            ownedBy = upstreamProvider,
            upstreamProviderName = upstreamDisplayName,
            upstreamAccountCount = upstreamAccountCount,
            upstreamAccountPins = upstreamAccountPins,
            contextWindow = listOfNotNull(
                positiveInt("context_window", "contextWindow", "context_length", "contextLength",
                    "context_limit", "contextLimit", "max_context_tokens",
                    "max_context_length", "maxContextLength", "max_model_len", "maxModelLen",
                    "context_size", "contextSize"),
                positiveInt("max_input_tokens", "maxInputTokens", "input_token_limit", "inputTokenLimit"),
            ).maxOrNull(),
            inputModalities = inputModalities(architecture),
            outputModalities = stringList("output_modalities", "outputModalities")
                ?: architecture?.stringList("output_modalities", "outputModalities")
                ?: emptyList(),
            attachment = boolean("attachment", "vision", "supports_image_in"),
            toolCall = boolean("tool_call", "toolCall", "tools", "supports_tools", "supportsTools")
                ?: supportedParameters.supportsAny("tools"),
            reasoning = boolean("reasoning", "thinking", "supports_reasoning")
                ?: supportedParameters.supportsAny(
                    "reasoning",
                    "reasoning_effort",
                    "include_reasoning",
                    "enable_thinking",
                    "thinking_budget",
                )
                ?: reasoningMetadata?.let { true },
            reasoningCapabilities = parseReasoningCapabilities(
                metadata = reasoningMetadata,
                supportedParameters = supportedParameters,
            ),
            structuredOutput = boolean("structured_output", "structuredOutput")
                ?: supportedParameters.supportsAny("structured_outputs", "response_format"),
            supportsTemperature = boolean("supports_temperature", "supportsTemperature")
                ?: supportedParameters.supportsAny("temperature"),
        )
    }

    private fun JsonObject.toAnthropicModel(): Model? {
        val base = toModel(defaultOwnedBy = "anthropic") ?: return null
        val capabilities = this["capabilities"]?.jsonObjectOrNull()
        val effort = capabilities?.get("effort")?.jsonObjectOrNull()
        val thinking = capabilities?.get("thinking")?.jsonObjectOrNull()
        val supportedEfforts = listOf(
            "low" to ReasoningEffort.LOW,
            "medium" to ReasoningEffort.MEDIUM,
            "high" to ReasoningEffort.HIGH,
            "xhigh" to ReasoningEffort.XHIGH,
            "max" to ReasoningEffort.MAX,
        ).mapNotNull { (field, value) ->
            value.takeIf { effort?.capabilitySupported(field) == true }
        }
        val effortSupported = effort?.boolean("supported") == true || supportedEfforts.isNotEmpty()
        val thinkingSupported = thinking?.boolean("supported") == true
        val reasoningSupported = when {
            effortSupported || thinkingSupported -> true
            effort?.boolean("supported") == false && thinking?.boolean("supported") == false -> false
            else -> null
        }
        return base.copy(
            attachment = capabilities?.capabilitySupported("image_input") ?: base.attachment,
            reasoning = reasoningSupported ?: base.reasoning,
            reasoningCapabilities = if (reasoningSupported == true) {
                ModelReasoningCapabilities(
                    supportedEfforts = supportedEfforts,
                    defaultEffort = ReasoningEffort.HIGH.takeIf {
                        ReasoningEffort.HIGH in supportedEfforts
                    },
                    defaultEnabled = true,
                    canDisable = thinkingSupported,
                )
            } else {
                base.reasoningCapabilities
            },
            structuredOutput = capabilities?.capabilitySupported("structured_outputs")
                ?: base.structuredOutput,
        )
    }

    private fun JsonObject.parseReasoningCapabilities(
        metadata: JsonObject?,
        supportedParameters: List<String>,
    ): ModelReasoningCapabilities? {
        val supportsBudget = supportedParameters.any {
            it == "thinking_budget" || it == "reasoning_budget"
        }
        val supportsToggle = "enable_thinking" in supportedParameters
        if (metadata == null && !supportsBudget && !supportsToggle) return null
        val supportedEfforts = metadata
            ?.stringList("supported_efforts", "supportedEfforts")
            .orEmpty()
            .mapNotNull(ReasoningEffort::fromWireValue)
            .filter { it != ReasoningEffort.DEFAULT }
            .ifEmpty {
                if (supportsBudget) {
                    listOf(
                        ReasoningEffort.LOW,
                        ReasoningEffort.MEDIUM,
                        ReasoningEffort.HIGH,
                        ReasoningEffort.XHIGH,
                        ReasoningEffort.MAX,
                    )
                } else {
                    emptyList()
                }
            }
        val mandatory = metadata?.boolean("mandatory") == true
        return ModelReasoningCapabilities(
            supportedEfforts = supportedEfforts.filter { it != ReasoningEffort.OFF },
            defaultEffort = ReasoningEffort.fromWireValue(
                metadata?.string("default_effort", "defaultEffort")
            ),
            defaultEnabled = metadata?.boolean("default_enabled", "defaultEnabled"),
            mandatory = mandatory,
            canDisable = !mandatory && (
                metadata != null ||
                    supportsToggle ||
                    supportedEfforts.contains(ReasoningEffort.OFF)
                ),
            supportsBudget = supportsBudget,
            maxBudgetTokens = metadata?.positiveInt(
                "max_budget_tokens",
                "maxBudgetTokens",
                "max_reasoning_tokens",
            ),
            supportsMaxTokens = metadata?.boolean("supports_max_tokens", "supportsMaxTokens"),
        )
    }

    private fun JsonObject.string(vararg names: String): String? =
        names.firstNotNullOfOrNull { name -> (this[name] as? JsonPrimitive)?.contentOrNull }

    private fun JsonObject.positiveInt(vararg names: String): Int? =
        names.firstNotNullOfOrNull { name -> (this[name] as? JsonPrimitive)?.intOrNull?.takeIf { it > 0 } }

    private fun JsonObject.boolean(vararg names: String): Boolean? =
        names.firstNotNullOfOrNull { name -> (this[name] as? JsonPrimitive)?.booleanOrNull }

    private fun JsonObject.stringList(vararg names: String): List<String>? =
        names.firstNotNullOfOrNull { name ->
            this[name]
                ?.jsonArrayOrNull()
                ?.mapNotNull { item -> (item as? JsonPrimitive)?.contentOrNull?.trim() }
                ?.filter { it.isNotBlank() }
                ?.takeIf { it.isNotEmpty() }
        }

    private fun JsonObject.capabilitySupported(name: String): Boolean? =
        this[name]
            ?.jsonObjectOrNull()
            ?.boolean("supported")

    private fun List<String>.supportsAny(vararg names: String): Boolean? =
        takeIf { supported -> names.any(supported::contains) }?.let { true }

    /**
     * 空列表表示远端没有提供输入模态元数据，后续才允许官方目录补齐。
     *
     * 不能把缺失字段直接折叠成 text：否则无法区分“远端明确声明仅文本”和
     * “标准 /models 根本未返回能力字段”，官方目录会错误覆盖前一种情况。
     */
    private fun JsonObject.inputModalities(architecture: JsonObject?): List<String> {
        stringList("input_modalities", "inputModalities")?.let { return it }
        architecture?.stringList("input_modalities", "inputModalities")?.let { return it }
        val capabilityNames = listOf(
            "attachment",
            "vision",
            "supports_image_in",
            "supports_video_in",
        )
        // Null or malformed fields do not assert that the model is text-only.
        if (capabilityNames.none { boolean(it) != null }) return emptyList()
        return buildList {
            add(Model.TEXT_MODALITY)
            if (boolean("attachment", "vision", "supports_image_in") == true) {
                add(Model.IMAGE_MODALITY)
            }
            if (boolean("supports_video_in") == true) {
                add("video")
            }
        }
    }

    private fun JsonElement.jsonObjectOrNull(): JsonObject? =
        this as? JsonObject

    private fun JsonElement.jsonArrayOrNull(): JsonArray? =
        this as? JsonArray
}
