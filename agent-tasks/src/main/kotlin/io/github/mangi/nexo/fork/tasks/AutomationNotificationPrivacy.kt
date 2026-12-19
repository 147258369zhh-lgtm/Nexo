package io.github.mangi.nexo.fork.tasks

import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/** Store only the condition results needed for local retries, never the OTP text itself. */
object AutomationNotificationPrivacy {
    private const val MATCHES = "_nexoLocalMatches"
    internal const val SENSITIVE = "_nexoOtpNotification"
    private val fields = listOf("title", "text", "subText")

    private fun keywords(spec: AutomationSpec): List<String> {
        val result = linkedSetOf<String>()
        fun visit(condition: AutomationCondition) {
            condition.payloadContains?.takeIf { it.isNotBlank() }?.let { result.add(it) }
            condition.groups.forEach(::visit)
        }
        visit(spec.condition)
        spec.steps.forEach { visit(it.conditions) }
        return result.toList()
    }

    private fun sensitive(value: JSONObject): Boolean =
        value.optBoolean(SENSITIVE) || ProactiveNotificationClassifier.isOtpNotification(
            value.optString("title"), value.optString("text"), value.optString("subText"),
        )

    internal fun forStorage(type: String, payload: JSONObject, spec: AutomationSpec): JSONObject {
        val copy = JSONObject(payload.toString())
        copy.remove(MATCHES)
        if (type != AutomationTrigger.NOTIFICATION_RECEIVED.name || !sensitive(copy)) {
            copy.remove(SENSITIVE)
            return copy
        }
        val values = fields.map { copy.optString(it) }
        fields.forEach { copy.remove(it) }
        copy.remove(SENSITIVE)
        val terms = keywords(spec)
        val hits = terms.indices.filter { i -> values.any { it.contains(terms[i], ignoreCase = true) } }
        if (hits.isNotEmpty()) {
            copy.put(MATCHES, JSONObject().put("policy", digest(terms)).put("indices", JSONArray(hits)))
        }
        return copy
    }

    internal fun upgradeStored(type: String, payload: JSONObject, spec: AutomationSpec): JSONObject =
        if (type == AutomationTrigger.NOTIFICATION_RECEIVED.name && sensitive(payload)) {
            forStorage(type, payload, spec)
        } else payload

    private fun digest(terms: List<String>): String = MessageDigest.getInstance("SHA-256")
        .digest(JSONArray(terms).toString().toByteArray()).joinToString("") { "%02x".format(it) }

    class Receipt internal constructor(val payload: JSONObject, val localMatches: Set<String>)

    /** Handles legacy plaintext, nested combined events, and locally persisted match indices. */
    fun read(raw: String, spec: AutomationSpec): Receipt = try {
        parse(raw, spec)
    } catch (_: org.json.JSONException) {
        // Android's parser includes the input in its exception. Do not forward it to task history.
        throw IllegalArgumentException("Invalid trigger receipt")
    }

    private fun parse(raw: String, spec: AutomationSpec): Receipt {
        require('\u0000' !in raw) { "Invalid trigger receipt" }
        val tokens = JSONTokener(raw)
        val root = requireNotNull(tokens.nextValue() as? JSONObject) { "Invalid trigger receipt" }
        require(tokens.nextClean().code == 0) { "Invalid trailing trigger data" }
        val terms by lazy { keywords(spec) }
        val fingerprint by lazy { digest(terms) }
        val matches = mutableSetOf<String>()
        fun visit(value: JSONObject, depth: Int) {
            require(depth <= 12) { "Invalid trigger nesting" }
            val saved = value.remove(MATCHES) as? JSONObject
            if (value.optString("type") == AutomationTrigger.NOTIFICATION_RECEIVED.name) {
                if (saved != null && saved.optString("policy") == fingerprint) {
                    val indices = saved.getJSONArray("indices")
                    for (i in 0 until indices.length()) {
                        val term = terms.getOrNull(indices.getInt(i))
                        requireNotNull(term) { "Invalid trigger match" }
                        matches.add(term)
                    }
                }
                if (sensitive(value)) {
                    for (field in fields) {
                        val text = value.remove(field) as? String ?: continue
                        matches.addAll(terms.filter { text.contains(it, ignoreCase = true) })
                    }
                }
            }
            value.remove(SENSITIVE)
            if (value.has("eventData")) {
                val children = value.getJSONArray("eventData")
                for (i in 0 until children.length()) visit(children.getJSONObject(i), depth + 1)
            }
        }
        visit(root, 0)
        return Receipt(root, matches)
    }
}
