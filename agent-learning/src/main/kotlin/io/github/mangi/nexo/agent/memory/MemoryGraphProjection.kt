package io.github.mangi.nexo.agent.memory

import io.github.zhh_lgtm.nexo.memory.MemoryEntityExtractor
import io.github.zhh_lgtm.nexo.memory.MemoryGraphEdge
import io.github.zhh_lgtm.nexo.memory.MemoryGraphLayoutEngine
import io.github.zhh_lgtm.nexo.memory.MemoryGraphNode
import io.github.zhh_lgtm.nexo.memory.MemoryGraphNodeKind
import io.github.zhh_lgtm.nexo.memory.MemoryGraphSnapshot

internal object MemoryGraphProjection {
    fun build(
        allEntries: List<MemoryEntry>,
        edges: List<MemoryEntityEdge>,
        entities: List<MemoryEntityNode>,
        scopeNames: Map<String, String>,
        includeArchived: Boolean,
        maxNodes: Int,
        now: Long,
    ): MemoryGraphSnapshot {
        val visibleEntries = allEntries.filter { entry ->
            when {
                entry.status == "active" -> (entry.expiresAt == null || entry.expiresAt > now) && (entry.validTo == null || entry.validTo > now)
                includeArchived -> entry.status in setOf("superseded", "archived")
                else -> false
            }
        }
        val activeIds = visibleEntries.map { it.id }.toSet()
        val rawEdges = edges.filter { it.entryId in activeIds }
        val entitiesById = entities.associateBy { it.id }

        val nodesById = linkedMapOf<String, MemoryGraphNode>()
        val graphEdges = mutableListOf<MemoryGraphEdge>()

        // Add primary memory nodes
        visibleEntries
            .sortedWith(compareByDescending<MemoryEntry> { it.importance }.thenByDescending { it.accessCount }.thenByDescending { it.updatedAt })
            .take(maxNodes)
            .forEach { entry ->
                val memNodeId = "mem:${entry.id}"
                nodesById[memNodeId] = MemoryGraphNode(
                    id = memNodeId,
                    label = entry.topic.ifBlank { entry.content.take(24) },
                    kind = MemoryGraphNodeKind.MEMORY,
                    tier = entry.resolvedTier(),
                    domain = entry.resolvedDomain(),
                    scope = entry.scope,
                    importance = entry.importance,
                    entryId = entry.id,
                    summary = entry.content,
                    updatedAt = entry.updatedAt,
                )
            }

        val entryById = visibleEntries.associateBy { it.id }

        fun scopeHubLabel(scopeKey: String): String = scopeNames[scopeKey] ?: when {
            scopeKey == "global" -> "核心记忆"
            scopeKey.startsWith("project:") -> scopeKey.removePrefix("project:").take(18)
            scopeKey.startsWith("meeting:") -> "会议:${scopeKey.removePrefix("meeting:").take(10)}"
            scopeKey.startsWith("task:") -> "任务:${scopeKey.removePrefix("task:").take(10)}"
            else -> "会话:${scopeKey.substringAfter(':').take(10)}"
        }

        fun scopeHubKind(scopeKey: String): MemoryGraphNodeKind = when {
            scopeKey == "global" -> MemoryGraphNodeKind.CORE
            scopeKey.startsWith("project:") -> MemoryGraphNodeKind.PROJECT
            else -> MemoryGraphNodeKind.SESSION
        }

        // Pre-create scope hubs so project/global/session entities resolve onto their canonical hub
        val scopeGroups = visibleEntries.groupBy { it.scope }.filter { (s, list) ->
            (s != "global" && list.isNotEmpty()) || (s == "global" && list.size >= 2)
        }
        scopeGroups.forEach { (scopeKey, groupEntries) ->
            val scopeHubId = "scope:$scopeKey"
            val scopeLabel = scopeHubLabel(scopeKey)
            if (!nodesById.containsKey(scopeHubId) && nodesById.size < maxNodes) {
                nodesById[scopeHubId] = MemoryGraphNode(
                    id = scopeHubId,
                    label = scopeLabel,
                    kind = scopeHubKind(scopeKey),
                    scope = scopeKey,
                    importance = 0.88,
                    summary = "$scopeLabel · 共 ${groupEntries.size} 条记忆",
                    updatedAt = groupEntries.maxOfOrNull { it.updatedAt } ?: now,
                )
            }
            if (nodesById.containsKey(scopeHubId)) {
                groupEntries.forEach { entry ->
                    val memNodeId = "mem:${entry.id}"
                    if (nodesById.containsKey(memNodeId)) {
                        graphEdges += MemoryGraphEdge(
                            id = "sc:${entry.id}",
                            sourceId = scopeHubId,
                            targetId = memNodeId,
                            relation = "归属",
                            weight = 0.65,
                            entryId = entry.id,
                            active = entry.status == "active",
                            validFrom = entry.effectiveValidFrom(),
                            validTo = entry.validTo,
                            observedAt = entry.createdAt,
                        )
                    }
                }
            }
        }

        // Map extracted entity relations onto deduplicated concept/entity or canonical memory/scope nodes
        for (edge in rawEdges) {
            val srcEnt = entitiesById[edge.sourceEntityId] ?: continue
            val dstEnt = entitiesById[edge.targetEntityId] ?: continue
            val ownerEntry = entryById[edge.entryId] ?: continue
            val ownerMemId = "mem:${ownerEntry.id}"
            val ownerTopicCanonical = MemoryEntityExtractor.canonicalize(ownerEntry.topic)

            fun resolveNodeId(ent: MemoryEntityNode): String? {
                if (ent.kind == "project") {
                    val hubId = "scope:${ent.scope}"
                    return if (nodesById.containsKey(hubId)) hubId else null
                }
                if (ent.kind == "topic" && ent.canonicalName == ownerTopicCanonical && nodesById.containsKey(ownerMemId)) {
                    return ownerMemId
                }
                if (!nodesById.containsKey(ent.id)) {
                    if (nodesById.size >= maxNodes) return null
                    nodesById[ent.id] = MemoryGraphNode(
                        id = ent.id,
                        label = ent.displayName,
                        kind = MemoryGraphNodeKind.ENTITY,
                        scope = ent.scope,
                        importance = (0.4 + ent.mentionCount * 0.08).coerceAtMost(0.95),
                        summary = "概念实体 · 被引用 ${ent.mentionCount} 次",
                        updatedAt = ent.updatedAt,
                    )
                }
                return ent.id
            }

            val srcId = resolveNodeId(srcEnt) ?: continue
            val dstId = resolveNodeId(dstEnt) ?: continue
            if (srcId == dstId) continue
            if (nodesById.containsKey(srcId) && nodesById.containsKey(dstId)) {
                val crossScope = srcEnt.scope != dstEnt.scope || ownerEntry.scope != srcEnt.scope
                graphEdges += MemoryGraphEdge(
                    id = edge.id,
                    sourceId = srcId,
                    targetId = dstId,
                    relation = edge.relation,
                    weight = edge.weight,
                    entryId = edge.entryId,
                    active = ownerEntry.status == "active" && edge.validFrom <= now && (edge.validTo == null || edge.validTo > now),
                    crossScope = crossScope,
                    validFrom = edge.validFrom,
                    validTo = edge.validTo,
                    observedAt = edge.createdAt,
                )
            }

            // Connect the owning memory node cleanly to genuine concept/tech entities (avoid redundant self/hub/already-linked edges)
            if (nodesById.containsKey(ownerMemId) && dstId != ownerMemId && srcId != ownerMemId && !dstId.startsWith("scope:")) {
                graphEdges += MemoryGraphEdge(
                    id = "me:${ownerEntry.id}:$dstId",
                    sourceId = ownerMemId,
                    targetId = dstId,
                    relation = "涉及",
                    weight = 0.72,
                    entryId = ownerEntry.id,
                    active = ownerEntry.status == "active" && edge.validFrom <= now && (edge.validTo == null || edge.validTo > now),
                    crossScope = ownerEntry.scope != dstEnt.scope,
                    validFrom = edge.validFrom,
                    validTo = edge.validTo,
                    observedAt = edge.createdAt,
                )
            }
            if (nodesById.containsKey(ownerMemId) && srcId != ownerMemId && dstId != ownerMemId && !srcId.startsWith("scope:") && srcEnt.kind != "topic") {
                graphEdges += MemoryGraphEdge(
                    id = "me:${ownerEntry.id}:$srcId",
                    sourceId = ownerMemId,
                    targetId = srcId,
                    relation = "涉及",
                    weight = 0.72,
                    entryId = ownerEntry.id,
                    active = ownerEntry.status == "active" && edge.validFrom <= now && (edge.validTo == null || edge.validTo > now),
                    crossScope = ownerEntry.scope != srcEnt.scope,
                    validFrom = edge.validFrom,
                    validTo = edge.validTo,
                    observedAt = edge.createdAt,
                )
            }
        }

        // Deduplicate edges strictly BEFORE computing node degrees so degree matches visible unique neighbors 1:1
        val finalEdges = graphEdges
            .filter { it.sourceId != it.targetId && nodesById.containsKey(it.sourceId) && nodesById.containsKey(it.targetId) }
            .distinctBy { edge ->
                val a = minOf(edge.sourceId, edge.targetId)
                val b = maxOf(edge.sourceId, edge.targetId)
                "$a|$b|${edge.relation}"
            }
        val neighborSets = hashMapOf<String, HashSet<String>>()
        for (edge in finalEdges) {
            neighborSets.getOrPut(edge.sourceId) { hashSetOf() }.add(edge.targetId)
            neighborSets.getOrPut(edge.targetId) { hashSetOf() }.add(edge.sourceId)
        }
        val finalNodes = nodesById.values.map { node ->
            node.copy(degree = neighborSets[node.id]?.size ?: 0)
        }
        val positions = MemoryGraphLayoutEngine.computeLayout(finalNodes, finalEdges)
        return MemoryGraphSnapshot(nodes = finalNodes, edges = finalEdges, positions = positions)
    }
}
