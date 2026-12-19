package io.github.mangi.nexo.agent.skill

import io.github.mangi.nexo.agent.runtime.AgentEvent

// A failed write, command or remote call can have committed a partial effect. The
// event stream cannot prove it was undone, even if a later call reports success.
private val recoverableReadTools = setOf("read_file", "stat_file", "list_directory", "glob_files", "grep_files")
private val recoverableReadFailures = setOf("FILE_NOT_FOUND", "NOT_REGULAR_FILE", "FILE_CHANGED", "INVALID_ARGUMENT")

internal data class VerifiedToolResult(
    val start: AgentEvent.ToolStarted,
    val finish: AgentEvent.ToolFinished,
    val priorReadFailure: String?,
    val verifiedGuiRecovery: Boolean = false,
)

internal fun verifiedToolResults(events: List<AgentEvent>): List<VerifiedToolResult>? {
    val inFlight = mutableMapOf<Pair<Int, String>, AgentEvent.ToolStarted>()
    val seen = mutableSetOf<Pair<Int, String>>()
    val verified = mutableListOf<VerifiedToolResult>()
    var failedRead: AgentEvent.ToolFinished? = null
    var staleGui: AgentEvent.ToolFinished? = null
    var refreshedGui: AgentEvent.ToolFinished? = null
    for (event in events) when (event) {
        is AgentEvent.ToolStarted -> {
            // Require a direct, serial retry in a later model round, not an already
            // running sibling or an arbitrary success elsewhere in the run.
            val stale = staleGui
            if (stale != null) {
                val required = if (refreshedGui == null) "observe_screen" else "tap"
                if (inFlight.isNotEmpty() || event.name != required ||
                    event.round <= (refreshedGui ?: stale).round) return null
            }
            val failure = failedRead
            if (failure != null && (inFlight.isNotEmpty() || event.name != failure.name || event.round <= failure.round)) return null
            val key = event.round to event.toolCallId
            if (!seen.add(key)) return null
            inFlight[key] = event
        }
        is AgentEvent.ToolFinished -> {
            val start = inFlight.remove(event.round to event.toolCallId) ?: return null
            if (start.name != event.name || event.effectUnknown || event.success == null) return null
            if (event.success == true) {
                val stale = staleGui
                if (stale != null) {
                    if (event.verifiedGuiDisplay != stale.verifiedGuiDisplay) return null
                    if (refreshedGui == null) {
                        refreshedGui = event
                        verified += VerifiedToolResult(start, event, null)
                        continue
                    }
                    staleGui = null
                    refreshedGui = null
                }
                verified += VerifiedToolResult(start, event, failedRead?.failureCode, verifiedGuiRecovery = stale != null)
                failedRead = null
            } else {
                if (staleGui != null) return null
                if (failedRead == null && inFlight.isEmpty() && event.name == "tap_element" &&
                    event.failureCode == "STALE_CONTENT" && event.verifiedGuiDisplay != null) {
                    staleGui = event
                    continue
                }
                if (failedRead != null || inFlight.isNotEmpty() || event.name !in recoverableReadTools ||
                    event.failureCode !in recoverableReadFailures) return null
                failedRead = event
            }
        }
        else -> Unit
    }
    return verified.takeIf { failedRead == null && staleGui == null && inFlight.isEmpty() }
}
