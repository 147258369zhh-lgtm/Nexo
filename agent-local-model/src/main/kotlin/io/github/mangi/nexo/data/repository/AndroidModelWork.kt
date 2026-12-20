package io.github.mangi.nexo.data.repository

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkManager
import androidx.work.workDataOf
import io.github.mangi.nexo.data.model.Model
import java.util.UUID
import java.util.concurrent.TimeUnit

class AndroidModelWork(private val worker: Class<out ModelDownloadWorker>) : LocalModelWork {
    override fun active(context: Context): Boolean =
        WorkManager.getInstance(context).getWorkInfosByTag(DOWNLOAD_WORK_NAME)
            .get(5, TimeUnit.SECONDS).any { !it.state.isFinished }

    override fun cancel(context: Context, workId: UUID?) {
        val manager = WorkManager.getInstance(context)
        if (workId != null) manager.cancelWorkById(workId) else manager.cancelUniqueWork(DOWNLOAD_WORK_NAME)
    }

    override fun enqueue(context: Context, request: LocalModelDownloadState, preset: LocalModelPreset?, workId: UUID) {
        val work = OneTimeWorkRequest.Builder(worker)
            .setId(workId)
            .setInputData(modelDownloadInput(request, preset))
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

internal fun modelDownloadInput(request: LocalModelDownloadState, preset: LocalModelPreset?): Data {
    val validated = requireNotNull(request.sourceUrl)
    return workDataOf(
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
    )
}
