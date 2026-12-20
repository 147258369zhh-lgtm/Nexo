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
import java.time.ZoneId
import kotlinx.coroutines.flow.first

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
    database: LearningDatabase = LearningDatabase.get(context),
    sources: List<EpisodicSignalSource> = defaultLocalSources(context),
    embeddingProvider: MemoryEmbeddingProvider? = MemoryEmbeddingRegistry.provider,
    isMemoryEnabled: suspend () -> Boolean = { AgentMemoryRepository.isEnabled() },
    clock: () -> Long = System::currentTimeMillis,
    zoneId: ZoneId = ZoneId.systemDefault(),
) : EpisodicCapsuleEngine(
    repository = MemoryReviewRepository(database, clock),
    graphRepository = MemoryGraphRepository(database, database.memoryDao(), clock),
    dao = database.memoryDao(),
    sources = sources,
    isMemoryEnabled = isMemoryEnabled,
    clock = clock,
    zoneId = zoneId,
    exclusive = { block -> NexoBackupOperations.exclusive(block = block) },
    provider = { embeddingProvider ?: MemoryEmbeddingRegistry.provider },
) {
    private val appContext = context.applicationContext ?: context

    override fun recordRun(at: Long, count: Int) = EpisodicCapsuleSettingsStore.recordRun(appContext, at, count)

    override fun isEnabled(): Boolean = EpisodicCapsuleSettingsStore.isEnabled(appContext)
    fun setEnabled(enabled: Boolean) = EpisodicCapsuleSettingsStore.setEnabled(appContext, enabled)

    companion object {
        const val CAPSULE_KEY_PREFIX = EpisodicCapsuleSynthesis.CAPSULE_KEY_PREFIX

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
            val notificationSource = EpisodicNotificationSource(
                search = { ageHours, limit ->
                    NotificationHistoryRepository(appCtx).search("", "", ageHours, limit)
                },
                isOtp = ProactiveNotificationClassifier::isOtpNotification,
            )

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
