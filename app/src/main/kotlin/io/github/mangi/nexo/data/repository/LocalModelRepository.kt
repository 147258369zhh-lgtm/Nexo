package io.github.mangi.nexo.data.repository

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.pm.ServiceInfo
import androidx.core.app.NotificationCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.control.NexoSettingsControlPlane
import io.github.mangi.nexo.agent.voice.LocalSpeechKind
import io.github.mangi.nexo.agent.voice.SpeechModelPackage
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.ProviderSetting
import java.io.File
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import org.json.JSONObject

internal object LocalModelRepository : LocalModelStore(
    LocalProviderStorage, AndroidModelArchives, AndroidModelWork,
)

private object LocalProviderStorage : LocalModelProviders {
    override suspend fun providerById(id: String) = ProviderRepository.providerById(id)
    override suspend fun addProvider(provider: ProviderSetting) = ProviderRepository.addProvider(provider)
    override suspend fun updateProvider(provider: ProviderSetting) = ProviderRepository.updateProvider(provider)
    override suspend fun saveModel(providerId: String, model: Model) {
        ModelRepository.saveModel(providerId, model)
    }
    override suspend fun deleteModel(providerId: String, modelId: String) =
        ModelRepository.deleteModel(providerId, modelId)

    override suspend fun selectAfterWarmup(context: Context, providerId: String, modelId: String, revision: Long) =
        NexoSettingsControlPlane.get(context).applyAfterWarmup(
            "settings.current_model", JSONObject().put("providerId", providerId).put("modelId", modelId), revision,
        )
}

private object AndroidModelArchives : LocalModelArchives {
    override fun extract(input: InputStream, name: String, target: File, maxBytes: Long, checkActive: () -> Unit) =
        SpeechModelPackage.extract(input, name, target, maxBytes, checkActive)

    override fun speechDirectory(root: File, checkActive: () -> Unit) =
        SpeechModelPackage.findImportRoot(root, checkActive)?.root

    override fun speechOutputsAudio(root: File) =
        SpeechModelPackage.inspect(root)?.let { it.kind == LocalSpeechKind.TTS }
}

private object AndroidModelWork : LocalModelWork {
    override fun active(context: Context): Boolean =
        WorkManager.getInstance(context).getWorkInfosByTag(DOWNLOAD_WORK_NAME)
            .get(5, TimeUnit.SECONDS).any { !it.state.isFinished }

    override fun cancel(context: Context, workId: UUID?) {
        val manager = WorkManager.getInstance(context)
        if (workId != null) manager.cancelWorkById(workId) else manager.cancelUniqueWork(DOWNLOAD_WORK_NAME)
    }

    override fun enqueue(context: Context, request: LocalModelDownloadState, preset: LocalModelPreset?, workId: UUID) {
        val validated = requireNotNull(request.sourceUrl)
        val work = OneTimeWorkRequestBuilder<LocalModelDownloadWorker>()
            .setId(workId)
            .setInputData(
                workDataOf(
                    "id" to requireNotNull(request.id),
                    "name" to request.displayName,
                    "url" to validated,
                    "fallbackUrls" to (preset?.downloadUrls.orEmpty()
                        .filterNot { it == validated }
                        .toTypedArray()),
                    "expectedSize" to (preset?.expectedSizeBytes ?: 0L),
                    "expectedSha" to (preset?.expectedSha256.orEmpty()),
                    "license" to (preset?.license.orEmpty()),
                    "inputModalities" to (preset?.inputModalities ?: listOf(Model.TEXT_MODALITY)).joinToString("|"),
                    "outputModalities" to (preset?.outputModalities ?: listOf(Model.TEXT_MODALITY)).joinToString("|"),
                ),
            )
            .addTag(DOWNLOAD_WORK_NAME)
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .setRequiresStorageNotLow(true)
                    .build(),
            )
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            DOWNLOAD_WORK_NAME, ExistingWorkPolicy.KEEP, work,
        ).result.get()
    }
}

