package io.github.mangi.nexo.fork.tasks

import org.json.JSONObject

/** Applies trigger-owned deterministic filters to device, notification, and hook events. */
object AutomationEventMatcher {
    fun matches(trigger: AutomationTriggerEntity, type: AutomationTrigger, payload: JSONObject): Boolean {
        if (trigger.type != type.name) return false
        return when (type) {
            AutomationTrigger.BLUETOOTH_CONNECTED,
            AutomationTrigger.BLUETOOTH_DISCONNECTED,
            -> matchBluetooth(trigger.source, payload)

            AutomationTrigger.NOTIFICATION_RECEIVED -> matchNotification(trigger.source, trigger.extension, payload)

            AutomationTrigger.HOOK_EVENT -> matchHookEvent(trigger.source, trigger.extension, payload)

            else -> true
        }
    }

    private fun matchBluetooth(source: String, payload: JSONObject): Boolean {
        val requested = source.trim()
        if (requested.isEmpty()) return true
        return payload.optString("address").equals(requested, ignoreCase = true) ||
            payload.optString("name").equals(requested, ignoreCase = true)
    }

    private fun matchNotification(source: String, extension: String, payload: JSONObject): Boolean {
        val trimmedSource = source.trim()
        val pkg = payload.optString("packageName").trim()
        val title = payload.optString("title")
        val text = payload.optString("text")
        val subText = payload.optString("subText")
        val combinedBody = "$title\n$text\n$subText"

        if (trimmedSource.startsWith("{")) {
            val rule = runCatching { JSONObject(trimmedSource) }.getOrNull() ?: return false
            val wantedPkg = rule.optString("packageName").trim()
            if (wantedPkg.isNotEmpty() && wantedPkg != "*" && !pkg.equals(wantedPkg, ignoreCase = true)) {
                return false
            }
            val titleContains = rule.optString("titleContains").trim()
            if (titleContains.isNotEmpty() && !title.contains(titleContains, ignoreCase = true)) {
                return false
            }
            val textContains = rule.optString("textContains").trim()
            if (textContains.isNotEmpty() && !combinedBody.contains(textContains, ignoreCase = true)) {
                return false
            }
        } else if (trimmedSource.isNotEmpty() && trimmedSource != "*") {
            if (!pkg.equals(trimmedSource, ignoreCase = true)) return false
        }

        val keyword = extension.trim()
        if (keyword.isNotEmpty() && !combinedBody.contains(keyword, ignoreCase = true)) {
            return false
        }
        return true
    }

    private fun matchHookEvent(source: String, extension: String, payload: JSONObject): Boolean {
        val trimmed = source.trim()
        val payloadModule = payload.optString("moduleId").trim()
        val payloadEvent = payload.optString("eventType").trim()
        if (payloadModule.isEmpty()) return false
        val colonIndex = trimmed.indexOf(':')
        val expectedModule = if (colonIndex >= 0) trimmed.substring(0, colonIndex).trim() else trimmed
        val expectedEvent = if (colonIndex >= 0) trimmed.substring(colonIndex + 1).trim() else extension.trim()
        if (expectedModule.isNotEmpty() && expectedModule != "*" && !payloadModule.equals(expectedModule, ignoreCase = true)) {
            return false
        }
        if (expectedEvent.isNotEmpty() && expectedEvent != "*" && !payloadEvent.equals(expectedEvent, ignoreCase = true)) {
            return false
        }
        return true
    }
}
