package io.github.mangi.nexo.agent.cloud

import io.github.mangi.nexo.agent.model.VertexEndpoint
import io.github.mangi.nexo.data.model.CloudToolsRuntimeConfig
import io.github.mangi.nexo.data.model.OnlineImageGenerationConfig
import io.github.mangi.nexo.data.model.*
import io.github.mangi.nexo.data.provider.GeminiModelCapabilities
import io.github.mangi.nexo.data.provider.ProviderSourceRegistry
import io.github.mangi.nexo.data.repository.RelayCapabilityOverrideStore
import io.github.mangi.nexo.data.repository.RelayMultimodalCapability
import io.github.mangi.nexo.data.repository.RelayProviderCapabilities
import java.util.Base64
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject

/** Synchronous image generation over Images API routes, separate from chat completion. */
object OnlineImageGeneration {
    private const val MIB = 1024L * 1024L

    enum class Api(val id: String) {
        OPENAI("online_image"), XAI("xai"), SEEDREAM("seedream"), SILICONFLOW("siliconflow"), GEMINI("gemini"), BAILIAN("bailian"),
    }

    fun api(provider: ProviderSetting): Api? {
        val host = provider.baseUrl.trim().toHttpUrlOrNull()?.host
        return when (ProviderSourceRegistry.resolve(provider)) {
            ProviderSourceTypes.GEMINI -> Api.GEMINI
            ProviderSourceTypes.BAILIAN -> Api.BAILIAN
            ProviderSourceTypes.XAI -> Api.XAI
            ProviderSourceTypes.SILICONFLOW -> Api.SILICONFLOW
            ProviderSourceTypes.CUSTOM, ProviderSourceTypes.OPENAI, ProviderSourceTypes.OPENROUTER -> when (host) {
                "ark.cn-beijing.volces.com" -> Api.SEEDREAM
                "api.siliconflow.cn", "api.siliconflow.com" -> Api.SILICONFLOW
                "api.x.ai", "cli-chat-proxy.grok.com" -> Api.XAI
                else -> Api.OPENAI
            }
            else -> null
        }
    }

    fun supportsOpenAiEdit(model: Model): Boolean =
        model.supportsImageEditing ?: model.modelId.startsWith("gpt-image-")

    fun candidates(
        providers: List<ProviderSetting>,
        edit: Boolean = false,
        relayOverrides: Map<String, RelayProviderCapabilities> = RelayCapabilityOverrideStore.loadAll(),
    ): List<ProviderModel> = providers.flatMap { provider ->
        val api = api(provider)
        if (!provider.isEnabled || provider.authMode != ProviderAuthModes.API_KEY || provider.apiKey.isBlank() || api == null ||
            provider !is OpenAiCompatibleProviderSetting && provider !is CustomProviderSetting && provider !is GeminiProviderSetting ||
            api != Api.OPENAI && (provider.customHeaders.isNotEmpty() || provider.customBody.isNotEmpty())) emptyList()
        else {
            val baseMatches = provider.models.filter { model -> model.isEnabled && (api == Api.OPENAI || model.customHeaders.isEmpty() && model.customBody.isEmpty()) &&
                when (api) {
                    Api.BAILIAN -> model.modelId.startsWith("qwen-image") || model.modelId == if (edit) "wan2.6-image" else "wan2.6-t2i"
                    Api.GEMINI -> provider is GeminiProviderSetting && GeminiModelCapabilities.supportsImageOutput(model.modelId)
                    Api.OPENAI -> !edit || supportsOpenAiEdit(model)
                    Api.XAI, Api.SEEDREAM, Api.SILICONFLOW -> true
                } && (model.outputModalities.any { it.equals(Model.IMAGE_MODALITY, ignoreCase = true) } ||
                    api == Api.OPENAI && model.modelId.isDedicatedOpenAiImageModel()) }
                .map { ProviderModel(provider, it) }
            val relayCap = if (edit) RelayMultimodalCapability.IMAGE_EDIT else RelayMultimodalCapability.IMAGE_GEN
            val override = relayOverrides[provider.id]?.takeIf {
                api == Api.OPENAI && RelayCapabilityOverrideStore.isRelayCandidate(provider) && relayCap in it.enabledCapabilities
            }
            if (override == null) baseMatches else {
                val seenIds = baseMatches.mapTo(hashSetOf()) { it.model.modelId.lowercase() }
                val relayExtras = resolveRelayImageModels(provider, override, relayCap, edit)
                    .filter { seenIds.add(it.modelId.lowercase()) }
                    .map { ProviderModel(provider, it) }
                baseMatches + relayExtras
            }
        }
    }

