package io.github.mangi.nexo.agent.cloud

import io.github.mangi.nexo.agent.model.ModelCallControl

/** A cloud task owns the call lifetime and reads only its persistence scope. */
interface CloudCallControl : ModelCallControl {
    val cloudScopeKey: String
    val cloudRunId: String?
    val cloudProjectId: String?
    fun throwIfStopped()
}
