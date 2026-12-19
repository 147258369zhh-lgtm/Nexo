package io.github.zhh_lgtm.nexo.run

/** A read-only view of the original Runtime result. The host persists the full wire value. */
interface TaskRuntimeReceipt {
    val runId: String
    val ok: Boolean
    val content: String
    val error: String?
    val failureCode: String?
    fun isTerminalTaskReceipt(runtimeRunId: String): Boolean
}
