package io.github.mangi.nexo.agent.virtualdisplay

/** Live accessibility observation of application-window focus on one display session. */
enum class VirtualDisplayFocusObservation(val wireValue: String) {
    UNKNOWN("unknown"),
    FOCUSED_APPLICATION_WINDOW("focused_application_window"),
    NO_FOCUSED_APPLICATION_WINDOW("no_focused_application_window"),
    UNAVAILABLE("unavailable"),
}

/** Exact capability for one active display session; it cannot survive ownership or session transfer. */
data class VirtualDisplayLease(
    val ownerRunId: String,
    val sessionId: String,
    val displayId: Int,
    val ownershipGeneration: Long = 0L,
)

/** The rendered content and manual-control epoch captured at the start of a gesture. */
data class VirtualDisplayGestureTarget(
    val lease: VirtualDisplayLease,
    val manualGeneration: Long,
    val width: Int,
    val height: Int,
) {
    companion object
}
