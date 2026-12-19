package io.github.mangi.nexo.data.repository

import java.io.File
import java.io.IOException
import kotlinx.serialization.Serializable

@Serializable
data class LocalModelCatalog(
    val version: Int = 1,
    val models: List<LocalModelRecord> = emptyList(),
)

enum class LocalModelDownloadStage {
    QUEUED,
    DOWNLOADING,
    VERIFYING,
    COMPLETED,
    FAILED,
    CANCELLED,
}

data class LocalModelDownloadState(
    val id: String? = null,
    val displayName: String = "",
    val stage: LocalModelDownloadStage? = null,
    val bytesDownloaded: Long = 0,
    val totalBytes: Long? = null,
    val message: String? = null,
    val workName: String? = null,
    val sourceUrl: String? = null,
) {
    val progress: Float?
        get() {
            val total = totalBytes?.takeIf { it > 0 } ?: return null
            return (bytesDownloaded.toFloat() / total).coerceIn(0f, 1f)
        }
}

data class LocalModelBinding(
    val providerId: String,
    val modelSelectionId: String,
)

data class BuiltinLocalModelDescriptor(
    val record: LocalModelRecord,
    val file: File,
    val settings: LocalModelRuntimeSettings,
)

data class BuiltinMnnModelDescriptor(
    val record: LocalModelRecord,
    val directory: File,
    val settings: LocalModelRuntimeSettings,
)

class LocalModelException(message: String, val retryable: Boolean = false, cause: Throwable? = null) :
    IOException(message, cause)

/** Hard上限：单个模型文件最多 8 GiB，下载、导入与续传都受它约束。 */
const val MAX_LOCAL_MODEL_BYTES = 8L * 1024 * 1024 * 1024
