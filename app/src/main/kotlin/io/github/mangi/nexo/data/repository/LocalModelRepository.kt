package io.github.mangi.nexo.data.repository

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.pm.ServiceInfo
import androidx.core.app.NotificationCompat
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.control.NexoSettingsControlPlane
import io.github.mangi.nexo.agent.voice.LocalSpeechKind
import io.github.mangi.nexo.agent.voice.SpeechModelPackage
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.ProviderSetting
import java.io.File
import java.io.InputStream
import org.json.JSONObject

internal object LocalModelRepository : LocalModelStore(
    LocalProviderStorage, AndroidModelArchives, AndroidModelWork(LocalModelDownloadWorker::class.java),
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

internal class LocalModelDownloadWorker(
    context: Context,
    parameters: WorkerParameters,
) : ModelDownloadWorker(context, parameters, LocalModelRepository, AndroidAgentLogger) {
    override fun createForegroundInfo(name: String, progress: Float?): ForegroundInfo {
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
    }
}
