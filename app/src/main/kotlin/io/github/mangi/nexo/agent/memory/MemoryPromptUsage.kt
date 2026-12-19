package io.github.mangi.nexo.agent.memory

import android.content.Context
import android.os.Looper
import androidx.room.RoomDatabase
import io.github.mangi.nexo.agent.model.ConfirmedPromptUsage
import io.github.mangi.nexo.agent.model.ProviderRequestPurpose
import io.github.mangi.nexo.fork.learning.LearningDatabase
import io.github.mangi.nexo.storage.MemoryPromptUsageEntity
import io.github.mangi.nexo.storage.NexoCoreDatabase
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException

internal object MemoryPromptUsage {
    /**
     * Call only after a successful provider completion on the exact request received by the provider;
     * never from selection, retry preflight, or assistant output. Returns no receipts when the
     * adapter can replace the message payload or short-circuit into a synthetic tool invocation.
     */
    fun recordConfirmedProviderRequest(
        context: Context,
        operationId: String,
        request: ConfirmedPromptUsage,
        memory: AgentMemoryContext,
    ) {
        if (!memory.enabled || memory.selectedTrace.isEmpty() || operationId.isBlank() ||
            request.purpose !in setOf(ProviderRequestPurpose.CHAT, ProviderRequestPurpose.FALLBACK)
        ) {
            return
        }
        val now = System.currentTimeMillis()
        if (request.embeddedLocalModel || request.hasCustomBody) {
            val usedIds = memory.selectedTrace
                .asSequence()
                .filter { it.sourceKind == "reviewed" }
                .map { it.id }
                .distinct()
                .toList()
            recordAccessCounts(context, usedIds, now)
            return
        }
        val receipts = MemoryPromptProjection.project(
            memory = memory,
            messages = request.messages,
            operationId = operationId.take(256),
            model = request.model.take(160),
            time = now,
        )
        if (receipts.isEmpty()) return
        val db = NexoCoreDatabase.get(context)
        runOffMain(db) {
            db.memoryPromptUsageDao().insertAll(receipts.map { it.toEntity() })
        }
        val includedIds = receipts.asSequence()
            .filter { it.included && it.sourceKind == "reviewed" }
            .map { it.entryId }
            .distinct()
            .toList()
        recordAccessCounts(context, includedIds, now)
    }

    internal fun recordAccessCounts(context: Context, entryIds: List<String>, accessedAt: Long) {
        val unique = entryIds.asSequence().filter(String::isNotBlank).distinct().toList()
        if (unique.isEmpty()) return
        runCatching {
            val learningDb = LearningDatabase.get(context)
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

    private inline fun <T> runOffMain(db: RoomDatabase, crossinline block: () -> T): T {
        if (Looper.myLooper() != Looper.getMainLooper()) return block()
        val future = CompletableFuture<T>()
        db.queryExecutor.execute {
            try {
                future.complete(block())
            } catch (error: Throwable) {
                future.completeExceptionally(error)
            }
        }
        return try {
            future.get()
        } catch (error: ExecutionException) {
            throw error.cause ?: error
        }
    }
}
