package io.github.mangi.nexo.agent.tool

import android.content.Context
import io.github.mangi.nexo.agent.memory.MemoryAutomationSettingsStore
import io.github.mangi.nexo.agent.memory.MemoryEntry
import io.github.mangi.nexo.agent.memory.MemoryReviewRepository
import io.github.mangi.nexo.agent.memory.StructuredMemoryTools
import io.github.mangi.nexo.data.repository.AgentMemoryRepository
import io.github.mangi.nexo.data.repository.NexoBackupOperations
import io.github.zhh_lgtm.nexo.memory.AgentMemoryScope
import org.json.JSONObject

internal fun AgentMemoryToolHandler(
    context: Context,
    enabled: suspend () -> Boolean,
    writable: Boolean,
    memoryScope: AgentMemoryScope,
    allowGlobalScope: Boolean,
    writeSource: String,
    writeEvidence: String,
    projectScope: AgentMemoryScope?,
    runScope: AgentMemoryScope?,
): AgentMemoryToolHandler = AgentMemoryToolHandler(
    operations = StructuredMemoryTools<MemoryEntry>(
        settings = { MemoryAutomationSettingsStore.read(context) },
        entries = { scope, query ->
            val repository = MemoryReviewRepository.open(context)
            if (query.isEmpty()) repository.active(listOf(scope)) else repository.search(listOf(scope), query, 30)
        },
        describe = { entry ->
            JSONObject().put("id", entry.id).put("topic", entry.topic).put("content", entry.content)
                .put("layer", entry.layer).put("tier", entry.resolvedTier().wire).put("domain", entry.resolvedDomain().wire)
                .put("importance", entry.importance).put("access_count", entry.accessCount)
                .put("source_ref", entry.effectiveSourceRef()).put("updated_at", entry.updatedAt)
        },
        persist = { write ->
            NexoBackupOperations.exclusive {
                MemoryReviewRepository.open(context).writeActive(
                    write.scope, write.layer, write.topic, write.content, write.evidence, write.source,
                    write.origin, write.expiresAt, write.expectedVersion, write.preserveExistingRetention,
                )
            }
        },
    ),
    enabled = { enabled() && AgentMemoryRepository.isEnabled() },
    writable = writable,
    memoryScope = memoryScope,
    allowGlobalScope = allowGlobalScope,
    writeSource = writeSource,
    writeEvidence = writeEvidence,
    projectScope = projectScope,
    runScope = runScope,
)
