package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.runtime.AgentBillingTokens
import io.github.mangi.nexo.agent.runtime.AgentTokenUsage
import java.io.InputStream
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject

/** Responses wire operations; the host owns authorized execution, cancellation and retry decisions. */
object OpenAiResponsesClient {
    private const val JSON_CONTENT_TYPE = "application/json; charset=utf-8"
    private val jsonMediaType = JSON_CONTENT_TYPE.toMediaType()

    const val id = "openai_responses"
    val capabilities = ProviderCapabilities(
        endpoint = EndpointKind.RESPONSES,
        streamingText = true,
        streamingToolCalls = true,
        imageInput = true,
        toolResultImages = false,
        strictTools = false,
        parallelToolCalls = true,
    )

    fun headers(apiKey: String, configure: (Headers.Builder) -> Unit): Headers = Headers.Builder()
        .add("Content-Type", JSON_CONTENT_TYPE)
        .add("Accept", "text/event-stream, application/json")
        .apply {
            if (apiKey.isNotBlank()) add("Authorization", "Bearer $apiKey")
            configure(this)
        }
        .build()

    fun request(baseUrl: String, headers: Headers, payload: JSONObject): Request = Request.Builder()
        .url(ProviderUrls.openAiResponsesUrl(baseUrl))
        .headers(headers)
        .post(payload.toString().toRequestBody(jsonMediaType))
        .build()

    fun consume(
        response: Response,
        streamRequested: () -> Boolean,
        checkActive: () -> Unit,
        onHttpError: (status: Int, body: String) -> Unit,
        onEvent: (ProviderEvent) -> Unit,
    ): ProviderResponse {
        onEvent(ProviderEvent.ResponseHeaders(
            response.code,
            localGatewayError = response.header("X-Nexo-Local-Error") == "1",
        ))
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
        val json = contentType.contains("application/json")
        val (isSse, body) = if (json) {
            sniffSse(response.body.byteStream(), checkActive)
        } else false to response.body.byteStream()
        val assistant = if (!isSse && (json || !streamRequested())) {
            val charset = response.body.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8
            OpenAiResponsesDecoder.readNonStreaming(body.readBytes().toString(charset), checkActive, onEvent)
        } else {
            readStreaming(body, checkActive, onEvent)
        }
        onEvent(ProviderEvent.Completed(assistant.optString("finish_reason").ifBlank { null }))
        return ProviderResponse(assistant)
    }

    fun readStreaming(stream: InputStream?, checkActive: () -> Unit, onEvent: (ProviderEvent) -> Unit): JSONObject =
        OpenAiResponsesDecoder.readStreaming(stream, checkActive, onEvent)
}
