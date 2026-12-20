package io.github.mangi.nexo.fork.tasks

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

abstract class TaskDeadlineWorker(
    context: Context,
    parameters: WorkerParameters,
    private val scheduler: TaskWorkScheduler,
    private val storage: (Context) -> AutomationEventStore,
) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        try {
            val dao = storage(applicationContext).tasks
            // Persist the due slot before handing off. A slow probe or a busy executor
            // must not cause an on-time slot to be misclassified as missed.
            val materialized = dao.materializeDueSchedules(System.currentTimeMillis(),
                runIdFactory = { UUID.randomUUID().toString() }, attentionIdFactory = { UUID.randomUUID().toString() })
            if (materialized.queuedRuns > 0) {
                AndroidAgentLogger.info("Task deadline materialized: queued=${materialized.queuedRuns}")
            }
            scheduler.dispatchReady(applicationContext, "deadline-$id").result.get(5, TimeUnit.SECONDS)
            Result.success()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            AndroidAgentLogger.warn("Task deadline dispatch failed: type=${failure.safeLogType()}")
            Result.retry()
        }
    }
}
