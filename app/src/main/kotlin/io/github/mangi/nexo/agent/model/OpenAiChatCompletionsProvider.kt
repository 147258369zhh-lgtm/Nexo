package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.runtime.AgentBillingTokens
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.agent.runtime.AgentTokenUsage
import io.github.mangi.nexo.data.model.EmbeddedMagpieConnection
import io.github.mangi.nexo.data.model.OpenAiEndpointMode
import io.github.mangi.nexo.data.model.ProviderAuthModes
import io.github.mangi.nexo.data.model.ProviderSourceTypes
import io.github.mangi.nexo.data.provider.ProviderSourceRegistry
import org.json.JSONArray
import org.json.JSONObject

internal object OpenAiChatCompletionsProvider : AgentProviderClient {
    private const val MAX_COMPATIBILITY_RETRIES = 2

    override val id = OpenAiChatCompletionsClient.id
    override val capabilities = OpenAiChatCompletionsClient.capabilities

    override fun complete(
        request: ProviderRequest,
        runController: AgentRunController,
        onEvent: (ProviderEvent) -> Unit
    ): ProviderResponse {
        return when (request.config.openAiEndpointMode) {
            EmbeddedMagpieConnection.MODE -> EmbeddedMagpieProcess.withSession(request.config, runController) { relay ->
                complete(request, runController, onEvent, relay, daemon = null)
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
                io.github.mangi.nexo.data.datastore.SettingsDataStore.applicationContext(), config.providerId, config.baseUrl,
            )
        }
        require(relay != null || daemon != null || config.openAiEndpointMode == OpenAiEndpointMode.CHAT_COMPLETIONS) {
            "当前 Provider 未配置为 Chat Completions API"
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

        val requestJsonObject = request.purpose == ProviderRequestPurpose.SKILL_REVIEW &&
            config.supportsStructuredOutput && relay == null && daemon == null
        val requestJson = buildRequestJson(config, request.messages, request.effectiveTools).apply {
            if (requestJsonObject) put("response_format", JSONObject().put("type", "json_object"))
            if (relay != null) put("model", EmbeddedMagpieConnection.MODEL_PREFIX + config.model)
            if (!request.purpose.allowsTools) {
                remove("tools")
                remove("tool_choice")
            }
        }
        val existingToolCallIds = OpenAiChatCompletionsRequest.referencedToolCallIds(request.messages, requestJson)
        runController.throwIfCancelled()
        // A number of OpenAI-compatible gateways reject optional fields that are valid in
        // the public API (most commonly reasoning controls, stream_options, or an empty tool
        // declaration). A rejected HTTP request has no model side effect, so retry once with a
        // conservative payload before surfacing the 400. This keeps normal chat working when a
        // provider's advertised compatibility is narrower than its endpoint name.
        var candidate = requestJson
        var compatibilityAttempt = 0
        var transportFallback = false
        while (true) {
            ProviderBudgetOutputLimit.apply(candidate, request, capabilities.endpoint)
            val httpRequest = OpenAiChatCompletionsClient.request(url, headers, candidate)
            runController.throwIfCancelled()
            onEvent(ProviderEvent.RequestStarted)
            var responseOutputStarted = false
            val outcome = runCatching {
                AuthorizedProviderHttp.execute(
                    client = client,
                    providerId = config.providerId,
                    authMode = config.authMode,
                    request = httpRequest,
                    controller = runController,
                    onAuthenticationRetry = {
                        onEvent(ProviderEvent.Usage(AgentTokenUsage(inputTokens = 0, outputTokens = 0,
                            billingBasis = AgentBillingTokens.OPENAI)))
                        onEvent(ProviderEvent.RequestStarted)
                    },
                ) { response ->
                    OpenAiChatCompletionsClient.consume(
                        response,
                        payload = candidate,
                        existingToolCallIds = existingToolCallIds,
                        checkActive = runController::throwIfCancelled,
                        onHttpError = { status, body ->
                            if (status == 400 && request.purpose.allowsAutomaticRetry &&
                                compatibilityAttempt < MAX_COMPATIBILITY_RETRIES
                            ) throw OpenAiCompatibilityRetry(body)
                        },
                        onEvent = { event ->
                            if (event is ProviderEvent.BlockStart ||
                                event is ProviderEvent.HostedToolStarted ||
                                event is ProviderEvent.SearchSuggestions
                            ) {
                                responseOutputStarted = true
                            }
                            onEvent(event)
                        },
                    )
                }
            }
            val retry = outcome.exceptionOrNull() as? OpenAiCompatibilityRetry
            if (retry != null) {
                val repaired = if (requestJsonObject && candidate.has("response_format") && rejectsJsonObject(retry.body)) {
                    JSONObject(candidate.toString()).apply { remove("response_format") }
                } else when (compatibilityAttempt) {
                    0 -> if (shouldRetryWithConservativePayload(retry.body, candidate)) {
                        conservativePayload(candidate, retry.body)
                    } else {
                        null
                    }
                    1 -> payloadWithoutTools(candidate, retry.body)
                    else -> null
                }
                if (repaired != null) {
                    candidate = repaired
                    compatibilityAttempt += 1
                    continue
                }
                throw AgentModelFailure.http(
                    status = 400,
                    body = retry.body,
                    includeParameterDetails = true,
                )
            }
            val transportFailure = outcome.exceptionOrNull()
            val isTimeout = AgentModelFailure.transport(transportFailure as? Exception ?: Exception())?.code == "MODEL_TIMEOUT"
            if (
                transportFailure != null &&
                request.purpose.allowsAutomaticRetry &&
                relay == null &&
                !(daemon != null && isTimeout) &&
                !transportFallback &&
                candidate.optBoolean("stream", true) &&
                !responseOutputStarted &&
                transportFailure.canRetryAsNonStreaming()
            ) {
                // A few compatible gateways accept stream=true but never close an SSE response,
                // while the same endpoint responds correctly to a normal JSON completion. Retry
                // once without streaming only before any visible output or hosted side effect.
                candidate = JSONObject(candidate.toString())
                    .put("stream", false)
                    .also {
                        it.remove("stream_options")
                        it.remove("include_usage")
                    }
                transportFallback = true
                continue
            }
            return outcome.getOrThrow()
        }
    }

    /** Marker used internally so a rejected first payload can be retried without classifying it
     * as a normal model failure or entering the model-level transient retry loop. */
    private class OpenAiCompatibilityRetry(val body: String) : RuntimeException()

    private fun rejectsJsonObject(body: String): Boolean {
        val error = runCatching { JSONObject(body).optJSONObject("error") }.getOrNull()
        val message = (error?.optString("message") ?: body).lowercase()
        val parameter = error?.optString("param").orEmpty()
        val format = parameter == "response_format" || parameter.startsWith("response_format.") ||
            "response_format" in message || "json_object" in message
        return format && (listOf("unsupported", "not supported", "does not support", "unknown", "unrecognized",
            "not permitted", "not allowed").any(message::contains) ||
            error?.optString("code") in setOf("unsupported_parameter", "unsupported_value", "unknown_parameter"))
    }

    private fun shouldRetryWithConservativePayload(
        body: String,
        request: JSONObject,
    ): Boolean {
        if (request.length() == 0) return false
        val lower = body.lowercase()
        // If the gateway explicitly rejects the model itself, changing optional fields cannot
        // help and would only delay the useful error shown to the user.
        val modelRejected = ("model" in lower || "model_not_found" in lower) &&
            listOf("does not exist", "not found", "unknown model", "unsupported model", "invalid model")
                .any(lower::contains)
        if (modelRejected) return false
        return true
    }

    private fun conservativePayload(
        source: JSONObject,
        errorBody: String,
    ): JSONObject {
        val payload = JSONObject(source.toString())
        val lower = errorBody.lowercase()
        val mentionsTools = listOf("tool", "function", "tool_choice").any(lower::contains)
        val mentionsReasoning = listOf("reasoning", "thinking", "enable_thinking").any(lower::contains)
        val mentionsStreamOptions = "stream_options" in lower || "include_usage" in lower
        val mentionsRoleOrPrefix = listOf("developer", "prefix", "prefill", "assistant", "role").any(lower::contains)
        val mentionsThinkingSignature = listOf(
            "thinking_signature_invalid",
            "invalid `signature` in `thinking",
            "invalid signature in thinking",
            "block is bound to a different conversation",
            "\"internal_code\":11159",
            "\"internal_code\":\"11159\"",
        ).any(lower::contains) || ("signature" in lower && "thinking" in lower)

        if (mentionsThinkingSignature) {
            payload.optJSONArray("messages")?.let { msgs ->
                for (i in 0 until msgs.length()) {
                    val msg = msgs.optJSONObject(i) ?: continue
                    if (msg.optString("role") != "assistant") continue
                    msg.remove("reasoning_content")
                    msg.remove("reasoning")
                    msg.remove("thinking")
                    val contentArr = msg.optJSONArray("content")
                    if (contentArr != null) {
                        val kept = JSONArray()
                        for (j in 0 until contentArr.length()) {
                            val block = contentArr.optJSONObject(j)
                            val bType = block?.optString("type").orEmpty().lowercase()
                            if (bType == "thinking" || bType == "redacted_thinking") continue
                            kept.put(contentArr.opt(j))
                        }
                        if (kept.length() > 0) msg.put("content", kept)
                    }
                }
            }
        }

        // These fields are optional in Chat Completions and are the most frequent source of
        // incompatibility. Keep tools unless the server specifically points at them.
        if (mentionsReasoning || !mentionsTools && !mentionsStreamOptions) {
            listOf("reasoning_effort", "reasoning", "thinking", "enable_thinking", "thinking_budget")
                .forEach(payload::remove)
        }
        if (mentionsStreamOptions || !mentionsReasoning && !mentionsTools) {
            payload.remove("stream_options")
        }
        if (mentionsRoleOrPrefix) {
            payload.optJSONArray("messages")?.let { msgs ->
                for (i in 0 until msgs.length()) {
                    val msg = msgs.optJSONObject(i) ?: continue
                    if (msg.optString("role") == "developer") msg.put("role", "system")
                    if (msg.has("prefix")) msg.remove("prefix")
                }
                if (msgs.length() > 0 && ("prefill" in lower || "last message" in lower || "assistant" in lower)) {
                    val last = msgs.optJSONObject(msgs.length() - 1)
                    if (last?.optString("role") == "assistant" && !last.has("tool_calls")) {
                        val prefill = last.optString("content").trim()
                        if (prefill.isNotEmpty()) {
                            last.put("role", "user").put("content", "请以如下开头直接续写回复正文：\n$prefill")
                        }
                    }
                }
            }
        }
        if (mentionsTools) {
            // Keep the function declarations on the compatibility retry.  Dropping the
            // entire `tools` array makes the request appear to work while silently turning
            // the Agent into a text-only chat (the exact failure mode users see).  Gateways
            // most commonly reject the optional `tool_choice` field; if a gateway truly
            // does not support tools, let the second request fail explicitly instead of
            // hiding the capability from the model.
            payload.remove("tool_choice")
        }
        return payload
    }

    /**
     * Some gateways advertise Chat Completions but reject function declarations wholesale. A
     * rejected request has not executed a model turn, so the safe final fallback keeps normal
     * conversation available while removing the unsupported optional capability.
     */
    private fun payloadWithoutTools(
        source: JSONObject,
        errorBody: String,
    ): JSONObject? {
        val tools = source.optJSONArray("tools") ?: return null
        if (tools.length() == 0) return null
        val lower = errorBody.lowercase()
        if (listOf("tool", "function", "tool_choice").none(lower::contains)) return null
        val modelRejected = ("model" in lower || "model_not_found" in lower) &&
            listOf("does not exist", "not found", "unknown model", "unsupported model", "invalid model")
                .any(lower::contains)
        if (modelRejected) return null
        if (AgentModelFailure.http(400, errorBody, includeParameterDetails = true).code == "CONTEXT_OVERFLOW") {
            return null
        }
        return JSONObject(source.toString()).also { payload ->
            payload.remove("tools")
            payload.remove("tool_choice")
            payload.remove("parallel_tool_calls")
        }
    }

    internal fun buildRequestJson(
        config: AgentModelClient.ModelConfig,
        messages: JSONArray,
        tools: JSONArray
    ): JSONObject {
        val sourceType = ProviderSourceRegistry.resolve(
            providerId = config.providerId,
            sourceType = config.providerSourceType,
            baseUrl = config.baseUrl,
            providerType = config.providerType,
        )
        val usableTools = if (config.supportsTools) {
            AgentToolSchema.sanitizeFunctionCatalog(tools)
        } else {
            JSONArray()
        }
        return OpenAiChatCompletionsRequest.build(
            options = OpenAiChatCompletionsRequestOptions(
                model = config.model,
                includeStreamUsage = sourceType != ProviderSourceTypes.OPENROUTER,
                extraBodyJson = config.extraBodyJson,
                enforceSubscriptionPayload = config.authMode == ProviderAuthModes.XAI_GROK,
                mergeCustomBody = { RequestBodyMerge.mergeCustomBody(it, config.customBody) },
                applyModelPolicy = { ProviderReasoning.applyOpenAiCompatibleRequest(it, config) },
            ),
            messages = messages,
            usableTools = usableTools,
        )
    }
}
