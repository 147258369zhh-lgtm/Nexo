package io.github.mangi.nexo.agent.cli

import io.github.mangi.nexo.agent.runtime.AgentTokenPriceStore
import android.content.Context
import io.github.mangi.nexo.agent.cloud.CloudDocumentTools
import io.github.mangi.nexo.agent.cloud.CloudToolContext
import io.github.mangi.nexo.agent.memory.LocalEmbeddingMemoryProvider
import io.github.mangi.nexo.agent.memory.MemoryEmbeddingRegistry
import io.github.mangi.nexo.agent.model.BudgetedAgentProvider
import io.github.mangi.nexo.agent.model.LocalEmbeddingRuntime
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.model.ProviderClientFactory
import io.github.mangi.nexo.agent.model.ProviderEvent
import io.github.mangi.nexo.agent.model.ProviderRequest
import io.github.mangi.nexo.agent.model.ProviderRequestPurpose
import io.github.mangi.nexo.agent.model.completeSuspend
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.agent.runtime.AgentTokenUsage
import io.github.mangi.nexo.agent.terminal.TerminalPrivateStorage
import io.github.mangi.nexo.agent.terminal.TerminalRuntime
import io.github.mangi.nexo.application.model.NexoModelCatalog
import io.github.mangi.nexo.data.model.CustomBody
import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.ProviderTypes
import io.github.mangi.nexo.data.repository.CloudToolsSettingsRepository
import io.github.mangi.nexo.data.repository.LocalModelFormat
import io.github.mangi.nexo.data.repository.LocalModelRecord
import io.github.mangi.nexo.data.repository.LocalModelRepository
import io.github.mangi.nexo.data.repository.RuntimeConfigRepository
import java.io.File
import java.nio.file.Files
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import org.json.JSONArray
import org.json.JSONObject

internal object NexoCliWorkspacePathResolver {
    fun workspaceRoot(context: Context): File =
        TerminalPrivateStorage.workspace(context.applicationContext.filesDir).canonicalFile

    fun resolveExistingWorkspaceFile(context: Context, rawPath: String): File? {
        val root = workspaceRoot(context)
        val candidate = mapToHostFile(root, rawPath) ?: return null
        val canonical = runCatching { candidate.canonicalFile }.getOrNull() ?: return null
        if (!canonical.toPath().startsWith(root.toPath())) return null
        if (!canonical.isFile || Files.isSymbolicLink(canonical.toPath())) return null
        return canonical
    }

    fun resolveWritableWorkspaceTarget(context: Context, rawPath: String): File? {
        val root = workspaceRoot(context)
        val candidate = mapToHostFile(root, rawPath) ?: return null
        val canonical = runCatching { candidate.canonicalFile }.getOrNull() ?: return null
        if (canonical == root || !canonical.toPath().startsWith(root.toPath())) return null
        return canonical
    }

    fun toGuestPath(context: Context, hostFile: File): String? {
        val root = workspaceRoot(context).toPath()
        val target = runCatching { hostFile.canonicalFile.toPath() }.getOrNull() ?: return null
        if (!target.startsWith(root)) return null
        val rel = root.relativize(target).toString().replace(File.separatorChar, '/')
        return if (rel.isEmpty()) TerminalRuntime.LINUX_WORKSPACE_PATH else "${TerminalRuntime.LINUX_WORKSPACE_PATH}/$rel"
    }

    private fun mapToHostFile(root: File, rawPath: String): File? {
        val trimmed = rawPath.trim()
        if (trimmed.isEmpty() || '\u0000' in trimmed) return null
        val wsPrefix = TerminalRuntime.LINUX_WORKSPACE_PATH.trimEnd('/')
        val inputsPrefix = TerminalRuntime.LINUX_INPUTS_PATH.trimEnd('/')
        return when {
            trimmed == wsPrefix -> root
            trimmed.startsWith("$wsPrefix/") -> File(root, trimmed.removePrefix("$wsPrefix/"))
            trimmed == inputsPrefix -> root
            trimmed.startsWith("$inputsPrefix/") -> File(root, trimmed.removePrefix("$inputsPrefix/"))
            File(trimmed).isAbsolute -> File(trimmed)
            else -> File(root, trimmed)
        }
    }
}

