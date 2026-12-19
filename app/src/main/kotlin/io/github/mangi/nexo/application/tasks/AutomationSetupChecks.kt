package io.github.mangi.nexo.application.tasks

import io.github.mangi.nexo.agent.model.RuntimeModelPreferences
import io.github.mangi.nexo.agent.model.ContextBudgetPolicy
import io.github.mangi.nexo.data.repository.RuntimeConfigRepository
import io.github.mangi.nexo.fork.a2a.A2ADatabase
import io.github.mangi.nexo.fork.meeting.MeetingRepository
import kotlinx.coroutines.flow.first

internal val AutomationSetupChecks = AutomationSetupValidator(
    checkModel = { profile, taskPrompt ->
        val config = io.github.mangi.nexo.application.model.NexoModelCatalog.currentPrimaryRuntimeConfig()
            ?: RuntimeModelPreferences.loadConfig()
        val tokens = ContextBudgetPolicy.estimateTextTokens(taskPrompt) + ContextBudgetPolicy.estimateTextTokens(config.systemPrompt)
        val resolved = RuntimeConfigRepository.automationRuntimeConfig(config, profileName = profile, estimatedInputTokens = tokens)
        resolved.config.validate()
    },
    agentEnabled = { context, target -> A2ADatabase.get(context).dao().agent(target)?.enabled == true },
    roomAvailable = { context, target ->
        val room = MeetingRepository.room(context, target).first()
        room != null && room.archivedAt == null
    },
)
