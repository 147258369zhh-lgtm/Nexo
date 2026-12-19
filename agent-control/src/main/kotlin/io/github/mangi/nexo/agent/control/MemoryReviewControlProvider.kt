package io.github.mangi.nexo.agent.control

import android.content.Context
import io.github.mangi.nexo.agent.memory.MemoryEntry
import io.github.mangi.nexo.agent.memory.MemoryReviewStore
import org.json.JSONArray
import org.json.JSONObject

class MemoryReviewControlProvider(
    private val listEntries: suspend (Context) -> List<MemoryEntry>,
    private val reviewStore: (Context) -> MemoryReviewStore,
) : NexoControlProvider {
    override val providerId = "memory_candidates"

    override fun capabilities(): List<NexoControlRegistration> = buildList {
        registerReadOnly(
            id = "state.memory_candidates",
            title = "记忆候选",
            category = "智能",
            summary = "读取等待软件管家复核或等待人工批准的记忆候选",
        ) { context ->
            val entries = listEntries(context)
            JSONObject().put(
                "candidates",
                JSONArray(entries
                    .filter { it.status in setOf("butler_review", "butler_approved", "pending", "conflict") }
                    .take(200)
                    .map { entry ->
                        JSONObject()
                            .put("id", entry.id)
                            .put("scope", entry.scope)
                            .put("layer", entry.layer)
                            .put("topic", entry.topic)
                            .put("status", entry.status)
                            .put("confidence", entry.confidence)
                            .put("conflictIds", entry.conflictIds)
                            .put("updatedAt", entry.updatedAt)
                    }),
            )
        }
        add(
            NexoControlRegistration(
                info = NexoControlCapabilityInfo(
                    id = "memory.candidate.review",
                    title = "审核记忆候选",
                    category = "智能",
                    summary = "软件管家复核内容质量、证据与冲突；通过后才允许人工批准",
                    danger = NexoControlDanger.WRITE,
                    parameters = JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject().put("candidateId", JSONObject().put("type", "string").put("minLength", 1)),
                        )
                        .put("required", JSONArray().put("candidateId"))
                        .put("additionalProperties", false),
                    canRead = false,
                ),
                execute = { context, parameters ->
                    val repository = reviewStore(context)
                    val candidateId = parameters.getString("candidateId")
                    val entry = repository.entry(candidateId)
                        ?: throw NexoControlException("MEMORY_CANDIDATE_NOT_FOUND", "记忆候选不存在")
                    val rejection = repository.review(candidateId, entry.updatedAt)
                    if (rejection != null) throw NexoControlException("MEMORY_BUTLER_REJECTED", rejection)
                    JSONObject().put("candidateId", candidateId).put("status", "butler_approved")
                },
            ),
        )
    }
}
