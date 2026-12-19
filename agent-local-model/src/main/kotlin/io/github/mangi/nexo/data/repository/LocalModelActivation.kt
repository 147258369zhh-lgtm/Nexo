package io.github.mangi.nexo.data.repository

import com.google.ai.edge.litertlm.ModelInfo
import io.github.mangi.nexo.agent.model.mnn.MnnModelPackage
import io.github.mangi.nexo.data.model.CustomProviderSetting
import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.ModelSource
import io.github.mangi.nexo.data.model.OpenAiEndpointMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Local model artifacts are kept as user-managed files. A downloaded artifact is not treated as
 * an API endpoint: binding it to a provider still requires an OpenAI-compatible local runtime.
 */
private data class NativeLiteRtModelInfo(
    val maxContextTokens: Int?,
    val supportsVision: Boolean,
    val supportsThinking: Boolean,
)

internal suspend fun LocalModelStore.bindRuntime(
    recordId: String,
    endpoint: String,
    serverModelId: String,
    contextWindow: Int,
    supportsTools: Boolean,
    supportsVision: Boolean,
    forcedProviderId: String? = null,
): LocalModelBinding = withContext(Dispatchers.IO) {
    val normalizedEndpoint = validateServiceEndpoint(endpoint)
    require(serverModelId.isNotBlank()) { "服务模型 ID 不能为空" }
    require(contextWindow in 1_024..1_048_576) { "上下文长度需在 1K 到 1M 之间" }
    val record = synchronized(catalogLock) {
        mutableModels.value.firstOrNull { it.id == recordId }
            ?: throw IllegalArgumentException("本地模型记录不存在")
    }
    // 每个服务地址一个 Provider：同一个端口上的多个模型共享 Provider，不同端口互不覆盖 baseUrl。
    val providerId = forcedProviderId ?: providerIdFor(normalizedEndpoint)
    val provider = providers.providerById(providerId) ?: providers.addProvider(
        CustomProviderSetting(
            id = providerId,
            name = "本地模型运行时",
            baseUrl = normalizedEndpoint,
            sourceType = "custom",
            endpointMode = OpenAiEndpointMode.CHAT_COMPLETIONS,
            isEnabled = true,
            isBuiltIn = false,
        ),
    )
    if (provider.apiKey.isNotBlank() || provider.customHeaders.isNotEmpty() || provider.customBody.isNotEmpty()) {
        requireMatchingProvider(normalizedEndpoint, provider)
    }
    if (provider is CustomProviderSetting && (provider.baseUrl != normalizedEndpoint || !provider.isEnabled)) {
        providers.updateProvider(
            provider.copy(baseUrl = normalizedEndpoint, isEnabled = true),
        )
    }
    val selectionId = record.boundModelSelectionId?.takeIf { existing ->
        provider.models.any { it.id == existing }
    } ?: "local-model-${record.sha256.take(16)}"
    val modalities = buildList {
        add(Model.TEXT_MODALITY)
        if (supportsVision) add(Model.IMAGE_MODALITY)
        addAll(record.inputModalities.filterNot { it == Model.IMAGE_MODALITY || it == Model.TEXT_MODALITY })
    }.distinct()
    providers.saveModel(
        providerId,
        Model(
            id = selectionId,
            modelId = serverModelId.trim(),
            displayName = record.displayName,
            isEnabled = true,
            contextWindow = contextWindow,
            contextWindowOverride = contextWindow,
            inputModalities = modalities,
            outputModalities = record.outputModalities,
            attachment = supportsVision,
            toolCall = supportsTools,
            reasoning = record.supportsReasoning,
            source = ModelSource.LOCAL,
            createdAt = record.installedAt,
        ),
    )
    mutateRecord(record.id) {
        it.copy(
            serviceEndpoint = normalizedEndpoint,
            serverModelId = serverModelId.trim(),
            contextWindow = contextWindow,
            supportsTools = supportsTools,
            inputModalities = modalities,
            boundProviderId = providerId,
            boundModelSelectionId = selectionId,
        )
    }
    LocalModelBinding(providerId, selectionId)
}

/**
 * Makes a downloaded LiteRT-LM or GGUF artifact an in-process model. No endpoint or API key is
 * requested from the user; ProviderClientFactory routes the generated provider to the exact
 * bundled runtime for the file format.
 */
