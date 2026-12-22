package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.runtime.AgentBillingTokens
import io.github.mangi.nexo.agent.runtime.AgentTokenUsage
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject

/** Chat Completions wire operations; the host owns credentials, call lifetime and replay policy. */
object OpenAiChatCompletionsClient {
    private const val JSON_CONTENT_TYPE = "application/json; charset=utf-8"
    private val jsonMediaType = JSON_CONTENT_TYPE.toMediaType()

    const val id = "openai_chat_completions"
    val capabilities = ProviderCapabilities(
        endpoint = EndpointKind.CHAT_COMPLETIONS,
        streamingText = true,
        streamingToolCalls = true,
        imageInput = true,
        toolResultImages = false,
        strictTools = false,
        parallelToolCalls = false,
    )

    fun headers(apiKey: String, configure: (Headers.Builder) -> Unit): Headers = Headers.Builder()
        .add("Content-Type", JSON_CONTENT_TYPE)
        .add("Accept", "text/event-stream")
        .apply {
            if (apiKey.isNotBlank()) add("Authorization", "Bearer $apiKey")
            configure(this)
        }
        .build()

    fun request(url: String, headers: Headers, payload: JSONObject): Request = Request.Builder()
        .url(url)
        .headers(headers)
        .post(payload.toString().toRequestBody(jsonMediaType))
        .build()

    fun consume(
        response: Response,
        payload: JSONObject,
        existingToolCallIds: Set<String>,
        checkActive: () -> Unit,
        onHttpError: (status: Int, body: String) -> Unit,
        onEvent: (ProviderEvent) -> Unit,
    ): ProviderResponse {
        onEvent(
            ProviderEvent.ResponseHeaders(
                httpCode = response.code,
                localGatewayError = response.header("X-Nexo-Local-Error") == "1",
                upstreamProvider = response.header("X-Nexo-Upstream-Provider")?.trim()?.takeIf { it.isNotBlank() }
                    ?: response.header("X-Magpie-Provider")?.trim()?.takeIf { it.isNotBlank() },
                upstreamAccount = response.header("X-Nexo-Upstream-Account")?.trim()?.takeIf { it.isNotBlank() },
                upstreamModel = response.header("X-Nexo-Upstream-Model")?.trim()?.takeIf { it.isNotBlank() }
                    ?: response.header("X-Magpie-Model")?.trim()?.takeIf { it.isNotBlank() },
                routeFallback = response.header("X-Nexo-Route-Fallback")?.trim()?.takeIf { it.isNotBlank() },
            )
        )
        if (!response.isSuccessful) {
            val body = response.peekBody(16_384).string()
            if (ProviderBudgetOutputLimit.isParameterRejection(response.code, body)) {
                onEvent(ProviderEvent.Usage(AgentTokenUsage(inputTokens = 0, outputTokens = 0,
                    billingBasis = AgentBillingTokens.OPENAI)))
            }
            onHttpError(response.code, body)
            throw AgentModelFailure.http(
                response.code, body,
                includeParameterDetails = response.code == 400,
                retryAfter = response.header("Retry-After"),
            )
        }
        val contentType = response.header("Content-Type").orEmpty().lowercase()
        val streamRequested = payload.optBoolean("stream", true)
        val (isSse, body) = if (streamRequested && contentType.contains("application/json")) {
            sniffSse(response.body.byteStream(), checkActive)
        } else false to response.body.byteStream()
        val assistant = if (!isSse && (contentType.contains("application/json") || !streamRequested)) {
            val charset = response.body.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8
            OpenAiChatCompletionsDecoder.readNonStreaming(
                body.readBytes().toString(charset), existingToolCallIds, onEvent, audioFormat(payload),
            )
        } else {
            OpenAiChatCompletionsDecoder.readStreaming(
                body, checkActive, existingToolCallIds, onEvent, audioFormat(payload),
            )
        }
        onEvent(ProviderEvent.Completed(assistant.optString("finish_reason").ifBlank { null }))
        return ProviderResponse(assistant)
    }

    private fun audioFormat(payload: JSONObject): String =
        payload.optJSONObject("audio")?.optString("format").orEmpty().ifBlank { "wav" }
}
