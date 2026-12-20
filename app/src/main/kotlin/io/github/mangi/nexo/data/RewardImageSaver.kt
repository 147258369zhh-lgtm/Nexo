package io.github.mangi.nexo.data

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import androidx.annotation.RawRes
import io.github.mangi.nexo.data.repository.GeneratedFilesArchive
import io.github.mangi.nexo.data.repository.CustomExportArtifacts
import io.github.mangi.nexo.core.StoragePressure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import io.github.mangi.nexo.data.repository.GeneratedFilesArchiveSettingsStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Copies the original bundled image without decoding or recompressing it. */
internal object RewardImageSaver {
    suspend fun save(context: Context, @RawRes resourceId: Int, fileName: String, mimeType: String): Uri =
        withContext(Dispatchers.IO) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Images.Media.MIME_TYPE, mimeType)
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/Nexo")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            StoragePressure.beforeWrite(context.filesDir)
            val uri = checkNotNull(resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)) {
                "Unable to create image"
            }
            var artifactId: String? = null
            try {
                context.resources.openRawResource(resourceId).use { input ->
                    checkNotNull(resolver.openOutputStream(uri)).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                        }
                    }
                }
                check(resolver.update(uri, ContentValues().apply {
                    put(MediaStore.Images.Media.IS_PENDING, 0)
                }, null, null) == 1) { "Unable to publish image" }
                currentCoroutineContext().ensureActive()
                artifactId = CustomExportArtifacts.record(context, uri.toString(), fileName,
                    "reward-export", "content", mimeType, null)
                try {
                    val settings = GeneratedFilesArchiveSettingsStore.read(context)
                    if (settings.enabled && settings.configured && settings.syncRewards) {
                        GeneratedFilesArchive.publishCustomFile(
                            context = context,
                            category = "reward",
                            subFolder = null,
                            fileName = fileName,
                        ) { context.resources.openRawResource(resourceId) }?.also {
                            CustomExportArtifacts.markExported(context, checkNotNull(artifactId))
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    io.github.mangi.nexo.core.AndroidAgentLogger.warn(
                        "Reward archive failed: type=${failure.javaClass.simpleName}",
                    )
                }
                uri
            } catch (error: Throwable) {
                if (artifactId == null) runCatching { resolver.delete(uri, null, null) }
                throw error
            }
        }
}
