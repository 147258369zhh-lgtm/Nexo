package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.runtime.AgentBillingTokens
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.agent.runtime.AgentTokenUsage
import io.github.mangi.nexo.data.model.OpenAiEndpointMode
import java.io.InputStream
import org.json.JSONArray
import org.json.JSONObject

internal object OpenAiResponsesProvider : AgentProviderClient {
    private const val MAX_COMPATIBILITY_RETRIES = 2

    override val id = OpenAiResponsesClient.id
    override val capabilities = OpenAiResponsesClient.capabilities

    override fun complete(
        request: ProviderRequest,
        runController: AgentRunController,
        onEvent: (ProviderEvent) -> Unit,
    ): ProviderResponse {
        val config = request.effectiveConfig
        require(config.openAiEndpointMode == OpenAiEndpointMode.RESPONSES) {
            "当前 Provider 未配置为 Responses API"
        }
        var candidate = buildRequestJson(config, request.messages, request.effectiveTools)
        var compatibilityAttempt = 0
        var transportFallback = false
        val headers = OpenAiResponsesClient.headers(config.apiKey) { builder ->
            ProviderRequestHeaders.mergeInto(
                builder, config.baseUrl, config.customHeaders, request.sessionId, config.authMode,
            )
        }
        while (true) {
            ProviderBudgetOutputLimit.apply(candidate, request, capabilities.endpoint)
            val httpRequest = OpenAiResponsesClient.request(config.baseUrl, headers, candidate)
            runController.throwIfCancelled()
            onEvent(ProviderEvent.RequestStarted)
            var responseOutputStarted = false
            val outcome = runCatching {
                AuthorizedProviderHttp.execute(
                    client = ModelHttpTransport.forEndpoint(AgentHttpClient.modelClient(request.purpose), httpRequest.url.toString(), config.allowInsecureHttp),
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
                    OpenAiResponsesClient.consume(
                        response,
                        streamRequested = { candidate.optBoolean("stream", true) },
                        checkActive = runController::throwIfCancelled,
                        onHttpError = { status, body ->
                            if (status == 400 && !request.isEmptyCompletionReplay && request.purpose.allowsAutomaticRetry &&
                                compatibilityAttempt < MAX_COMPATIBILITY_RETRIES
                            ) throw OpenAiCompatibilityRetry(body)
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
                    1 -> payloadWithoutTools(candidate, failure.body)
                    else -> null
                }
                if (repaired != null) {
                    candidate = repaired
                    compatibilityAttempt += 1
                    continue
                }
                throw AgentModelFailure.http(
                    status = 400,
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
                failure.canRetryAsNonStreaming()
            ) {
                candidate = JSONObject(candidate.toString()).put("stream", false)
                transportFallback = true
                continue
            }
            return outcome.getOrThrow()
        }
    }

    private class OpenAiCompatibilityRetry(val body: String) : RuntimeException()

    private fun conservativePayload(source: JSONObject, errorBody: String): JSONObject {
        val payload = JSONObject(source.toString())
        val lower = errorBody.lowercase()
        if (listOf("reasoning", "thinking", "effort").any(lower::contains)) {
            payload.remove("reasoning")
        }
        if (listOf("store", "previous_response").any(lower::contains)) {
            payload.remove("store")
        }
        if (lower.contains("tool_choice")) payload.remove("tool_choice")
        return payload
    }

    private fun payloadWithoutTools(source: JSONObject, errorBody: String): JSONObject? {
        val tools = source.optJSONArray("tools") ?: return null
        if (tools.length() == 0) return null
        val lower = errorBody.lowercase()
        if (listOf("tool", "function", "tool_choice").none(lower::contains)) return null
        return JSONObject(source.toString()).also { payload ->
            payload.remove("tools")
            payload.remove("tool_choice")
            payload.remove("parallel_tool_calls")
        }
    }

    internal fun buildRequestJson(
        config: AgentModelClient.ModelConfig,
        messages: JSONArray,
        tools: JSONArray,
    ): JSONObject = ResponsesRequestBuilder.build(
        config,
        messages,
        if (config.supportsTools) AgentToolSchema.sanitizeFunctionCatalog(tools) else JSONArray(),
    )

    internal fun readStreamingResponse(
        stream: InputStream?,
        runController: AgentRunController,
        onEvent: (ProviderEvent) -> Unit,
    ): JSONObject = OpenAiResponsesClient.readStreaming(stream, runController::throwIfCancelled, onEvent)
}