    private fun resolveRelayImageModels(
        provider: ProviderSetting,
        override: RelayProviderCapabilities,
        capability: RelayMultimodalCapability,
        edit: Boolean,
    ): List<Model> {
        val explicitId = override.capabilityModels[capability]?.trim().orEmpty()
        if (explicitId.isNotEmpty()) {
            val existing = provider.models.firstOrNull { it.isEnabled && it.modelId.equals(explicitId, ignoreCase = true) }
            val resolved = if (existing != null) {
                existing.copy(
                    outputModalities = (existing.outputModalities + Model.IMAGE_MODALITY).distinct(),
                    supportsImageEditing = if (edit) true else existing.supportsImageEditing,
                )
            } else {
                Model(
                    id = "relay:${capability.name.lowercase()}:$explicitId",
                    modelId = explicitId,
                    displayName = explicitId,
                    outputModalities = listOf(Model.IMAGE_MODALITY),
                    supportsImageEditing = if (edit) true else null,
                    toolCall = false,
                    source = ModelSource.MANUAL,
                )
            }
            return listOf(resolved)
        }
        val matched = provider.models.filter { it.isEnabled && RelayCapabilityOverrideStore.matchesCapability(it, capability) }
            .map { model ->
                model.copy(
                    outputModalities = (model.outputModalities + Model.IMAGE_MODALITY).distinct(),
                    supportsImageEditing = if (edit) true else model.supportsImageEditing,
                )
            }
        if (matched.isNotEmpty()) return matched
        val fallbackId = RelayCapabilityOverrideStore.defaultPlaceholderModel(capability)
        return listOf(
            Model(
                id = "relay:${capability.name.lowercase()}:$fallbackId",
                modelId = fallbackId,
                displayName = fallbackId,
                outputModalities = listOf(Model.IMAGE_MODALITY),
                supportsImageEditing = if (edit) true else null,
                toolCall = false,
                source = ModelSource.MANUAL,
            ),
        )
    }

    internal const val GEMINI_IMAGE_API_REVISION = "2026-05-20"
    private val imageRatios = setOf("1:1", "2:3", "3:2", "3:4", "4:3", "4:5", "5:4", "9:16", "16:9", "21:9")

    private fun aspectRatio(args: JSONObject): String? = args.optString("aspect_ratio").trim()
        .takeUnless { it.isEmpty() || it == "auto" }
        ?.also { require(it in imageRatios) { "图片宽高比无效" } }

    internal fun usesVertex(candidate: ProviderModel): Boolean =
        (candidate.provider as? GeminiProviderSetting)?.geminiEndpointMode?.let(GeminiEndpointMode::isVertex) == true

    internal fun usesGeminiInteractions(candidate: ProviderModel): Boolean =
        !usesVertex(candidate) && GeminiModelCapabilities.usesInteractionsForImageOutput(candidate.model.modelId)

    fun select(providers: List<ProviderSetting>, args: JSONObject): ProviderModel? {
        val matches = matching(providers, args)
        require(matches.size <= 1) { "存在多个图片模型，请指定供应商和模型" }
        return matches.singleOrNull()
    }

    fun boundCandidate(providers: List<ProviderSetting>, edit: Boolean,
        binding: io.github.mangi.nexo.data.model.ImageModelBinding,
    ): ProviderModel? = candidates(providers, edit).singleOrNull { (provider, model) ->
        provider.id == binding.providerId && model.id == binding.modelId
    }?.takeIf(::candidateValid)

