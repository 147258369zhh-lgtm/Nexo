package io.github.mangi.nexo.data.repository

import android.content.Context
import android.app.ForegroundServiceStartNotAllowedException
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import io.github.mangi.nexo.core.AgentLogger
import io.github.mangi.nexo.data.model.Model
import kotlinx.coroutines.CancellationException

private const val MAX_RETRIES = 3

abstract class ModelDownloadWorker(
    context: Context,
    parameters: WorkerParameters,
    private val store: LocalModelStore,
    private val logger: AgentLogger,
) : CoroutineWorker(context, parameters) {
    private val owner = parameters.id
    private val downloadId = inputData.getString("id") ?: ""
    private val name = inputData.getString("name") ?: "本地模型"

    protected abstract fun createForegroundInfo(name: String, progress: Float?): ForegroundInfo

    final override suspend fun getForegroundInfo(): ForegroundInfo = createForegroundInfo(name, null)

    final override suspend fun doWork(): Result {
        val primaryUrl = inputData.getString("url") ?: return Result.failure()
        val configuredSources = (listOf(primaryUrl) + inputData.getStringArray("fallbackUrls").orEmpty())
            .distinct()
            .filter(String::isNotBlank)
        store.init(applicationContext)
        val previousSource = store.download.value.sourceUrl?.takeIf { it in configuredSources }
        val sources = listOfNotNull(previousSource) + configuredSources.filterNot { it == previousSource }
        val expectedSize = inputData.getLong("expectedSize", 0L).takeIf { it > 0 }
        if (!store.updateDownloadProgress(
            owner = owner,
            context = applicationContext,
            id = downloadId,
            displayName = name,
            stage = LocalModelDownloadStage.DOWNLOADING,
            bytesDownloaded = store.download.value.bytesDownloaded,
            totalBytes = expectedSize,
            sourceUrl = sources.firstOrNull(),
        )) return Result.failure()
        return try {
            foregroundSafely(null)
            val (completed, usedUrl) = downloadFromSources(sources, expectedSize)
            if (!store.completeDownload(
                applicationContext, downloadId, owner,
                LocalModelDownloadState(
                    id = completed.id,
                    displayName = completed.displayName,
                    stage = LocalModelDownloadStage.COMPLETED,
                    bytesDownloaded = completed.sizeBytes,
                    totalBytes = completed.sizeBytes,
                    workName = DOWNLOAD_WORK_NAME,
                    sourceUrl = usedUrl,
                ),
            )) return Result.failure()
            // Connecting metadata must not invalidate an already-completed download. The model
            // selector is populated immediately; engine loading is user-visible and warm-up is
            // performed by the local-model screen so a 2.5 GB model does not keep dataSync busy.
            store.autoActivateBuiltInIfConfigured(completed.id)
            Result.success(workDataOf("recordId" to completed.id))
        } catch (cancelled: CancellationException) {
            try {
                store.updateDownloadProgress(
                    owner = owner,
                    context = applicationContext,
                    id = downloadId,
                    displayName = name,
                    stage = LocalModelDownloadStage.QUEUED,
                    bytesDownloaded = store.download.value.bytesDownloaded,
                    totalBytes = store.download.value.totalBytes,
                    message = "queued",
                )
            } catch (failure: Exception) {
                cancelled.addSuppressed(failure)
                logger.warn("Cannot update stopped download: ${failure.javaClass.simpleName}")
            }
            throw cancelled
        } catch (blocked: ForegroundServiceStartNotAllowedException) {
            val current = store.download.value
            store.updateDownloadProgress(
                owner = owner,
                context = applicationContext,
                id = downloadId,
                displayName = name,
                stage = LocalModelDownloadStage.QUEUED,
                bytesDownloaded = current.bytesDownloaded,
                totalBytes = current.totalBytes,
                message = "等待系统允许后台下载",
            )
            Result.retry()
        } catch (failure: Exception) {
            failure.rethrowStop()
            recordFailure(failure)
        }
    }

    private fun recordFailure(failure: Exception): Result {
        val retryable = failure is LocalModelException && failure.retryable
        val willRetry = retryable && runAttemptCount < MAX_RETRIES
        val current = store.download.value
        store.updateDownloadProgress(
            owner = owner,
            context = applicationContext,
            id = downloadId,
            displayName = name,
            stage = if (willRetry) LocalModelDownloadStage.QUEUED else LocalModelDownloadStage.FAILED,
            bytesDownloaded = current.bytesDownloaded,
            totalBytes = current.totalBytes,
            message = if (willRetry) {
                "下载中断，将在后台自动重试：${failure.message.orEmpty().take(120)}"
            } else {
                failure.message ?: "下载失败"
            },
        )
        return if (willRetry) Result.retry() else Result.failure()
    }

    private suspend fun downloadFromSources(
        sources: List<String>,
        expectedSize: Long?,
    ): Pair<LocalModelRecord, String> {
        val sourceFailures = mutableListOf<Exception>()
        for ((index, source) in sources.withIndex()) {
            try {
                val record = store.performDownload(
                    context = applicationContext,
                    id = downloadId,
                    displayName = name,
                    sourceUrl = source,
                    expectedSize = expectedSize,
                    expectedSha = inputData.getString("expectedSha")?.takeIf { it.isNotBlank() },
                    license = inputData.getString("license")?.takeIf { it.isNotBlank() },
                    inputModalities = inputData.getString("inputModalities")
                        ?.split('|')?.filter(String::isNotBlank) ?: listOf(Model.TEXT_MODALITY),
                    outputModalities = inputData.getString("outputModalities")
                        ?.split('|')?.filter(String::isNotBlank) ?: listOf(Model.TEXT_MODALITY),
                    onProgress = { bytes, total -> publishProgress(source, bytes, total) },
                )
                return record to source
            } catch (failure: Exception) {
                failure.rethrowStop()
                if (failure is ForegroundServiceStartNotAllowedException) throw failure
                sourceFailures += failure
                val next = sources.getOrNull(index + 1) ?: continue
                if (!store.updateDownloadProgress(
                    owner = owner,
                    context = applicationContext,
                    id = downloadId,
                    displayName = name,
                    stage = LocalModelDownloadStage.QUEUED,
                    bytesDownloaded = 0L,
                    totalBytes = expectedSize,
                    message = "当前下载源不可用，正在切换备用源",
                    sourceUrl = next,
                )) throw CancellationException("Download no longer active")
            }
        }
        throw sourceFailures.lastOrNull()
            ?.let { last ->
                LocalModelException(
                    "所有下载源均失败：${last.message.orEmpty().take(160)}",
                    retryable = sourceFailures.any { it is LocalModelException && it.retryable },
                    cause = last,
                )
            }
            ?: LocalModelException("没有可用的模型下载源", retryable = false)
    }

    private suspend fun publishProgress(source: String, bytes: Long, total: Long?) {
        runCatching { setProgress(workDataOf("bytes" to bytes, "total" to (total ?: -1L))) }
            .onFailure {
                if (it is CancellationException) throw it
                logger.warn("Cannot update download progress: ${it.javaClass.simpleName}")
            }
        val stage = if (total != null && bytes >= total) {
            LocalModelDownloadStage.VERIFYING
        } else {
            LocalModelDownloadStage.DOWNLOADING
        }
        if (!store.updateDownloadProgress(
            owner = owner,
            context = applicationContext,
            id = downloadId,
            displayName = name,
            stage = stage,
            bytesDownloaded = bytes,
            totalBytes = total,
            sourceUrl = source,
        )) throw CancellationException("Download no longer active")
        foregroundSafely(
            total?.takeIf { it > 0 }?.let { (bytes.toFloat() / it).coerceIn(0f, 1f) },
        )
    }

    private var lastForegroundAt: Long? = null

    /**
     * 前台服务只是“保活”手段：Android 12+ 后台启动受限、Android 14+ 还要求 manifest 声明类型，
     * 系统禁止启动前台服务时通过 WorkManager 退避等待，再从临时文件继续。
     */
    private suspend fun foregroundSafely(progress: Float?) {
        val now = android.os.SystemClock.elapsedRealtime()
        // 进度回调每 4 MiB 一次，这里限制通知刷新频率，避免刷爆 NotificationManager。
        if (lastForegroundAt?.let { now - it < 1_000 } == true) return
        lastForegroundAt = now
        runForegroundNotification({ failure ->
            logger.warn("Cannot start download foreground notification: ${failure.javaClass.simpleName}")
        }) {
            setForeground(createForegroundInfo(name, progress))
        }
    }
}

internal suspend fun runForegroundNotification(onUnavailable: (Exception) -> Unit, start: suspend () -> Unit) {
    try {
        start()
    } catch (blocked: ForegroundServiceStartNotAllowedException) {
        throw blocked
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: SecurityException) {
        onUnavailable(failure)
    } catch (failure: IllegalStateException) {
        onUnavailable(failure)
    }
}
