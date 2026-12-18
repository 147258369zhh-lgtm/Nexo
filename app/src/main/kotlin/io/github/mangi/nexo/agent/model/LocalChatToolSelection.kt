package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.prompt.PromptRunScope
import io.github.mangi.nexo.agent.prompt.PromptStage
import io.github.mangi.nexo.data.repository.LocalModelRepository
import io.github.mangi.nexo.agent.model.LocalChatToolSchemaSelection as AgentModelToolSchemaSelection
import io.github.zhh_lgtm.nexo.kernel.api.RunMode
import org.json.JSONArray

/** Projects a subset of already authorized schemas. This never creates a tool, grant or activation. */
internal object LocalChatToolSelection {
    fun enabled(
        config: ModelConfig, mode: RunMode?, scope: PromptRunScope, simple: Boolean,
        preference: (String) -> Boolean = { id ->
            LocalModelRepository.models.value.firstOrNull { it.id == id }?.runtimeSettings?.lightweightChatTools ?: true
        },
    ): Boolean = config.isEmbeddedLocalTextModel() && config.supportsTools && !simple &&
        (mode == null || mode == RunMode.CHAT) && scope.effectiveStage == PromptStage.NORMAL &&
        scope.meetingRoomId.isEmpty() && scope.subagentName.isEmpty() && scope.automationId.isEmpty() &&
        preference(config.model)

    fun select(
        authorized: JSONArray, input: String, recommended: List<String>, active: Set<String>,
        selectedSkill: Boolean,
    ): JSONArray = AgentModelToolSchemaSelection.select(authorized, input, recommended, active, selectedSkill)
}
