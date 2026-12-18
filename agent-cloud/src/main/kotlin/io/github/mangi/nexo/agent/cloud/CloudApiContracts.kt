package io.github.mangi.nexo.agent.cloud

import java.io.IOException
import org.json.JSONObject

data class CloudImageInput(val bytes: ByteArray, val mime: String) {
    fun dataUri() = "data:$mime;base64," + java.util.Base64.getEncoder().encodeToString(bytes)
    fun sha256(): String = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 255) }
}

/** Messages intentionally exclude provider response text, URLs, headers and request payloads. */
class CloudApiException(
    val code: String,
    val httpStatus: Int? = null,
    val outcomeUnknown: Boolean = false,
) : IOException("云服务请求未完成：$code") {
    fun toJson(): JSONObject = JSONObject().put("ok", false).put("error", code)
        .put("http_status", httpStatus ?: JSONObject.NULL).put("outcome_unknown", outcomeUnknown)
        .put("retry_safe", !outcomeUnknown)
}