    internal fun orderedCandidate(config: CloudToolsRuntimeConfig, edit: Boolean): ProviderModel? {
        val available = candidates(config.imageProviders, edit).associateBy { (provider, model) -> provider.id to model.id }
        return config.modelOrder.firstNotNullOfOrNull { binding ->
            if (!binding.enabled) null
            else available[binding.providerId to binding.modelId]?.takeIf(::candidateValid)
        }
    }

    fun matching(providers: List<ProviderSetting>, args: JSONObject): List<ProviderModel> {
        val modelId = args.optString("model").trim()
        val providerId = args.optString("provider_id").trim()
        return candidates(providers, edit = args.optString("operation") == "image_edit").filter { candidateValid(it) }.filter { (provider, model) ->
            (providerId.isEmpty() || provider.id == providerId) &&
                (modelId.isEmpty() || model.id == modelId || model.modelId == modelId)
        }
    }

    fun endpoint(config: OnlineImageGenerationConfig): String {
        require(config.protocol == "openai_images") { "不支持的图片接口协议" }
        require(config.model.isNotBlank() && config.model.length <= 256 && config.model.none(Char::isISOControl)) { "图片模型名称无效" }
        require(config.responseFormat in setOf("auto", "b64_json", "url")) { "不支持的图片响应格式" }
        val url = imageBaseUrl(config.baseUrl)
        val base = url.toString().trimEnd('/')
        return if (url.encodedPath.trimEnd('/').endsWith("/images/generations")) base else "$base/images/generations"
    }

    fun supportsOpenAiImageCatalog(provider: ProviderSetting): Boolean =
        provider.authMode == ProviderAuthModes.API_KEY &&
            (provider is OpenAiCompatibleProviderSetting || provider is CustomProviderSetting) &&
            api(provider) == Api.OPENAI && runCatching { imageBaseUrl(provider.baseUrl) }.isSuccess

    private fun imageBaseUrl(baseUrl: String): HttpUrl {
        val url = baseUrl.trim().toHttpUrlOrNull() ?: error("图片接口地址无效")
        require(url.isHttps && url.username.isEmpty() && url.password.isEmpty() && url.query == null && url.fragment == null) {
            "图片接口须为不含凭据或查询参数的 HTTPS 地址"
        }
        return url
    }

    fun bailianBase(provider: ProviderSetting): String {
        val url = provider.baseUrl.toHttpUrlOrNull() ?: error("百炼地址无效")
        require(url.isHttps && url.port == 443 && url.username.isEmpty() && url.password.isEmpty() &&
            url.query == null && url.fragment == null && url.host in setOf(
                "dashscope.aliyuncs.com", "dashscope-intl.aliyuncs.com", "dashscope-us.aliyuncs.com")) { "百炼地址无效" }
        require(url.encodedPath.trimEnd('/') in setOf("", "/compatible-mode/v1")) { "百炼地址路径无效" }
        return "https://${url.host}"
    }

    internal fun hasAsyncBailian(providers: List<ProviderSetting>): Boolean =
        (candidates(providers) + candidates(providers, edit = true)).any {
            api(it.provider) == Api.BAILIAN && it.model.modelId in setOf("wan2.6-t2i", "wan2.6-image") && candidateValid(it)
        }

    fun candidateValid(candidate: ProviderModel): Boolean = runCatching {
        require(candidate.provider.apiKey.length <= 8192 && candidate.provider.apiKey.none { it == '\r' || it == '\n' })
        when (val api = checkNotNull(api(candidate.provider))) {
            Api.BAILIAN -> bailianBase(candidate.provider)
            Api.GEMINI -> geminiEndpoint(candidate)
            else -> endpoint(imagesSettings(candidate, api))
        }
    }.isSuccess

