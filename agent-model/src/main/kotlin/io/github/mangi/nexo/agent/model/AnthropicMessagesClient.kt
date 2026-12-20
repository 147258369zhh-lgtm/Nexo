package io.github.mangi.nexo.agent.model

import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray

class AnthropicMessagesCallConfig(
    val baseUrl: String,
    val apiKey: String,
    val anthropicVersion: String,
    val requestOptions: AnthropicMessagesRequestOptions,
    val retryWithAdaptiveThinking: Boolean = false,
)

object AnthropicMessagesClient {
    private const val JSON_CONTENT_TYPE = "application/json; charset=utf-8"
    private val jsonMediaType = JSON_CONTENT_TYPE.toMediaType()

    const val id = "anthropic_messages"
    val capabilities = ProviderCapabilities(
        endpoint = EndpointKind.ANTHROPIC_MESSAGES,
        streamingText = true,
        streamingToolCalls = true,
        imageInput = true,
        toolResultImages = false,
        strictTools = false,
        parallelToolCalls = false,
    )

    fun complete(
        config: AnthropicMessagesCallConfig,
        messages: JSONArray,
        tools: JSONArray,
        budgetCeiling: Int?,
        contextCeiling: Int?,
        configureHeaders: (Headers.Builder) -> Unit,
        clientForEndpoint: (String) -> OkHttpClient,
        registerCancellation: (() -> Unit) -> AutoCloseable,
        checkActive: () -> Unit,
        onEvent: (ProviderEvent) -> Unit,
    ): ProviderResponse {
        val headers = Headers.Builder()
            .add("Content-Type", JSON_CONTENT_TYPE)
            .add("Accept", "text/event-stream")
            .add("anthropic-version", config.anthropicVersion)
            .apply {
                if (config.apiKey.isNotBlank()) add("x-api-key", config.apiKey)
                configureHeaders(this)
            }
            .build()
        val payload = AnthropicMessagesRequest.build(config.requestOptions, messages, tools)
        if (config.retryWithAdaptiveThinking) AnthropicAdaptiveRetry.rewrite(payload)
        ProviderBudgetOutputLimit.apply(
            payload, config.requestOptions.model, budgetCeiling, contextCeiling, capabilities.endpoint,
        )
        var httpRequest = Request.Builder()
            .url(ProviderUrls.anthropicMessagesUrl(config.baseUrl))
            .headers(headers)
            .post(payload.toString().toRequestBody(jsonMediaType))
            .build()

        var retried = false
        while (true) {
            val call = clientForEndpoint(httpRequest.url.toString()).newCall(httpRequest)
            val binding = registerCancellation(call::cancel)
            try {
                checkActive()
                onEvent(ProviderEvent.RequestStarted)
                val response = call.execute()
                try {
                    onEvent(ProviderEvent.ResponseHeaders(response.code))
                    checkActive()
                    if (!response.isSuccessful) {
                        val errorBody = response.peekBody(16_384).string()
                        if (response.code == 400 && AnthropicAdaptiveRetry.matches(payload, errorBody)) {
                            throw AgentModelFailure(
                                AnthropicAdaptiveRetry.FAILURE_CODE,
                                true,
                                "模型接口要求使用自适应思考参数（HTTP 400）。",
                            )
                        }
                        val fields = buildList {
                            if (payload.has("thinking")) add("thinking")
                            if (payload.optJSONObject("thinking")?.has("budget_tokens") == true) add("budget_tokens")
                            if (payload.optJSONObject("output_config")?.has("effort") == true) add("output_config.effort")
                        }
                        if (!retried && ProviderThinkingRejection.matches(response.code, errorBody, fields)) {
                            payload.remove("thinking")
                            payload.optJSONObject("output_config")?.let { output ->
                                output.remove("effort")
                                if (output.length() == 0) payload.remove("output_config")
                            }
                            httpRequest = httpRequest.newBuilder().post(payload.toString().toRequestBody(jsonMediaType)).build()
                            retried = true
                            continue
                        }
                        throw AgentModelFailure.http(
                            status = response.code,
                            body = errorBody,
                            includeParameterDetails = response.code == 400,
                            retryAfter = response.header("Retry-After"),
                        )
                    }
                    val assistant = AnthropicMessagesStream.read(response.body.byteStream(), checkActive, onEvent)
                    onEvent(ProviderEvent.Completed(assistant.optString("finish_reason").ifBlank { null }))
                    return ProviderResponse(assistant)
                } finally {
                    response.close()
                }
            } catch (failure: Throwable) {
                checkActive()
                throw failure
            } finally {
                binding.close()
            }
        }
    }
}
