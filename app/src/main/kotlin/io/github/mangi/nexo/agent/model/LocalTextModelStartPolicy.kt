package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.model.AgentModelLocalTextModelStartPolicy

/** Prevents chat inference from implicitly loading a local text model. */
internal object LocalTextModelStartPolicy {
    const val NOT_STARTED = AgentModelLocalTextModelStartPolicy.NOT_STARTED
    const val START_REQUIRED = AgentModelLocalTextModelStartPolicy.START_REQUIRED

    fun requireStarted(activeRecordId: String?, requestedRecordId: String) {
        AgentModelLocalTextModelStartPolicy.requireStarted(activeRecordId, requestedRecordId)
    }
}
