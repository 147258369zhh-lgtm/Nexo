package io.github.mangi.nexo.agent.memory

import android.content.Context
import android.os.PowerManager
import androidx.room.RoomDatabase
import io.github.mangi.nexo.storage.withTransaction
import io.github.mangi.nexo.agent.model.AgentModelFailure
import io.github.mangi.nexo.agent.model.ModelCallControl
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.zhh_lgtm.nexo.memory.MemoryAutomationPolicy
import io.github.zhh_lgtm.nexo.memory.MemorySemanticScorer
import kotlinx.coroutines.*

/** One maintenance pass, serialized by the caller with any other manual or periodic pass. */
abstract class MemoryMaintenanceEngine<DB : RoomDatabase, C : ModelCallControl>(
    private val context: Context,
    private val activeRun: () -> Boolean,
    private val database: () -> DB,
    private val daoFor: (DB) -> MemoryAutomationDao,
    private val repository: (DB) -> MemoryReviewStore,
    private val enabled: suspend () -> Boolean,
    private val model: suspend () -> ModelConfig?,
    private val controllerFor: (ModelConfig) -> C,
    private val scorer: () -> MemorySemanticScorer<MemoryEntry>?,
    private val provider: () -> MemoryEmbeddingProvider?,
    private val isBackupBusy: (Exception) -> Boolean,
    private val settingsStore: MemoryAutomationSettingsStore,
) {
    enum class Outcome { COMPLETE, RETRY }

    protected abstract suspend fun <T> exclusive(block: suspend () -> T): T
    protected abstract suspend fun <T> transaction(db: DB, block: suspend (MemoryReviewStore) -> T): T
    protected abstract suspend fun nightly(
        settings: MemoryAutomationSettings, db: DB, manual: Boolean, now: Long,
    ): EpisodicSynthesisReport?
    protected abstract fun blocked(
        settings: MemoryAutomationSettings, config: ModelConfig, manual: Boolean, budgetExhausted: Boolean,
    ): String?
    protected abstract suspend fun scopeKeys(keys: List<String>): List<String>
    protected abstract suspend fun knownProjects(): Map<String, String>
    protected abstract fun extract(
        config: ModelConfig, job: MemoryJob, keys: List<String>, existing: List<MemoryEntry>, controller: C,
    ): List<MemoryExtractionDecision>

    private fun status(text: String) = settingsStore.status(context, text)

    suspend fun run(manual: Boolean): Outcome = withContext(Dispatchers.IO) {
        val settings = settingsStore.read(context)
        if (!manual && !settings.idleEnabled) return@withContext Outcome.COMPLETE
        if (activeRun()) {
            status("等待 Agent 任务完成")
            return@withContext Outcome.RETRY
        }
        if (!manual && settings.screenOffOnly && context.getSystemService(PowerManager::class.java)?.isInteractive == true) {
            status("等待熄屏"); return@withContext Outcome.RETRY
        }
        val now = System.currentTimeMillis()
        if (!manual && now - settingsStore.lastActivity(context) < settings.quietMinutes * 60_000L) {
            status("等待空闲 ${settings.quietMinutes} 分钟"); return@withContext Outcome.RETRY
        }
        val db = database()
        val dao = daoFor(db)
        val memoryEnabled = settings.extractMemory && enabled()
        if (!memoryEnabled) {
            status("自动提取已关闭")
            return@withContext Outcome.COMPLETE
        }
        val repo = prepare(db, dao, settings, now)
        val episodicReport = optionalPass { nightly(settings, db, manual, now) }
        val episodicCreated = episodicReport?.capsulesCreated ?: 0
        suspend fun replaceIfCurrent(expected: MemoryJob, replacement: MemoryJob): Boolean = db.withTransaction {
            if (dao.job(expected.id) != expected) return@withTransaction false
            dao.updateJob(replacement)
            true
        }
        suspend fun requeueAfterCancellation(working: MemoryJob) = withContext(NonCancellable) {
            val queued = working.copy(status = "queued", detail = "等待下次空闲", updatedAt = System.currentTimeMillis())
            replaceIfCurrent(working, queued)
        }
        suspend fun learningBudgetExhausted() = dao.attemptsSince(now - 86_400_000L) >= settings.dailyLimit
        var processed = 0
        var totalExtracted = 0
        repeat(settings.batchSize) {
            ensureActive()
            if (activeRun()) return@repeat
            if (learningBudgetExhausted()) {
                status("今日学习额度已用完（每日 ${settings.dailyLimit} 次）")
                return@withContext Outcome.COMPLETE
            }
            val job = dao.nextJob() ?: return@repeat
            if (now - job.createdAt > 7L * 86_400_000) {
                exclusive { replaceIfCurrent(job, job.copy(text = "", status = "expired", detail = "来源超过 7 天", updatedAt = now)) }
                return@repeat
            }
            val config = model() ?: kotlin.run {
                status("暂无可用的整理模型")
                settingsStore.recordRunOutcome(context, lastError = "暂无可用的整理模型")
                return@withContext Outcome.COMPLETE
            }
            blocked(settings, config, manual, learningBudgetExhausted())?.let { reason ->
                status(reason)
                return@withContext Outcome.RETRY
            }
            val working = MemoryJobQueue.start(job, System.currentTimeMillis())
            if (!exclusive { replaceIfCurrent(job, working) }) return@repeat
            val controller = controllerFor(config)
            val requestStarted = System.nanoTime()
            val watchdog = launch {
                while (isActive) {
                    delay(500)
                    if (System.nanoTime() - requestStarted > 90_000_000_000L ||
                        activeRun() ||
                        blocked(settingsStore.read(context), config, manual, false) != null) controller.cancel()
                }
            }
            status("正在整理第 ${processed + 1} 个来源")
            try {
                val savedEntries = process(db, dao, repo, job, working, settings, config, controller)
                    ?: return@repeat
                processed++
                val jobSavedCount = savedEntries.size
                totalExtracted += jobSavedCount
                for (entry in savedEntries) {
                    SqliteEmbeddingSemanticScorer.indexEntryIfAvailable(dao, entry, provider())
                }
                settingsStore.recordRunOutcome(context, extractedDelta = jobSavedCount, skippedDelta = if (jobSavedCount == 0) 1 else 0, lastError = "")
            } catch (timeout: TimeoutCancellationException) {
                if (!isActive) {
                    requeueAfterCancellation(working)
                    throw timeout
                }
                val next = MemoryJobQueue.retry(working, "整理超时", System.currentTimeMillis())
                if (!replaceIfCurrent(working, next)) return@repeat
                val exhausted = next.status == "failed"
                settingsStore.recordRunOutcome(context, failedDelta = if (exhausted) 1 else 0, lastError = "模型整理超时")
                status("整理超时，稍后重试")
                return@withContext if (exhausted) Outcome.COMPLETE else Outcome.RETRY
            } catch (cancelled: CancellationException) {
                controller.cancel()
                requeueAfterCancellation(working)
                throw cancelled
            } catch (failure: Exception) {
                // A restore or save may be committing. The next worker reconciles the running row.
                if (isBackupBusy(failure)) return@withContext Outcome.RETRY
                val modelCode = (failure as? AgentModelFailure)?.code
                val reason = MemoryJobQueue.yieldReason(controller.isCancelled, modelCode)
                if (reason != null) {
                    val deferred = working.copy(status = "queued", attempts = job.attempts,
                        detail = reason, updatedAt = System.currentTimeMillis())
                    if (!replaceIfCurrent(working, deferred)) return@repeat
                    status(reason)
                    return@withContext Outcome.COMPLETE
                }
                val errSummary = "${failure.javaClass.simpleName}: ${failure.message.orEmpty().take(80)}".trimEnd(':', ' ')
                val next = MemoryJobQueue.retry(working, "整理未完成：$errSummary", System.currentTimeMillis())
                if (!replaceIfCurrent(working, next)) return@repeat
                val exhausted = next.status == "failed"
                settingsStore.recordRunOutcome(context, failedDelta = if (exhausted) 1 else 0, lastError = errSummary)
                status("整理未完成，稍后重试")
                return@withContext if (exhausted) Outcome.COMPLETE else Outcome.RETRY
            } finally {
                controller.cancel()
                watchdog.cancel()
            }
        }
        status(when {
            processed > 0 && totalExtracted > 0 -> "本次整理 $processed 个来源，产出 $totalExtracted 条记忆"
            episodicCreated > 0 -> "本次合成 $episodicCreated 个情景记忆胶囊"
            processed > 0 -> "本次已检查 $processed 个来源（暂无新记忆）"
            else -> "暂无待整理来源"
        })
        Outcome.COMPLETE
    }

    private suspend fun prepare(db: DB, dao: MemoryAutomationDao, settings: MemoryAutomationSettings, now: Long): MemoryReviewStore {
        exclusive {
            dao.recoverJobs()
            dao.pruneJobs(now - 30L * 86_400_000)
        }
        val repo = repository(db)
        optionalPass { exclusive { repo.runLifecyclePass(settings.retentionDays) } }
        return repo
    }

    private suspend fun <T> optionalPass(block: suspend () -> T): T? = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Throwable) {
        null
    }

    private suspend fun process(
        db: DB,
        dao: MemoryAutomationDao,
        repo: MemoryReviewStore,
        job: MemoryJob,
        working: MemoryJob,
        settings: MemoryAutomationSettings,
        config: ModelConfig,
        controller: C,
    ): List<MemoryEntry>? {
        val rawKeys = job.scopes.lines().filter { it.isNotBlank() }
        val keys = scopeKeys(rawKeys)
        val projects = knownProjects()
        val parsedScopes = keys.mapNotNull { runCatching { MemoryAutomationPolicy.parseScope(it) }.getOrNull() }
        val semanticScorer = runCatching { scorer() }.getOrNull()
        val existing = MemoryDecisionWriter.selectRelevantExisting(repo, parsedScopes, job.text, semanticScorer, limit = 16)
        val decisions = withTimeout(90_000) {
            runInterruptible {
                extract(config, job, keys, existing, controller)
            }
        }
        return exclusive {
            transaction(db) { writer ->
                MemoryDecisionWriter.commitExtractionInTx(
                    db, dao, writer, job, working, decisions, settings, keys, projects, existing,
                )
            }
        }
    }
}
