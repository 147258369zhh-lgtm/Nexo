package io.github.mangi.nexo.agent.memory

import android.content.Context
import android.content.SharedPreferences
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import io.github.mangi.nexo.NexoApp
import io.github.mangi.nexo.agent.device.BoundedRootCommandExecutor
import io.github.mangi.nexo.agent.tool.AgentColorOsMemoryTools
import io.github.mangi.nexo.config.HookPreferences
import io.github.mangi.nexo.config.Prefs
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.data.repository.AgentMemoryRepository
import io.github.mangi.nexo.data.repository.NexoBackupBusyException
import io.github.mangi.nexo.data.repository.NexoBackupOperations
import io.github.mangi.nexo.fork.learning.LearningDatabase
import io.github.zhh_lgtm.nexo.kernel.api.BreenoSyncCursor
import io.github.zhh_lgtm.nexo.kernel.api.BreenoSyncPolicy
import io.github.zhh_lgtm.nexo.kernel.api.HookModuleId
import io.github.zhh_lgtm.nexo.memory.AgentMemoryScope
import io.github.zhh_lgtm.nexo.memory.LayeredMemoryRouting
import io.github.zhh_lgtm.nexo.memory.MemoryAutomationPolicy
import io.github.zhh_lgtm.nexo.memory.MemoryDomain
import io.github.zhh_lgtm.nexo.memory.MemoryTier
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal fun interface BreenoIncrementalSource {
    fun fetchPage(sinceMs: Long, lastMemoryId: String, limit: Int): String
}

internal data class BreenoSyncState(
    val policy: BreenoSyncPolicy,
    val cursor: BreenoSyncCursor,
    val hookEnabled: Boolean,
    val lastStatus: String,
    val lastError: String,
)

internal data class BreenoSyncOutcome(
    val executed: Boolean,
    val status: String,
    val importedCount: Int = 0,
    val conflictCount: Int = 0,
    val skippedCount: Int = 0,
    val cursor: BreenoSyncCursor,
    val errorCode: String = "",
)

/**
 * Isolated ColorOS Breeno Memory incremental sync module.
 *
 * - Default 3-day periodic WorkManager cadence (`BreenoSyncPolicy.DEFAULT_INTERVAL_DAYS = 3`),
 *   ZERO disk polling.
 * - Strictly watermarked pagination (`COALESCE(update_time, created_time)` + `memory_id`),
 *   dedup via `sourceRef = "coloros:breeno:<memory_id>"`, sensitive-data filtering,
 *   and Layer 2 Conflict Inbox routing on conflicting facts.
 * - Clean no-op when Stage 4 hook `HookModuleId.COLOROS_BREENO_MEMORY_SYNC` is disabled.
 */
