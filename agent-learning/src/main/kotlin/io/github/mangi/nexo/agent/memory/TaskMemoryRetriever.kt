package io.github.mangi.nexo.agent.memory

import io.github.zhh_lgtm.nexo.memory.AgentMemoryScope
import io.github.zhh_lgtm.nexo.memory.AgentMemoryScopeType
import io.github.zhh_lgtm.nexo.memory.MemoryDomain
import io.github.zhh_lgtm.nexo.memory.MemoryRouteResult
import io.github.zhh_lgtm.nexo.memory.MemoryRouter
import io.github.zhh_lgtm.nexo.memory.MemoryRouterCandidate
import io.github.zhh_lgtm.nexo.memory.MemorySemanticScorer
import io.github.zhh_lgtm.nexo.memory.MemoryTier
import kotlinx.coroutines.CancellationException

class TaskMemoryRetriever(
    private val repository: MemoryReviewStore,
    private val onSourceFailure: (String, Exception) -> Unit,
) {
    suspend fun loadContext(
        allowed: List<AgentMemoryScope>,
        query: String,
        contextWindow: Int?,
        includeCrossProject: Boolean,
        now: Long,
        semanticScorer: suspend () -> MemorySemanticScorer<MemoryEntry>?,
    ): AgentMemoryContext {
        val routed = route(allowed, query, contextWindow, includeCrossProject, now, semanticScorer)
        return AgentMemoryContext(
            enabled = true,
            revision = "",
            byteSize = 0,
            coreContent = routed.boundedEntries.joinToString("\n\n") { it.renderedText },
            coreTruncated = routed.boundedEntries.size < routed.selected.size,
            headingIndex = routed.boundedHeadingIndex,
            composedHeadingIndex = routed.headingIndex,
            coreHasBreeno = routed.boundedEntries.any { it.candidate.sourceRef.startsWith("coloros:breeno:") },
            headingHasBreeno = routed.boundedHeadingHasBreeno,
            composedHeadingHasBreeno = routed.headingHasBreeno,
            coreBudgetChars = routed.coreBudgetChars,
            selectedEntries = routed.selected.map { it.renderedText },
            selectedTrace = routed.selected.map { item ->
                val e = item.candidate.entry
                SelectedMemoryTrace(e.id, e.scope, e.layer, "reviewed", e.updatedAt.toString(), item.candidate.pinned,
                    isBreeno = item.candidate.sourceRef.startsWith("coloros:breeno:"))
            },
        )
    }

    private suspend fun route(
        allowed: List<AgentMemoryScope>,
        query: String,
        contextWindow: Int?,
        includeCrossProject: Boolean,
        now: Long,
        semanticScorer: suspend () -> MemorySemanticScorer<MemoryEntry>?,
    ): MemoryRouteResult<MemoryEntry> {
        val keys = allowed.map { it.key }.toSet()
        val primaryEntries = readSource("reviewed") {
            repository.forPrompt(allowed, query)
        }.orEmpty()
        val graphBoosts = readSource("temporal_graph_boost") {
            repository.graphRepository.temporalGraphBoost(query = query, primaryScopes = keys, atMs = now)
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
                repository.graphRepository.findCrossProjectNeighbors(query = query, primaryScopes = keys, limit = 3)
            }.orEmpty().filter { it.entry.scope.startsWith("project:") }
            neighbors.forEach { neighbor ->
                candidates += neighbor.entry.toRouterCandidate(
                    crossProject = true,
                    bridgeEntities = neighbor.bridgeEntities,
                    graphBoost = neighbor.graphBoost,
                )
            }
        }

        val scorer = readSource("semantic") { semanticScorer() }
        return MemoryRouter.route(
            candidates = candidates,
            allowedScopes = keys,
            query = query,
            contextWindow = contextWindow,
            now = now,
            semanticScorer = scorer,
            deferPromptBudget = true,
        )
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
        failure.rethrowMemoryCancellation()
        onSourceFailure(name, failure)
        null
    }
}

internal fun Exception.rethrowMemoryCancellation() {
    if (this is CancellationException || this is InterruptedException ||
        this is io.github.zhh_lgtm.nexo.run.RunStopSignal
    ) throw this
}
