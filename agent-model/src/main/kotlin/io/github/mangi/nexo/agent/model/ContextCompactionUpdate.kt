package io.github.mangi.nexo.agent.model

/** Compaction lifecycle facts emitted to the application run/event host. */
data class ContextCompactionUpdate(
    val operationId: String,
    val phase: String,
    val tokensBefore: Int? = null,
    val tokensAfter: Int? = null,
    val reasonCode: String = "",
    val summary: String = "",
    val diagnosticCode: String = "",
) {
    companion object {
        const val PHASE_STARTED = "started"
        const val PHASE_COMPLETED = "completed"
    }
}