    private fun imagesSettings(candidate: ProviderModel, api: Api): OnlineImageGenerationConfig {
        val base = candidate.provider.baseUrl.trim()
        val service = when (api) {
            Api.XAI -> setOf("api.x.ai") to "/v1"
            Api.SEEDREAM -> setOf("ark.cn-beijing.volces.com") to "/api/v3"
            Api.SILICONFLOW -> setOf("api.siliconflow.cn", "api.siliconflow.com") to "/v1"
            else -> null
        }
        if (service != null) {
            val (hosts, prefix) = service
            val url = base.toHttpUrlOrNull() ?: error("图片服务地址无效")
            require(url.isHttps && url.host in hosts && url.port == 443 &&
                url.username.isEmpty() && url.password.isEmpty() && url.query == null && url.fragment == null &&
                url.encodedPath.trimEnd('/') in setOf(prefix, "$prefix/images/generations")) { "须使用该供应商官方图片 API 地址" }
        }
        return OnlineImageGenerationConfig(enabled = true, baseUrl = base,
            model = candidate.model.modelId, responseFormat = when (api) {
                Api.XAI -> "b64_json"
                Api.SEEDREAM -> "url"
                else -> "auto"
            })
    }

    fun geminiEndpoint(candidate: ProviderModel): String {
        val provider = candidate.provider as? GeminiProviderSetting ?: error("Gemini 配置无效")
        require(GeminiModelCapabilities.supportsImageOutput(candidate.model.modelId))
        if (usesVertex(candidate)) {
            return VertexEndpoint.url(provider.geminiEndpointMode, provider.baseUrl, candidate.model.modelId, stream = false)
        }
        require(provider.geminiEndpointMode == GeminiEndpointMode.AI_STUDIO) { "无效的 Gemini 接入模式" }
        val url = provider.baseUrl.trim().toHttpUrlOrNull() ?: error("Gemini 地址无效")
        require(url.isHttps && url.username.isEmpty() && url.password.isEmpty() && url.query == null && url.fragment == null)
        val model = GeminiModelCapabilities.normalize(candidate.model.modelId)
        if (usesGeminiInteractions(candidate)) {
            require(url.host == "generativelanguage.googleapis.com" && url.port == 443 && url.encodedPath.trimEnd('/') == "/v1beta") {
                "该 Gemini 图片模型需使用 Google AI Studio 官方地址"
            }
            return url.toString().trimEnd('/') + "/interactions"
        }
        return url.toString().trimEnd('/') + "/models/$model:generateContent"
    }

    fun geminiRequest(args: JSONObject, images: List<CloudImageInput> = emptyList(), vertexModelId: String? = null): JSONObject {
        require(!args.optBoolean("async", false) && CloudMediaProtocol.integer(args, "n", 1, 1..1) == 1)
        val size = args.optString("size").trim().uppercase()
        val vertexModel = vertexModelId?.let(GeminiModelCapabilities::normalize)
        val allowedSizes = when (vertexModel) {
            null -> emptySet()
            "gemini-2.5-flash-image" -> setOf("1K")
            // Model and regional quotas still determine which sizes the account can request.
            else -> setOf("512", "1K", "2K", "4K")
        }
        require(size.isEmpty() || size in allowedSizes) { "此 Gemini 图片模型不支持该尺寸" }
        val config = JSONObject().put("responseModalities", JSONArray(listOf("TEXT", "IMAGE")))
        if (vertexModel != null) {
            val imageConfig = JSONObject()
            aspectRatio(args)?.let { imageConfig.put("aspectRatio", it) }
            if (size.isNotEmpty() && vertexModel != "gemini-2.5-flash-image") imageConfig.put("imageSize", size)
            if (imageConfig.length() > 0) config.put("imageConfig", imageConfig)
        }
        val parts = JSONArray().put(JSONObject().put("text", CloudMediaProtocol.text(args, "prompt", 16_000)))
        images.forEach { image -> parts.put(JSONObject().put("inlineData", JSONObject()
            .put("mimeType", image.mime).put("data", Base64.getEncoder().encodeToString(image.bytes)))) }
        return JSONObject().put("contents", JSONArray().put(JSONObject().put("parts", parts)))
            .put("generationConfig", config)
    }

