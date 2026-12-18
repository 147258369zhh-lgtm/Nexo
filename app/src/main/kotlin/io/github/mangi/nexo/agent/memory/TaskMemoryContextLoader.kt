package io.github.mangi.nexo.agent.memory

import android.content.Context
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import io.github.mangi.nexo.data.repository.AgentMemoryRepository
import io.github.mangi.nexo.fork.learning.LearningDatabase
import io.github.zhh_lgtm.nexo.memory.AgentMemoryScope
import io.github.zhh_lgtm.nexo.memory.AgentMemoryScopeType
import io.github.zhh_lgtm.nexo.memory.MemoryDomain
import io.github.zhh_lgtm.nexo.memory.MemoryRouter
import io.github.zhh_lgtm.nexo.memory.MemoryRouterCandidate
import io.github.zhh_lgtm.nexo.memory.MemoryTier
import io.github.zhh_lgtm.nexo.memory.TaskMemorySelector
import kotlinx.coroutines.CancellationException

/** Main and child runs use the same ownership, retrieval, deduplication, routing, and total budget. */
internal object TaskMemoryContextLoader {

    suspend fun build(
        context: Context,
        scopes: List<AgentMemoryScope>,
        query: String,
        contextWindow: Int?,
        includeCrossProject: Boolean = true,
    ): AgentMemoryContext {
        val memoryEnabled = AgentMemoryRepository.isEnabled()
        val allowed = MemoryExtractionApplier.resolveEffectiveScopes(context, scopes)
        val keys = allowed.map { it.key }.toSet()
        if (!memoryEnabled) {
            return AgentMemoryContext(
                enabled = false,
                revision = "",
                byteSize = 0,
                coreContent = "",
                coreTruncated = false,
                headingIndex = "",
                coreBudgetChars = TaskMemorySelector.coreBudget(contextWindow),
                selectedEntries = emptyList(),
                selectedTrace = emptyList(),
            )
        }

        val db = LearningDatabase.get(context)
        val now = System.currentTimeMillis()
        val repository = MemoryReviewRepository(db) { now }
        val graphRepository = MemoryGraphRepository(db) { now }
        val primaryEntries = readSource("reviewed") {
            repository.forPrompt(allowed, query)
        }.orEmpty()
        val graphBoosts = readSource("temporal_graph_boost") {
            graphRepository.temporalGraphBoost(query = query, primaryScopes = keys, atMs = now)
        }.orEmpty()
        val primaryIds = primaryEntries.mapTo(hashSetOf()) { it.id }
        val missingGraphIds = graphBoosts.entries
            .asSequence()
            .filter { (id, boost) -> boost > 0.0 && id !in primaryIds }
            .sortedByDescending { it.value }
            .take(24)
            .map { it.key }
            .toList()
        val graphOnlyEntries = if (missingGraphIds.isNotEmpty()) {
            readSource("temporal_graph_entries") {
                repository.activeByIds(missingGraphIds, keys, now)
            }.orEmpty()
        } else {
            emptyList()
        }

        val candidates = mutableListOf<MemoryRouterCandidate<MemoryEntry>>()
        (primaryEntries + graphOnlyEntries).distinctBy { it.id }.forEach { entry ->
            candidates += entry.toRouterCandidate(
                crossProject = false,
                bridgeEntities = emptyList(),
                graphBoost = graphBoosts[entry.id] ?: 0.0,
            )
        }

        val allowCrossProject = includeCrossProject && allowed.any { it.type == AgentMemoryScopeType.PROJECT }
        if (allowCrossProject) {
            val neighbors = readSource("graph") {
                graphRepository.findCrossProjectNeighbors(query = query, primaryScopes = keys, limit = 3)
            }.orEmpty().filter { it.entry.scope.startsWith("project:") }
            neighbors.forEach { neighbor ->
                candidates += neighbor.entry.toRouterCandidate(
                    crossProject = true,
                    bridgeEntities = neighbor.bridgeEntities,
                    graphBoost = neighbor.graphBoost,
                )
            }
        }

        val semanticScorer = readSource("semantic") { SqliteEmbeddingSemanticScorer.ifAvailable(context) }
        val routed = MemoryRouter.route(
            candidates = candidates,
            allowedScopes = keys,
            query = query,
            contextWindow = contextWindow,
            now = now,
            semanticScorer = semanticScorer,
            deferPromptBudget = true,
        )

        val app = context.applicationContext
        val memory = AgentMemoryContext(
            enabled = true,
            revision = "",
            byteSize = 0,
            coreContent = routed.selected.joinToString("\n\n") { it.renderedText },
            coreTruncated = routed.omitted.values.any { it == "budget" },
            headingIndex = routed.headingIndex,
            coreBudgetChars = routed.coreBudgetChars,
            selectedEntries = routed.selected.map { it.renderedText },
            selectedTrace = routed.selected.map { item ->
                val e = item.candidate.entry
                SelectedMemoryTrace(e.id, e.scope, e.layer, "reviewed", e.updatedAt.toString(), item.candidate.pinned)
            },
        )
        return memory.copy(recordConfirmedUsage = { operationId, request ->
            MemoryPromptUsage.recordConfirmedProviderRequest(app, operationId, request, memory)
        })
    }

    private fun MemoryEntry.toRouterCandidate(
        crossProject: Boolean,
        bridgeEntities: List<String>,
        graphBoost: Double = 0.0,
    ): MemoryRouterCandidate<MemoryEntry> {
        val tier = resolvedTier()
        return MemoryRouterCandidate(
            entry = this,
            tier = tier,
            domain = resolvedDomain(),
            importance = importance,
            confidence = confidence,
            stability = stability,
            accessCount = accessCount,
            lastAccessedAt = lastAccessedAt,
            validFrom = effectiveValidFrom(),
            validTo = validTo,
            sourceRef = effectiveSourceRef(),
            crossProject = crossProject,
            bridgeEntities = bridgeEntities,
            residentHint = if (crossProject) false else if (scope == AgentMemoryScope.GLOBAL.key) {
                layer in setOf("core", "long_term") && resolvedDomain() != MemoryDomain.PROJECT
            } else {
                layer in setOf("core", "working", "project")
            },
            graphBoost = graphBoost,
            pinned = !crossProject && tier == MemoryTier.L0_CORE,
        )
    }

    private suspend fun <T> readSource(name: String, block: suspend () -> T): T? = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        AndroidAgentLogger.warn("Memory $name source unavailable: type=${failure.safeLogType()}")
        null
    }
}
