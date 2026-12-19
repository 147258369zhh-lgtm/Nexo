package io.github.mangi.nexo.agent.workflow

import android.content.Context
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

/** Autonomous escalation from CHAT to PLAN or GOAL is always enabled by default. */
object AgentWorkflowAutoEscalationStore {
    @Suppress("UNUSED_PARAMETER")
    fun isEnabled(context: Context): Boolean = true

    @Suppress("UNUSED_PARAMETER")
    fun setEnabled(context: Context, enabled: Boolean) = Unit

    @Suppress("UNUSED_PARAMETER")
    fun observe(context: Context): Flow<Boolean> = flowOf(true)
}
