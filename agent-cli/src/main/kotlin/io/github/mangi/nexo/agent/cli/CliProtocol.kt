package io.github.mangi.nexo.agent.cli

import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeHandler
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeRegistry
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeRequest
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeResponse
import io.github.zhh_lgtm.nexo.kernel.api.PolicyDecision
import io.github.zhh_lgtm.nexo.kernel.api.PolicyOrigin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

/** Wire parsing uses only the identity supplied by the authenticated host. */
object CliProtocol {
    private const val DEFAULT_FAST_TIMEOUT_MS: Int = 30_000
    private const val DEFAULT_IO_TIMEOUT_MS: Int = 180_000
    private const val DEFAULT_AI_TIMEOUT_MS: Int = 300_000
    private const val MIN_TIMEOUT_SEC: Int = 1
    private const val MAX_TIMEOUT_SEC: Int = 600

    fun resolveCommandTimeoutMs(
        namespace: String,
        action: String,
        requestedTimeoutSec: Int? = null,
    ): Int {
        if (requestedTimeoutSec != null && requestedTimeoutSec > 0) {
            return requestedTimeoutSec.coerceIn(MIN_TIMEOUT_SEC, MAX_TIMEOUT_SEC) * 1_000
        }
        return when (namespace.trim().lowercase()) {
            "llm", "speech", "vision" -> DEFAULT_AI_TIMEOUT_MS
            "embed", "bus", "mcp", "browser", "plugin", "web", "mail", "drive", "automation" -> DEFAULT_IO_TIMEOUT_MS
            else -> DEFAULT_FAST_TIMEOUT_MS
        }
    }

    fun commands(registry: CliBridgeRegistry): OpenAiProxyReply {
        val commands = JSONArray().apply {
            registry.listCommands().forEach { cmd ->
                put(
                    JSONObject()
                        .put("namespace", cmd.namespace)
                        .put("action", cmd.action)
                        .put("summary", cmd.summary)
                        .put("effect_class", cmd.effectClass.name),
                )
            }
        }
        val body = JSONObject().put("ok", true).put("exit_code", 0).put("commands", commands).toString()
        return OpenAiProxyReply(200, body = body)
    }

    suspend fun invoke(
        rawBody: String,
        headers: Map<String, String>,
        origin: PolicyOrigin,
        runId: String?,
        sessionKey: String?,
        dispatch: suspend (CliBridgeRequest, Int) -> OpenAiProxyReply,
    ): OpenAiProxyReply {
        val json = cliResult<JSONObject> {
            val tokens = org.json.JSONTokener(rawBody)
            val value = tokens.nextValue() as? JSONObject ?: throw org.json.JSONException("Expected an object")
            require(tokens.nextClean() == '\u0000' && '\u0000' !in rawBody)
            value
        }.getOrElse { return error(400, "INVALID_JSON", "Request body must be valid JSON") }
        val namespace = json.optString("namespace").trim().lowercase()
        val action = json.optString("action").trim().lowercase()
        val request = cliResult {
            CliBridgeRequest(
                namespace = namespace,
                action = action,
                args = json.optJSONObject("args")?.toStringMap().orEmpty(),
                positional = json.optJSONArray("positional")?.toStringList().orEmpty(),
                origin = origin,
                runId = runId,
                sessionKey = sessionKey,
                jsonOutput = json.optBoolean("json_output", true),
            )
        }.getOrElse { return error(400, "INVALID_REQUEST", "Invalid CLI bridge request") }
        val requestedTimeoutSec = json.optInt("timeout_sec", -1).takeIf { it > 0 }
            ?: request.args["timeout"]?.toIntOrNull()?.takeIf { it > 0 }
            ?: headers["x-nexo-timeout-sec"]?.toIntOrNull()?.takeIf { it > 0 }
        return dispatch(request, resolveCommandTimeoutMs(request.namespace, request.action, requestedTimeoutSec))
    }

    suspend fun execute(
        handler: CliBridgeHandler,
        request: CliBridgeRequest,
        timeoutMs: Int,
    ): CliBridgeResponse = cliResult {
        withTimeoutOrNull(timeoutMs.toLong()) {
            currentCoroutineContext().ensureActive()
            handler.handle(request)
        } ?: CliBridgeResponse.error(
            "COMMAND_TIMEOUT", "CLI command '${request.fullCommandName}' timed out after ${timeoutMs / 1000}s",
        )
    }.getOrElse {
        currentCoroutineContext().ensureActive()
        CliBridgeResponse.error("HANDLER_FAILED", "CLI command failed")
    }

