package io.github.mangi.nexo.agent.tool

import io.github.mangi.nexo.agent.virtualdisplay.CanvasRoutingPolicy
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayController
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayLease
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplaySnapshot
import io.github.zhh_lgtm.nexo.kernel.api.VirtualDisplayInterventionReason
import org.json.JSONObject

/** Coordinates user presentation and NeedsIntervention transitions while the host retains lease ownership. */
class AgentPresentToUserHandler(private val host: Host) {
    interface Host {
        fun selectRequestedSessionError(args: JSONObject): String?
        fun currentDisplaySnapshot(): VirtualDisplaySnapshot
        fun activeDisplayId(): Int
        fun handoffToMainDisplay(): Boolean
        fun clearPublishedObservation()
        fun selectMainDisplayAndReleaseLease()
        fun addDisplaySessions(result: JSONObject): JSONObject

        fun requestVirtualDisplayIntervention(
            lease: VirtualDisplayLease,
            reason: VirtualDisplayInterventionReason,
            prompt: String,
            handoffToMainSuggested: Boolean,
        ): Boolean {
            return VirtualDisplayController.requestIntervention(
                reason = reason,
                prompt = prompt,
                handoffToMainSuggested = handoffToMainSuggested,
                lease = lease,
            )
        }
    }

    fun execute(args: JSONObject): String {
        host.selectRequestedSessionError(args)?.let { return it }
        val snapshot = host.currentDisplaySnapshot()
        val reason = args.optString("reason").trim()
        val interventionReason = VirtualDisplayInterventionReason.classify(reason)
        val stayInVirtualDisplay = args.optBoolean("stay_in_virtual_display", false) ||
            args.optBoolean("intervention_only", false)
        val wasVirtual = snapshot.active || CanvasRoutingPolicy.isVirtualDisplay(host.activeDisplayId())

        // Use the lease associated with the response metadata, even if selection changes.
        val interventionAccepted = wasVirtual && snapshot.lease?.let { lease ->
            host.requestVirtualDisplayIntervention(
                lease = lease,
                reason = interventionReason,
                prompt = reason,
                handoffToMainSuggested = !stayInVirtualDisplay,
            )
        } == true

        if (wasVirtual && stayInVirtualDisplay) {
            if (!interventionAccepted) {
                host.clearPublishedObservation()
                return errorResult("DISPLAY_HANDOFF_FAILED", "画面交接未确认完成，请重新观察当前会话后重试")
            }
            return host.addDisplaySessions(
                JSONObject()
                    .put("ok", true)
                    .put("tool", "present_to_user")
                    .put("canvas", CanvasRoutingPolicy.CanvasTarget.VIRTUAL_DISPLAY.wireName)
                    .put("display_id", snapshot.displayId)
                    .put("presented", true)
                    .put("state", "NeedsIntervention")
                    .put("intervention_reason", interventionReason.wireName)
                    .put("source_session_id", snapshot.sessionId)
                    .put("source_display_id", snapshot.displayId)
                    .apply {
                        if (snapshot.appName.isNotBlank()) put("app_name", snapshot.appName)
                        if (snapshot.packageName.isNotBlank()) put("package_name", snapshot.packageName)
                        if (reason.isNotBlank()) put("reason", reason)
                    },
            ).toString()
        }

        val presented = if (wasVirtual) host.handoffToMainDisplay() else true
        if (!presented && wasVirtual) {
            host.clearPublishedObservation()
            return errorResult("DISPLAY_HANDOFF_FAILED", "画面交接未确认完成，请重新观察当前会话后重试")
        }
        host.selectMainDisplayAndReleaseLease()
        return host.addDisplaySessions(
            JSONObject()
                .put("ok", true)
                .put("tool", "present_to_user")
                .put("canvas", CanvasRoutingPolicy.CanvasTarget.MAIN_DISPLAY.wireName)
                .put("display_id", android.view.Display.DEFAULT_DISPLAY)
                .put("presented", presented)
                .put("intervention_reason", interventionReason.wireName)
                .put("source_session_id", snapshot.sessionId)
                .put("source_display_id", snapshot.displayId)
                .apply {
                    if (snapshot.appName.isNotBlank()) put("app_name", snapshot.appName)
                    if (snapshot.packageName.isNotBlank()) put("package_name", snapshot.packageName)
                    if (reason.isNotBlank()) put("reason", reason)
                },
        ).toString()
    }

    private fun errorResult(code: String, message: String): String =
        JSONObject().put("ok", false).put("code", code).put("message", message).toString()
}
