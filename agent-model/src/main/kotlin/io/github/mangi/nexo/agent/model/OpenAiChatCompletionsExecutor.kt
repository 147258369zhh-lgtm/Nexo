package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.runtime.AgentBillingTokens
import io.github.mangi.nexo.agent.runtime.AgentTokenUsage
import io.github.mangi.nexo.data.model.OpenAiEndpointMode
import io.github.mangi.nexo.data.model.ProviderAuthModes
import io.github.mangi.nexo.data.model.ProviderSourceTypes
import io.github.mangi.nexo.data.provider.ProviderSourceResolver
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure OpenAI Chat Completions execution engine (compatibility retries, thinking-signature recovery,
 * non-streaming SSE fallback, and request payload construction).
 */
object OpenAiChatCompletionsExecutor {
    private const val MAX_COMPATIBILITY_RETRIES = 2

    fun complete(
        request: ProviderRequest,
        runController: ModelCallControl,
        url: String,
        client: OkHttpClient,
        headers: Headers,
        localLoopback: Boolean = false,
        modelNameOverride: String? = null,
        allowNonStreamTimeoutFallback: Boolean = true,
        allowNonStreamTransportFallback: Boolean = true,
        executeHttp: (OkHttpClient, String, String, Request, ModelCallControl, () -> Unit, (Response) -> ProviderResponse) -> ProviderResponse,
        onEvent: (ProviderEvent) -> Unit,
    ): ProviderResponse {
        val config = request.effectiveConfig
        require(localLoopback || config.openAiEndpointMode == OpenAiEndpointMode.CHAT_COMPLETIONS) {
            "当前 Provider 未配置为 Chat Completions API"
        }
        val requestJsonObject = request.purpose == ProviderRequestPurpose.SKILL_REVIEW &&
            config.supportsStructuredOutput && !localLoopback
        val requestJson = buildRequestJson(config, request.messages, request.effectiveTools).apply {
            if (!localLoopback && request.sessionId.isNotBlank() && !has("prompt_cache_key")
            ) put("prompt_cache_key", java.util.UUID.nameUUIDFromBytes(request.sessionId.toByteArray(Charsets.UTF_8)).toString())
            if (requestJsonObject) put("response_format", JSONObject().put("type", "json_object"))
            if (!modelNameOverride.isNullOrBlank()) put("model", modelNameOverride)
            if (!request.purpose.allowsTools) {
                remove("tools")
                remove("tool_choice")
            }
        }
        val existingToolCallIds = OpenAiChatCompletionsRequest.referencedToolCallIds(request.messages, requestJson)
        runController.throwIfCancelled()

        var candidate = requestJson
        var compatibilityAttempt = 0
        var transportFallback = false
        while (true) {
            ProviderBudgetOutputLimit.apply(candidate, request, OpenAiChatCompletionsClient.capabilities.endpoint)
            val httpRequest = OpenAiChatCompletionsClient.request(url, headers, candidate)
            runController.throwIfCancelled()
            onEvent(ProviderEvent.RequestStarted)
            var responseOutputStarted = false
            val outcome = runCatching {
                executeHttp(
                    client,
                    config.providerId,
                    config.authMode,
                    httpRequest,
                    runController,
                    {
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
                            if ((status == 400 || status == 422) && request.purpose.allowsAutomaticRetry &&
                                compatibilityAttempt < MAX_COMPATIBILITY_RETRIES
                            ) throw OpenAiCompatibilityRetry(status, body)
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
                    1 -> if (shouldRetryWithConservativePayload(retry.body, candidate)) {
                        conservativePayload(candidate, retry.body)
                            .takeIf { it.toString() != candidate.toString() } ?: payloadWithoutTools(candidate, retry.body)
                    } else {
                        null
                    }
                    else -> null
                }
                if (repaired != null && (compatibilityAttempt == 0 || repaired.toString() != candidate.toString())) {
                    candidate = repaired
                    compatibilityAttempt += 1
                    continue
                }
                throw AgentModelFailure.http(
                    status = retry.status,
                    body = retry.body,
                    includeParameterDetails = true,
                )
            }
            val transportFailure = outcome.exceptionOrNull()
            val isTimeout = AgentModelFailure.transport(transportFailure as? Exception ?: Exception())?.code == "MODEL_TIMEOUT"
            if (
                transportFailure != null &&
                request.purpose.allowsAutomaticRetry &&
                allowNonStreamTransportFallback &&
                (allowNonStreamTimeoutFallback || !isTimeout) &&
                !transportFallback &&
                candidate.optBoolean("stream", true) &&
                !responseOutputStarted &&
                !request.gatewayManaged && AgentModelProviderStreamFallback.canRetryAsNonStreaming(transportFailure)
            ) {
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

    private class OpenAiCompatibilityRetry(val status: Int, val body: String) : RuntimeException()

    fun rejectsJsonObject(body: String): Boolean {
        val error = runCatching { JSONObject(body).optJSONObject("error") }.getOrNull()
        val message = (error?.optString("message") ?: body).lowercase()
        val parameter = error?.optString("param").orEmpty()
        val format = parameter == "response_format" || parameter.startsWith("response_format.") ||
            "response_format" in message || "json_object" in message
        return format && (listOf("unsupported", "not supported", "does not support", "unknown", "unrecognized",
            "not permitted", "not allowed").any(message::contains) ||
            error?.optString("code") in setOf("unsupported_parameter", "unsupported_value", "unknown_parameter"))
    }

    fun shouldRetryWithConservativePayload(
        body: String,
        request: JSONObject,
    ): Boolean {
        val lower = body.lowercase()
        val rejected = listOf("unsupported", "not supported", "does not support", "unknown parameter",
            "unrecognized", "not allowed", "invalid parameter", "invalid value").any(lower::contains)
        val namedParameter = listOf("reasoning", "thinking", "stream_options", "include_usage",
            "tool", "function", "developer", "prefix", "prefill", "thinking_signature_invalid", "prompt_cache_key").any(lower::contains) ||
            ("signature" in lower && "thinking" in lower)
        return request.length() > 0 && (rejected && namedParameter ||
            "thinking_signature_invalid" in lower || ("invalid" in lower && "signature" in lower && "thinking" in lower))

    }

    fun conservativePayload(
        source: JSONObject,
        errorBody: String,
    ): JSONObject {
        val payload = JSONObject(source.toString())
        val lower = errorBody.lowercase()
        if ("prompt_cache_key" in lower && payload.has("prompt_cache_key")) {
            payload.remove("prompt_cache_key")
            return payload
        }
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

        if (mentionsReasoning) {
            listOf("reasoning_effort", "reasoning", "thinking", "enable_thinking", "thinking_budget")
                .forEach(payload::remove)
            if (!mentionsThinkingSignature) return payload
        }
        if (mentionsStreamOptions) {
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
            payload.remove("tool_choice")
        }
        return payload
    }

    fun payloadWithoutTools(
        source: JSONObject,
        errorBody: String,
    ): JSONObject? {
        val tools = source.optJSONArray("tools") ?: return null
        if (tools.length() == 0) return null
        val lower = errorBody.lowercase()
        if ("tool_choice" in lower && !Regex("\\btools\\b|\\bfunctions\\b").containsMatchIn(lower)) return null
        if (listOf("tool", "function").none(lower::contains) ||
            listOf("unsupported", "not supported", "does not support", "unknown parameter", "unrecognized")
                .none(lower::contains)) return null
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

    fun buildRequestJson(
        config: ModelConfig,
        messages: JSONArray,
        tools: JSONArray,
    ): JSONObject {
        val sourceType = ProviderSourceResolver.resolve(
            providerId = config.providerId,
            sourceType = config.providerSourceType,
            baseUrl = config.baseUrl,
            providerType = config.providerType,
        )
        val usableTools = if (config.supportsTools) {
            ProviderToolSchemas.projectUnionTypes(AgentToolSchema.sanitizeFunctionCatalog(tools))
        } else {
            JSONArray()
        }
        return OpenAiChatCompletionsRequest.build(
            options = OpenAiChatCompletionsRequestOptions(
                model = config.model,
                mistralEndpoint = config.baseUrl.substringAfter("://").substringBefore('/').substringBefore(':')
                    .equals("api.mistral.ai", ignoreCase = true),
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
