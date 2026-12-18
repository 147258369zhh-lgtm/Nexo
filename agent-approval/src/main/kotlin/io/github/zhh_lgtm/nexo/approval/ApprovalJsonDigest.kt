package io.github.zhh_lgtm.nexo.approval

import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

/** Deterministic canonical JSON SHA-256 digest and audit-reason redaction shared by approval stores. */
object ApprovalJsonDigest {
    private val SENSITIVE_KEY_PATTERN = Regex(
        "password|token|secret|api.?key|authorization|credential",
        RegexOption.IGNORE_CASE,
    )

    fun equal(left: JSONObject, right: JSONObject): Boolean = canonical(left) == canonical(right)

    fun hash(value: JSONObject): String = MessageDigest.getInstance("SHA-256")
        .digest(canonical(value).toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    fun protectReason(reason: String, parameters: JSONObject?): String {
        var safe = reason.take(800)
        fun redact(value: Any?, sensitive: Boolean = false) {
            when (value) {
                is JSONObject -> value.keys().forEach { key ->
                    redact(value.opt(key), sensitive || SENSITIVE_KEY_PATTERN.containsMatchIn(key))
                }
                is JSONArray -> (0 until value.length()).forEach { redact(value.opt(it), sensitive) }
                else -> if (sensitive && value != null && value != JSONObject.NULL && value.toString().length >= 3) {
                    safe = safe.replace(value.toString(), "[已保护]")
                }
            }
        }
        redact(parameters)
        return safe
    }

    private fun canonical(value: Any?): String = when (value) {
        null, JSONObject.NULL -> "null"
        is JSONObject -> value.keys().asSequence().sorted().joinToString(",", "{", "}") {
            "${JSONObject.quote(it)}:${canonical(value.opt(it))}"
        }
        is JSONArray -> (0 until value.length()).joinToString(",", "[", "]") { canonical(value.opt(it)) }
        is String -> JSONObject.quote(value)
        is Number -> value.toString().toBigDecimalOrNull()?.stripTrailingZeros()?.toPlainString() ?: value.toString()
        else -> value.toString()
    }
}
