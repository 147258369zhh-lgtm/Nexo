package io.github.mangi.nexo.agent.tool

import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayController
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayLease
import org.json.JSONObject

fun addDisplaySessions(
    result: JSONObject,
    browserRunId: String,
    activeDisplayLease: VirtualDisplayLease?,
): JSONObject = result.apply {
    activeDisplayLease?.takeIf(VirtualDisplayController::validate)?.let { put("session_id", it.sessionId) }
    put("display_sessions", org.json.JSONArray().apply {
        VirtualDisplayController.snapshotsForRun(browserRunId).forEach { snapshot ->
            put(JSONObject().put("session_id", snapshot.sessionId).put("display_id", snapshot.displayId)
                .put("app_name", snapshot.appName).put("package_name", snapshot.packageName)
                .put("lifecycle", snapshot.lifecycle.name.lowercase()))
        }
    })
}
