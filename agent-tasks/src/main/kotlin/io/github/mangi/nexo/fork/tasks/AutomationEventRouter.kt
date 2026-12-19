package io.github.mangi.nexo.fork.tasks

import android.content.Context
import io.github.mangi.nexo.core.HookTelemetryStore
import io.github.zhh_lgtm.nexo.kernel.api.HookModuleTelemetry
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject

/**
 * Zero-overhead deterministic event ingress for [AutomationTrigger.NOTIFICATION_RECEIVED]
 * and [AutomationTrigger.HOOK_EVENT].
 *
 * Keeps in-memory active trigger flags so incoming notifications or hook telemetry produce
 * zero DB hits when no matching trigger is enabled.
 */
class AutomationEventRouter(
    private val dispatcher: (Context, AutomationTrigger, String, JSONObject) -> Unit,
    private val classify: (Context, String, String?, String?, String?, Long) -> Unit,
) {
    private val hasNotificationTriggers = AtomicBoolean(false)
    private val hasHookTriggers = AtomicBoolean(false)
    private val hookListenerInstalled = AtomicBoolean(false)

    private val hookListener: (Context?, HookModuleTelemetry) -> Unit = { context, telemetry ->
        if (context != null && hasHookTriggers.get()) {
            val eventType = when {
                telemetry.circuitOpen -> "circuit_open"
                telemetry.installIncompatible -> "install_incompatible"
                telemetry.installedCount > 0 -> "active"
                else -> "telemetry_updated"
            }
            onHookEvent(
                context = context.applicationContext,
                moduleId = telemetry.moduleId.wireId,
                eventType = eventType,
                detail = telemetry.lastErrorType.ifBlank { telemetry.incompatibleDetail },
                timestampMs = telemetry.updatedAtMs.takeIf { it > 0L } ?: System.currentTimeMillis(),
            )
        }
    }

    fun syncActiveTriggerHints(triggers: List<AutomationTriggerEntity>) {
        var notif = false
        var hook = false
        for (trigger in triggers) {
            if (!trigger.enabled) continue
            if (trigger.type == AutomationTrigger.NOTIFICATION_RECEIVED.name) notif = true
            if (trigger.type == AutomationTrigger.HOOK_EVENT.name) hook = true
        }
        hasNotificationTriggers.set(notif)
        hasHookTriggers.set(hook)
    }

    internal fun ensureHookTelemetryListenerRegistered() {
        if (hookListenerInstalled.compareAndSet(false, true)) {
            HookTelemetryStore.addListener(hookListener)
        }
    }

    /**
     * Dispatches a deterministic notification event when at least one notification trigger
     * is active, and feeds the fast zero-LLM [ProactiveNotificationClassifier] asynchronously
     * (0 DB hits when proactive engine is disabled or notification is noise).
     */
    fun onNotificationPosted(
        context: Context,
        packageName: String,
        title: String?,
        text: String?,
        subText: String?,
        postedAt: Long,
    ): Boolean {
        if (packageName.isBlank()) return false
        classify(context, packageName, title, text, subText, postedAt)
        if (!hasNotificationTriggers.get()) return false
        val safeTitle = title.orEmpty().take(240)
        val safeText = text.orEmpty().take(1_000)
        val safeSubText = subText.orEmpty().take(240)
        val payload = JSONObject()
            .put("packageName", packageName)
            .put("title", safeTitle)
            .put("text", safeText)
            .put("subText", safeSubText)
            .put("postedAt", postedAt)
        if (ProactiveNotificationClassifier.isOtpNotification(title, text, subText)) {
            payload.put(AutomationNotificationPrivacy.SENSITIVE, true)
        }
        val key = "notif:$packageName:$postedAt:${safeTitle.hashCode()}:${safeText.hashCode()}"
        dispatcher(context.applicationContext, AutomationTrigger.NOTIFICATION_RECEIVED, key, payload)
        return true
    }

    /**
     * Dispatches a deterministic Hook module event ONLY when at least one hook trigger is active.
     */
    private fun onHookEvent(
        context: Context,
        moduleId: String,
        eventType: String,
        detail: String = "",
        timestampMs: Long = System.currentTimeMillis(),
    ): Boolean {
        if (!hasHookTriggers.get()) return false
        val normalizedModule = moduleId.trim()
        val normalizedEvent = eventType.trim()
        if (normalizedModule.isEmpty() || normalizedEvent.isEmpty()) return false
        val payload = JSONObject()
            .put("moduleId", normalizedModule)
            .put("eventType", normalizedEvent)
            .put("detail", detail.take(500))
            .put("timestampMs", timestampMs)
        val key = "hook:$normalizedModule:$normalizedEvent:$timestampMs"
        dispatcher(context.applicationContext, AutomationTrigger.HOOK_EVENT, key, payload)
        return true
    }

    companion object {
        fun decodePayload(type: String, raw: String?): JSONObject? {
            if (raw == null || '\u0000' in raw) return null
            return try {
                val tokens = org.json.JSONTokener(raw)
                val payload = tokens.nextValue() as? JSONObject ?: return null
                if (tokens.nextClean().code != 0) return null
                if (type == AutomationTrigger.NOTIFICATION_RECEIVED.name &&
                    (payload.opt("packageName") as? String).isNullOrBlank()) return null
                payload
            } catch (_: org.json.JSONException) {
                null
            }
        }
    }
}
