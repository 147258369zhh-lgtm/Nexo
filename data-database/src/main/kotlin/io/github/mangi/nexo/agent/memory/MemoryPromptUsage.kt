package io.github.mangi.nexo.agent.memory

import android.content.Context
import io.github.mangi.nexo.storage.MemoryPromptUsageEntity
import io.github.mangi.nexo.storage.NexoCoreDatabase
import io.github.mangi.nexo.storage.runOffMain

object MemoryPromptUsage {
    fun record(context: Context, receipts: List<MemoryUsageReceipt>, reviewedIds: List<String>, time: Long) {
        if (receipts.isNotEmpty()) {
            val db = NexoCoreDatabase.get(context)
            runOffMain(db) {
                db.memoryPromptUsageDao().insertAll(receipts.map { it.toEntity() })
            }
        }
        recordAccessCounts(context, reviewedIds, time)
    }

    private fun recordAccessCounts(context: Context, entryIds: List<String>, accessedAt: Long) {
        val unique = entryIds.asSequence().filter(String::isNotBlank).distinct().toList()
        if (unique.isEmpty()) return
        runCatching {
            val learningDb = NexoCoreDatabase.get(context)
            runOffMain(learningDb) {
                val dao = learningDb.memoryDao()
                unique.chunked(200).forEach { chunk ->
                    dao.incrementAccessNow(chunk, accessedAt)
                }
            }
        }
    }

    fun recent(context: Context, entryId: String? = null): List<MemoryUsageReceipt> {
        val db = NexoCoreDatabase.get(context)
        return runOffMain(db) {
            val rows = if (entryId == null) {
                db.memoryPromptUsageDao().recentAll(100)
            } else {
                db.memoryPromptUsageDao().recentForEntry(entryId, 20)
            }
            rows.map { it.toReceipt() }
        }
    }

    fun between(context: Context, start: Long, end: Long): List<MemoryUsageReceipt> {
        val db = NexoCoreDatabase.get(context)
        return runOffMain(db) {
            db.memoryPromptUsageDao().betweenIncluded(start, end).map { it.toReceipt() }
        }
    }

    private fun MemoryUsageReceipt.toEntity(): MemoryPromptUsageEntity = MemoryPromptUsageEntity(
        entryId = entryId,
        scope = scope,
        version = version,
        sourceKind = sourceKind,
        operationId = operationId,
        model = model,
        submittedAt = submittedAt,
        included = included,
    )

    private fun MemoryPromptUsageEntity.toReceipt(): MemoryUsageReceipt = MemoryUsageReceipt(
        entryId = entryId,
        scope = scope,
        version = version,
        sourceKind = sourceKind,
        operationId = operationId,
        model = model,
        submittedAt = submittedAt,
        included = included,
    )
}
