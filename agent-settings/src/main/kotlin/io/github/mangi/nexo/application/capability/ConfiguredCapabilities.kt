package io.github.mangi.nexo.application.capability

import io.github.mangi.nexo.agent.cloud.CloudMediaTools
import io.github.mangi.nexo.agent.cloud.CloudToolAvailability
import io.github.mangi.nexo.agent.cloud.OnlineImageGeneration
import io.github.mangi.nexo.agent.cloud.OnlineMusicGeneration
import io.github.mangi.nexo.agent.cloud.OnlineVideoGeneration
import io.github.mangi.nexo.agent.model.AgentCloudToolCatalog
import io.github.mangi.nexo.data.model.*
import io.github.mangi.nexo.data.provider.BuiltinProviders
import io.github.mangi.nexo.data.provider.GeminiModelCapabilities
import io.github.mangi.nexo.data.provider.ProviderSourceRegistry
import io.github.mangi.nexo.data.provider.SharedProviderCredentials
import io.github.mangi.nexo.data.repository.RelayCapabilityOverrideStore
import io.github.mangi.nexo.data.repository.RelayMultimodalCapability
import io.github.mangi.nexo.data.repository.RelayProviderCapabilities
import io.github.mangi.nexo.data.repository.resolveCloudProviderCredentials
import io.github.mangi.nexo.data.repository.validateWebToolsConfiguration

/** Configuration evidence only; composing the catalog never calls a remote provider. */
object ConfiguredCapabilities {
    data class Capability(val label: String, val selectable: Boolean)
    data class Account(val id: String, val name: String, val capabilities: List<Capability>)
    data class UnlockableProvider(
        val id: String,
        val providerId: String?,
        val sourceType: String,
        val brandKey: String,
        val name: String,
        val capabilities: List<String>,
    )
    data class CloudChoice(val backend: String, val accountId: String? = null, val accountName: String? = null)
    data class SpeechChoice(val asr: AsrProvider? = null, val tts: TtsProvider? = null, val accountId: String? = null,
        val accountName: String? = null, val source: SpeechConnectionSource = SpeechConnectionSource.DEFAULT,
        val ready: Boolean = true, val current: Boolean = false)

    fun webAccounts(settings: WebToolsSettings, providers: List<ProviderSetting>): List<ProviderSetting> = providers.filter {
        SharedProviderCredentials.deepSeek(settings.deepSeek.baseUrl.ifBlank { DeepSeekWebConfig.DEFAULT_BASE_URL }, listOf(it)) != null
    }

    fun customWebReady(settings: WebToolsSettings, credentials: WebToolsCredentials, search: Boolean): Boolean =
        runCatching {
            val probe = if (search) settings.copy(searchBackend = WebToolBackend.CUSTOM, fetchBackend = WebToolBackend.BUILTIN)
                else settings.copy(searchBackend = WebToolBackend.BUILTIN, fetchBackend = WebToolBackend.CUSTOM)
            validateWebToolsConfiguration(probe, credentials, hasProviderDeepSeekKey = false)
        }.isSuccess

    fun cloudAccounts(provider: String, settings: CloudToolsSettings, providers: List<ProviderSetting>): List<ProviderSetting> =
        providers.filter { row -> when (provider) {
            "deepseek" -> SharedProviderCredentials.deepSeek(settings.deepSeek.baseUrl, listOf(row)) != null
            "bailian" -> SharedProviderCredentials.bailianCloud(publicBailianBase(settings).orEmpty(), listOf(row)) != null
            else -> false
        } }

    private fun publicBailianBase(settings: CloudToolsSettings): String? = settings.bailian.baseUrl.ifBlank {
        if (settings.bailian.workspaceId.isBlank() && settings.bailian.region == "cn-beijing") "https://dashscope.aliyuncs.com"
        else return null
    }

    fun cloudAccountId(settings: CloudToolsSettings, backend: String): String? = when (backend) {
        "deepseek" -> settings.deepSeekAccountId
        "bailian" -> settings.bailianAccountId
        else -> null
    }

    fun selectCloudAccount(settings: CloudToolsSettings, choice: CloudChoice): CloudToolsSettings = when (choice.backend) {
        "deepseek" -> settings.copy(deepSeekAccountId = choice.accountId)
        "bailian" -> settings.copy(bailianAccountId = choice.accountId, bailian =
            if (choice.accountId == null) settings.bailian else settings.bailian.copy(
                baseUrl = publicBailianBase(settings) ?: settings.bailian.baseUrl))
        else -> settings
    }

    fun cloudChoices(definition: CloudCapabilityDefinition, settings: CloudToolsSettings,
        credentials: CloudToolsCredentials, providers: List<ProviderSetting>): List<CloudChoice> = buildList {
        definition.providers.forEach { backend ->
            if (backend == OnlineMusicGeneration.PROVIDER) {
                val bound = OnlineMusicGeneration.bound(providers, settings.defaultMusicGeneration)
                if (bound != null && cloudChoiceReady(definition, backend, settings, credentials, providers))
                    add(CloudChoice(backend, bound.provider.id, bound.provider.name))
                return@forEach
            }
            cloudAccounts(backend, settings, providers).forEach { account ->
                val choice = CloudChoice(backend, account.id, account.name)
                if (cloudChoiceReady(definition, backend, selectCloudAccount(settings, choice), credentials, providers)) add(choice)
            }
            val choice = CloudChoice(backend)
            if (credentials.configured(backend) &&
                cloudChoiceReady(definition, backend, selectCloudAccount(settings, choice), credentials, emptyList())) add(choice)
        }
    }

