package io.github.mangi.nexo.agent.workflow

import io.github.mangi.nexo.agent.memory.MemoryExtractionApplier
import io.github.mangi.nexo.agent.memory.MemoryExtractionRouting
import io.github.mangi.nexo.agent.memory.MemoryReviewRepository
import io.github.mangi.nexo.fork.tasks.AgentTaskDatabase
import io.github.mangi.nexo.fork.tasks.AgentTaskWorkScheduler
import io.github.mangi.nexo.fork.tasks.AutomationRepository

internal val NotebookExtractionDispatcher = NotebookExtractionActions(
    projectFor = { context, text ->
        MemoryExtractionRouting.inferProjectIdByName(text, MemoryExtractionApplier.loadKnownProjects(context))
    },
    propose = { context, item ->
        MemoryReviewRepository.open(context).propose(
            scope = item.scope,
            layer = item.layer,
            topic = item.topic,
            content = item.content,
            evidence = item.evidence,
            source = item.source,
            explicitlyRequested = true,
            userCuratedImport = true,
            explicitTier = item.explicitTier,
            explicitDomain = item.explicitDomain,
        ) != null
    },
    automation = { AutomationRepository(AgentTaskDatabase.get(it)) },
    refreshNextDeadline = AgentTaskWorkScheduler::refreshNextDeadline,
)
