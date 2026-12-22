package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.agent.model.AgentModelFailure
import io.github.mangi.nexo.agent.model.ModelAuthorizedHttp
import io.github.mangi.nexo.agent.model.ModelCallControl
import io.github.mangi.nexo.agent.model.ModelHttpTransport
import io.github.mangi.nexo.agent.model.ProviderRequestHeaders
import io.github.mangi.nexo.agent.model.ProviderUrls
import io.github.mangi.nexo.agent.runtime.AgentRunCancelledException
import io.github.mangi.nexo.core.AgentLogger
import io.github.mangi.nexo.data.model.AnthropicProviderSetting
import io.github.mangi.nexo.data.model.EmbeddedMagpieConnection
import io.github.mangi.nexo.data.model.GeminiProviderSetting
import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.ProviderAuthException
import io.github.mangi.nexo.data.model.ProviderAuthModes
import io.github.mangi.nexo.data.model.ProviderCredentialBinding
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.model.usesEmbeddedMagpie
import io.github.mangi.nexo.data.model.usesMagpieGateway
import io.github.mangi.nexo.data.provider.OfficialModelCatalog
import io.github.mangi.nexo.data.provider.ProviderConnectionProfile
import io.github.mangi.nexo.data.provider.PublicModelChannels
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

interface CatalogCredentials<C : ModelCallControl> {
    fun binding(providerId: String, authMode: String): ProviderCredentialBinding
    fun isCurrent(binding: ProviderCredentialBinding): Boolean
    fun accessToken(binding: ProviderCredentialBinding, controller: C, rejected: String?): String
}

class RemoteCatalogReader<C : ModelCallControl>(
    private val newController: () -> C,
    private val httpClient: () -> OkHttpClient,
    private val storedCredentials: CatalogCredentials<C>,
    private val modelsUrl: (ProviderConnectionProfile) -> String,
    private val validateTarget: (ProviderConnectionProfile, HttpUrl) -> Unit,
    private val accountId: (String) -> String,
    private val approvePlugin: (ProviderSetting) -> Unit,
    private val gatewayCall: () -> Call,
    private val musicCatalog: (ProviderSetting) -> List<Model>?,
    private val supportsImageCatalog: (ProviderSetting) -> Boolean,
    private val logger: AgentLogger,
) {
    private companion object {
        const val MAX_CATALOG_BYTES = 4 * 1024 * 1024L
    }

    suspend fun fetch(provider: ProviderSetting): Result<List<Model>> =
        fetchCatalog(provider).map(RemoteModelCatalog::models)

    suspend fun fetchCatalog(provider: ProviderSetting): Result<RemoteModelCatalog> {
        val client = if (provider.allowInsecureHttp) {
            httpClient()
        } else {
            ModelHttpTransport.httpsOnly(httpClient().newBuilder()).build()
        }
        return fetchCatalog(provider, client, storedCredentials)
    }

    suspend fun fetchCatalog(
        provider: ProviderSetting,
        client: OkHttpClient,
        credentials: CatalogCredentials<C>,
    ): Result<RemoteModelCatalog> = withContext(Dispatchers.IO) {
        suspendCancellableCoroutine { continuation ->
            val controller = newController()
            continuation.invokeOnCancellation { controller.cancel() }
            try {
                controller.throwIfCancelled()
                if (PublicModelChannels.isPublic(provider.id)) {
                    require(provider.isEnabled) { "公共渠道已停用" }
                }
                if (provider.id.startsWith("plugin2_")) {
                    approvePlugin(provider)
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
                val musicPresets = musicCatalog(provider)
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
                            executeJson(request, provider, controller, endpointClient, credentials, maxBytes, binding)
                        }
                    }
                    profile == null && provider is AnthropicProviderSetting -> fetchAnthropic(provider, controller, client, credentials)
                    else -> fetchOpenAiCompatible(provider, controller, client, credentials, binding)
                }
                val models = if (profile == ProviderConnectionProfile.OPENAI_CODEX) fetched else
                    RemoteModelCatalogFilter.catalogModels(provider, fetched, supportsImageCatalog(provider))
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

    private fun fetchMagpieGatewayModels(controller: C): List<Model> {
        val call = gatewayCall()
        val binding = controller.registerCancel(call::cancel)
        val body = try {
            call.execute().use { response ->
                val text = response.body?.string().orEmpty()
                if (!response.isSuccessful) error("账号网关模型目录请求失败（HTTP ${response.code}）：${text.take(180)}")
                text
            }
        } finally {
            binding.close()
        }
        return RemoteModelCatalogParser.parseOpenAiModels(body)
    }

    private fun fetchOpenAiCompatible(
        provider: ProviderSetting,
        controller: C,
        client: OkHttpClient,
        credentials: CatalogCredentials<C>,
        binding: ProviderCredentialBinding?,
    ): List<Model> {
        val profile = ProviderConnectionProfile.forAuthMode(provider.authMode)
        val baseUrl = profile?.baseUrl ?: provider.baseUrl
        val request = Request.Builder()
            .url(profile?.let(modelsUrl) ?: ProviderUrls.openAiModelsUrl(baseUrl))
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
        val body = executeJson(request, provider, controller, endpointClient, credentials, binding = binding)
        return when (profile) {
            ProviderConnectionProfile.OPENAI_CODEX -> RemoteModelCatalogParser.parseCodexModels(body)
            ProviderConnectionProfile.XAI_GROK -> OfficialModelCatalog.enrich(
                provider,
                RemoteModelCatalogParser.parseGrokModels(body) { count ->
                    logger.info("Provider catalog skipped unsupported protocols: count=$count")
                },
            )
            else -> if (provider.id == PublicModelChannels.KILO) {
                KiloFreeCatalog.parse(body).also { models ->
                    PublicModelChannels.updateFreeModels(models.map { it.modelId }.toSet())
                }
            } else OfficialModelCatalog.enrich(provider, RemoteModelCatalogParser.parseOpenAiModels(body))
        }
    }

    private fun fetchAnthropic(
        provider: AnthropicProviderSetting,
        controller: C,
        client: OkHttpClient,
        credentials: CatalogCredentials<C>,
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
        return OfficialModelCatalog.enrich(provider, executeJson(request, provider, controller, endpointClient, credentials).let(RemoteModelCatalogParser::parseAnthropicModels))
    }

    private fun executeJson(
        request: Request,
        provider: ProviderSetting,
        controller: C,
        client: OkHttpClient,
        credentials: CatalogCredentials<C>,
        maxBytes: Long = MAX_CATALOG_BYTES,
        binding: ProviderCredentialBinding? = null,
    ): String = ModelAuthorizedHttp.execute(
        client = client.newBuilder().callTimeout(20, java.util.concurrent.TimeUnit.SECONDS)
            .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false).build(),
        providerId = provider.id,
        authMode = provider.authMode,
        request = request,
        controller = controller,
        codexAccountId = accountId,
        validateTarget = validateTarget,
        accessToken = { _, _, _, rejected ->
            val pinned = requireNotNull(binding)
            if (!credentials.isCurrent(pinned)) throw ProviderAuthException("oauth_session_changed", "登录账号已变更，请重新拉取模型")
            credentials.accessToken(pinned, controller, rejected)
        },
    ) { response ->
        if (!response.isSuccessful) {
            throw AgentModelFailure.http(response.code, response.peekBody(16_384).string())
        }
        val body = response.peekBody(maxBytes + 1).bytes()
        require(body.size <= maxBytes) { "服务商模型目录超过大小限制" }
        body.toString(Charsets.UTF_8)
    }
}
