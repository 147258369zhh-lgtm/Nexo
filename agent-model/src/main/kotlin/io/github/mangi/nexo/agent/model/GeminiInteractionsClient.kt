package io.github.mangi.nexo.agent.model

import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray

object GeminiInteractionsClient {
    private const val JSON_CONTENT_TYPE = "application/json; charset=utf-8"
    private val jsonMediaType = JSON_CONTENT_TYPE.toMediaType()

    const val id = "gemini_interactions"
    val capabilities = ProviderCapabilities(
        endpoint = EndpointKind.GEMINI_INTERACTIONS,
        streamingText = true,
        streamingToolCalls = true,
        imageInput = true,
        toolResultImages = false,
        strictTools = false,
        parallelToolCalls = true,
    )

    fun complete(
        baseUrl: String,
        apiKey: String,
        additionalHeaders: Headers,
        options: GeminiInteractionsRequestOptions,
        messages: JSONArray,
        tools: JSONArray,
        budgetCeiling: Int?,
        contextCeiling: Int?,
        clientForEndpoint: (String) -> OkHttpClient,
        registerCancellation: (() -> Unit) -> AutoCloseable,
        checkActive: () -> Unit,
        onEvent: (ProviderEvent) -> Unit,
    ): ProviderResponse {
        val headers = additionalHeaders.newBuilder().apply {
            removeAll("Authorization")
            removeAll("x-goog-api-key")
            if (apiKey.isNotBlank()) set("x-goog-api-key", apiKey)
            set("Content-Type", JSON_CONTENT_TYPE)
            set("Accept", "text/event-stream")
        }.build()
        val body = GeminiInteractionsRequest.build(options, messages, tools)
        ProviderBudgetOutputLimit.apply(body, options.model, budgetCeiling, contextCeiling, capabilities.endpoint)
        var httpRequest = Request.Builder().url(ProviderUrls.geminiInteractionsUrl(baseUrl))
            .headers(headers)
            .post(body.toString().toRequestBody(jsonMediaType))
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
                        val generation = body.optJSONObject("generation_config")
                        if (!retried && generation != null &&
                            ProviderThinkingRejection.matches(
                                response.code, errorBody, listOf("thinking_level", "thinking_summaries").filter(generation::has),
                            )
                        ) {
                            generation.remove("thinking_level")
                            generation.remove("thinking_summaries")
                            httpRequest = httpRequest.newBuilder().post(body.toString().toRequestBody(jsonMediaType)).build()
                            retried = true
                            continue
                        }
                        throw AgentModelFailure.http(response.code, errorBody, includeParameterDetails = true, retryAfter = response.header("Retry-After"))
                    }
                    val previousAssistant = (messages.length() - 1 downTo 0).firstNotNullOfOrNull {
                        messages.optJSONObject(it)?.takeIf { message -> message.optString("role") == "assistant" }
                    }
                    val pendingSuggestions = previousAssistant?.let(GeminiEphemeralState::pendingSuggestions) ?: JSONArray()
                    val assistant = GeminiInteractionsStream(onEvent, pendingSuggestions)
                        .read(response.body.byteStream(), checkActive)
                    onEvent(ProviderEvent.Completed(assistant.optString("finish_reason")))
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
