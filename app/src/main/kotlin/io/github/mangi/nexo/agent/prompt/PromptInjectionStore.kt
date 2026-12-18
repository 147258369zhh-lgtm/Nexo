package io.github.mangi.nexo.agent.prompt

import io.github.mangi.nexo.agent.runtime.AgentBoundaryStore
import io.github.mangi.nexo.config.Prefs

internal object PromptInjectionStore : PromptTemplateStore() {
    override fun preferences() = Prefs.localAgentPreferences()
    override fun legacyBehavior() = AgentBoundaryStore.behavior()
}
