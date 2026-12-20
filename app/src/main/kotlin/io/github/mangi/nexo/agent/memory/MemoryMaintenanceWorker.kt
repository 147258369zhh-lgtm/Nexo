package io.github.mangi.nexo.agent.memory

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.application.model.BackgroundLightSubtask
import io.github.mangi.nexo.application.model.NexoModelCatalog
import io.github.mangi.nexo.data.repository.AgentMemoryRepository
import io.github.mangi.nexo.data.repository.NexoBackupOperations
import io.github.mangi.nexo.fork.learning.LearningDatabase
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicInteger

internal object MemoryAutomationCapture : MemoryCaptureEngine<LearningDatabase>(
    settings = MemoryAutomationSettingsStore::read,
    enabled = AgentMemoryRepository::isEnabled,
    database = { LearningDatabase.get(it) },
    daoFor = LearningDatabase::memoryDao,
    schedule = { MemoryMaintenanceScheduler.enqueue(it, manual = false) },
) {
    val activeRuns = AtomicInteger(0)

    override suspend fun <T> exclusive(block: suspend () -> T): T =
        NexoBackupOperations.exclusive(block = block)

    override suspend fun <T> transaction(db: LearningDatabase, block: suspend (MemoryReviewStore) -> T): T =
        MemoryReviewRepository.transaction(db, block)
}

internal class MemoryMaintenanceWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result = try {
        gate.withLock {
            val outcome = Maintenance(applicationContext).run(inputData.getBoolean("manual", false))
            when (outcome) {
                MemoryMaintenanceEngine.Outcome.COMPLETE -> Result.success()
                MemoryMaintenanceEngine.Outcome.RETRY -> Result.retry()
            }
        }
    } catch (_: io.github.mangi.nexo.data.repository.NexoBackupBusyException) { Result.retry() }

    private class Maintenance(private val appContext: Context) :
        MemoryMaintenanceEngine<LearningDatabase, AgentRunController>(
            context = appContext,
            activeRun = { MemoryAutomationCapture.activeRuns.get() > 0 },
            database = { LearningDatabase.get(appContext) },
            daoFor = LearningDatabase::memoryDao,
            repository = { MemoryReviewRepository(it) },
            enabled = AgentMemoryRepository::isEnabled,
            model = { resolveBackgroundLightModelConfig() },
            controllerFor = { config ->
                AgentRunController().apply {
                    if (config.isEmbeddedLocalTextModel()) requireOnDeviceProcessing()
                }
            },
            scorer = { SqliteEmbeddingSemanticScorer.ifAvailable(appContext) },
            provider = { MemoryEmbeddingRegistry.provider },
            isBackupBusy = { it is io.github.mangi.nexo.data.repository.NexoBackupBusyException },
            settingsStore = MemoryAutomationSettingsStore,
        ) {
        override suspend fun <T> exclusive(block: suspend () -> T): T =
            NexoBackupOperations.exclusive(block = block)

        override suspend fun <T> transaction(db: LearningDatabase, block: suspend (MemoryReviewStore) -> T): T =
            MemoryReviewRepository.transaction(db, block)

        override suspend fun nightly(settings: MemoryAutomationSettings, db: LearningDatabase, manual: Boolean, now: Long) =
            EpisodicMemoryCapsuleService.runNightlyMaintenanceIfEligible(appContext, settings, db, manual, now)

        override fun blocked(settings: MemoryAutomationSettings, config: ModelConfig, manual: Boolean, budgetExhausted: Boolean) =
            MaintenanceEligibility.reason(appContext, settings, config, manual, budgetExhausted)

        override suspend fun scopeKeys(keys: List<String>) =
            MemoryExtractionApplier.resolveEffectiveScopeKeys(appContext, keys)

        override suspend fun knownProjects() = MemoryExtractionApplier.loadKnownProjects(appContext)

        override fun extract(
            config: ModelConfig, job: MemoryJob, keys: List<String>, existing: List<MemoryEntry>, controller: AgentRunController,
        ) = MemoryAutomaticExtractor.extractDecisions(appContext, config, job.text, keys, existing, controller, job.id)
    }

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
