package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.data.model.EmbeddedMagpieConnection
import org.json.JSONArray
import org.json.JSONObject

/** Host adapter binding [OpenAiChatCompletionsExecutor] to Magpie relay/daemon, Plugin2 approval, and Android HTTP/OAuth. */
internal object OpenAiChatCompletionsProvider : AgentProviderClient {
    override val id = OpenAiChatCompletionsClient.id
    override val capabilities = OpenAiChatCompletionsClient.capabilities

    override fun complete(
        request: ProviderRequest,
        runController: AgentRunController,
        onEvent: (ProviderEvent) -> Unit,
    ): ProviderResponse = when (request.config.openAiEndpointMode) {
        EmbeddedMagpieConnection.MODE -> EmbeddedMagpieProcess.withSession(request.config, runController) { relay ->
            complete(request, runController, onEvent, relay = relay, daemon = null)
        }
        EmbeddedMagpieConnection.GATEWAY_MODE -> complete(
            request,
            runController,
            onEvent,
            relay = null,
            daemon = EmbeddedMagpieDaemon.ensureRunning(),
        )
        else -> complete(request, runController, onEvent, relay = null, daemon = null)
    }

    private fun complete(
        request: ProviderRequest,
        runController: AgentRunController,
        onEvent: (ProviderEvent) -> Unit,
        relay: EmbeddedMagpieProcess.Session?,
        daemon: EmbeddedMagpieDaemon.Session?,
    ): ProviderResponse {
        val config = request.effectiveConfig
        if (config.providerId.startsWith("plugin2_")) {
            io.github.mangi.nexo.agent.plugin2.Plugin2Store.requireApprovedProvider(
                io.github.mangi.nexo.data.datastore.SettingsDataStore.applicationContext(),
                config.providerId,
                config.baseUrl,
            )
        }
        val url = relay?.chatUrl ?: daemon?.chatUrl ?: ProviderUrls.openAiChatCompletionsUrl(config.baseUrl)
        val client = when {
            relay != null -> EmbeddedMagpieProcess.client(request.purpose, relay)
            daemon != null -> EmbeddedMagpieDaemon.modelHttpClient(request.purpose, daemon)
            else -> ModelHttpTransport.forEndpoint(AgentHttpClient.modelClient(request.purpose), url, config.allowInsecureHttp)
        }
        val localLoopback = relay != null || daemon != null
        val headers = OpenAiChatCompletionsClient.headers(relay?.capability ?: daemon?.capability ?: config.apiKey) { builder ->
            if (!localLoopback) {
                ProviderRequestHeaders.mergeInto(
                    builder, config.baseUrl, config.customHeaders, request.sessionId, config.authMode, config.model,
                )
            } else if (daemon != null) {
                request.sessionId?.trim()?.takeIf { it.isNotBlank() }?.let { sessionId ->
                    builder.set("X-Magpie-Session", sessionId)
                }
                config.customHeaders.forEach { header ->
                    val name = header.name.trim()
                    val value = header.value.trim()
                    if (value.isNotBlank() && (
                            name.equals("X-Nexo-Account", ignoreCase = true) ||
                                name.equals("X-Magpie-Account", ignoreCase = true)
                            )
                    ) {
                        builder.set(name, value)
                    }
                }
            }
        }
        return OpenAiChatCompletionsExecutor.complete(
            request = request,
            runController = runController,
            url = url,
            client = client,
            headers = headers,
            localLoopback = localLoopback,
            modelNameOverride = relay?.let { EmbeddedMagpieConnection.MODEL_PREFIX + config.model },
            allowNonStreamTimeoutFallback = daemon == null,
            allowNonStreamTransportFallback = relay == null,
            executeHttp = { httpClient, providerId, authMode, httpRequest, _, onAuthRetry, consume ->
                AuthorizedProviderHttp.execute(
                    client = httpClient,
                    providerId = providerId,
                    authMode = authMode,
                    request = httpRequest,
                    controller = runController,
                    onAuthenticationRetry = onAuthRetry,
                    consume = consume,
                )
            },
            onEvent = onEvent,
        )
    }

    internal fun buildRequestJson(
        config: ModelConfig,
        messages: JSONArray,
        tools: JSONArray,
    ): JSONObject = OpenAiChatCompletionsExecutor.buildRequestJson(config, messages, tools)
}
