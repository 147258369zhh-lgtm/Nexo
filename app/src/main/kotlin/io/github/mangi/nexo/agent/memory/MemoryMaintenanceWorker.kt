package io.github.mangi.nexo.agent.memory

import io.github.zhh_lgtm.nexo.memory.MemoryAutomationPolicy
import io.github.zhh_lgtm.nexo.memory.SubjectMemory
import io.github.zhh_lgtm.nexo.memory.LayeredMemoryRouting
import android.content.Context
import android.os.PowerManager
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import androidx.room.withTransaction
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.application.model.BackgroundLightSubtask
import io.github.mangi.nexo.application.model.NexoModelCatalog
import io.github.mangi.nexo.data.repository.AgentMemoryRepository
import io.github.zhh_lgtm.nexo.memory.AgentMemoryScope
import io.github.mangi.nexo.data.repository.NexoBackupOperations
import io.github.mangi.nexo.fork.learning.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicInteger

internal object MemoryAutomationCapture {
    val activeRuns = AtomicInteger(0)
    data class ExplicitReceipt(val message: String)
    private const val RECEIPT_PREFIX = "显式记忆 · "
    private const val COALESCE_WINDOW_MS = 30L * 60_000L
    private const val COALESCE_MAX_CHARS = 3_600

    suspend fun capture(context: Context, runId: String, source: String, text: String, scopes: List<AgentMemoryScope>,
        allowExplicitNote: Boolean = true, confirmedConclusion: String? = null, humanTurn: String = text,
        recentContext: String? = null): ExplicitReceipt? {
        val s = MemoryAutomationSettingsStore.read(context)
        val memoryEnabled = AgentMemoryRepository.isEnabled()
        val allowsAutomatic = s.extractMemory && memoryEnabled
        val db by lazy { LearningDatabase.get(context) }
        val now = System.currentTimeMillis()
        val safeSource = source.take(256)
        val encodedScopes = scopes.distinctBy { it.key }.joinToString("\n") { it.key }
        // Commands from the human turn do not depend on an extraction model or idle conditions.
        // A durable, content-free receipt makes replay idempotent, even after a later forget.
        val direct = SubjectMemory.isCommand(humanTurn)
        val preference = if (!direct && allowExplicitNote && allowsAutomatic && s.capturePreferences)
            LayeredMemoryRouting.preference(humanTurn, scopes) else null
        val working = if (!direct && allowExplicitNote && allowsAutomatic && s.captureDecisions)
            LayeredMemoryRouting.workingNote(humanTurn, scopes) else null
        val command = if (allowExplicitNote && direct) SubjectMemory.command(humanTurn, scopes) else preference ?: working
        if (command != null || direct && !memoryEnabled) {
            if (!allowExplicitNote) return null
            if (!memoryEnabled) return ExplicitReceipt("记忆已关闭，未修改任何记忆。")
            return NexoBackupOperations.exclusive {
                db.withTransaction {
                    val dao = db.memoryDao()
                    dao.job(runId)?.let { prior ->
                        return@withTransaction ExplicitReceipt(if (prior.detail.startsWith(RECEIPT_PREFIX))
                            prior.detail.removePrefix(RECEIPT_PREFIX) + "（原请求回执，未重复写入）"
                        else "此请求已处理，未重复写入。")
                    }
                    val repository = MemoryReviewRepository(db)
                    val detail = when (command) {
                        is SubjectMemory.Command.Write -> {
                            val saved = repository.writeActive(command.scope, command.layer, command.topic, command.content,
                                humanTurn.trim(), safeSource, MemoryWriteOrigin.USER,
                                if (command.scope.type.path in setOf("global", "project") || command.scope == AgentMemoryScope.GLOBAL) null
                                else MemoryAutomationPolicy.layerExpiry(command.layer, command.scope, s.retentionDays, now),
                                preserveExistingRetention = command.preserveExistingRetention)
                            if (saved != null) if (command.correction) "已更正并生效" else "已记入${if (command.scope == AgentMemoryScope.GLOBAL) "个人" else if (command.scope.type.path == "project") "项目" else "当前会话"}记忆"
                            else "未保存：内容不符合写入规则"
                        }
                        is SubjectMemory.Command.Forget -> {
                            val forgotten = repository.forget(command.scope, command.target)
                            if (forgotten > 0) "已忘记 $forgotten 条同名记忆" else "当前范围没有精确匹配的记忆"
                        }
                        null -> "未保存：范围、格式或敏感内容不符合要求"
                    }
                    dao.insertJob(MemoryJob(runId, safeSource, encodedScopes, "", now, status = "done", detail = RECEIPT_PREFIX + detail))
                    ExplicitReceipt(detail)
                }
            }
        }
        if (!MemoryAutomationPolicy.allowed(text)) return null
        val conclusion = confirmedConclusion?.takeIf { allowsAutomatic && s.captureDecisions && allowExplicitNote &&
            it.length in 7..1200 && MemoryAutomationPolicy.allowed(it) && !MemoryAutomationPolicy.sensitive(it) &&
            confirmation.matches(humanTurn.trim()) }
        val owner = scopes.lastOrNull { it != AgentMemoryScope.GLOBAL }
        if (conclusion != null && owner != null) {
            NexoBackupOperations.exclusive {
                db.withTransaction {
                    val dao = db.memoryDao()
                    if (dao.job(runId) != null) return@withTransaction
                    val saved = MemoryReviewRepository(db).writeActive(owner, "long_term", "已确认结论",
                        conclusion, humanTurn.trim(), safeSource, MemoryWriteOrigin.USER,
                        MemoryAutomationPolicy.layerExpiry("long_term", owner, s.retentionDays, now))
                    val detail = when (saved?.status) {
                        "active" -> "用户确认的结论已生效"
                        null -> "确认的结论未通过写入规则"
                        else -> "已收到确认，结论与已有记忆冲突"
                    }
                    dao.insertJob(MemoryJob(runId, safeSource, encodedScopes, "", now, status = "done", detail = detail))
                }
            }
            return null
        }
        if (allowsAutomatic && allowExplicitNote && !direct && shouldEnqueueAutomaticTurn(humanTurn)) {
            val cleanTurn = humanTurn.trim().take(2400)
            val safeRecent = recentContext?.trim()?.take(900)?.takeIf {
                it.isNotEmpty() &&
                    MemoryAutomationPolicy.allowed(it) &&
                    !MemoryAutomationPolicy.sensitive(it) &&
                    !MemoryAutomationPolicy.attemptsContextOverride(it)
            }
            val turnPayload = if (safeRecent != null) {
                "【近期对话参考】\n$safeRecent\n\n【本轮用户原话】\n$cleanTurn".take(3200)
            } else {
                cleanTurn
            }
            if (MemoryAutomationPolicy.allowed(cleanTurn) &&
                !MemoryAutomationPolicy.sensitive(cleanTurn) &&
                !MemoryAutomationPolicy.attemptsContextOverride(cleanTurn)
            ) {
                NexoBackupOperations.exclusive {
                    db.withTransaction {
                        val dao = db.memoryDao()
                        val jobId = "auto:$runId"
                        if (dao.job(jobId) != null || dao.job(runId) != null) return@withTransaction
                        val existingQueued = dao.queuedJobForScopes(encodedScopes)
                        if (existingQueued != null &&
                            now - existingQueued.updatedAt <= COALESCE_WINDOW_MS &&
                            existingQueued.text.length + cleanTurn.length + 12 <= COALESCE_MAX_CHARS
                        ) {
                            val merged = "${existingQueued.text}\n---\n【后续用户原话】\n$cleanTurn".take(4000)
                            dao.updateJob(existingQueued.copy(source = safeSource, text = merged, updatedAt = now))
                        } else {
                            dao.insertJob(MemoryJob(jobId, safeSource, encodedScopes, turnPayload, now, status = "queued"))
                        }
                    }
                }
                MemoryMaintenanceScheduler.enqueue(context, manual = false)
            }
        }
        return null
    }

