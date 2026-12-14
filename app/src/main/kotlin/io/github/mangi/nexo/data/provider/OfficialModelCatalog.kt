package io.github.mangi.nexo.data.provider

import io.github.mangi.nexo.agent.model.ModelCapabilityInference
import io.github.mangi.nexo.data.model.CustomProviderSetting
import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.ModelSource
import io.github.mangi.nexo.data.model.OpenAiCompatibleProviderSetting
import io.github.mangi.nexo.data.model.OpenAiEndpointMode
import io.github.mangi.nexo.data.model.ProviderAuthModes
import io.github.mangi.nexo.data.model.ProviderEndpoint
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.model.ProviderSourceTypes
import io.github.mangi.nexo.data.model.catalogAcceptsChat
import java.util.UUID
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal object OfficialModelCatalog {
    internal const val CURRENT_REVISION = 8
    private const val BAILIAN_MEDIA_REVISION = 8
    private const val DEFAULT_FALLBACK_CONTEXT_WINDOW = 128_000

    // Published DashScope models with matching native media adapters, not account entitlements.
    // wan2.6-image is the image-only edit mode, not the interleaved text/image streaming API.
    private val bailianMediaModels = listOf(
        bailianMediaModel("wan2.6-t2i", "Wan 2.6 Text to Image", Model.IMAGE_MODALITY),
        bailianMediaModel("wan2.6-image", "Wan 2.6 Image Edit", Model.IMAGE_MODALITY, imageInput = true),
        bailianMediaModel("wan2.7-t2v", "Wan 2.7 Text to Video", "video"),
        bailianMediaModel("wan2.6-i2v", "Wan 2.6 Image to Video", "video", imageInput = true),
        bailianMediaModel("wan2.6-i2v-flash", "Wan 2.6 Image to Video Flash", "video", imageInput = true),
    )
    private val bailianMediaById = bailianMediaModels.associateBy { it.modelId }

    // 旧安装只补入本次新增的模型，避免恢复用户主动删除的旧预设。
    private val additionsByRevision = mapOf(
        1 to mapOf(
            ProviderSourceTypes.OPENAI to setOf("gpt-6-astra", "gpt-6-sol", "gpt-6-luna"),
            ProviderSourceTypes.ANTHROPIC to setOf("claude-fable-5-1", "claude-opus-5-5"),
            ProviderSourceTypes.BAILIAN to setOf(
                "qwen3.8-max", "qwen3.8-flash", "deepseek-v4.1-flash", "kimi-k3",
            ),
            ProviderSourceTypes.DEEPSEEK to setOf("deepseek-flash"),
            ProviderSourceTypes.MIMO to setOf("mimo-v2.6-pro", "mimo-v2.6-flash"),
            ProviderSourceTypes.STEPFUN to setOf("step-5-preview"),
        ),
        2 to mapOf(ProviderSourceTypes.OPENAI to setOf("gpt-6.1-sol")),
        4 to mapOf(ProviderSourceTypes.GEMINI to setOf("gemini-3.8-flash", "gemini-4-argon", "gemini-3.5-flash-lite")),
        7 to mapOf(ProviderSourceTypes.GEMINI to setOf("gemini-4-neon", "gemini-4-hydrogen", "gemini-4-carbon")),
        BAILIAN_MEDIA_REVISION to mapOf(ProviderSourceTypes.BAILIAN to bailianMediaById.keys),
    )

    private val modelsByCatalogId: Map<String, List<Model>> = mapOf(
        ProviderSourceTypes.OPENAI to listOf(
            officialModel(
                id = "builtin-openai-gpt-6-1-sol",
                modelId = "gpt-6.1-sol",
                displayName = "GPT-6.1 Sol",
                ownedBy = "openai",
                inputModalities = listOf(Model.TEXT_MODALITY, Model.IMAGE_MODALITY),
                toolCall = true,
                reasoning = true,
                structuredOutput = true,
                contextWindow = 1_050_000,
            ),
            officialModel(
                id = "builtin-openai-gpt-6-luna",
                modelId = "gpt-6-luna",
                displayName = "GPT-6 Luna",
                ownedBy = "openai",
                inputModalities = listOf(Model.TEXT_MODALITY, Model.IMAGE_MODALITY),
                toolCall = true,
                reasoning = true,
                structuredOutput = true,
                contextWindow = 1_050_000,
            ),
            officialModel(
                id = "builtin-openai-gpt-6-astra",
                modelId = "gpt-6-astra",
                displayName = "GPT-6 Astra",
                ownedBy = "openai",
                inputModalities = listOf(Model.TEXT_MODALITY, Model.IMAGE_MODALITY),
                toolCall = true,
                reasoning = true,
                structuredOutput = true,
                contextWindow = 1_050_000,
            ),
        ),
        ProviderSourceTypes.GEMINI to listOf(
            officialModel(
                id = "builtin-gemini-3-8-flash",
                modelId = "gemini-3.8-flash",
                displayName = "Gemini 3.8 Flash",
                ownedBy = "google",
                inputModalities = listOf(Model.TEXT_MODALITY, Model.IMAGE_MODALITY),
                toolCall = true,
                reasoning = true,
                structuredOutput = true,
                contextWindow = 1_048_576,
            ),
            officialModel(
                id = "builtin-gemini-4-argon",
                modelId = "gemini-4-argon",
                displayName = "Gemini 4 Argon",
                ownedBy = "google",
                inputModalities = listOf(Model.TEXT_MODALITY, Model.IMAGE_MODALITY),
                toolCall = true,
                reasoning = true,
                structuredOutput = true,
                contextWindow = 1_048_576,
            ),
            officialModel(
                id = "builtin-gemini-3-5-flash-lite",
                modelId = "gemini-3.5-flash-lite",
                displayName = "Gemini 3.5 Flash-Lite",
                ownedBy = "google",
                inputModalities = listOf(Model.TEXT_MODALITY, Model.IMAGE_MODALITY),
                toolCall = true,
                reasoning = true,
                structuredOutput = true,
                contextWindow = 1_048_576,
            ),
            officialModel(
                id = "builtin-gemini-4-neon",
                modelId = "gemini-4-neon",
                displayName = "Gemini 4 Neon",
                ownedBy = "google",
                inputModalities = listOf(Model.TEXT_MODALITY, Model.IMAGE_MODALITY),
                toolCall = true,
                reasoning = true,
                structuredOutput = true,
                contextWindow = 1_048_576,
            ),
            officialModel(
                id = "builtin-gemini-4-hydrogen",
                modelId = "gemini-4-hydrogen",
                displayName = "Gemini 4 Hydrogen",
                ownedBy = "google",
                inputModalities = listOf(Model.TEXT_MODALITY, Model.IMAGE_MODALITY),
                toolCall = true,
                reasoning = true,
                structuredOutput = true,
                contextWindow = 1_048_576,
            ),
            officialModel(
                id = "builtin-gemini-4-carbon",
                modelId = "gemini-4-carbon",
                displayName = "Gemini 4 Carbon",
                ownedBy = "google",
                inputModalities = listOf(Model.TEXT_MODALITY, Model.IMAGE_MODALITY),
                toolCall = true,
                reasoning = true,
                structuredOutput = true,
                contextWindow = 1_048_576,
            ),
        ),
        ProviderSourceTypes.ANTHROPIC to listOf(
            officialModel(
                id = "builtin-anthropic-claude-fable-5-1",
                modelId = "claude-fable-5-1",
                displayName = "Claude Fable 5.1",
                ownedBy = "anthropic",
                inputModalities = listOf(Model.TEXT_MODALITY, Model.IMAGE_MODALITY),
                toolCall = true,
                reasoning = true,
                contextWindow = 1_000_000,
            ),
            officialModel(
                id = "builtin-anthropic-claude-opus-5-5",
                modelId = "claude-opus-5-5",
                displayName = "Claude Opus 5.5",
                ownedBy = "anthropic",
                inputModalities = listOf(Model.TEXT_MODALITY, Model.IMAGE_MODALITY),
                toolCall = true,
                reasoning = true,
                contextWindow = 1_000_000,
            ),
            officialModel(
                id = "builtin-anthropic-claude-fable-5",
                modelId = "claude-fable-5",
                displayName = "Claude Fable 5",
                ownedBy = "anthropic",
                inputModalities = listOf(Model.TEXT_MODALITY, Model.IMAGE_MODALITY),
                toolCall = true,
                reasoning = true,
                contextWindow = 1_000_000,
            ),
            officialModel(
                id = "builtin-anthropic-claude-opus-4-8",
                modelId = "claude-opus-4-8",
                displayName = "Claude Opus 4.8",
                ownedBy = "anthropic",
                inputModalities = listOf(Model.TEXT_MODALITY, Model.IMAGE_MODALITY),
                toolCall = true,
                reasoning = true,
                contextWindow = 1_000_000,
            ),
            officialModel(
                id = "builtin-anthropic-claude-sonnet-5",
                modelId = "claude-sonnet-5",
                displayName = "Claude Sonnet 5",
                ownedBy = "anthropic",
                inputModalities = listOf(Model.TEXT_MODALITY, Model.IMAGE_MODALITY),
                toolCall = true,
                reasoning = true,
                contextWindow = 1_000_000,
            ),
        ),
        ProviderSourceTypes.BAILIAN to listOf(
            officialModel(
                id = "builtin-bailian-qwen3-8-max",
                modelId = "qwen3.8-max",
                displayName = "Qwen3.8 Max",
                ownedBy = "qwen",
                inputModalities = listOf(Model.TEXT_MODALITY, Model.IMAGE_MODALITY, "video"),
                toolCall = true,
                reasoning = true,
                structuredOutput = true,
                contextWindow = 1_000_000,
            ),
            officialModel(
                id = "builtin-bailian-qwen3-8-flash",
                modelId = "qwen3.8-flash",
                displayName = "Qwen3.8 Flash",
                ownedBy = "qwen",
                inputModalities = listOf(Model.TEXT_MODALITY, Model.IMAGE_MODALITY, "video"),
                toolCall = true,
                reasoning = true,
                structuredOutput = true,
                contextWindow = 1_000_000,
            ),
            officialModel(
                id = "builtin-bailian-qwen3-7-plus",
                modelId = "qwen3.7-plus",
                displayName = "Qwen3.7 Plus",
                ownedBy = "qwen",
                inputModalities = listOf(Model.TEXT_MODALITY, Model.IMAGE_MODALITY),
                toolCall = true,
                reasoning = true,
                structuredOutput = true,
                contextWindow = 1_000_000,
            ),
            officialModel(
                id = "builtin-bailian-deepseek-v4-1-flash",
                modelId = "deepseek-v4.1-flash",
                displayName = "DeepSeek V4.1 Flash",
                ownedBy = "deepseek",
                inputModalities = listOf(Model.TEXT_MODALITY, Model.IMAGE_MODALITY),
                toolCall = true,
                reasoning = true,
                structuredOutput = true,
                contextWindow = 1_000_000,
            ),
            officialModel(
                id = "builtin-bailian-kimi-k3",
                modelId = "kimi-k3",
                displayName = "Kimi K3",
                ownedBy = "moonshot",
                inputModalities = listOf(Model.TEXT_MODALITY, Model.IMAGE_MODALITY),
                toolCall = true,
                reasoning = true,
                structuredOutput = true,
                contextWindow = 1_000_000,
            ),
            officialModel(
                id = "builtin-bailian-kimi-k2-7-code",
                modelId = "kimi-k2.7-code",
                displayName = "Kimi K2.7 Code",
                ownedBy = "moonshot",
                inputModalities = listOf(Model.TEXT_MODALITY, Model.IMAGE_MODALITY, "video"),
                toolCall = true,
                reasoning = true,
                contextWindow = 256_000,
            ),
            officialModel(
                id = "builtin-bailian-kimi-k2-6",
                modelId = "kimi-k2.6",
                displayName = "Kimi K2.6",
                ownedBy = "moonshot",
                inputModalities = listOf(Model.TEXT_MODALITY, Model.IMAGE_MODALITY, "video"),
                toolCall = true,
                reasoning = true,
                contextWindow = 256_000,
            ),
        ),
        ProviderSourceTypes.DEEPSEEK to listOf(
            officialModel(
                id = "builtin-deepseek-v4-pro",
                modelId = "deepseek-v4-pro",
                displayName = "DeepSeek V4 Pro",
                ownedBy = "deepseek",
                toolCall = true,
                reasoning = true,
                structuredOutput = true,
                contextWindow = 1_048_576,
            ),
            officialModel(
                id = "builtin-deepseek-flash",
                modelId = "deepseek-flash",
                displayName = "DeepSeek Flash",
                ownedBy = "deepseek",
                inputModalities = listOf(Model.TEXT_MODALITY, Model.IMAGE_MODALITY),
                toolCall = true,
                reasoning = true,
                structuredOutput = true,
                contextWindow = 1_048_576,
            ),
        ),
        ProviderSourceTypes.MOONSHOT to listOf(
            officialModel(
                id = "builtin-kimi-k3",
                modelId = "kimi-k3",
                displayName = "Kimi K3",
                ownedBy = "moonshot",
                inputModalities = listOf(Model.TEXT_MODALITY, Model.IMAGE_MODALITY, "video"),
                toolCall = true,
                reasoning = true,
                structuredOutput = true,
                contextWindow = 1_048_576,
            ),
            officialModel(
                id = "builtin-kimi-k2-7-code",
                modelId = "kimi-k2.7-code",
                displayName = "Kimi K2.7 Code",
                ownedBy = "moonshot",
                inputModalities = listOf(Model.TEXT_MODALITY, Model.IMAGE_MODALITY, "video"),
                toolCall = true,
                reasoning = true,
                structuredOutput = true,
                contextWindow = 256_000,
            ),
            officialModel(
                id = "builtin-kimi-k2-7-code-highspeed",
                modelId = "kimi-k2.7-code-highspeed",
                displayName = "Kimi K2.7 Code HighSpeed",
                ownedBy = "moonshot",
                inputModalities = listOf(Model.TEXT_MODALITY, Model.IMAGE_MODALITY, "video"),
                toolCall = true,
                reasoning = true,
                structuredOutput = true,
                contextWindow = 256_000,
            ),
            officialModel(
                id = "builtin-kimi-k2-6",
                modelId = "kimi-k2.6",
                displayName = "Kimi K2.6",
                ownedBy = "moonshot",
                inputModalities = listOf(Model.TEXT_MODALITY, Model.IMAGE_MODALITY, "video"),
                toolCall = true,
                reasoning = true,
                structuredOutput = true,
                contextWindow = 256_000,
            ),
        ),
        ProviderSourceTypes.MIMO to listOf(
            officialModel(
                id = "builtin-mimo-v2-6-pro",
                modelId = "mimo-v2.6-pro",
                displayName = "MiMo V2.6 Pro",
                ownedBy = "xiaomi",
                inputModalities = listOf(Model.TEXT_MODALITY, Model.IMAGE_MODALITY, "video", "audio"),
                toolCall = true,
                reasoning = true,
                structuredOutput = true,
                contextWindow = 1_000_000,
            ),
            officialModel(
                id = "builtin-mimo-v2-6-flash",
                modelId = "mimo-v2.6-flash",
                displayName = "MiMo V2.6 Flash",
                ownedBy = "xiaomi",
                inputModalities = listOf(Model.TEXT_MODALITY, Model.IMAGE_MODALITY, "video", "audio"),
                toolCall = true,
                reasoning = true,
                structuredOutput = true,
                contextWindow = 1_000_000,
            ),
            officialModel(
                id = "builtin-mimo-v2-5-pro",
                modelId = "mimo-v2.5-pro",
                displayName = "MiMo V2.5 Pro",
                ownedBy = "xiaomi",
                toolCall = true,
                reasoning = true,
                structuredOutput = true,
                contextWindow = 1_000_000,
            ),
            officialModel(
                id = "builtin-mimo-v2-5",
                modelId = "mimo-v2.5",
                displayName = "MiMo V2.5",
                ownedBy = "xiaomi",
                inputModalities = listOf(Model.TEXT_MODALITY, Model.IMAGE_MODALITY, "video", "audio"),
                toolCall = true,
                reasoning = true,
                structuredOutput = true,
                contextWindow = 1_000_000,
            ),
        ),
        ProviderSourceTypes.MINIMAX to listOf(
            officialModel(
                id = "builtin-minimax-m3",
                modelId = "MiniMax-M3",
                displayName = "MiniMax M3",
                ownedBy = "minimax",
                inputModalities = listOf(Model.TEXT_MODALITY, Model.IMAGE_MODALITY, "video"),
                toolCall = true,
                reasoning = true,
                contextWindow = 1_000_000,
            ),
        ),
        ProviderSourceTypes.STEPFUN to listOf(
            officialModel(
                id = "builtin-stepfun-step-5-preview",
                modelId = "step-5-preview",
                displayName = "Step 5 Preview",
                ownedBy = "stepfun",
                inputModalities = listOf(Model.TEXT_MODALITY, Model.IMAGE_MODALITY, "video"),
                toolCall = true,
                reasoning = true,
                structuredOutput = true,
                contextWindow = 1_000_000,
            ),
            officialModel(
                id = "builtin-stepfun-step-3-7-flash",
                modelId = "step-3.7-flash",
                displayName = "Step 3.7 Flash",
                ownedBy = "stepfun",
                inputModalities = listOf(Model.TEXT_MODALITY, Model.IMAGE_MODALITY, "video"),
                toolCall = true,
                reasoning = true,
                contextWindow = 256_000,
            ),
        ),
    )

    fun modelsForProvider(provider: ProviderSetting): List<Model> {
        val catalogId = catalogIdFor(provider)
        return (modelsForCatalogId(catalogId) + bailianMediaModelsFor(provider, catalogId))
            .map { it.withCatalogReasoningCapabilities(catalogId) }
            .withStableSortOrder()
    }

    /** Candidates for explicit adoption on an existing connection. Never rewrites stored rows. */
    fun missingBailianMediaModels(provider: ProviderSetting): List<Model> {
        val existingIds = provider.models.mapTo(mutableSetOf()) { it.id }
        val existingModelIds = provider.models.mapTo(mutableSetOf()) { it.modelId.trim().lowercase() }
        val nextSortOrder = (provider.models.maxOfOrNull { it.sortOrder } ?: -1) + 1
        return bailianMediaModelsFor(provider, catalogIdFor(provider))
            .filterNot { it.id in existingIds || it.modelId in existingModelIds }
            .mapIndexed { index, model -> model.copy(sortOrder = nextSortOrder + index) }
    }

    fun modelsAddedSince(provider: ProviderSetting, revision: Int): List<Model> {
        val catalogId = catalogIdFor(provider) ?: return emptyList()
        val addedIds = additionsByRevision
            .filterKeys { it > revision }
            .values
            .flatMap { it[catalogId].orEmpty() }
            .toSet()
        val missingMediaIds = if (catalogId == ProviderSourceTypes.BAILIAN && revision < BAILIAN_MEDIA_REVISION) {
            missingBailianMediaModels(provider).mapTo(mutableSetOf()) { it.modelId }
        } else {
            emptySet()
        }
        return modelsForProvider(provider).filter {
            it.modelId in addedIds && (it.modelId !in bailianMediaById || it.modelId in missingMediaIds)
        }
    }

    private val allOfficialById: Map<String, Pair<String, Model>> by lazy {
        buildMap {
            modelsByCatalogId.forEach { (catalogId, models) ->
                models.forEach { model -> putIfAbsent(model.modelId.lowercase(), catalogId to model) }
            }
        }
    }

    fun enrich(provider: ProviderSetting, models: List<Model>): List<Model> {
        val catalogId = catalogIdFor(provider)
        val catalogEnriched = enrich(catalogId, models)
        if (provider is io.github.mangi.nexo.data.model.GeminiProviderSetting) {
            return catalogEnriched.map { model ->
                if (!model.catalogAcceptsChat()) model
                else model.copy(
                    tryUnknownCapabilities = true,
                    contextWindow = model.contextWindow ?: DEFAULT_FALLBACK_CONTEXT_WINDOW,
                )
            }
        }
        val enriched = applyInferredDefaults(
            models = catalogEnriched,
            isLocal = ProviderEndpoint.isLocalOrPrivate(provider.baseUrl),
        )
        if (!supportsBailianMediaCatalog(provider, catalogId)) return enriched
        // /models can be ID-only or report generic chat metadata. Normalize only the exact
        // published media IDs observed in this response; absence says nothing about entitlement.
        return enriched.map { discovered ->
            val preset = bailianMediaById[discovered.modelId.trim().lowercase()]
            if (preset == null || discovered.source != ModelSource.REMOTE) return@map discovered
            discovered.copy(
                displayName = discovered.displayName.takeUnless { it.isBlank() || it == discovered.modelId }
                    ?: preset.displayName,
                ownedBy = discovered.ownedBy ?: preset.ownedBy,
                contextWindow = null,
                inputModalities = preset.inputModalities,
                outputModalities = preset.outputModalities,
                attachment = preset.attachment,
                toolCall = false,
                tryUnknownCapabilities = false,
                reasoning = false,
                reasoningCapabilities = null,
                structuredOutput = false,
                supportsTemperature = false,
            )
        }
    }

    internal fun enrich(catalogId: String?, models: List<Model>): List<Model> {
        val scopedById = catalogId?.let { id ->
            modelsByCatalogId[id]?.associate { it.modelId.lowercase() to (id to it) }
        }
        return models.map { model ->
            val key = model.modelId.lowercase()
            val strippedKey = key.substringAfterLast('/', key).substringBefore(':')
            val (resolvedCatalogId, official) = scopedById?.get(key)
                ?: allOfficialById[key]
                ?: scopedById?.get(strippedKey)
                ?: allOfficialById[strippedKey]
                ?: return@map model
            model.copy(
                displayName = model.displayName
                    .takeUnless { it.isBlank() || it == model.modelId }
                    ?: official.displayName,
                ownedBy = model.ownedBy ?: official.ownedBy,
                contextWindow = model.contextWindow ?: official.contextWindow,
                inputModalities = model.inputModalities.ifEmpty { official.inputModalities },
                outputModalities = model.outputModalities.ifEmpty { official.outputModalities },
                attachment = model.attachment ?: official.attachment,
                toolCall = model.toolCall ?: official.toolCall,
                reasoning = model.reasoning ?: official.reasoning,
                reasoningCapabilities = if (model.reasoning == false) {
                    null
                } else {
                    model.reasoningCapabilities
                        ?: official.withCatalogReasoningCapabilities(resolvedCatalogId).reasoningCapabilities
                },
                structuredOutput = model.structuredOutput ?: official.structuredOutput,
                supportsTemperature = model.supportsTemperature ?: official.supportsTemperature,
            )
        }
    }

    private fun applyInferredDefaults(models: List<Model>, isLocal: Boolean): List<Model> {
        val catalogMedian = ModelCapabilityInference.medianContextWindow(models.mapNotNull { it.contextWindow })
        return models.map { model ->
            if (!model.catalogAcceptsChat()) return@map model
            val inferred = ModelCapabilityInference.infer(
                modelId = model.modelId,
                ownedBy = model.ownedBy,
                isLocal = isLocal,
                catalogMedianContext = catalogMedian,
            )
            val resolvedAttachment = model.attachment ?: inferred.supportsVisionInput
            val resolvedInputModalities = if (model.inputModalities.isEmpty()) {
                buildList {
                    add(Model.TEXT_MODALITY)
                    if (resolvedAttachment == true) add(Model.IMAGE_MODALITY)
                }
            } else {
                model.inputModalities
            }
            val resolvedOutputModalities = if (model.outputModalities.isEmpty() && inferred.supportsImageOutput == true) {
                listOf(Model.TEXT_MODALITY, Model.IMAGE_MODALITY)
            } else {
                model.outputModalities
            }
            model.copy(
                contextWindow = model.contextWindow ?: inferred.contextWindow ?: DEFAULT_FALLBACK_CONTEXT_WINDOW,
                toolCall = model.toolCall ?: inferred.supportsTools ?: true,
                reasoning = model.reasoning ?: inferred.supportsReasoning,
                structuredOutput = model.structuredOutput ?: true,
                tryUnknownCapabilities = true,
                attachment = resolvedAttachment,
                inputModalities = resolvedInputModalities,
                outputModalities = resolvedOutputModalities,
            )
        }
    }

    private fun modelsForCatalogId(catalogId: String?): List<Model> =
        modelsByCatalogId[catalogId].orEmpty()

    private fun Model.withCatalogReasoningCapabilities(catalogId: String?): Model =
        copy(
            reasoningCapabilities = reasoningCapabilities
                ?: catalogId?.let { ReasoningCapabilityResolver.catalogCapabilities(it, modelId) }
        )

    private fun List<Model>.withStableSortOrder(): List<Model> =
        mapIndexed { index, model -> model.copy(sortOrder = index) }

    private fun catalogIdFor(provider: ProviderSetting): String? {
        val resolved = ProviderSourceRegistry.resolve(provider)
        if (resolved != ProviderSourceTypes.CUSTOM) return resolved
        val endpointMode = when (provider) {
            is OpenAiCompatibleProviderSetting -> provider.endpointMode
            is CustomProviderSetting -> provider.endpointMode
            else -> null
        }
        return ProviderSourceTypes.OPENAI.takeIf { endpointMode == OpenAiEndpointMode.RESPONSES }
    }

    private fun supportsBailianMediaCatalog(provider: ProviderSetting, catalogId: String?): Boolean {
        if (catalogId != ProviderSourceTypes.BAILIAN || provider.authMode != ProviderAuthModes.API_KEY ||
            provider.customHeaders.isNotEmpty() || provider.customBody.isNotEmpty()
        ) return false
        val endpointMode = when (provider) {
            is OpenAiCompatibleProviderSetting -> provider.endpointMode
            is CustomProviderSetting -> provider.endpointMode
            else -> return false
        }
        if (endpointMode != OpenAiEndpointMode.CHAT_COMPLETIONS) return false
        val url = provider.baseUrl.toHttpUrlOrNull() ?: return false
        return url.isHttps && url.host == "dashscope.aliyuncs.com" && url.port == 443 &&
            url.username.isEmpty() && url.password.isEmpty() && url.query == null && url.fragment == null &&
            url.encodedPath in setOf("/compatible-mode/v1", "/compatible-mode/v1/")
    }

    private fun bailianMediaModelsFor(provider: ProviderSetting, catalogId: String?): List<Model> {
        if (!supportsBailianMediaCatalog(provider, catalogId)) return emptyList()
        if (provider.id == BuiltinProviders.BAILIAN_ID) return bailianMediaModels
        // Room uses a globally unique row ID. Keep bindings stable without sharing IDs across providers.
        return bailianMediaModels.map { model ->
            val id = UUID.nameUUIDFromBytes("nexo-bailian-media:${provider.id}:${model.modelId}".toByteArray(Charsets.UTF_8))
            model.copy(id = id.toString(), isBuiltIn = false)
        }
    }

    private fun bailianMediaModel(
        modelId: String,
        displayName: String,
        output: String,
        imageInput: Boolean = false,
    ): Model =
        officialModel(
            id = "builtin-bailian-${modelId.replace('.', '-')}",
            modelId = modelId,
            displayName = displayName,
            ownedBy = "wan",
            inputModalities = if (imageInput) listOf(Model.TEXT_MODALITY, Model.IMAGE_MODALITY)
                else listOf(Model.TEXT_MODALITY),
            outputModalities = listOf(output),
            attachment = imageInput,
            toolCall = false,
            reasoning = false,
            structuredOutput = false,
            supportsTemperature = false,
        )

    private fun officialModel(
        id: String,
        modelId: String,
        displayName: String,
        ownedBy: String,
        inputModalities: List<String> = listOf(Model.TEXT_MODALITY),
        outputModalities: List<String> = listOf(Model.TEXT_MODALITY),
        contextWindow: Int? = null,
        attachment: Boolean? = null,
        toolCall: Boolean? = null,
        reasoning: Boolean? = null,
        structuredOutput: Boolean? = null,
        supportsTemperature: Boolean? = null,
    ): Model =
        Model(
            id = id,
            modelId = modelId,
            displayName = displayName,
            ownedBy = ownedBy,
            isBuiltIn = true,
            source = ModelSource.CATALOG,
            contextWindow = contextWindow,
            inputModalities = inputModalities,
            outputModalities = outputModalities,
            attachment = attachment,
            toolCall = toolCall,
            reasoning = reasoning,
            structuredOutput = structuredOutput,
            supportsTemperature = supportsTemperature,
        )
}
