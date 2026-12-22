package io.github.mangi.nexo.agent.model

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray

class VertexCallConfig(
    val endpointMode: String,
    val baseUrl: String,
    val apiKey: String,
    val model: String,
    val includeThoughts: Boolean,
    val thinkingLevel: String?,
    val supportsThinkingLevel: Boolean,
)

object VertexGenerateContentClient {
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    const val id: String = "vertex_generate_content"
    val capabilities = ProviderCapabilities(
        endpoint = EndpointKind.VERTEX_GENERATE_CONTENT,
        streamingText = true,
        streamingToolCalls = true,
        imageInput = true,
        toolResultImages = false,
        strictTools = false,
        parallelToolCalls = true,
    )

    fun previewRequest(
        config: VertexCallConfig,
        messages: JSONArray,
        tools: JSONArray,
    ): org.json.JSONObject = VertexGenerateContentRequest.build(config, messages, tools)

    fun complete(
        config: VertexCallConfig,
        messages: JSONArray,
        tools: JSONArray,
        purpose: ProviderRequestPurpose,
        budgetCeiling: Int?,
        contextCeiling: Int?,
        baseClient: OkHttpClient,
        registerCancellation: (() -> Unit) -> AutoCloseable,
        checkActive: () -> Unit,
        onEvent: (ProviderEvent) -> Unit,
    ): ProviderResponse {
        val url = VertexEndpoint.url(config.endpointMode, config.baseUrl, config.model, stream = true)
        require(config.apiKey.isNotBlank() && config.apiKey.length <= 8192 && config.apiKey.none(Char::isISOControl)) {
            "请填写有效的 Google Cloud API Key"
        }
        val body = VertexGenerateContentRequest.build(config, messages, tools, purpose)
        ProviderBudgetOutputLimit.apply(body, config.model, budgetCeiling, contextCeiling, capabilities.endpoint)
        var httpRequest = Request.Builder().url(url)
            .header("x-goog-api-key", config.apiKey)
            .header("Accept", "text/event-stream")
            .post(body.toString().toRequestBody(jsonMediaType)).build()
        val client = baseClient.newBuilder()
            .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false).build()
        var retried = false
        while (true) {
            val call = client.newCall(httpRequest)
            val binding = registerCancellation(call::cancel)
            try {
                checkActive()
                onEvent(ProviderEvent.RequestStarted)
                val response = call.execute()
                try {
                    checkActive()
                    onEvent(ProviderEvent.ResponseHeaders(response.code))
                    if (!response.isSuccessful) {
                        val errorBody = response.peekBody(16_384).string()
                        val generation = body.optJSONObject("generationConfig")
                        if (!retried && generation != null && generation.has("thinkingConfig") &&
                            ProviderThinkingRejection.matches(response.code, errorBody, listOf("thinkingconfig", "thinking_config"))) {
                            generation.remove("thinkingConfig")
                            httpRequest = httpRequest.newBuilder().post(body.toString().toRequestBody(jsonMediaType)).build()
                            retried = true
                            continue
                        }
                        throw AgentModelFailure.http(response.code, errorBody, retryAfter = response.header("Retry-After"))
                    }
                    val assistant = VertexGenerateContentStream(
                        onEvent,
                        requireToolSignature = !config.model.removePrefix("models/").startsWith("gemini-2."),
                    ).read(response.body.byteStream(), checkActive)
                    onEvent(ProviderEvent.Completed(assistant.optString("finish_reason")))
                    return ProviderResponse(assistant)
                } finally {
                    response.close()
                }
            } catch (failure: Exception) {
                checkActive()
                throw failure
            } finally {
                binding.close()
            }
        }
    }
}