    private fun shouldEnqueueAutomaticTurn(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.length < 8) return false
        return !trivialTurn.matches(trimmed)
    }

    private val trivialTurn = Regex("^(?:好的|收到|谢谢|明白了|行|可以|嗯|ok|yes|no|thanks)[。！!.]?$", RegexOption.IGNORE_CASE)
    private val confirmation = Regex("^(?:确认结论|确认决议|就按这个方案定了|按这个方案定了)[。！!！]?$")

}

internal class MemoryMaintenanceWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result = try {
        gate.withLock { withContext(Dispatchers.IO) {
        val context = applicationContext
        val settings = MemoryAutomationSettingsStore.read(context)
        val manual = inputData.getBoolean("manual", false)
        fun status(text: String) = MemoryAutomationSettingsStore.status(context, text)
        if (!manual && !settings.idleEnabled) return@withContext Result.success()
        if (MemoryAutomationCapture.activeRuns.get() > 0) { status("等待 Agent 任务完成"); return@withContext Result.retry() }
        if (!manual && settings.screenOffOnly && context.getSystemService(PowerManager::class.java)?.isInteractive == true) {
            status("等待熄屏"); return@withContext Result.retry()
        }
        val now = System.currentTimeMillis()
        if (!manual && now - MemoryAutomationSettingsStore.lastActivity(context) < settings.quietMinutes * 60_000L) {
            status("等待空闲 ${settings.quietMinutes} 分钟"); return@withContext Result.retry()
        }
        val db = LearningDatabase.get(context); val dao = db.memoryDao()
        val memoryEnabled = settings.extractMemory && AgentMemoryRepository.isEnabled()
        if (!memoryEnabled) { status("自动提取已关闭"); return@withContext Result.success() }
        NexoBackupOperations.exclusive {
            dao.recoverJobs()
            dao.pruneJobs(now - 30L * 86_400_000)
        }
        val repo = MemoryReviewRepository(db)
        val lifecycleReport = try {
            NexoBackupOperations.exclusive { repo.runLifecyclePass(settings.retentionDays) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            null
        }
        val episodicReport = try {
            EpisodicMemoryCapsuleService.runNightlyMaintenanceIfEligible(context, settings, db, manual, now)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            null
        }
        val episodicCreated = episodicReport?.capsulesCreated ?: 0
        suspend fun replaceIfCurrent(expected: MemoryJob, replacement: MemoryJob): Boolean = db.withTransaction {
            if (dao.job(expected.id) != expected) return@withTransaction false
            dao.updateJob(replacement)
            true
        }
        suspend fun learningBudgetExhausted() = dao.attemptsSince(now - 86_400_000L) >= settings.dailyLimit
        var processed = 0
        var totalExtracted = 0
        var totalSkipped = 0
        var totalFailed = 0
        repeat(settings.batchSize) {
            ensureActive()
            if (MemoryAutomationCapture.activeRuns.get() > 0) return@repeat
            if (learningBudgetExhausted()) { status("今日学习额度已用完（每日 ${settings.dailyLimit} 次）"); return@withContext Result.success() }
            val job = dao.nextJob() ?: return@repeat
            if (now - job.createdAt > 7L * 86_400_000) {
                NexoBackupOperations.exclusive { replaceIfCurrent(job, job.copy(text = "", status = "expired", detail = "来源超过 7 天", updatedAt = now)) }
                totalSkipped++
                return@repeat
            }
            val config = resolveBackgroundLightModelConfig() ?: run {
                status("暂无可用的整理模型")
                MemoryAutomationSettingsStore.recordRunOutcome(context, lastError = "暂无可用的整理模型")
                return@withContext Result.success()
            }
            MaintenanceEligibility.reason(context, settings, config, manual, learningBudgetExhausted())?.let { reason -> status(reason); return@withContext Result.retry() }
            val working = job.copy(status = "running", attempts = job.attempts + 1, updatedAt = System.currentTimeMillis())
            if (!NexoBackupOperations.exclusive { replaceIfCurrent(job, working) }) return@repeat
            val controller = AgentRunController().apply {
                if (config.isEmbeddedLocalTextModel()) requireOnDeviceProcessing()
            }
            val requestStarted = System.nanoTime()
            val watchdog = launch {
                while (isActive) {
                    delay(500)
                    if (System.nanoTime() - requestStarted > 90_000_000_000L ||
                        MemoryAutomationCapture.activeRuns.get() > 0 ||
                        MaintenanceEligibility.reason(context, MemoryAutomationSettingsStore.read(context), config, manual) != null) controller.cancel()
                }
            }
            status("正在整理第 ${processed + 1} 个来源")
            try {
                val rawKeys = job.scopes.lines().filter { it.isNotBlank() }
                val keys = MemoryExtractionApplier.resolveEffectiveScopeKeys(context, rawKeys)
                val knownProjects = MemoryExtractionApplier.loadKnownProjects(context)
                val parsedScopes = keys.mapNotNull { runCatching { MemoryAutomationPolicy.parseScope(it) }.getOrNull() }
                val semanticScorer = runCatching { SqliteEmbeddingSemanticScorer.ifAvailable(context) }.getOrNull()
                val existing = MemoryExtractionApplier.selectRelevantExisting(repo, parsedScopes, job.text, semanticScorer, limit = 16)
                val decisions = withTimeout(90_000) {
                    runInterruptible {
                        MemoryAutomaticExtractor.extractDecisions(context, config, job.text, keys, existing, controller, job.id)
                    }
                }
                val savedEntries = mutableListOf<MemoryEntry>()
                var jobSavedCount = 0
                NexoBackupOperations.exclusive { db.withTransaction {
                    // A logical restore discards old sources, including an extraction already in flight.
                    if (dao.job(working.id) != working) return@withTransaction
                    var proposals = 0
                    val applyNow = System.currentTimeMillis()
                    for (decision in decisions) {
                        val saved = MemoryExtractionApplier.applyDecisionInTx(
                            db = db,
                            repo = repo,
                            decision = decision,
                            settings = settings,
                            scopeKeys = keys,
                            knownProjects = knownProjects,
                            jobSource = job.source,
                            jobCreatedAt = job.createdAt,
                            contextText = job.text,
                            now = applyNow,
                        )
                        if (saved != null) {
                            proposals++
                            savedEntries += saved
                        }
                    }
                    jobSavedCount = proposals
                    dao.updateJob(working.copy(text = "", status = "done",
                        detail = if (proposals == 0) "已检查，未产生可保留的候选" else "已整理，处理记忆 $proposals 条（含自动生效/去重/更新）", updatedAt = System.currentTimeMillis()))
                    processed++
                } }
                if (jobSavedCount > 0) totalExtracted += jobSavedCount else totalSkipped++
                for (entry in savedEntries) {
                    SqliteEmbeddingSemanticScorer.indexEntryIfAvailable(dao, entry)
                }
                MemoryAutomationSettingsStore.recordRunOutcome(context, extractedDelta = jobSavedCount, skippedDelta = if (jobSavedCount == 0) 1 else 0, lastError = "")
            } catch (busy: io.github.mangi.nexo.data.repository.NexoBackupBusyException) {
                // A restore or save may be committing. The next worker reconciles the running row.
                return@withContext Result.retry()
            } catch (timeout: TimeoutCancellationException) {
                val exhausted = working.attempts >= 3
                replaceIfCurrent(working, working.copy(status = if (exhausted) "failed" else "queued",
                    text = if (exhausted) "" else working.text, detail = "整理超时", updatedAt = System.currentTimeMillis()))
                MemoryAutomationSettingsStore.recordRunOutcome(context, failedDelta = if (exhausted) 1 else 0, lastError = "模型整理超时")
                status("整理超时，稍后重试")
                return@withContext if (exhausted) Result.success() else Result.retry()
            } catch (cancelled: CancellationException) {
                controller.cancel()
                withContext(NonCancellable) { replaceIfCurrent(working, working.copy(status = "queued", detail = "等待下次空闲", updatedAt = System.currentTimeMillis())) }
                throw cancelled
            } catch (failure: Exception) {
                val modelFailure = failure as? io.github.mangi.nexo.agent.model.AgentModelFailure
                val budgetDenied = modelFailure != null && MaintenanceEligibility.isBudgetDenial(modelFailure.code)
                val yields = budgetDenied || modelFailure != null &&
                    modelFailure.code in setOf("RESOURCE_YIELD", "BACKUP_IN_PROGRESS", "DATA_RESTORE_PENDING")
                if (controller.isCancelled || yields) {
                    replaceIfCurrent(working, working.copy(status = "queued", attempts = job.attempts,
                        detail = if (budgetDenied) "预算不足，等待下次空闲" else "等待下次空闲",
                        updatedAt = System.currentTimeMillis()))
                    status(if (budgetDenied) "预算不足，等待下次空闲" else "等待下次空闲")
                    return@withContext Result.success()
                }
                val exhausted = working.attempts >= 3
                val errSummary = "${failure.javaClass.simpleName}: ${failure.message.orEmpty().take(80)}".trimEnd(':', ' ')
                replaceIfCurrent(working, working.copy(status = if (exhausted) "failed" else "queued",
                    text = if (exhausted) "" else working.text, detail = "整理未完成：$errSummary", updatedAt = System.currentTimeMillis()))
                totalFailed++
                MemoryAutomationSettingsStore.recordRunOutcome(context, failedDelta = if (exhausted) 1 else 0, lastError = errSummary)
                status("整理未完成，稍后重试")
                return@withContext if (exhausted) Result.success() else Result.retry()
            } finally { controller.cancel(); watchdog.cancel() }
        }
        status(when {
            processed > 0 && totalExtracted > 0 -> "本次整理 $processed 个来源，产出 $totalExtracted 条记忆"
            episodicCreated > 0 -> "本次合成 $episodicCreated 个情景记忆胶囊"
            processed > 0 -> "本次已检查 $processed 个来源（暂无新记忆）"
            else -> "暂无待整理来源"
        })
        Result.success()
        } }
    } catch (_: io.github.mangi.nexo.data.repository.NexoBackupBusyException) { Result.retry() }
    companion object {
        private val gate = Mutex()

        /**
         * Resolves the silent background-light model configuration via Stage 2's unified
         * [NexoModelCatalog.resolveBackgroundLightConfig] (`BackgroundLightSubtask.MEMORY`).
         */
        internal suspend fun resolveBackgroundLightModelConfig(): ModelConfig? =
            NexoModelCatalog.resolveBackgroundLightConfig(BackgroundLightSubtask.MEMORY)
    }
}