internal class ColorOsBreenoMemorySyncService(
    private val context: Context,
    private val database: LearningDatabase = LearningDatabase.get(context),
    private val source: BreenoIncrementalSource = defaultSource(context),
    private val isHookEnabled: () -> Boolean = { defaultHookEnabled(context) },
    private val isMemoryEnabled: suspend () -> Boolean = { defaultMemoryEnabled() },
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val appContext = context.applicationContext
    private val repository = MemoryReviewRepository(database, clock)

    fun readPolicy(): BreenoSyncPolicy = Store.readPolicy(appContext)

    fun savePolicy(policy: BreenoSyncPolicy): BreenoSyncPolicy {
        val normalized = policy.normalized()
        Store.savePolicy(appContext, normalized)
        ColorOsBreenoMemorySyncScheduler.sync(appContext, normalized)
        return normalized
    }

    fun readCursor(): BreenoSyncCursor = Store.readCursor(appContext)

    fun readState(): BreenoSyncState = BreenoSyncState(
        policy = readPolicy(),
        cursor = readCursor(),
        hookEnabled = isHookEnabled(),
        lastStatus = Store.lastStatus(appContext),
        lastError = Store.lastError(appContext),
    )

    suspend fun syncIfDue(): BreenoSyncOutcome = runSync(force = false)

    suspend fun syncNow(): BreenoSyncOutcome = runSync(force = true)

    private suspend fun runSync(force: Boolean): BreenoSyncOutcome = withContext(Dispatchers.IO) {
        val policy = readPolicy().normalized()
        val initialCursor = readCursor()
        if (!isHookEnabled()) {
            Store.recordStatus(appContext, "小布记忆同步 Hook 未启用", "")
            return@withContext BreenoSyncOutcome(
                executed = false,
                status = "hook_disabled",
                cursor = initialCursor,
            )
        }
        if (!isMemoryEnabled()) {
            Store.recordStatus(appContext, "记忆总开关已关闭", "")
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
                Store.recordStatus(appContext, "同步失败：$err", err)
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
                Store.recordStatus(appContext, message, code)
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
                    NexoBackupOperations.exclusive {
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
                } catch (_: NexoBackupBusyException) {
                    if (pageAdvanced || pageAdded > 0) {
                        cursor = cursor.advance(
                            updatedTimeMs = pageMaxTs,
                            memoryId = pageLastId,
                            addedCount = pageAdded,
                            syncedAtMs = cursor.lastSyncAtMs,
                        )
                        Store.saveCursor(appContext, cursor)
                    }
                    Store.recordStatus(appContext, "备份或记忆整理进行中，小布同步已顺延", "NEXO_BACKUP_BUSY")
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
            Store.saveCursor(appContext, cursor)

            val hasMore = json.optBoolean("has_more", false)
            if (!hasMore || count == 0) break
        }

        if (pagesFetched > 0 && cursor.lastSyncAtMs < now) {
            cursor = cursor.copy(lastSyncAtMs = now)
            Store.saveCursor(appContext, cursor)
        }
        val summary = when {
            imported > 0 && conflicts > 0 -> "已同步 $imported 条记忆，$conflicts 条进入冲突收件箱"
            imported > 0 -> "已增量同步 $imported 条小布记忆"
            conflicts > 0 -> "发现 $conflicts 条与现有记忆冲突，已送入冲突收件箱"
            else -> "已是最新，无新增小布记忆"
        }
        Store.recordStatus(appContext, summary, "")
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

    internal object Store {
        private const val PREFS_NAME = "nexo_coloros_breeno_sync"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_INTERVAL_DAYS = "interval_days"
        private const val KEY_BATCH_SIZE = "batch_size"
        private const val KEY_MAX_PAGES = "max_pages"
        private const val KEY_CURSOR_TIME = "cursor_updated_ms"
        private const val KEY_CURSOR_ID = "cursor_memory_id"
        private const val KEY_TOTAL_SYNCED = "total_synced"
        private const val KEY_LAST_SYNC_AT = "last_sync_at"
        private const val KEY_LAST_STATUS = "last_status"
        private const val KEY_LAST_ERROR = "last_error"
        private const val KEY_CACHED_HOOK_ENABLED = "cached_hook_enabled"

        private fun prefs(context: Context): SharedPreferences =
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        fun readPolicy(context: Context): BreenoSyncPolicy = prefs(context).let { p ->
            BreenoSyncPolicy(
                enabled = p.getBoolean(KEY_ENABLED, true),
                intervalDays = p.getInt(KEY_INTERVAL_DAYS, BreenoSyncPolicy.DEFAULT_INTERVAL_DAYS),
                batchSize = p.getInt(KEY_BATCH_SIZE, BreenoSyncPolicy.DEFAULT_BATCH_SIZE),
                maxPagesPerRun = p.getInt(KEY_MAX_PAGES, BreenoSyncPolicy.DEFAULT_MAX_PAGES),
            ).normalized()
        }

        fun savePolicy(context: Context, policy: BreenoSyncPolicy) {
            val normalized = policy.normalized()
            prefs(context).edit()
                .putBoolean(KEY_ENABLED, normalized.enabled)
                .putInt(KEY_INTERVAL_DAYS, normalized.intervalDays)
                .putInt(KEY_BATCH_SIZE, normalized.batchSize)
                .putInt(KEY_MAX_PAGES, normalized.maxPagesPerRun)
                .commit()
        }

        fun readCursor(context: Context): BreenoSyncCursor = prefs(context).let { p ->
            BreenoSyncCursor(
                lastUpdatedTimeMs = p.getLong(KEY_CURSOR_TIME, 0L).coerceAtLeast(0L),
                lastMemoryId = p.getString(KEY_CURSOR_ID, "").orEmpty(),
                totalSyncedCount = p.getLong(KEY_TOTAL_SYNCED, 0L).coerceAtLeast(0L),
                lastSyncAtMs = p.getLong(KEY_LAST_SYNC_AT, 0L).coerceAtLeast(0L),
            )
        }

        fun saveCursor(context: Context, cursor: BreenoSyncCursor) {
            prefs(context).edit()
                .putLong(KEY_CURSOR_TIME, cursor.lastUpdatedTimeMs)
                .putString(KEY_CURSOR_ID, cursor.lastMemoryId)
                .putLong(KEY_TOTAL_SYNCED, cursor.totalSyncedCount)
                .putLong(KEY_LAST_SYNC_AT, cursor.lastSyncAtMs)
                .commit()
        }

        fun recordStatus(context: Context, status: String, error: String) {
            prefs(context).edit()
                .putString(KEY_LAST_STATUS, status.take(200))
                .putString(KEY_LAST_ERROR, error.take(120))
                .commit()
        }

        fun lastStatus(context: Context): String = prefs(context).getString(KEY_LAST_STATUS, "尚未同步").orEmpty()
        fun lastError(context: Context): String = prefs(context).getString(KEY_LAST_ERROR, "").orEmpty()

        fun saveCachedHookEnabled(context: Context, enabled: Boolean) {
            prefs(context).edit().putBoolean(KEY_CACHED_HOOK_ENABLED, enabled).commit()
        }

        fun readCachedHookEnabled(context: Context): Boolean? {
            val p = prefs(context)
            return if (p.contains(KEY_CACHED_HOOK_ENABLED)) p.getBoolean(KEY_CACHED_HOOK_ENABLED, true) else null
        }

        fun resetForTests(context: Context) {
            prefs(context).edit().clear().commit()
        }
    }

    companion object {
        const val SOURCE_REF_PREFIX: String = "coloros:breeno:"
        private const val ENHANCEMENT_HISTORY_PREFS = "nexo_enhancement_ui_history"

        internal fun defaultHookEnabled(context: Context): Boolean {
            val appContext = context.applicationContext
            val livePrefs = NexoApp.settingsPreferences.value
                ?: HookPreferences.remotePreferencesForUi(NexoApp.serviceInstance)
            if (livePrefs != null) {
                val enabled = Prefs.isHookModuleEnabled(livePrefs, HookModuleId.COLOROS_BREENO_MEMORY_SYNC)
                Store.saveCachedHookEnabled(appContext, enabled)
                return enabled
            }
            Store.readCachedHookEnabled(appContext)?.let { return it }
            val key = HookModuleId.COLOROS_BREENO_MEMORY_SYNC.enabledPrefKey
            val historyPrefs = runCatching {
                appContext.getSharedPreferences(ENHANCEMENT_HISTORY_PREFS, Context.MODE_PRIVATE)
            }.getOrNull()
            if (historyPrefs != null && historyPrefs.contains(key)) {
                return historyPrefs.getBoolean(key, HookModuleId.COLOROS_BREENO_MEMORY_SYNC.defaultEnabled)
            }
            val localPrefs = Prefs.localAgentPreferences()
            if (localPrefs != null && localPrefs.contains(key)) {
                return localPrefs.getBoolean(key, HookModuleId.COLOROS_BREENO_MEMORY_SYNC.defaultEnabled)
            }
            return HookModuleId.COLOROS_BREENO_MEMORY_SYNC.defaultEnabled
        }

        internal suspend fun defaultMemoryEnabled(): Boolean =
            AgentMemoryRepository.isEnabled()

        private fun defaultSource(context: Context): BreenoIncrementalSource =
            BreenoIncrementalSource { sinceMs, lastMemoryId, limit ->
                BoundedRootCommandExecutor(AndroidAgentLogger).use { root ->
                    AgentColorOsMemoryTools(context.applicationContext, root)
                        .syncIncremental(sinceMs = sinceMs, lastMemoryId = lastMemoryId, limit = limit)
                        .content
                }
            }
    }
}

internal object ColorOsBreenoMemorySyncScheduler {
    const val PERIODIC_WORK_NAME: String = "nexo-coloros-breeno-sync-periodic"
    const val MANUAL_WORK_NAME: String = "nexo-coloros-breeno-sync-manual"

    fun sync(context: Context, policy: BreenoSyncPolicy = ColorOsBreenoMemorySyncService.Store.readPolicy(context)) {
        val appContext = context.applicationContext
        val normalized = policy.normalized()
        runCatching {
            val manager = WorkManager.getInstance(appContext)
            if (!normalized.enabled) {
                manager.cancelUniqueWork(PERIODIC_WORK_NAME)
                return@runCatching
            }
            val constraints = Constraints.Builder()
                .setRequiresBatteryNotLow(true)
                .build()
            val periodic = PeriodicWorkRequestBuilder<ColorOsBreenoMemorySyncWorker>(
                normalized.intervalDays.toLong(),
                TimeUnit.DAYS,
            )
                .setConstraints(constraints)
                .setInputData(workDataOf(ColorOsBreenoMemorySyncWorker.KEY_MANUAL to false))
                .build()
            manager.enqueueUniquePeriodicWork(
                PERIODIC_WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                periodic,
            )
        }
    }

    fun enqueueManualSync(context: Context) {
        val appContext = context.applicationContext
        runCatching {
            val request = OneTimeWorkRequestBuilder<ColorOsBreenoMemorySyncWorker>()
                .setInputData(workDataOf(ColorOsBreenoMemorySyncWorker.KEY_MANUAL to true))
                .build()
            WorkManager.getInstance(appContext).enqueueUniqueWork(
                MANUAL_WORK_NAME,
                ExistingWorkPolicy.REPLACE,
                request,
            )
        }
    }
}