internal fun NexoCliOpenAiProxy.Companion.default(contextProvider: () -> Context?): NexoCliOpenAiProxy = NexoCliOpenAiProxy(
    backend = object : OpenAiProxyBackend {
        override suspend fun listModels(): List<CliModelDescriptor> {
            val ctx = contextProvider() ?: error("Host context unavailable")
            return NexoCliModelBridge.listModels(ctx, localOnly = false)
        }

        override suspend fun completeChat(request: CliLlmCompletionRequest): CliLlmCompletionResult {
            val ctx = contextProvider() ?: error("Host context unavailable")
            return NexoCliModelBridge.complete(ctx, request)
        }

        override suspend fun embed(text: String, modelId: String?, localOnly: Boolean): CliEmbeddingResult {
            val ctx = contextProvider() ?: error("Host context unavailable")
            return NexoCliModelBridge.embed(ctx, text, localOnly = localOnly, modelId = modelId)
        }
    },
)

internal object NexoCliModelBridge {
    suspend fun listModels(context: Context, localOnly: Boolean = false): List<CliModelDescriptor> =
        withContext(Dispatchers.IO) {
            val out = mutableListOf<CliModelDescriptor>()
            val seen = mutableSetOf<String>()
            cliResult { LocalModelRepository.init(context.applicationContext) }
            LocalModelRepository.models.value.forEach { rec ->
                if (!isLocalArtifactPresent(context, rec)) return@forEach
                val isEmbed = "embedding" in rec.outputModalities
                val isText = Model.TEXT_MODALITY in rec.outputModalities || isEmbed
                if (!isText) return@forEach
                val id = rec.id
                if (seen.add(id)) {
                    out += CliModelDescriptor(
                        id = id,
                        displayName = rec.displayName,
                        providerId = providerIdForLocalFormat(rec.format),
                        isLocal = true,
                        supportsVision = rec.supportsVision,
                        isEmbedding = isEmbed,
                    )
                }
            }
            if (!localOnly) {
                val snap = cliResult { NexoModelCatalog.ensureLoadedSnapshot() }.getOrNull()
                snap?.providers.orEmpty().forEach { provider ->
                    if (!provider.isEnabled) return@forEach
                    val ready = snap?.credentialReady?.get(provider.id) ?: false
                    if (!ready) return@forEach
                    val isLocalProv = NexoModelCatalog.isLocalBuiltInProvider(provider.id)
                    provider.models.filter { it.isEnabled }.forEach { model ->
                        if (seen.add(model.modelId)) {
                            out += CliModelDescriptor(
                                id = model.modelId,
                                displayName = model.displayName.ifBlank { model.modelId },
                                providerId = provider.id,
                                isLocal = isLocalProv,
                                supportsVision = Model.IMAGE_MODALITY in model.inputModalities,
                                isEmbedding = false,
                            )
                        }
                    }
                }
            }
            out
        }

