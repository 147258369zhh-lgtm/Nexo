package io.github.mangi.nexo.agent.virtualdisplay

import org.json.JSONObject

/** Restricts channel output to operational flags and scopes session state to its owner. */
object VirtualDisplayChannelStatus {
    fun forRun(runId: String?): JSONObject {
        val id = runId?.takeIf { it.isNotBlank() }
        val snapshot = id?.let(VirtualDisplayController::snapshotForRun)
        return project(snapshot, id)
    }

    internal fun project(snapshot: VirtualDisplaySnapshot?, runId: String?): JSONObject {
        val owned = snapshot?.takeIf {
            !runId.isNullOrBlank() && it.ownerRunId == runId
        }
        return JSONObject()
            .put("ready", owned?.readiness == VirtualDisplayReadiness.READY)
            .put("needs_intervention", owned?.needsIntervention == true)
            .put("can_input", owned?.let { it.canTryInput && !it.needsIntervention && !it.userControlling && it.ownerRunId == runId } == true)
    }

    fun available(): Boolean = VirtualDisplayController.host?.enabled() == true
}
