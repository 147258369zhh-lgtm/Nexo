package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.config.Prefs
import io.github.mangi.nexo.data.repository.RuntimeLimitsProvider
import io.github.zhh_lgtm.nexo.kernel.api.RunBudget
import io.github.zhh_lgtm.nexo.kernel.api.RunSource

/** Owner controls apply only to new runs; tool permissions and provider limits are independent. */
object AgentRunResourceSettings {
    private fun limited(key: String): Boolean {
        val default = Prefs.Keys.BOOLEAN_DEFAULTS.getValue(key)
        return Prefs.localAgentPreferences()?.getBoolean(key, default) ?: default
    }

    fun budgetFor(request: AgentRuntimeWire.RunRequest): RunBudget? {
        if (request.operation != AgentRuntimeWire.OP_CHAT) return null
        val limits = RuntimeLimitsProvider.current()
        return when (NexoRunMapper.source(request)) {
            RunSource.CHAT -> if (limits.mainLimitEnabled || limited(Prefs.Keys.AGENT_MAIN_RESOURCE_LIMIT)) {
                RunBudgetPolicy.main(limits)
            } else {
                null
            }
            RunSource.AUTOMATION -> if (limited(Prefs.Keys.AGENT_BACKGROUND_RESOURCE_LIMIT)) null else RunBudget()
            else -> null
        }
    }

    fun childBudget(base: RunBudget): RunBudget {
        if (!limited(Prefs.Keys.AGENT_CHILD_RESOURCE_LIMIT)) return base
        return RunBudgetPolicy.child(base, RuntimeLimitsProvider.current())
    }
}