    internal fun geminiInteractionsRequest(args: JSONObject, modelId: String, images: List<CloudImageInput>): JSONObject {
        val model = GeminiModelCapabilities.normalize(modelId)
        require(!args.optBoolean("async", false) && CloudMediaProtocol.integer(args, "n", 1, 1..1) == 1)
        require(GeminiModelCapabilities.usesInteractionsForImageOutput(model))
        val input = JSONArray().put(JSONObject().put("type", "text").put("text", CloudMediaProtocol.text(args, "prompt", 16_000)))
        images.forEach { image -> input.put(JSONObject().put("type", "image").put("mime_type", image.mime)
            .put("data", Base64.getEncoder().encodeToString(image.bytes))) }
        val format = JSONObject().put("type", "image")
        args.optString("size").trim().uppercase().takeIf(String::isNotEmpty)?.let { size ->
            require(size in if (model == "gemini-3.1-flash-lite-image") setOf("1K") else setOf("1K", "2K", "4K"))
            format.put("image_size", size)
        }
        aspectRatio(args)?.let { format.put("aspect_ratio", it) }
        return JSONObject().put("model", model).put("input", input).put("response_format", format).put("store", false)
    }

    internal fun geminiResponseImages(response: JSONObject, interactions: Boolean): Sequence<Pair<String, String>> = sequence {
        if (interactions) {
            val steps = response.optJSONArray("steps") ?: throw CloudApiException("image_data_missing", outcomeUnknown = true)
            for (i in 0 until steps.length()) {
                val step = steps.optJSONObject(i)?.takeIf { it.optString("type") == "model_output" && !it.optBoolean("thought") } ?: continue
                val content = step.optJSONArray("content") ?: continue
                for (j in 0 until content.length()) {
                    val part = content.optJSONObject(j)?.takeIf { it.optString("type") == "image" && !it.optBoolean("thought") } ?: continue
                    yield(part.optString("data") to part.optString("mime_type"))
                }
            }
        } else {
            val parts = response.optJSONArray("candidates")?.optJSONObject(0)?.optJSONObject("content")?.optJSONArray("parts")
                ?: throw CloudApiException("image_data_missing", outcomeUnknown = true)
            for (i in 0 until parts.length()) {
                val part = parts.optJSONObject(i)?.takeUnless { it.optBoolean("thought") } ?: continue
                val image = part.optJSONObject("inlineData") ?: part.optJSONObject("inline_data") ?: continue
                yield(image.optString("data") to image.optString("mimeType", image.optString("mime_type")))
            }
        }
    }

    fun request(args: JSONObject, config: OnlineImageGenerationConfig): JSONObject {
        endpoint(config)
        require(args.optString("model").let { it.isBlank() || it == config.model }) { "请在在线图片模型设置中更换模型" }
        require(!args.optBoolean("async", false)) { "此图片接口只支持同步生成" }
        val body = JSONObject().put("model", config.model)
            .put("prompt", CloudMediaProtocol.text(args, "prompt", 16_000))
            .put("n", CloudMediaProtocol.integer(args, "n", 1, 1..4))
        if (config.responseFormat != "auto") body.put("response_format", config.responseFormat)
        args.optString("size").trim().takeIf(String::isNotEmpty)?.let { raw ->
            val size = raw.replace('*', 'x')
            val match = Regex("([1-9][0-9]{2,3})x([1-9][0-9]{2,3})").matchEntire(size)
            require(size == "auto" || match != null && match.groupValues.drop(1).all { it.toInt() in 256..4096 }) {
                "图片 size 须为 auto 或 256–4096 范围的宽x高；具体尺寸仍须由模型支持"
            }
            body.put("size", size)
        }
        return body
    }

