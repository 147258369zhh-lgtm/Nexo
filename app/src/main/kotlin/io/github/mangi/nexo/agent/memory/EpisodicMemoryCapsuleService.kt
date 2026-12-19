package io.github.mangi.nexo.agent.memory

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager
import io.github.mangi.nexo.agent.workflow.NotebookRepository
import io.github.mangi.nexo.data.repository.AgentMemoryRepository
import io.github.mangi.nexo.data.repository.NexoBackupOperations
import io.github.mangi.nexo.data.repository.NotificationHistoryRepository
import io.github.mangi.nexo.fork.learning.LearningDatabase
import io.github.mangi.nexo.fork.tasks.ProactiveNotificationClassifier
import io.github.mangi.nexo.fork.tasks.ProactiveProposalCategory
import io.github.mangi.nexo.fork.tasks.ProactiveProposalRepository
import io.github.mangi.nexo.fork.tasks.ProactiveProposalStatus
import io.github.zhh_lgtm.nexo.memory.AgentMemoryScope
import io.github.zhh_lgtm.nexo.memory.LayeredMemoryRouting
import io.github.zhh_lgtm.nexo.memory.MemoryDomain
import io.github.zhh_lgtm.nexo.memory.MemoryTier
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal object EpisodicCapsuleSettingsStore {
    private const val PREFS_NAME = "nexo_episodic_capsule"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_LAST_RUN_AT = "last_run_at"
    private const val KEY_LAST_CREATED = "last_created"

    private fun prefs(context: Context) =
        (context.applicationContext ?: context).getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_ENABLED, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).commit()
    }

    fun lastRunAt(context: Context): Long = prefs(context).getLong(KEY_LAST_RUN_AT, 0L)

    fun recordRun(context: Context, nowMs: Long, createdCount: Int) {
        prefs(context).edit()
            .putLong(KEY_LAST_RUN_AT, nowMs)
            .putInt(KEY_LAST_CREATED, createdCount.coerceAtLeast(0))
            .apply()
    }

    fun resetForTests(context: Context) {
        prefs(context).edit().clear().commit()
    }
}

/**
 * Privacy-First Episodic Memory Capsule (`L3_EVENT`) service.
 *
 * - Runs on-device during nightly/idle [MemoryMaintenanceWorker] with zero silent network calls.
 * - Redacts OTPs, passwords, tokens, bank cards, and PII BEFORE synthesis.
 * - Deduplicates idempotently via deterministic `capsuleKey` (`episodic:<date>:<category>:<hash>`).
 * - Persists exclusively into existing `LearningDatabase` (`MemoryReviewRepository` + `MemoryGraphRepository`
 *   + `SqliteEmbeddingSemanticScorer`) — ZERO new SQLite `.db` files!
 */