    fun cloudChoiceReady(definition: CloudCapabilityDefinition, provider: String, settings: CloudToolsSettings,
        credentials: CloudToolsCredentials, providers: List<ProviderSetting>): Boolean {
        if (provider !in definition.providers) return false
        val operation = definition.operation
        val route = settings.routes[operation] ?: CloudCapabilityRoute(provider)
        val resolved = resolveCloudProviderCredentials(settings.copy(enabled = true,
            routes = settings.routes + (operation to route.copy(primary = provider, backup = "", enabled = true))), credentials, providers)
        val tool = if (operation in CloudMediaTools.operations) AgentCloudToolCatalog.MEDIA else AgentCloudToolCatalog.DOCUMENT
        val routeOnly = if (operation in setOf("image_generate", "image_edit", "image_status", "video_generate", "video_status", "media_tasks")) {
            // These selectors are for the legacy service route. Model-account choices live above it.
            CloudToolsRuntimeConfig(resolved.settings.copy(onlineImage = OnlineImageGenerationConfig(),
                defaultImageGeneration = null, defaultImageEditing = null, defaultVideoGeneration = null, defaultImageToVideo = null),
                resolved.credentials, emptyList())
        } else resolved
        return CloudToolAvailability.unavailableCode(tool, operation, routeOnly) == null
    }

    fun selectSpeech(settings: SpeechSettings, choice: SpeechChoice): SpeechSettings = when {
        choice.current -> settings
        choice.asr != null -> settings.copy(asr = choice.asr, asrAccountId = choice.accountId, asrConnectionSource = choice.source)
        choice.tts != null -> settings.copy(tts = choice.tts, ttsAccountId = choice.accountId, ttsConnectionSource = choice.source)
        else -> settings
    }

    fun accountOverview(
        providers: List<ProviderSetting>,
        cloud: CloudToolsSettings,
        web: WebToolsSettings,
        asr: List<SpeechChoice>,
        tts: List<SpeechChoice>,
        relayOverrides: Map<String, RelayProviderCapabilities>,
        connected: (ProviderSetting) -> Boolean,
    ): List<Account> =
        providers.distinctBy { it.id }.filter { it.isEnabled && connected(it) }.map { provider ->
            val single = listOf(provider)
            val modelLabels = provider.models.filter(Model::isEnabled).flatMap { it.catalogCapabilities() }.toSet()
            val capabilities = linkedMapOf<String, Boolean>()
            fun support(label: String, state: Boolean) { capabilities[label] = capabilities[label] == true || state }
            val text = provider.models.any { provider.chatSelectionIssue(it) == null }
            if (text) support("文本对话", true)
            val generate = OnlineImageGeneration.candidates(single, relayOverrides = relayOverrides).any(OnlineImageGeneration::candidateValid)
            val edit = OnlineImageGeneration.candidates(single, edit = true, relayOverrides = relayOverrides).any(OnlineImageGeneration::candidateValid)
            if (generate || CatalogCapability.IMAGE_GENERATION in modelLabels) support("生图", generate)
            if (edit) support("改图", true)
            val textVideo = OnlineVideoGeneration.candidates(single, fromImage = false, relayOverrides = relayOverrides).isNotEmpty()
            val imageVideo = OnlineVideoGeneration.candidates(single, fromImage = true, relayOverrides = relayOverrides).isNotEmpty()
            if (textVideo || !imageVideo && CatalogCapability.VIDEO in modelLabels) support("文生视频", textVideo)
            if (imageVideo) support("图生视频", true)
            val music = OnlineMusicGeneration.candidates(single, relayOverrides = relayOverrides).isNotEmpty()
            if (music || CatalogCapability.MUSIC in modelLabels) support("音乐生成", music)
            val recognition = asr.any { it.accountId == provider.id && it.ready }
            val synthesis = tts.any { it.accountId == provider.id && it.ready }
            if (recognition || CatalogCapability.ASR in modelLabels) support("语音识别", recognition)
            if (synthesis || CatalogCapability.TTS in modelLabels) support("语音播报", synthesis)
            val relayCaps = if (RelayCapabilityOverrideStore.isRelayCandidate(provider)) {
                relayOverrides[provider.id]?.enabledCapabilities.orEmpty()
            } else {
                emptySet()
            }
            relayCaps.forEach { capability ->
                when (capability) {
                    RelayMultimodalCapability.IMAGE_GEN -> support("生图", true)
                    RelayMultimodalCapability.IMAGE_EDIT -> support("改图", true)
                    RelayMultimodalCapability.VIDEO_GEN -> {
                        support("文生视频", true)
                        support("图生视频", true)
                    }
                    RelayMultimodalCapability.MUSIC_GEN -> support("音乐生成", true)
                    RelayMultimodalCapability.TTS -> support("语音播报", true)
                    RelayMultimodalCapability.ASR -> support("语音识别", true)
                    RelayMultimodalCapability.OCR -> support("文档 OCR", true)
                    RelayMultimodalCapability.EMBEDDING -> support("向量 Embedding", true)
                    RelayMultimodalCapability.RERANK -> support("重排 Rerank", true)
                    RelayMultimodalCapability.WEB_SEARCH -> support("联网搜索", true)
                }
            }
            if (webAccounts(web, single).isNotEmpty()) {
                support("网页搜索", true)
                support("网页读取", true)
            }
            if (provider.hostedWebSearchEnabled && provider.models.any { model -> provider.chatSelectionIssue(model) == null && when (provider) {
                is OpenAiCompatibleProviderSetting -> provider.endpointMode == OpenAiEndpointMode.RESPONSES
                is CustomProviderSetting -> provider.endpointMode == OpenAiEndpointMode.RESPONSES
                is GeminiProviderSetting -> provider.geminiEndpointMode == GeminiEndpointMode.AI_STUDIO &&
                    GeminiModelCapabilities.supportsHostedSearch(model.modelId)
                else -> false
            } }) support("模型自带联网", true)
            val mediaDefaults = setOf("image_generate", "image_edit", "image_status", "video_generate", "video_status", "media_tasks", "music_generate")
            CloudCapabilities.definitions.filterNot { it.operation in mediaDefaults }.forEach { definition ->
                definition.providers.forEach { backend ->
                    if (cloudAccounts(backend, cloud, single).isNotEmpty()) {
                        val choice = CloudChoice(backend, provider.id, provider.name)
                        support(definition.label, cloudChoiceReady(definition, backend, selectCloudAccount(cloud, choice),
                            CloudToolsCredentials(), single))
                    }
                }
            }
            Account(provider.id, provider.name, capabilities.map { (label, state) -> Capability(label, state) })
        }