internal class LocalModelDownloadWorker(
    context: Context,
    parameters: WorkerParameters,
) : CoroutineWorker(context, parameters) {
    private val owner = parameters.id
    private val downloadId = inputData.getString("id") ?: ""
    private val name = inputData.getString("name") ?: "本地模型"

    override suspend fun getForegroundInfo(): ForegroundInfo = createForegroundInfo(null)

    override suspend fun doWork(): Result {
        val primaryUrl = inputData.getString("url") ?: return Result.failure()
        val sources = (listOf(primaryUrl) + inputData.getStringArray("fallbackUrls").orEmpty())
            .distinct()
            .filter(String::isNotBlank)
        LocalModelRepository.init(applicationContext)
        val expectedSize = inputData.getLong("expectedSize", 0L).takeIf { it > 0 }
        if (!LocalModelRepository.updateDownloadProgress(
            owner = owner,
            context = applicationContext,
            id = downloadId,
            displayName = name,
            stage = LocalModelDownloadStage.DOWNLOADING,
            bytesDownloaded = 0L,
            totalBytes = expectedSize,
            sourceUrl = sources.firstOrNull(),
        )) return Result.failure()
        return try {
            foregroundSafely(null)
            var record: LocalModelRecord? = null
            var usedUrl = sources.firstOrNull().orEmpty()
            val sourceFailures = mutableListOf<Exception>()
            for (source in sources) {
                try {
                    record = LocalModelRepository.performDownload(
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
                        onProgress = { bytes, total ->
                            runCatching { setProgress(workDataOf("bytes" to bytes, "total" to (total ?: -1L))) }
                                .onFailure {
                                    if (it is CancellationException) throw it
                                    AndroidAgentLogger.warn("Cannot update download progress: ${it.javaClass.simpleName}")
                                }
                            val stage = if (total != null && bytes >= total) {
                                LocalModelDownloadStage.VERIFYING
                            } else {
                                LocalModelDownloadStage.DOWNLOADING
                            }
                            if (!LocalModelRepository.updateDownloadProgress(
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
                        },
                    )
                    usedUrl = source
                    break
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    if (failure is InterruptedException || failure is io.github.zhh_lgtm.nexo.run.RunStopSignal) throw failure
                    sourceFailures += failure
                    if (source != sources.last()) {
                        if (!LocalModelRepository.updateDownloadProgress(
                            owner = owner,
                            context = applicationContext,
                            id = downloadId,
                            displayName = name,
                            stage = LocalModelDownloadStage.QUEUED,
                            bytesDownloaded = 0L,
                            totalBytes = expectedSize,
                            message = "当前下载源不可用，正在切换备用源",
                            sourceUrl = sources.getOrNull(sources.indexOf(source) + 1),
                        )) throw CancellationException("Download no longer active")
                    }
                }
            }
            val completed = record ?: throw sourceFailures.lastOrNull()
                ?.let { last ->
                    LocalModelException(
                        "所有下载源均失败：${last.message.orEmpty().take(160)}",
                        retryable = sourceFailures.any { it is LocalModelException && it.retryable },
                        cause = last,
                    )
                }
                ?: LocalModelException("没有可用的模型下载源", retryable = false)
            if (!LocalModelRepository.completeDownload(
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
            LocalModelRepository.autoActivateBuiltInIfConfigured(completed.id)
            Result.success(workDataOf("recordId" to completed.id))
        } catch (cancelled: CancellationException) {
            LocalModelRepository.updateDownloadProgress(
                owner = owner,
                context = applicationContext,
                id = downloadId,
                displayName = name,
                stage = LocalModelDownloadStage.QUEUED,
                bytesDownloaded = LocalModelRepository.download.value.bytesDownloaded,
                totalBytes = LocalModelRepository.download.value.totalBytes,
                message = "queued",
            )
            throw cancelled
        } catch (failure: Exception) {
            if (failure is InterruptedException || failure is io.github.zhh_lgtm.nexo.run.RunStopSignal) throw failure
            val retryable = failure is LocalModelException && failure.retryable
            val willRetry = retryable && runAttemptCount < MAX_RETRIES
            val current = LocalModelRepository.download.value
            LocalModelRepository.updateDownloadProgress(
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
            if (willRetry) Result.retry() else Result.failure()
        }
    }

    private var lastForegroundAt = 0L

    /**
     * 前台服务只是“保活”手段：Android 12+ 后台启动受限、Android 14+ 还要求 manifest 声明类型，
     * 任何一步失败都不应该让下载本身失败。
     */
    private suspend fun foregroundSafely(progress: Float?) {
        val now = android.os.SystemClock.elapsedRealtime()
        // 进度回调每 4 MiB 一次，这里限制通知刷新频率，避免刷爆 NotificationManager。
        if (now - lastForegroundAt < 1_000) return
        lastForegroundAt = now
        runCatching { setForeground(createForegroundInfo(progress)) }.onFailure { if (it is CancellationException) throw it }
    }

    private fun createForegroundInfo(progress: Float?): ForegroundInfo {
        runCatching {
            applicationContext.getSystemService(NotificationManager::class.java)?.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    applicationContext.getString(R.string.local_models_notification_channel),
                    NotificationManager.IMPORTANCE_LOW,
                ),
            )
        }
        val intent = applicationContext.packageManager.getLaunchIntentForPackage(applicationContext.packageName)
        val pending = intent?.let {
            PendingIntent.getActivity(
                applicationContext,
                0,
                it,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }
        val builder = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentTitle(applicationContext.getString(R.string.local_models_download_running, name))
            .setContentText(applicationContext.getString(R.string.local_models_download_foreground))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setContentIntent(pending)
        if (progress != null) {
            val percent = (progress * 100).toInt().coerceIn(0, 100)
            builder.setProgress(100, percent, false)
            builder.setContentText(
                "$percent% · " + applicationContext.getString(R.string.local_models_download_foreground),
            )
        } else {
            builder.setProgress(0, 0, true)
        }
        return ForegroundInfo(
            NOTIFICATION_ID,
            builder.build(),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
    }

    companion object {
        private const val CHANNEL_ID = "local-model-downloads"
        private const val NOTIFICATION_ID = 8140
        private const val MAX_RETRIES = 3
    }
}