internal suspend fun LocalModelStore.activateRuntime(recordId: String): LocalModelBinding = withContext(Dispatchers.IO) {
    val context = requireContext()
    val source = synchronized(catalogLock) {
        mutableModels.value.firstOrNull { it.id == recordId }
            ?: readCatalog(context).models.firstOrNull { it.id == recordId }
            ?: throw IllegalArgumentException("本地模型记录不存在")
    }
    require(source.format in setOf(LocalModelFormat.LITERT_LM, LocalModelFormat.GGUF, LocalModelFormat.MNN)) {
        "该模型格式需要兼容的外部运行时；内置引擎支持 .litertlm、.gguf 和 MNN 目录"
    }
    require(
        Model.TEXT_MODALITY in source.outputModalities &&
            "audio" !in source.outputModalities &&
            "embedding" !in source.outputModalities,
    ) {
        "该文件是语音、嵌入或其他专用组件，不能作为聊天模型启动"
    }
    val settings = source.runtimeSettings.validated()
    val sourcePath = artifactFile(context, source)
    if (source.format == LocalModelFormat.MNN) {
        require(MnnModelPackage.isModelDirectory(sourcePath)) { "MNN 模型目录已丢失或不完整，请重新导入" }
    } else {
        require(sourcePath.isFile) { "模型文件已丢失，请重新导入或下载" }
    }
    val endpoint = when (source.format) {
        LocalModelFormat.LITERT_LM -> BUILTIN_LITERT_ENDPOINT
        LocalModelFormat.GGUF -> BUILTIN_GGUF_ENDPOINT
        LocalModelFormat.MNN -> BUILTIN_MNN_ENDPOINT
        else -> error("unsupported built-in model format")
    }
    val providerId = when (source.format) {
        LocalModelFormat.LITERT_LM -> BUILTIN_PROVIDER_ID
        LocalModelFormat.GGUF -> BUILTIN_GGUF_PROVIDER_ID
        LocalModelFormat.MNN -> BUILTIN_MNN_PROVIDER_ID
        else -> error("unsupported built-in provider")
    }
    val nativeInfo = if (source.format == LocalModelFormat.LITERT_LM) {
        runCatching {
            ModelInfo.from(sourcePath.absolutePath).use { info ->
                val llm = info as? ModelInfo.Llm
                NativeLiteRtModelInfo(
                    maxContextTokens = info.maxContextTokens().takeIf { it > 0 },
                    supportsVision = info.inputModalities().vision,
                    supportsThinking = llm?.supportsThinking() == true,
                )
            }
        }.onFailure { (it as? Exception)?.rethrowStop() }.getOrNull()
    } else {
        null
    }
    val nativeSettings = if (nativeInfo?.supportsVision == true) {
        settings.copy(imageInputEnabled = true)
    } else {
        settings
    }
    val nativeContextWindow = nativeInfo?.maxContextTokens
        ?.let { max -> minOf(nativeSettings.contextWindow, max) }
        ?: nativeSettings.contextWindow
    val nativeInputModalities = buildList {
        add(Model.TEXT_MODALITY)
        if (nativeInfo?.supportsVision == true) add(Model.IMAGE_MODALITY)
    }
    val binding = bindToProvider(
        recordId = source.id,
        endpoint = endpoint,
        serverModelId = source.id,
        contextWindow = nativeContextWindow,
        // Text chat models now use the in-process text tool bridge implemented by all three
        // bundled engines. Dedicated ASR/TTS/embedding artifacts are rejected above and never
        // receive chat tool capability.
        supportsTools = true,
        supportsVision = nativeInfo?.supportsVision == true,
        forcedProviderId = providerId,
    )
    mutateRecord(source.id) {
        it.copy(
            runtime = when (source.format) {
                LocalModelFormat.LITERT_LM -> LocalModelRuntime.BUILT_IN_LITERT_LM
                LocalModelFormat.GGUF -> LocalModelRuntime.BUILT_IN_LLAMA_CPP
                else -> LocalModelRuntime.BUILT_IN_MNN
            },
            runtimeSettings = nativeSettings.copy(contextWindow = nativeContextWindow),
            supportsTools = true,
            supportsReasoning = nativeInfo?.supportsThinking ?: source.supportsReasoning,
            inputModalities = if (nativeInfo != null) nativeInputModalities else source.inputModalities,
            contextWindow = nativeContextWindow,
        )
    }
    binding
}

/** Selects an already loaded built-in model. Call this only after warm-up succeeds so a
 * device-specific load failure never becomes the global default model. */
internal suspend fun LocalModelStore.selectRuntime(recordId: String, expectedRevision: Long) = withContext(Dispatchers.IO) {
    val record = synchronized(catalogLock) { mutableModels.value.firstOrNull { it.id == recordId } }
        ?: throw IllegalArgumentException("本地模型记录不存在")
    require(record.runtime in setOf(
        LocalModelRuntime.BUILT_IN_LITERT_LM,
        LocalModelRuntime.BUILT_IN_LLAMA_CPP,
        LocalModelRuntime.BUILT_IN_MNN,
    )) {
        "本地模型尚未完成内置运行时注册"
    }
    val selectionId = requireNotNull(record.boundModelSelectionId) {
        "本地模型尚未连接到模型选择器"
    }
    val providerId = requireNotNull(record.boundProviderId) { "本地模型缺少 Provider 记录" }
    providers.selectAfterWarmup(requireContext(), providerId, selectionId, expectedRevision)
}

internal suspend fun LocalModelStore.changeRuntimeSettings(
    recordId: String,
    transform: (LocalModelRuntimeSettings) -> LocalModelRuntimeSettings,
): LocalModelRecord {
    val record = mutateRecord(recordId) {
        val normalized = transform(it.runtimeSettings).validated()
        it.copy(
            runtimeSettings = normalized,
            contextWindow = normalized.contextWindow,
        )
    }
    val providerId = record.boundProviderId
    val selectionId = record.boundModelSelectionId
    if (providerId != null && selectionId != null) {
        providers.providerById(providerId)?.models
            ?.firstOrNull { it.id == selectionId }
            ?.let { model ->
                providers.saveModel(
                    providerId,
                    model.copy(
                        contextWindow = record.runtimeSettings.contextWindow,
                        contextWindowOverride = record.runtimeSettings.contextWindow,
                        inputModalities = record.inputModalities,
                        attachment = record.supportsVision,
                    ),
                )
            }
    }
    return record
}

/** 每个服务地址一个 Provider；默认端口沿用历史 id，保证既有绑定不失效。 */
private fun LocalModelStore.providerIdFor(endpoint: String): String =
    if (endpoint == LocalModelRecord.DEFAULT_LOCAL_SERVICE_ENDPOINT) {
        PROVIDER_ID
    } else {
        "$PROVIDER_ID-${LocalModelFiles.shortHash(endpoint, 8)}"
    }