    suspend fun complete(context: Context, req: CliLlmCompletionRequest): CliLlmCompletionResult =
        withContext(Dispatchers.IO) {
            val baseConfig = resolveConfig(context, req.modelId, req.localOnly, req.requireVision)
                ?: error(
                    if (req.localOnly) "未找到可用的本地离线文本模型，请先在本地模型页安装并启用"
                    else "未配置可用模型，请先在设置中配置云端或本地模型",
                )
            val config = applyRequestParameters(baseConfig, req)
            val runController = AgentRunController()
            if (req.localOnly) runController.requireOnDeviceProcessing()
            val provider = BudgetedAgentProvider.wrap(ProviderClientFactory.getClient(config))
            val startedAt = System.currentTimeMillis()
            var usage: AgentTokenUsage? = null
            val requestTools = req.tools ?: JSONArray()
            val response = provider.completeSuspend(
                request = ProviderRequest(
                    config = config,
                    messages = req.messages,
                    tools = requestTools,
                    purpose = ProviderRequestPurpose.CHAT,
                    contextOutputTokenCeiling = req.maxTokens,
                ),
                runController = runController,
            ) { event ->
                if (event is ProviderEvent.Usage) usage = event.usage
            }
            io.github.mangi.nexo.agent.runtime.AgentRunMetricsStore.recordUtilityModelUsage(
                prices = ::AgentTokenPriceStore,
                operation = "cli_llm",
                providerId = config.providerId,
                modelId = config.model,
                modelName = config.model,
                usage = usage,
                durationMs = System.currentTimeMillis() - startedAt,
                succeeded = true,
                context = context,
            )
            val msg = response.assistantMessage
            val content = extractTextContent(msg.opt("content"))
            val reasoning = msg.optString("reasoning_content").orEmpty()
            val toolCalls = msg.optJSONArray("tool_calls")?.takeIf { it.length() > 0 }
            CliLlmCompletionResult(
                model = config.model,
                providerId = config.providerId,
                isLocal = config.isEmbeddedLocalTextModel(),
                content = content,
                reasoningContent = reasoning,
                finishReason = response.stopReason.name.lowercase(Locale.ROOT),
                promptTokens = usage?.inputTokens ?: 0,
                completionTokens = usage?.outputTokens ?: 0,
                toolCalls = toolCalls,
            )
        }

    internal fun applyRequestParameters(
        config: ModelConfig,
        req: CliLlmCompletionRequest,
    ): ModelConfig {
        val overrides = linkedMapOf<String, CustomBody>()
        req.temperature?.takeIf { !it.isNaN() && !it.isInfinite() }?.let {
            overrides["temperature"] = CustomBody("temperature", JsonPrimitive(it.coerceIn(0.0, 2.0)))
        }
        req.topP?.takeIf { !it.isNaN() && !it.isInfinite() }?.let {
            overrides["top_p"] = CustomBody("top_p", JsonPrimitive(it.coerceIn(0.0, 1.0)))
        }
        req.maxTokens?.takeIf { it > 0 }?.let {
            overrides["max_tokens"] = CustomBody("max_tokens", JsonPrimitive(it.coerceIn(1, 32_768)))
        }
        req.toolChoice?.let { choice ->
            val elem = when (choice) {
                is String -> JsonPrimitive(choice)
                is JSONObject -> runCatching { Json.parseToJsonElement(choice.toString()) }.getOrNull()
                else -> null
            }
            if (elem != null) overrides["tool_choice"] = CustomBody("tool_choice", elem)
        }
        if (overrides.isEmpty()) return config
        val merged = config.customBody.filterNot { it.key in overrides } + overrides.values
        return config.copy(customBody = merged)
    }

