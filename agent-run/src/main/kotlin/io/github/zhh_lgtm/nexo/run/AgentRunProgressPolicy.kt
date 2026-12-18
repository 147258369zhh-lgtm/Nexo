package io.github.zhh_lgtm.nexo.run

/** Pure selection rules for presenting active run progress in the Android host. */
object AgentRunProgressPolicy {
    fun <T> visibleRun(runs: List<T>, ownerId: String?, id: (T) -> String, quiet: (T) -> Boolean): T? =
        runs.firstOrNull { id(it) == ownerId && !quiet(it) } ?: runs.firstOrNull { !quiet(it) }

    fun hideAmbientOverlay(quiet: Boolean, needsUserControl: Boolean): Boolean = quiet && !needsUserControl
}