    suspend fun execute(context: CloudToolContext, args: JSONObject, config: CloudToolsRuntimeConfig,
        transport: CloudApiTransport, downloader: CloudMediaDownload, selected: ProviderModel? = null,
        images: List<CloudImageInput> = emptyList()): JSONObject {
        val api = selected?.let { checkNotNull(api(it.provider)) } ?: Api.OPENAI
        val settings = selected?.let { imagesSettings(it, api) } ?: config.settings.onlineImage
        val edit = images.isNotEmpty()
        val operation = if (edit) "image_edit" else "image_generate"
        check(settings.enabled)
        val route = config.settings.routes[operation]
        check(route?.enabled != false) { "图片能力已停用" }
        val timeout = (route?.timeoutSeconds ?: 180).also { require(it in 1..600) }
        val fileMiB = (route?.maxFileMiB ?: 16).also { require(it in 1..100) }
        val maxBytes = minOf(16L * MIB, fileMiB * MIB)
        val generation = endpoint(settings)
        val target = if (edit && api in setOf(Api.OPENAI, Api.XAI)) generation.removeSuffix("generations") + "edits" else generation
        val normalizedArgs = JSONObject(args.toString()).apply { if (selected != null) put("model", selected.model.modelId) }
        val size = normalizedArgs.optString("size").trim()
        if (api == Api.XAI) {
            require(size.uppercase() in setOf("", "AUTO", "1K", "2K")) { "xAI 图片接口仅支持 1K/2K，不支持像素尺寸" }
            normalizedArgs.remove("size")
        }
        if (api == Api.SEEDREAM && size.uppercase() in setOf("1K", "2K", "4K")) normalizedArgs.remove("size")
        val body = request(normalizedArgs, settings)
        val maxCount = body.getInt("n")
        when (api) {
            Api.XAI -> {
                size.lowercase().takeIf { it in setOf("1k", "2k") }?.let { body.put("resolution", it) }
                aspectRatio(args)?.let { body.put("aspect_ratio", it) }
                if (edit) {
                    val inputs = images.map { JSONObject().put("url", it.dataUri()).put("type", "image_url") }
                    if (inputs.size == 1) body.put("image", inputs.single()) else body.put("images", JSONArray(inputs))
                }
            }
            Api.SEEDREAM -> {
                require(maxCount == 1) { "当前火山方舟路线每次生成一张，避免隐式多次计费" }
                body.remove("n")
                if (size.uppercase() in setOf("1K", "2K", "4K")) body.put("size", size.uppercase())
                else if (size == "auto") body.remove("size")
                if (args.has("watermark")) body.put("watermark", args.getBoolean("watermark"))
                if (edit) {
                    val inputs = images.map(CloudImageInput::dataUri)
                    if (inputs.size == 1) body.put("image", inputs.single()) else body.put("image", JSONArray(inputs))
                }
            }
            Api.SILICONFLOW -> {
                require(maxCount == 1 && images.size <= 1) { "硅基流动路线每次生成一张，最多一张参考图" }
                body.remove("n")
                body.remove("size")?.toString()?.takeUnless { it == "auto" }?.let { body.put("image_size", it) }
                images.singleOrNull()?.let { body.put("image", it.dataUri()) }
            }
            Api.OPENAI -> {
                val gptImage = settings.model.startsWith("gpt-image-")
                require(!edit || selected != null && supportsOpenAiEdit(selected.model))
                args.optString("quality").trim().takeIf(String::isNotEmpty)?.let { quality ->
                    require((gptImage || selected?.model?.supportsImageEditing == true) && quality in setOf("auto", "low", "medium", "high")) { "OpenAI 图片质量无效" }
                    body.put("quality", quality)
                }
            }
            else -> error("Unexpected Images API adapter")
        }
        val key = selected?.provider?.apiKey ?: config.credentials.onlineImageApiKey
        require(key.isNotBlank() && key.length <= 8192 && key.none { it == '\r' || it == '\n' }) { "请保存图片接口 API Key" }
        val requestId = args.getString("request_id")
        val fingerprint = CloudRequestLedger.fingerprint(JSONObject().put("endpoint", target).put("body", body)
            .put("account", CloudRequestLedger.fingerprint(JSONObject().put("credential", key)))
            .apply { if (edit && api == Api.OPENAI) put("references", JSONArray(images.map { it.sha256() })) })
        val ledger = CloudRequestLedger(context.androidContext, "online-image:${context.scopeKey}")
        return ledger.execute(requestId, operation, fingerprint) {
            // Chat custom body/headers may contain incompatible or sensitive parameters.
            // Images uses its own schema and only the saved provider's standard bearer credential.
            val headers = mapOf("Authorization" to "Bearer $key")
            val response = try {
                if (edit && api == Api.OPENAI) {
                    transport.imageMultipart(context.controller, target, body, images, headers, timeout)
                } else {
                    transport.json(context.controller, "POST", target, body, headers, timeout,
                        maxResponseBytes = 32L * MIB, requireJsonContentType = true)
                }
            } catch (failure: CloudApiException) {
                val code = when (failure.httpStatus) {
                    401, 403 -> "image_account_or_model_denied"
                    405, 501 -> "image_endpoint_unsupported"
                    404 -> "image_endpoint_or_model_not_found"
                    else -> throw failure
                }
                throw CloudApiException(code, failure.httpStatus, failure.outcomeUnknown)
            }
            val data = response.optJSONArray(if (api == Api.SILICONFLOW) "images" else "data")
                ?: throw CloudApiException("image_data_missing", outcomeUnknown = true)
            if (data.length() !in 1..maxCount) throw CloudApiException("image_result_count_invalid", outcomeUnknown = true)
            val files = JSONArray()
            var totalBytes = 0L
            for (index in 0 until data.length()) {
                context.controller.throwIfStopped()
                val item = data.optJSONObject(index) ?: throw CloudApiException("image_data_invalid", outcomeUnknown = true)
                val encoded = (item.opt("b64_json") as? String)?.takeIf(String::isNotBlank)
                val url = (item.opt("url") as? String)?.takeIf(String::isNotBlank)
                val bytes = if (encoded != null) decodeImage(encoded, maxBytes) else {
                    if (url == null) throw CloudApiException("image_result_empty", outcomeUnknown = true)
                    val binary = try { downloader.downloadPublicImage(context.controller, url, maxBytes, timeout) }
                    catch (failure: CloudApiException) {
                        // The submit already succeeded. Download denial/failure must not signal safe resubmission.
                        throw CloudApiException("image_${failure.code}", failure.httpStatus, outcomeUnknown = true)
                    }
                    val detected = verifiedImageMime(binary.bytes)
                    val declared = binary.mimeType.substringBefore(';').trim().lowercase()
                    if (declared != detected && declared != "application/octet-stream") {
                        throw CloudApiException("image_content_type_mismatch", outcomeUnknown = true)
                    }
                    binary.bytes
                }
                totalBytes += bytes.size
                if (totalBytes > 32L * MIB) throw CloudApiException("image_result_too_large", outcomeUnknown = true)
                val mime = verifiedImageMime(bytes)
                val extension = when (mime) { "image/jpeg" -> "jpg"; "image/webp" -> "webp"; else -> "png" }
                val receipt = context.publishOutput(
                    "image_result_save_failed", "generated-$requestId-${index + 1}.$extension", mime, bytes,
                )
                files.put(receipt)
            }
            JSONObject().put("ok", true).put("operation", operation).put("provider", api.id)
                .put("model", settings.model).put("pending", false).put("files", files)
        }
    }

    fun decodeImage(encoded: String, maxBytes: Long): ByteArray {
        if (encoded.length.toLong() > ((maxBytes + 2) / 3) * 4) throw CloudApiException("image_result_too_large", outcomeUnknown = true)
        val bytes = try { Base64.getDecoder().decode(encoded) }
        catch (_: IllegalArgumentException) { throw CloudApiException("image_base64_invalid", outcomeUnknown = true) }
        if (bytes.isEmpty() || bytes.size > maxBytes) throw CloudApiException("image_result_too_large", outcomeUnknown = true)
        verifiedImageMime(bytes)
        return bytes
    }

    internal fun verifiedImageMime(bytes: ByteArray, outcomeUnknown: Boolean = true): String = CloudMediaTools.detectedInputMime(bytes).also {
        if (it !in setOf("image/png", "image/jpeg", "image/webp")) throw CloudApiException("image_result_type_invalid", outcomeUnknown = outcomeUnknown)
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth !in 1..8192 || bounds.outHeight !in 1..8192 ||
            bounds.outWidth.toLong() * bounds.outHeight > 33_554_432L) {
            throw CloudApiException("image_dimensions_invalid", outcomeUnknown = outcomeUnknown)
        }
    }
}