    suspend fun embed(
        context: Context,
        text: String,
        localOnly: Boolean = false,
        modelId: String? = null,
    ): CliEmbeddingResult = withContext(Dispatchers.IO) {
        val trimmed = text.trim()
        require(trimmed.isNotEmpty()) { "Embedding text must not be empty" }
        val registryProvider = MemoryEmbeddingRegistry.provider
        if (modelId.isNullOrBlank() && registryProvider != null && cliResult { registryProvider.isReady() }.getOrDefault(false)) {
            registryProvider.embed(trimmed)?.takeIf { it.isNotEmpty() }?.let { vec ->
                return@withContext CliEmbeddingResult(
                    model = registryProvider.modelId,
                    vector = vec,
                    isLocal = registryProvider.modelId.startsWith("local:"),
                )
            }
        }
        cliResult { LocalModelRepository.init(context.applicationContext) }
        val localRecord = resolveLocalEmbeddingRecord(context, modelId)
        if (localRecord != null) {
            val res = LocalEmbeddingRuntime.embed(context.applicationContext, localRecord, trimmed)
            return@withContext CliEmbeddingResult(
                model = "local:${localRecord.id}",
                vector = res.vector,
                isLocal = true,
            )
        }
        if (localOnly) {
            error("未找到可用的本地向量模型（LiteRT-LM Embedding）")
        }
        val cloudConfig = CloudToolsSettingsRepository.resolveRuntimeConfig(context.applicationContext)
        if (!cloudConfig.credentials.configured("bailian")) {
            error("未安装本地向量模型且未配置云端百炼 Embedding 凭据")
        }
        var capturedVector: FloatArray? = null
        var capturedModel = modelId?.takeIf(String::isNotBlank) ?: cloudConfig.settings.bailian.embeddingModel
        val cloudCtx = CloudToolContext(
            androidContext = context.applicationContext,
            controller = AgentRunController(),
            resolveInput = { error("Unexpected file input") },
            saveOutput = { _, _, bytes ->
                runCatching {
                    val parsed = JSONObject(bytes.toString(Charsets.UTF_8))
                    val arr = parsed.optJSONArray("data")?.optJSONObject(0)?.optJSONArray("embedding")
                    if (arr != null && arr.length() > 0) {
                        capturedVector = FloatArray(arr.length()) { i -> arr.getDouble(i).toFloat() }
                    }
                    parsed.optString("model").takeIf(String::isNotBlank)?.let { capturedModel = it }
                }
                JSONObject().put("ok", true)
            },
            scopeKey = "cli-embed",
        )
        val args = JSONObject()
            .put("operation", "embedding")
            .put("texts", JSONArray().put(trimmed))
            .put("request_id", "cli-emb-${UUID.randomUUID().toString().take(12)}")
        if (!modelId.isNullOrBlank()) args.put("model", modelId)
        val result = CloudDocumentTools.executeConfigured(cloudCtx, args, cloudConfig)
        if (!result.optBoolean("ok", false)) {
            error(result.optString("error").ifBlank { "云端向量化调用失败" })
        }
        val vec = capturedVector ?: error("云端向量响应为空")
        CliEmbeddingResult(model = capturedModel, vector = vec, isLocal = false)
    }

    private suspend fun resolveConfig(
        context: Context,
        requestedModel: String?,
        localOnly: Boolean,
        requireVision: Boolean,
    ): ModelConfig? {
        cliResult { LocalModelRepository.init(context.applicationContext) }
        val normalized = requestedModel?.trim()?.takeIf(String::isNotEmpty)
        val forceLocal = localOnly || normalized.equals("local", ignoreCase = true) ||
            normalized.equals("nexo-local", ignoreCase = true)
        if (forceLocal) {
            val targetId = normalized?.takeUnless { it.equals("local", true) || it.equals("nexo-local", true) }
            val record = findLocalChatRecord(context, targetId, requireVision) ?: return null
            return localRecordToModelConfig(record)
        }
        if (normalized != null && !normalized.equals("nexo-default", ignoreCase = true)) {
            findLocalChatRecord(context, normalized, requireVision)?.let { return localRecordToModelConfig(it) }
            NexoModelCatalog.resolveRuntimeConfig(normalized)?.let { cfg ->
                if (!requireVision || cfg.supportsImageInput) return cfg
            }
        }
        val primary = NexoModelCatalog.currentPrimaryRuntimeConfig()
        if (primary != null && (!requireVision || primary.supportsImageInput)) return primary
        if (requireVision) {
            val snap = cliResult { NexoModelCatalog.ensureLoadedSnapshot() }.getOrNull()
            snap?.providers.orEmpty().forEach { provider ->
                if (!provider.isEnabled || snap?.credentialReady?.get(provider.id) != true) return@forEach
                val visionModel = provider.models.firstOrNull { it.isEnabled && Model.IMAGE_MODALITY in it.inputModalities }
                if (visionModel != null) {
                    return RuntimeConfigRepository.buildRuntimeConfig(provider, visionModel)
                }
            }
            findLocalChatRecord(context, null, requireVision = true)?.let { return localRecordToModelConfig(it) }
        }
        return primary ?: findLocalChatRecord(context, null, requireVision)?.let(::localRecordToModelConfig)
    }