    suspend fun proxy(proxy: NexoCliOpenAiProxy, kind: String, rawBody: String, timeoutMs: Int): OpenAiProxyReply {
        return withTimeoutOrNull(timeoutMs.toLong()) {
            when (kind) {
                "models" -> proxy.handleModels()
                "embeddings" -> proxy.handleEmbeddings(rawBody)
                else -> proxy.handleChatCompletions(rawBody)
            }
        } ?: NexoCliOpenAiProxy.openAiError(
            504,
            "timeout_error",
            "request_timeout",
            "OpenAI proxy request timed out after ${timeoutMs / 1000}s",
        )
    }

    fun result(response: CliBridgeResponse): OpenAiProxyReply {
        val httpStatus = when {
            response.ok -> 200
            response.errorCode == "COMMAND_TIMEOUT" -> 504
            response.exitCode == CliBridgeResponse.EXIT_APPROVAL_REQUIRED -> 202
            response.exitCode == CliBridgeResponse.EXIT_POLICY_DENIED -> 403
            response.exitCode == CliBridgeResponse.EXIT_NOT_FOUND -> 404
            else -> 400
        }
        val envelope = JSONObject()
            .put("ok", response.ok)
            .put("exit_code", response.exitCode)
            .put("data", parseJsonValue(response.payloadJson))
        response.errorCode?.let { envelope.put("error_code", it) }
        if (response.message.isNotBlank()) envelope.put("message", response.message)
        response.approvalId?.let { envelope.put("approval_id", it) }
        return OpenAiProxyReply(httpStatus, body = envelope.toString(), exitCode = response.exitCode)
    }

    fun approval(decision: PolicyDecision.AskUser, approvalId: String): OpenAiProxyReply {
        val payload = JSONObject().put("ok", false).put("status", "waiting_for_approval")
            .put("exit_code", CliBridgeResponse.EXIT_APPROVAL_REQUIRED).put("error_code", "WAITING_FOR_APPROVAL")
            .put("approval_id", approvalId).put("reason_code", decision.reasonCode)
            .put("red_line", decision.redLine?.wireValue ?: JSONObject.NULL)
            .put("title", decision.title).put("message", decision.reason)
        return OpenAiProxyReply(202, body = payload.toString(), exitCode = CliBridgeResponse.EXIT_APPROVAL_REQUIRED)
    }

    fun denied(decision: PolicyDecision.Deny): OpenAiProxyReply {
        val payload = JSONObject().put("ok", false).put("exit_code", CliBridgeResponse.EXIT_POLICY_DENIED)
            .put("code", "POLICY_DENIED").put("error_code", decision.reasonCode.ifBlank { "POLICY_DENIED" })
            .put("message", decision.message)
        return OpenAiProxyReply(403, body = payload.toString(), exitCode = CliBridgeResponse.EXIT_POLICY_DENIED)
    }

    fun error(status: Int, code: String, message: String, exitCode: Int = CliBridgeResponse.EXIT_ERROR) =
        OpenAiProxyReply(status, body = errorJson(code, message, exitCode), exitCode = exitCode)

    internal fun write(out: java.io.OutputStream, reply: OpenAiProxyReply) {
        val (statusCode, contentType, body, exitCode) = reply
        val bytes = body.toByteArray(Charsets.UTF_8)
        val reason = when (statusCode) {
            200 -> "OK"
            202 -> "Accepted"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            403 -> "Forbidden"
            404 -> "Not Found"
            500 -> "Internal Server Error"
            502 -> "Bad Gateway"
            504 -> "Gateway Timeout"
            else -> "Error"
        }
        val header = buildString {
            append("HTTP/1.1 ").append(statusCode).append(' ').append(reason).append("\r\n")
            append("Content-Type: ").append(contentType).append("\r\n")
            append("Content-Length: ").append(bytes.size).append("\r\n")
            append("X-Nexo-Exit-Code: ").append(exitCode).append("\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(header.toByteArray(Charsets.US_ASCII))
        out.write(bytes)
        out.flush()
    }

    private fun errorJson(code: String, message: String, exitCode: Int): String =
        JSONObject()
            .put("ok", false)
            .put("exit_code", exitCode)
            .put("error_code", code)
            .put("message", message)
            .toString()

    private fun parseJsonValue(raw: String): Any {
        val trimmed = raw.trim()
        return cliResult {
            when {
                trimmed.startsWith("{") -> JSONObject(trimmed)
                trimmed.startsWith("[") -> JSONArray(trimmed)
                else -> JSONObject().put("raw", trimmed)
            }
        }.getOrElse { JSONObject().put("raw", trimmed) }
    }

    private fun JSONObject.toStringMap(): Map<String, String> = buildMap {
        val it = keys()
        while (it.hasNext()) {
            val k = it.next()
            put(k, optString(k))
        }
    }

    private fun JSONArray.toStringList(): List<String> = buildList {
        for (i in 0 until length()) {
            add(optString(i))
        }
    }

}
