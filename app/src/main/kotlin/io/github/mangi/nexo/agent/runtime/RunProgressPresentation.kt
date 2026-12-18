package io.github.mangi.nexo.agent.runtime

/** Presentation only: never changes task admission, approvals, execution or the foreground lease. */
internal object RunProgressPresentation {
    data class GuiAction(val runId: String, val resume: Boolean)
    data class NotificationKey(val text: String, val shortText: String, val promoted: Boolean, val guiAction: GuiAction?)

    fun <T> visibleRun(runs: List<T>, ownerId: String?, id: (T) -> String, quiet: (T) -> Boolean): T? =
        io.github.zhh_lgtm.nexo.run.AgentRunProgressPolicy.visibleRun(runs, ownerId, id, quiet)

    fun hideAmbientOverlay(quiet: Boolean, needsUserControl: Boolean): Boolean =
        io.github.zhh_lgtm.nexo.run.AgentRunProgressPolicy.hideAmbientOverlay(quiet, needsUserControl)
}
