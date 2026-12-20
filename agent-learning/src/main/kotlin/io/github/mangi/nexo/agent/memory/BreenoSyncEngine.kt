package io.github.mangi.nexo.agent.memory

import android.content.Context
import io.github.zhh_lgtm.nexo.kernel.api.BreenoSyncCursor
import io.github.zhh_lgtm.nexo.kernel.api.BreenoSyncPolicy
import io.github.zhh_lgtm.nexo.memory.AgentMemoryScope
import io.github.zhh_lgtm.nexo.memory.LayeredMemoryRouting
import io.github.zhh_lgtm.nexo.memory.MemoryAutomationPolicy
import io.github.zhh_lgtm.nexo.memory.MemoryDomain
import io.github.zhh_lgtm.nexo.memory.MemoryTier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

fun interface BreenoIncrementalSource {
    fun fetchPage(sinceMs: Long, lastMemoryId: String, limit: Int): String
}

data class BreenoSyncState(
    val policy: BreenoSyncPolicy,
    val cursor: BreenoSyncCursor,
    val hookEnabled: Boolean,
    val lastStatus: String,
    val lastError: String,
)

data class BreenoSyncOutcome(
    val executed: Boolean,
    val status: String,
    val importedCount: Int = 0,
    val conflictCount: Int = 0,
    val skippedCount: Int = 0,
    val cursor: BreenoSyncCursor,
    val errorCode: String = "",
)

