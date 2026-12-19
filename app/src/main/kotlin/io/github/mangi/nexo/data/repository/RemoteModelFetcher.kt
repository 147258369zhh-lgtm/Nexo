package io.github.mangi.nexo.data.repository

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
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.provider.OfficialModelCatalog
import io.github.mangi.nexo.data.provider.ProviderConnectionProfile
import io.github.mangi.nexo.data.provider.modelsUrl
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

internal object RemoteModelFetcher {
    private const val MAX_CATALOG_BYTES = 4 * 1024 * 1024L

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
                            executeJson(request, provider, controller, endpointClient, credentials, maxBytes, binding)
                        }
                    }
                    profile == null && provider is AnthropicProviderSetting -> fetchAnthropic(provider, controller, client, credentials)
                    else -> fetchOpenAiCompatible(provider, controller, client, credentials, binding)
                }
                val models = if (profile == ProviderConnectionProfile.OPENAI_CODEX) fetched else
                    RemoteModelCatalogFilter.catalogModels(provider, fetched, OnlineImageGeneration.supportsOpenAiImageCatalog(provider))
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
        fun accessToken(binding: ProviderCredentialBinding, controller: AgentRunController, rejected: String?): String
    }

    private object StoredCredentials : Credentials {
        override fun binding(providerId: String, authMode: String) = ProviderCredentialRepository.binding(providerId, authMode)
        override fun isCurrent(binding: ProviderCredentialBinding) = ProviderCredentialRepository.isCurrent(binding)
        override fun accessToken(binding: ProviderCredentialBinding, controller: AgentRunController, rejected: String?) =
            ProviderCredentialRepository.accessToken(binding, controller, rejected)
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
        return RemoteModelCatalogParser.parseOpenAiModels(body)
    }

    private fun fetchOpenAiCompatible(
        provider: ProviderSetting,
        controller: AgentRunController,
        client: OkHttpClient,
        credentials: Credentials,
        binding: ProviderCredentialBinding?,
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
        val body = executeJson(request, provider, controller, endpointClient, credentials, binding = binding)
        return when (profile) {
            ProviderConnectionProfile.OPENAI_CODEX -> RemoteModelCatalogParser.parseCodexModels(body)
            ProviderConnectionProfile.XAI_GROK -> OfficialModelCatalog.enrich(
                provider,
                RemoteModelCatalogParser.parseGrokModels(body) { count ->
                    AndroidAgentLogger.info("Provider catalog skipped unsupported protocols: count=$count")
                },
            )
            else -> OfficialModelCatalog.enrich(provider, RemoteModelCatalogParser.parseOpenAiModels(body))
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
        return OfficialModelCatalog.enrich(provider, executeJson(request, provider, controller, endpointClient, credentials).let(RemoteModelCatalogParser::parseAnthropicModels))
    }

    private fun executeJson(
        request: Request,
        provider: ProviderSetting,
        controller: AgentRunController,
        client: OkHttpClient,
        credentials: Credentials,
        maxBytes: Long = MAX_CATALOG_BYTES,
        binding: ProviderCredentialBinding? = null,
    ): String = AuthorizedProviderHttp.execute(
        client = client.newBuilder().callTimeout(20, java.util.concurrent.TimeUnit.SECONDS)
            .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false).build(),
        providerId = provider.id,
        authMode = provider.authMode,
        request = request,
        controller = controller,
        accessToken = { _, _, run, rejected ->
            val pinned = requireNotNull(binding)
            if (!credentials.isCurrent(pinned)) throw ProviderAuthException("oauth_session_changed", "登录账号已变更，请重新拉取模型")
            credentials.accessToken(pinned, run, rejected)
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
