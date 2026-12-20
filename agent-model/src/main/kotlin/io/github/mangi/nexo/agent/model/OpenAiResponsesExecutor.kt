package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.runtime.AgentBillingTokens
import io.github.mangi.nexo.agent.runtime.AgentTokenUsage
import io.github.mangi.nexo.data.model.OpenAiEndpointMode
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure OpenAI Responses API execution engine (compatibility retries, non-streaming fallback,
 * and request payload construction).
 */
object OpenAiResponsesExecutor {
    private const val MAX_COMPATIBILITY_RETRIES = 2

    fun complete(
        request: ProviderRequest,
        runController: ModelCallControl,
        clientForEndpoint: (endpoint: String, allowInsecureHttp: Boolean) -> OkHttpClient,
        executeHttp: (OkHttpClient, String, String, Request, ModelCallControl, () -> Unit, (Response) -> ProviderResponse) -> ProviderResponse,
        onEvent: (ProviderEvent) -> Unit,
    ): ProviderResponse {
        val config = request.effectiveConfig
        require(config.openAiEndpointMode == OpenAiEndpointMode.RESPONSES) {
            "当前 Provider 未配置为 Responses API"
        }
        var candidate = buildRequestJson(config, request.messages, request.effectiveTools)
        if (request.sessionId.isNotBlank() && !candidate.has("prompt_cache_key")) {
            candidate.put("prompt_cache_key", java.util.UUID.nameUUIDFromBytes(request.sessionId.toByteArray(Charsets.UTF_8)).toString())
        }
        var compatibilityAttempt = 0
        var transportFallback = false
        val headers = OpenAiResponsesClient.headers(config.apiKey) { builder ->
            ProviderRequestHeaders.mergeInto(
                builder, config.baseUrl, config.customHeaders, request.sessionId, config.authMode,
            )
        }
        while (true) {
            ProviderBudgetOutputLimit.apply(candidate, request, OpenAiResponsesClient.capabilities.endpoint)
            val httpRequest = OpenAiResponsesClient.request(config.baseUrl, headers, candidate)
            runController.throwIfCancelled()
            onEvent(ProviderEvent.RequestStarted)
            var responseOutputStarted = false
            val outcome = runCatching {
                executeHttp(
                    clientForEndpoint(httpRequest.url.toString(), config.allowInsecureHttp),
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
                    OpenAiResponsesClient.consume(
                        response,
                        streamRequested = { candidate.optBoolean("stream", true) },
                        checkActive = runController::throwIfCancelled,
                        onHttpError = { status, body ->
                            if ((status == 400 || status == 422) && !request.isEmptyCompletionReplay && request.purpose.allowsAutomaticRetry &&
                                compatibilityAttempt < MAX_COMPATIBILITY_RETRIES
                            ) throw OpenAiCompatibilityRetry(status, body)
                        },
                        onEvent = { event ->
                            if (event is ProviderEvent.BlockStart || event is ProviderEvent.HostedToolStarted) {
                                responseOutputStarted = true
                            }
                            onEvent(event)
                        },
                    )
                }
            }
            val failure = outcome.exceptionOrNull()
            if (failure is OpenAiCompatibilityRetry) {
                val repaired = when (compatibilityAttempt) {
                    0 -> conservativePayload(candidate, failure.body)
                    1 -> conservativePayload(candidate, failure.body)
                        .takeIf { it.toString() != candidate.toString() } ?: payloadWithoutTools(candidate, failure.body)
                    else -> null
                }
                if (repaired != null && repaired.toString() != candidate.toString()) {
                    candidate = repaired
                    compatibilityAttempt += 1
                    continue
                }
                throw AgentModelFailure.http(
                    status = failure.status,
                    body = failure.body,
                    includeParameterDetails = true,
                )
            }
            if (
                failure != null &&
                request.purpose.allowsAutomaticRetry &&
                !request.isEmptyCompletionReplay &&
                !transportFallback &&
                candidate.optBoolean("stream", true) &&
                !responseOutputStarted &&
                !request.gatewayManaged && AgentModelProviderStreamFallback.canRetryAsNonStreaming(failure)
            ) {
                candidate = JSONObject(candidate.toString()).put("stream", false)
                transportFallback = true
                continue
            }
            return outcome.getOrThrow()
        }
    }

    private class OpenAiCompatibilityRetry(val status: Int, val body: String) : RuntimeException()

    fun conservativePayload(source: JSONObject, errorBody: String): JSONObject {
        val payload = JSONObject(source.toString())
        val lower = errorBody.lowercase()
        if (listOf("unsupported", "not supported", "does not support", "unknown parameter", "unrecognized",
                "not allowed", "invalid parameter", "invalid value").none(lower::contains)) return payload
        if ("prompt_cache_key" in lower && payload.has("prompt_cache_key")) {
            payload.remove("prompt_cache_key")
            return payload
        }
        if (listOf("reasoning", "thinking", "effort").any(lower::contains)) {
            payload.remove("reasoning")
            return payload
        }
        if (listOf("store", "previous_response").any(lower::contains)) {
            payload.remove("store")
        }
        if (lower.contains("tool_choice")) payload.remove("tool_choice")
        return payload
    }

    fun payloadWithoutTools(source: JSONObject, errorBody: String): JSONObject? {
        val tools = source.optJSONArray("tools") ?: return null
        if (tools.length() == 0) return null
        val lower = errorBody.lowercase()
        if (listOf("tool", "function").none(lower::contains) ||
            listOf("unsupported", "not supported", "does not support", "unknown parameter", "unrecognized")
                .none(lower::contains)) return null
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
    ): JSONObject = ResponsesRequestBuilder.build(
        config,
        messages,
        if (config.supportsTools) AgentToolSchema.sanitizeFunctionCatalog(tools) else JSONArray(),
    )
}