/** Imports eligible pages and advances the watermark only through processed rows. */
abstract class BreenoSyncEngine(
    private val appContext: Context,
    private val repository: MemoryReviewStore,
    private val source: BreenoIncrementalSource,
    private val isHookEnabled: () -> Boolean,
    private val isMemoryEnabled: suspend () -> Boolean,
    private val clock: () -> Long,
    private val store: BreenoSyncPreferences,
    private val schedule: (Context, BreenoSyncPolicy) -> Unit,
    private val exclusive: suspend (suspend () -> MemoryEntry?) -> MemoryEntry?,
    private val isBackupBusy: (IllegalStateException) -> Boolean,
) {
    private companion object {
        const val SOURCE_REF_PREFIX = "coloros:breeno:"
    }

    fun readPolicy(): BreenoSyncPolicy = store.readPolicy(appContext)

    fun savePolicy(policy: BreenoSyncPolicy): BreenoSyncPolicy {
        val normalized = policy.normalized()
        store.savePolicy(appContext, normalized)
        schedule(appContext, normalized)
        return normalized
    }

    fun readCursor(): BreenoSyncCursor = store.readCursor(appContext)

    fun readState(): BreenoSyncState = BreenoSyncState(
        policy = readPolicy(),
        cursor = readCursor(),
        hookEnabled = isHookEnabled(),
        lastStatus = store.lastStatus(appContext),
        lastError = store.lastError(appContext),
    )

    suspend fun syncIfDue(): BreenoSyncOutcome = runSync(force = false)

    suspend fun syncNow(): BreenoSyncOutcome = runSync(force = true)

    private suspend fun runSync(force: Boolean): BreenoSyncOutcome = withContext(Dispatchers.IO) {
        val policy = readPolicy().normalized()
        val initialCursor = readCursor()
        if (!isHookEnabled()) {
            store.recordStatus(appContext, "小布记忆同步 Hook 未启用", "")
            return@withContext BreenoSyncOutcome(
                executed = false,
                status = "hook_disabled",
                cursor = initialCursor,
            )
        }
        if (!isMemoryEnabled()) {
            store.recordStatus(appContext, "记忆总开关已关闭", "")
            return@withContext BreenoSyncOutcome(
                executed = false,
                status = "memory_disabled",
                cursor = initialCursor,
            )
        }
        val now = clock()
        if (!force && !policy.isDue(initialCursor.lastSyncAtMs, now)) {
            return@withContext BreenoSyncOutcome(
                executed = false,
                status = "not_due",
                cursor = initialCursor,
            )
        }

        var cursor = initialCursor
        var imported = 0
        var conflicts = 0
        var skipped = 0
        var pagesFetched = 0

        while (pagesFetched < policy.maxPagesPerRun) {
            val raw = runCatching {
                source.fetchPage(cursor.lastUpdatedTimeMs, cursor.lastMemoryId, policy.batchSize)
            }.getOrElse { failure ->
                val err = failure.message.orEmpty().ifBlank { failure.javaClass.simpleName }
                store.recordStatus(appContext, "同步失败：$err", err)
                return@withContext BreenoSyncOutcome(
                    executed = true,
                    status = "fetch_failed",
                    importedCount = imported,
                    conflictCount = conflicts,
                    skippedCount = skipped,
                    cursor = cursor,
                    errorCode = "BREENO_FETCH_FAILED",
                )
            }
            val json = runCatching { JSONObject(raw) }.getOrNull()
            if (json == null || !json.optBoolean("ok", false)) {
                val code = json?.optString("code", "BREENO_SYNC_ERROR").orEmpty().ifBlank { "BREENO_SYNC_ERROR" }
                val message = json?.optString("message", "小布记忆暂不可用").orEmpty().ifBlank { "小布记忆暂不可用" }
                store.recordStatus(appContext, message, code)
                return@withContext BreenoSyncOutcome(
                    executed = true,
                    status = "source_unavailable",
                    importedCount = imported,
                    conflictCount = conflicts,
                    skippedCount = skipped,
                    cursor = cursor,
                    errorCode = code,
                )
            }

            val items = json.optJSONArray("items")
            val count = items?.length() ?: 0
            pagesFetched++

            var pageMaxTs = cursor.lastUpdatedTimeMs
            var pageLastId = cursor.lastMemoryId
            var pageAdded = 0
            var pageAdvanced = false

            fun advancePageWatermark(ts: Long, id: String) {
                if (ts > pageMaxTs || (ts == pageMaxTs && id > pageLastId)) {
                    pageMaxTs = ts
                    pageLastId = id
                    pageAdvanced = true
                }
            }

            for (index in 0 until count) {
                val row = items?.optJSONObject(index) ?: continue
                val memoryId = row.optString("memory_id").trim()
                if (memoryId.isBlank()) {
                    skipped++
                    continue
                }
                val syncTs = row.optLong("sync_timestamp", 0L).coerceAtLeast(0L)
                val updateTs = row.optLong("update_time", 0L).coerceAtLeast(0L)
                val createdTs = row.optLong("created_time", 0L).coerceAtLeast(0L)
                val itemTs = maxOf(syncTs, updateTs, createdTs)

                val sourceRef = "$SOURCE_REF_PREFIX$memoryId"
                val existing = repository.findBySourceRef(sourceRef)
                if (existing != null) {
                    skipped++
                    advancePageWatermark(itemTs, memoryId)
                    continue
                }
                val candidate = extractCleanCandidate(row)
                if (candidate == null) {
                    skipped++
                    advancePageWatermark(itemTs, memoryId)
                    continue
                }

                val saved = try {
                    exclusive {
                        repository.propose(
                            scope = AgentMemoryScope.GLOBAL,
                            layer = LayeredMemoryRouting.EPISODIC,
                            topic = candidate.topic,
                            content = candidate.content,
                            evidence = candidate.evidence,
                            source = sourceRef,
                            explicitTier = MemoryTier.L3_EVENT.wire,
                            explicitDomain = MemoryDomain.EVENT.wire,
                            importance = 0.66,
                            sourceRef = sourceRef,
                            autoActivateWhenUnconflicted = true,
                        )
                    }
                } catch (failure: IllegalStateException) {
                    if (!isBackupBusy(failure)) throw failure
                    if (pageAdvanced || pageAdded > 0) {
                        cursor = cursor.advance(
                            updatedTimeMs = pageMaxTs,
                            memoryId = pageLastId,
                            addedCount = pageAdded,
                            syncedAtMs = cursor.lastSyncAtMs,
                        )
                        store.saveCursor(appContext, cursor)
                    }
                    store.recordStatus(appContext, "备份或记忆整理进行中，小布同步已顺延", "NEXO_BACKUP_BUSY")
                    return@withContext BreenoSyncOutcome(
                        executed = false,
                        status = "busy",
                        importedCount = imported,
                        conflictCount = conflicts,
                        skippedCount = skipped,
                        cursor = cursor,
                        errorCode = "NEXO_BACKUP_BUSY",
                    )
                }
                advancePageWatermark(itemTs, memoryId)
                when (saved?.status) {
                    "active" -> {
                        imported++
                        pageAdded++
                    }
                    "conflict" -> {
                        conflicts++
                        pageAdded++
                    }
                    else -> skipped++
                }
            }

            val nextSince = json.optLong("next_since_ms", pageMaxTs).coerceAtLeast(pageMaxTs)
            val nextId = json.optString("next_last_memory_id", pageLastId).trim().ifBlank { pageLastId }
            cursor = cursor.advance(
                updatedTimeMs = nextSince,
                memoryId = nextId,
                addedCount = pageAdded,
                syncedAtMs = now,
            )
            store.saveCursor(appContext, cursor)

            val hasMore = json.optBoolean("has_more", false)
            if (!hasMore || count == 0) break
        }

        if (pagesFetched > 0 && cursor.lastSyncAtMs < now) {
            cursor = cursor.copy(lastSyncAtMs = now)
            store.saveCursor(appContext, cursor)
        }
        val summary = when {
            imported > 0 && conflicts > 0 -> "已同步 $imported 条记忆，$conflicts 条进入冲突收件箱"
            imported > 0 -> "已增量同步 $imported 条小布记忆"
            conflicts > 0 -> "发现 $conflicts 条与现有记忆冲突，已送入冲突收件箱"
            else -> "已是最新，无新增小布记忆"
        }
        store.recordStatus(appContext, summary, "")
        BreenoSyncOutcome(
            executed = true,
            status = "synced",
            importedCount = imported,
            conflictCount = conflicts,
            skippedCount = skipped,
            cursor = cursor,
        )
    }

    private data class CleanCandidate(
        val topic: String,
        val content: String,
        val evidence: String,
    )

    private fun extractCleanCandidate(row: JSONObject): CleanCandidate? {
        val rawBody = listOf(
            row.optString("data_text_cleanup"),
            row.optString("data_text"),
            row.optString("data_abstract"),
            row.optString("notes"),
        ).firstOrNull { it.isNotBlank() }?.trim().orEmpty()
        if (rawBody.length < 4) return null
        val topicBase = listOf(
            row.optString("scene_name"),
            row.optString("classify"),
            row.optString("data_category"),
            row.optString("app_name"),
        ).firstOrNull { it.isNotBlank() }?.trim() ?: "小布记忆"
        val topic = sanitizeMemoryForStorage("小布·$topicBase", 100)
        val content = sanitizeMemoryForStorage(rawBody, 1000)
        val combined = "$topic\n$content"
        if (topic.isBlank() || content.length < 4) return null
        if (!MemoryAutomationPolicy.allowed(combined) ||
            MemoryAutomationPolicy.sensitive(combined) ||
            MemoryAutomationPolicy.attemptsContextOverride(combined)
        ) {
            return null
        }
        return CleanCandidate(
            topic = topic,
            content = content,
            evidence = content.take(400),
        )
    }
}
