package io.github.mangi.nexo.fork.conversations

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal class ConversationArchiveWorker(
    appContext: Context,
    workerParams: WorkerParameters,
) : CoroutineWorker(appContext, workerParams) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        try {
            ConversationExtensionRepository.scanSemanticCandidatesNow(applicationContext, now, includeIdle = true)
            ConversationExtensionRepository.recordArchiveCheck(
                context = applicationContext,
                checkedAt = now,
                error = null,
            )
            Result.success()
        } catch (failure: Throwable) {
            if (failure is kotlinx.coroutines.CancellationException) throw failure
            AndroidAgentLogger.warn(
                "Conversation auto archive failed: type=${failure.safeLogType()}",
            )
            try {
                ConversationExtensionRepository.recordArchiveCheck(
                    context = applicationContext,
                    checkedAt = now,
                    error = failure.javaClass.simpleName,
                )
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                AndroidAgentLogger.warn("Archive check status unavailable: type=${error.safeLogType()}")
            }
            Result.retry()
        }
    }
}