    private data class ProviderGuideSpec(
        val builtinId: String?,
        val sourceType: String,
        val brandKey: String,
        val name: String,
        val capabilities: List<String>,
        val hostHint: String? = null,
    )

    private val providerGuideCatalog = listOf(
        ProviderGuideSpec(BuiltinProviders.GEMINI_ID, ProviderSourceTypes.GEMINI, "gemini", "Gemini", listOf("生图", "改图", "朗读", "联网")),
        ProviderGuideSpec(BuiltinProviders.OPENAI_ID, ProviderSourceTypes.OPENAI, "openai", "OpenAI", listOf("生图", "改图", "联网")),
        ProviderGuideSpec(BuiltinProviders.BAILIAN_ID, ProviderSourceTypes.BAILIAN, "bailian", "阿里百炼", listOf("生图", "视频", "语音识别", "朗读", "云工具")),
        ProviderGuideSpec(null, ProviderSourceTypes.CUSTOM, "doubao", "豆包 / 火山", listOf("生图", "改图", "语音识别", "朗读"), hostHint = "volces.com"),
        ProviderGuideSpec(BuiltinProviders.MINIMAX_ID, ProviderSourceTypes.MINIMAX, "minimax", "MiniMax", listOf("朗读")),
        ProviderGuideSpec(BuiltinProviders.MIMO_ID, ProviderSourceTypes.MIMO, "mimo", "小米 MiMo", listOf("语音识别", "朗读")),
        ProviderGuideSpec(BuiltinProviders.DEEPSEEK_ID, ProviderSourceTypes.DEEPSEEK, "deepseek", "DeepSeek", listOf("语音识别", "朗读", "网页搜索", "云工具")),
        ProviderGuideSpec(BuiltinProviders.SILICONFLOW_ID, ProviderSourceTypes.SILICONFLOW, "siliconflow", "硅基流动", listOf("生图", "改图")),
        ProviderGuideSpec(BuiltinProviders.XAI_ID, ProviderSourceTypes.XAI, "xai", "xAI", listOf("生图", "改图")),
    )

    fun unlockableProviders(
        providers: List<ProviderSetting>,
        connected: (ProviderSetting) -> Boolean,
    ): List<UnlockableProvider> {
        val unique = providers.distinctBy { it.id }
        return providerGuideCatalog.mapNotNull { spec ->
            val matching = unique.filter { row ->
                if (spec.hostHint != null) row.baseUrl.contains(spec.hostHint, ignoreCase = true)
                else ProviderSourceRegistry.resolve(row) == spec.sourceType
            }
            if (matching.any { it.isEnabled && connected(it) }) return@mapNotNull null
            val existing = matching.firstOrNull { it.id == spec.builtinId } ?: matching.firstOrNull()
            UnlockableProvider(
                id = existing?.id ?: "guide-${spec.brandKey}",
                providerId = existing?.id,
                sourceType = spec.sourceType,
                brandKey = spec.brandKey,
                name = existing?.name?.takeIf(String::isNotBlank) ?: spec.name,
                capabilities = spec.capabilities,
            )
        }
    }
}