internal class EpisodicMemoryCapsuleService(
    context: Context,
    private val database: LearningDatabase = LearningDatabase.get(context),
    private val sources: List<EpisodicSignalSource> = defaultLocalSources(context),
    private val embeddingProvider: MemoryEmbeddingProvider? = MemoryEmbeddingRegistry.provider,
    private val isMemoryEnabled: suspend () -> Boolean = { AgentMemoryRepository.isEnabled() },
    private val clock: () -> Long = System::currentTimeMillis,
    private val zoneId: ZoneId = ZoneId.systemDefault(),
) {
    private val appContext = context.applicationContext ?: context
    private val repository = MemoryReviewRepository(database, clock)
    private val graphRepository = MemoryGraphRepository(database, database.memoryDao(), clock)
    private val dao = database.memoryDao()

    fun isEnabled(): Boolean = EpisodicCapsuleSettingsStore.isEnabled(appContext)
    fun setEnabled(enabled: Boolean) = EpisodicCapsuleSettingsStore.setEnabled(appContext, enabled)

    suspend fun synthesizeWindow(
        fromMs: Long = clock() - DEFAULT_LOOKBACK_MS,
        toMs: Long = clock(),
    ): EpisodicSynthesisReport = withContext(Dispatchers.IO) {
        if (!isEnabled() || !isMemoryEnabled()) {
            return@withContext EpisodicSynthesisReport(false, 0, 0, 0, 0, 0)
        }
        val windowStart = minOf(fromMs, toMs)
        val windowEnd = maxOf(fromMs, toMs)
        val rawSignals = sources.flatMap { source ->
            ensureActive()
            episodicResult { source.collect(windowStart, windowEnd) }.getOrDefault(emptyList())
        }.filter { it.timestampMs in windowStart..windowEnd && (it.title.isNotBlank() || it.text.isNotBlank()) }
        ensureActive()
        if (rawSignals.isEmpty()) {
            EpisodicCapsuleSettingsStore.recordRun(appContext, clock(), 0)
            return@withContext EpisodicSynthesisReport(true, 0, 0, 0, 0, 0)
        }

        val plan = EpisodicCapsuleSynthesis(zoneId).plan(rawSignals)
        val createdCapsules = mutableListOf<EpisodicCapsule>()
        var skippedDup = 0
        var embeddedCount = 0
        for ((capsule, evidence, triples) in plan.drafts) {
            ensureActive()
            if (!isEnabled() || !isMemoryEnabled()) break
            val capsuleKey = capsule.capsuleKey
            val saved = NexoBackupOperations.exclusive {
                if (repository.findBySourceRef(capsuleKey) != null) {
                    skippedDup++
                    return@exclusive null
                }
                repository.writeActive(
                    scope = AgentMemoryScope.GLOBAL,
                    layer = LayeredMemoryRouting.EPISODIC,
                    topic = capsule.topic,
                    content = capsule.summary,
                    evidence = evidence,
                    source = capsuleKey,
                    origin = MemoryWriteOrigin.VERIFIED,
                    expiresAt = null,
                    explicitTier = MemoryTier.L3_EVENT.wire,
                    explicitDomain = MemoryDomain.EVENT.wire,
                    importance = 0.60,
                    sourceRef = capsuleKey,
                    extraTriples = triples,
                )
            }
            if (saved != null) {
                val activeProvider = embeddingProvider ?: MemoryEmbeddingRegistry.provider
                if (activeProvider != null && SqliteEmbeddingSemanticScorer.indexEntryIfAvailable(dao, saved, activeProvider)) {
                    embeddedCount++
                }
                createdCapsules += capsule.copy(topic = saved.topic, summary = saved.content, entryId = saved.id)
            }
        }
        ensureActive()
        val created = createdCapsules.size
        EpisodicCapsuleSettingsStore.recordRun(appContext, clock(), created)
        EpisodicSynthesisReport(true, rawSignals.size, created, skippedDup, plan.redactedCount, embeddedCount, createdCapsules)
    }

    /**
     * Queries episodic `L3_EVENT` capsules overlapping `[fromMs, toMs]`, ranked by lexical overlap,
     * temporal knowledge graph boost ([MemoryGraphRepository]), and Int8 embeddings when ready.
     */
    suspend fun queryTimeline(
        fromMs: Long,
        toMs: Long,
        query: String = "",
        limit: Int = 10,
    ): List<EpisodicCapsule> = withContext(Dispatchers.IO) {
        val start = minOf(fromMs, toMs)
        val end = maxOf(fromMs, toMs)
        val active = repository.active(listOf(AgentMemoryScope.GLOBAL)).filter { entry ->
            val ref = entry.effectiveSourceRef()
            ref.startsWith(CAPSULE_KEY_PREFIX) && entry.resolvedTier() == MemoryTier.L3_EVENT
        }
        if (active.isEmpty()) return@withContext emptyList()

        val timeline = EpisodicTimeline(zoneId)
        val timeMatched = active.mapNotNull { entry ->
            val capsule = timeline.restore(entry, entry.effectiveSourceRef(), entry.createdAt)
            if (capsule.rangeEndMs >= start && capsule.rangeStartMs <= end) entry to capsule else null
        }
        if (timeMatched.isEmpty()) return@withContext emptyList()

        val cleanQuery = query.trim()
        if (cleanQuery.isEmpty()) {
            return@withContext timeline.rank(timeMatched.map { it.second }, cleanQuery, limit, emptyMap(), emptyMap())
        }

        val graphBoosts = episodicResult {
            graphRepository.temporalGraphBoost(cleanQuery, setOf(AgentMemoryScope.GLOBAL.key), atMs = clock())
        }.getOrDefault(emptyMap())
        val activeProvider = embeddingProvider ?: MemoryEmbeddingRegistry.provider
        val semanticScores = if (activeProvider != null && episodicResult { activeProvider.isReady() }.getOrDefault(false)) {
            episodicResult {
                SqliteEmbeddingSemanticScorer(dao, activeProvider).scores(cleanQuery, timeMatched.map { it.first })
            }.getOrDefault(emptyMap())
        } else emptyMap()

        timeline.rank(timeMatched.map { it.second }, cleanQuery, limit, graphBoosts, semanticScores)
    }

    companion object {
        const val CAPSULE_KEY_PREFIX = EpisodicCapsuleSynthesis.CAPSULE_KEY_PREFIX
        const val DEFAULT_LOOKBACK_MS: Long = 36L * 3_600_000L

        /** Nightly/idle hook for [MemoryMaintenanceWorker]; honors on-device [MaintenanceEligibility] with zero network calls. */
        suspend fun runNightlyMaintenanceIfEligible(
            context: Context,
            settings: MemoryAutomationSettings,
            database: LearningDatabase,
            manual: Boolean,
            nowMs: Long = System.currentTimeMillis(),
        ): EpisodicSynthesisReport? {
            if (!EpisodicCapsuleSettingsStore.isEnabled(context)) return null
            if (!isOnDeviceMaintenanceEligible(context, settings, manual, nowMs)) return null
            return episodicResult {
                EpisodicMemoryCapsuleService(context = context, database = database, clock = { nowMs }).synthesizeWindow()
            }.getOrNull()
        }

        private fun isOnDeviceMaintenanceEligible(
            context: Context,
            settings: MemoryAutomationSettings,
            manual: Boolean,
            nowMs: Long,
        ): Boolean {
            if (MemoryAutomationCapture.activeRuns.get() > 0) return false
            val power = context.getSystemService(PowerManager::class.java)
            val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val charging = battery?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) in
                setOf(BatteryManager.BATTERY_STATUS_CHARGING, BatteryManager.BATTERY_STATUS_FULL)
            val mem = ActivityManager.MemoryInfo()
            context.getSystemService(ActivityManager::class.java)?.getMemoryInfo(mem)
            val blockedReason = MaintenanceEligibility.evaluate(
                settings = settings,
                embeddedLocal = true,
                manual = manual,
                screenOn = power?.isInteractive == true,
                charging = charging,
                connected = false,
                unmetered = false,
                idleMs = nowMs - MemoryAutomationSettingsStore.lastActivity(context),
                foreground = AppForegroundState.isVisible,
                budgetExhausted = false,
                resourcesLimited = mem.lowMemory || power?.isPowerSaveMode == true ||
                    (power?.currentThermalStatus ?: 0) >= PowerManager.THERMAL_STATUS_SEVERE,
            )
            return blockedReason == null
        }

        fun defaultLocalSources(context: Context): List<EpisodicSignalSource> {
            val appCtx = context.applicationContext ?: context
            val ownPackages = setOf("io.github.zhh_lgtm.nexo", "io.github.mangi.nexo", "android", "com.android.systemui")

            // 1. Recent notification_history (last 24h non-OTP highlights)
            val notificationSource = EpisodicSignalSource { fromMs, toMs ->
                episodicResult {
                    val nowMs = System.currentTimeMillis()
                    val ageHours = (((nowMs - fromMs).coerceAtLeast(3_600_000L) + 3_599_999L) / 3_600_000L)
                        .toInt()
                        .coerceIn(1, 168)
                    val raw = NotificationHistoryRepository(appCtx).search(
                        query = "",
                        packageName = "",
                        maxAgeHours = ageHours,
                        limit = 60,
                    )
                    val items = JSONObject(raw).optJSONArray("items") ?: return@episodicResult emptyList()
                    buildList {
                        for (i in 0 until items.length()) {
                            val obj = items.optJSONObject(i) ?: continue
                            val postedAt = obj.optLong("posted_at", 0L)
                            if (postedAt !in fromMs..toMs) continue
                            val pkg = obj.optString("package_name").trim()
                            if (pkg.isEmpty() || pkg in ownPackages) continue
                            val title = obj.optString("title").trim()
                            val text = obj.optString("text").trim()
                            val subText = obj.optString("sub_text").trim()
                            if (ProactiveNotificationClassifier.isOtpNotification(title, text, subText)) continue
                            val body = listOf(text, subText).filter(String::isNotBlank).joinToString(" ").take(240)
                            if (title.isBlank() && body.isBlank()) continue
                            add(
                                EpisodicSignal(
                                    id = "notif:$pkg:$postedAt:${(title + body).hashCode()}",
                                    category = EpisodicSignalCategory.NOTIFICATION_DIGEST,
                                    timestampMs = postedAt,
                                    title = title.ifBlank { pkg }.take(80),
                                    text = body,
                                    tags = listOf("通知"),
                                    sourceLabel = pkg,
                                ),
                            )
                        }
                    }
                }.getOrDefault(emptyList())
            }

            // 2. Recent Notebook entries (last 24h non-deleted summaries/titles)
            val notebookSource = EpisodicSignalSource { fromMs, toMs ->
                episodicResult {
                    NotebookRepository(appCtx).summaries("all", "", 50).first()
                        .filter { it.deletedAt == null && it.updatedAt in fromMs..toMs }
                        .mapNotNull { note ->
                            val title = note.title.trim()
                            val preview = note.preview.trim().take(280)
                            if (title.isBlank() && preview.isBlank()) return@mapNotNull null
                            EpisodicSignal(
                                id = "notebook:${note.id}:${note.revision}",
                                category = EpisodicSignalCategory.NOTEBOOK_TRANSCRIPT,
                                timestampMs = note.updatedAt,
                                title = title.ifBlank { "笔记记录" }.take(80),
                                text = preview,
                                tags = listOf("笔记"),
                                sourceLabel = "notebook",
                            )
                        }
                }.getOrDefault(emptyList())
            }

            // 3. Both active AND recently executed ProactiveProposalRepository items
            val proactiveSource = EpisodicSignalSource { fromMs, toMs ->
                episodicResult {
                    val repo = ProactiveProposalRepository.forContext(appCtx)
                    val eligibleStatuses = setOf(
                        ProactiveProposalStatus.PENDING.name,
                        ProactiveProposalStatus.SNOOZED.name,
                        ProactiveProposalStatus.ACCEPTED.name,
                        ProactiveProposalStatus.EXECUTED.name,
                    )
                    val combined = (repo.listActive(limit = 50) + repo.listRecent(limit = 60))
                        .distinctBy { it.id }
                        .filter { it.createdAt in fromMs..toMs && it.status in eligibleStatuses }
                    combined.map { item ->
                        val category = when (item.parsedCategory()) {
                            ProactiveProposalCategory.TRAVEL, ProactiveProposalCategory.MEETING -> EpisodicSignalCategory.CALENDAR_TRAVEL
                            ProactiveProposalCategory.NOTEBOOK -> EpisodicSignalCategory.NOTEBOOK_TRANSCRIPT
                            ProactiveProposalCategory.DIGEST -> EpisodicSignalCategory.NOTIFICATION_DIGEST
                            else -> EpisodicSignalCategory.PROACTIVE_PROPOSAL
                        }
                        val statusTag = if (item.status == ProactiveProposalStatus.EXECUTED.name) "已执行" else null
                        EpisodicSignal(
                            id = "proactive:${item.id}",
                            category = category,
                            timestampMs = item.createdAt,
                            title = item.title,
                            text = item.shortSummary,
                            tags = listOfNotNull(item.parsedCategory().label, statusTag),
                            sourceLabel = item.sourcePackage.orEmpty(),
                        )
                    }
                }.getOrDefault(emptyList())
            }

            return listOf(notificationSource, notebookSource, proactiveSource)
        }
    }
}

/** An unavailable local source can be skipped. A cancelled run must stop before any further writes. */
private inline fun <T> episodicResult(block: () -> T): Result<T> = try {
    Result.success(block())
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (error: Exception) {
    android.util.Log.w("EpisodicMemory", "Local operation failed (${error.javaClass.simpleName})")
    Result.failure(error)
}
