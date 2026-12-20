package io.github.mangi.nexo.agent.prompt

import android.content.Context
import io.github.mangi.nexo.agent.model.AgentPromptBuilder
import io.github.mangi.nexo.agent.model.ContextBudgetPolicy
import io.github.mangi.nexo.agent.model.ProviderClientFactory
import io.github.mangi.nexo.agent.roleplay.RoleplayRunContext
import io.github.mangi.nexo.agent.roleplay.RoleplayRunResolver
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.agent.skill.SkillContext
import io.github.mangi.nexo.config.Prefs
import io.github.mangi.nexo.data.repository.CharacterRepository
import io.github.mangi.nexo.data.repository.RuntimeConfigRepository

internal val promptWirePreviewBuilder = PromptWirePreviewBuilder<RoleplayRunContext>(
    ContextBudgetPolicy::currentThresholdPercent,
) { model, input, history, resolved, role ->
    val initial = AgentPromptBuilder.buildInitialMessages(
        config = model,
        prompt = input,
        images = emptyList(),
        history = history,
        skillContext = SkillContext.EMPTY,
        roleplayContext = role,
        promptInjection = resolved,
        simpleChat = !model.supportsTools,
    )
    role?.projectMessages(initial.messages, compose = resolved.composition != null) ?: initial.messages
}

internal val promptAssemblyAuditStore = PromptAssemblyAuditStore(
    Prefs::localAgentPreferences,
    promptWirePreviewBuilder::project,
)

internal val promptBehaviorLabRunner = PromptBehaviorLabRunner<AgentRunController>(
    buildConfig = RuntimeConfigRepository::buildRuntimeConfig,
    provider = ProviderClientFactory::transport,
    thresholdPercent = ContextBudgetPolicy::currentThresholdPercent,
) { model, scenario, resolved ->
    AgentPromptBuilder.buildInitialMessages(
        config = model,
        prompt = scenario.prompt,
        images = emptyList(),
        history = scenario.history,
        skillContext = SkillContext.EMPTY,
        memoryContext = scenario.memoryContext,
        promptInjection = resolved,
        simpleChat = !scenario.includeMockTools,
    ).messages
}

internal val promptBehaviorLabStore = PromptBehaviorLabStore(Prefs::localAgentPreferences)

internal suspend fun loadPromptPreviewScope(context: Context, target: PromptTarget, window: Int?) =
    resolvePromptPreviewScope(
        target, window,
        resolveRole = { id, limit -> RoleplayRunResolver.resolve(context, id, limit, false) },
        readCharacter = { id ->
            CharacterRepository.initialize(context)
            runCatching { CharacterRepository.get(id) }.getOrNull()?.card
        },
    )