    private fun findLocalChatRecord(context: Context, modelHint: String?, requireVision: Boolean): LocalModelRecord? {
        val candidates = LocalModelRepository.models.value.filter { rec ->
            rec.format in setOf(LocalModelFormat.LITERT_LM, LocalModelFormat.GGUF, LocalModelFormat.MNN) &&
                Model.TEXT_MODALITY in rec.outputModalities &&
                "embedding" !in rec.outputModalities &&
                (!requireVision || rec.supportsVision) &&
                isLocalArtifactPresent(context, rec)
        }
        if (modelHint.isNullOrBlank()) return candidates.firstOrNull()
        return candidates.firstOrNull {
            it.id.equals(modelHint, ignoreCase = true) ||
                it.displayName.equals(modelHint, ignoreCase = true) ||
                it.serverModelId.equals(modelHint, ignoreCase = true)
        }
    }

    private fun resolveLocalEmbeddingRecord(context: Context, modelHint: String?): LocalModelRecord? {
        if (!modelHint.isNullOrBlank()) {
            val clean = modelHint.removePrefix("local:")
            LocalModelRepository.recordsForAbility(input = "text", output = "embedding")
                .firstOrNull { (it.id == clean || it.displayName.equals(clean, true)) && isLocalArtifactPresent(context, it) }
                ?.let { return it }
        }
        return LocalEmbeddingMemoryProvider.resolveInstalledEmbeddingRecord(context)
    }

    private fun isLocalArtifactPresent(context: Context, record: LocalModelRecord): Boolean =
        runCatching { LocalModelRepository.artifactFile(context, record).exists() }.getOrDefault(false)

    private fun providerIdForLocalFormat(format: LocalModelFormat): String = when (format) {
        LocalModelFormat.GGUF -> LocalModelRepository.BUILTIN_GGUF_PROVIDER_ID
        LocalModelFormat.MNN -> LocalModelRepository.BUILTIN_MNN_PROVIDER_ID
        else -> LocalModelRepository.BUILTIN_PROVIDER_ID
    }

    private fun localRecordToModelConfig(record: LocalModelRecord): ModelConfig {
        val (providerId, endpoint) = when (record.format) {
            LocalModelFormat.GGUF -> LocalModelRepository.BUILTIN_GGUF_PROVIDER_ID to LocalModelRepository.BUILTIN_GGUF_ENDPOINT
            LocalModelFormat.MNN -> LocalModelRepository.BUILTIN_MNN_PROVIDER_ID to LocalModelRepository.BUILTIN_MNN_ENDPOINT
            else -> LocalModelRepository.BUILTIN_PROVIDER_ID to LocalModelRepository.BUILTIN_LITERT_ENDPOINT
        }
        return ModelConfig(
            providerId = providerId,
            providerName = "Nexo Local",
            providerType = ProviderTypes.OPENAI_COMPATIBLE,
            baseUrl = endpoint,
            apiKey = "",
            model = record.id,
            modelDisplayName = record.displayName,
            contextWindow = record.contextWindow,
            systemPrompt = "",
            supportsTools = false,
            supportsImageInput = record.supportsVision,
        )
    }

    private fun extractTextContent(raw: Any?): String = when (raw) {
        is String -> raw
        is JSONArray -> buildString {
            for (i in 0 until raw.length()) {
                val part = raw.optJSONObject(i) ?: continue
                if (part.optString("type") == "text") append(part.optString("text"))
            }
        }
        else -> ""
    }
}
