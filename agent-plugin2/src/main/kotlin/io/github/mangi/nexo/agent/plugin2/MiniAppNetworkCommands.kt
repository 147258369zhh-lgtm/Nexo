package io.github.mangi.nexo.agent.plugin2

import android.database.sqlite.SQLiteException
import android.os.SystemClock
import android.util.Base64
import io.github.mangi.nexo.agent.capability.A2AToolCallIdentity
import io.github.mangi.nexo.agent.web.WebHttpResponse
import io.github.mangi.nexo.agent.web.WebRequestException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl
import org.json.JSONObject

internal class MiniAppNetworkCommands(
    private val store: Plugin2Store,
    private val permissions: MiniAppPermissionStore,
    private val sessions: Plugin2InvocationSessions,
    private val authorization: MiniAppAuthorization,
    private val fetchResource: suspend (HttpUrl) -> WebHttpResponse,
    private val fetchNetwork: (suspend (record: Plugin2Record, url: String, method: String, headers: Map<String, String>, body: String?) -> JSONObject)?,
) {
    suspend fun networkFetch(
        record: Plugin2Record,
        uri: java.net.URI,
        params: JSONObject,
        checkCurrent: suspend () -> Unit,
    ): JSONObject {
        val httpMethod = params.optString("method", "GET").trim().uppercase().ifBlank { "GET" }
        require(httpMethod in setOf("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD")) {
            "不支持的 HTTP 方法：$httpMethod"
        }
        val headers = linkedMapOf<String, String>()
        params.optJSONObject("headers")?.let { hdr ->
            val keys = hdr.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                headers[k] = hdr.optString(k)
            }
        }
        val body = if (params.has("body") && !params.isNull("body")) params.optString("body") else null
        val responseType = params.optString("responseType", "text").trim().lowercase().ifBlank { "text" }
        val custom = fetchNetwork
        if (custom != null) {
            val out = custom(record, uri.toString(), httpMethod, headers, body)
            if (responseType == "base64" && !out.has("bodyBase64") && out.has("body")) {
                out.put("bodyBase64", Base64.encodeToString(out.optString("body").toByteArray(Charsets.UTF_8), Base64.NO_WRAP))
            }
            return out
        }
        return Plugin2NetworkTransport.executeNetworkFetch(
            checkCurrent = checkCurrent,
            record = record,
            permissions = permissions,
            initialUrl = uri.toString(),
            initialMethod = httpMethod,
            initialHeaders = headers,
            initialBody = body,
            responseType = responseType,
        )
    }

    suspend fun getResource(
        record: Plugin2Record,
        params: JSONObject,
        approve: (suspend (Plugin2ResourceApprovalRequest) -> Boolean)?,
        session: Plugin2InvocationSessions.Session,
    ): JSONObject {
        val url = Plugin2ResourceValidation.validate(params.opt("url") as? String ?: "")
        Plugin2RuntimeFenceEnforcer.enforceResourceUrl(record, url, permissions)
        val request = Plugin2ResourceApprovalRequest(UUID.randomUUID().toString(), record.id, record.version, url.toString())
        val digest = A2AToolCallIdentity.canonicalArgumentsDigest(JSONObject().put("url", request.url))
        val controller = authorization.currentRun()
        val runId = controller?.executionIdentity?.runId?.value
        val expiresAt = SystemClock.elapsedRealtime() + MiniAppAuthorization.APPROVAL_TIMEOUT_MS
        suspend fun ensureResourceAuthorized() {
            currentCoroutineContext().ensureActive()
            sessions.requireActive(record.id, session)
            controller?.throwIfStopped()
            if (controller?.isOnDeviceOnly == true) {
                throw Plugin2InvocationDenied("当前运行仅限本机", "PLUGIN2_ON_DEVICE_ONLY")
            }
            if (SystemClock.elapsedRealtime() >= expiresAt) {
                throw Plugin2InvocationDenied("资源授权已到期", "PLUGIN2_RESOURCE_APPROVAL_EXPIRED")
            }
            requirePlugin2InvocationRecord(store.findRecord(record.id), record, store.isSafeMode())
        }
        suspend fun audit(stage: String, reason: String) = withContext(Dispatchers.IO + NonCancellable) {
            try {
                authorization.appendAudit(JSONObject()
                    .put("type", "plugin_resource_call").put("request_id", request.id)
                    .put("source_plugin_id", record.id).put("version", record.version).put("run_id", runId)
                    .put("host", url.host).put("destination_digest", digest)
                    .put("stage", stage).put("reason", reason).put("at", System.currentTimeMillis()))
            } catch (_: SQLiteException) {
                io.github.mangi.nexo.core.AndroidAgentLogger.warn("Plugin resource audit unavailable")
            }
        }
        var stage = "denied"
        try {
            ensureResourceAuthorized()
            if (approve == null || withTimeoutOrNull(MiniAppAuthorization.APPROVAL_TIMEOUT_MS) { approve(request) } != true) {
                throw Plugin2InvocationDenied("此资源需要宿主单次授权", "PLUGIN2_RESOURCE_APPROVAL_REQUIRED")
            }
            audit("admitted", "local_single_call")
            ensureResourceAuthorized()
            stage = "request_failed"
            val response = try {
                val remaining = (expiresAt - SystemClock.elapsedRealtime()).coerceAtLeast(0)
                withTimeoutOrNull(remaining) { fetchResource(url) }
                    ?: throw Plugin2InvocationDenied("资源授权已到期", "PLUGIN2_RESOURCE_APPROVAL_EXPIRED")
            } catch (failure: WebRequestException) {
                throw Plugin2InvocationDenied(failure.message.orEmpty(), failure.code)
            }
            stage = "result_withheld"
            val mime = Plugin2ResourceValidation.checkedMimeType(response)
            val result = JSONObject().put("mimeType", mime)
                .put("base64", Base64.encodeToString(response.bytes, Base64.NO_WRAP))
            ensureResourceAuthorized()
            audit("result_ready", "local_single_call")
            ensureResourceAuthorized()
            return result
        } catch (failure: Plugin2InvocationDenied) {
            audit(stage, failure.code)
            throw failure
        } catch (failure: CancellationException) {
            audit(stage, "PLUGIN2_RESOURCE_CANCELLED")
            throw failure
        }
    }
}
