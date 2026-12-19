package io.github.mangi.nexo.data.repository

import android.content.Context
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal val activeStages = setOf(
    LocalModelDownloadStage.QUEUED,
    LocalModelDownloadStage.DOWNLOADING,
    LocalModelDownloadStage.VERIFYING,
)

internal class LocalModelDownloadStatus {
    private var owner: UUID? = null
    private val mutableDownload = MutableStateFlow(LocalModelDownloadState())
    private val mutableDownloadStatus = MutableStateFlow(LocalModelDownloadState())
    val state = mutableDownload.asStateFlow()
    val status = mutableDownloadStatus.asStateFlow()

    @Synchronized
    private fun publishDownload(state: LocalModelDownloadState) {
        mutableDownload.value = state
        mutableDownloadStatus.value = state.copy(bytesDownloaded = 0, totalBytes = null,
            message = state.message.takeIf { state.stage == LocalModelDownloadStage.FAILED })
    }

    @Synchronized
    fun restore(context: Context) {
        owner = preferences(context).getString("download_owner", null)?.let {
            try {
                UUID.fromString(it)
            } catch (_: IllegalArgumentException) {
                throw LocalModelException("下载任务标识无效")
            }
        }
        publishDownload(readDownloadState(context))
    }

    @Synchronized
    fun begin(context: Context, next: LocalModelDownloadState, work: UUID) {
        owner = work
        writeDownloadState(context, next)
    }

    @Synchronized
    fun reject(context: Context, work: UUID) {
        if (owner == work && state.value.stage == LocalModelDownloadStage.QUEUED) {
            writeDownloadState(context, LocalModelDownloadState())
        }
    }

    @Synchronized
    fun cancel(context: Context, work: LocalModelWork) {
        val current = state.value
        if (current.stage !in activeStages) return
        work.cancel(context, owner)
        writeDownloadState(context, current.copy(
            stage = LocalModelDownloadStage.CANCELLED,
            message = "已取消，临时文件保留，重新开始同一地址可续传",
        ))
    }

    @Synchronized
    fun clear(context: Context) {
        if (state.value.stage !in activeStages) writeDownloadState(context, LocalModelDownloadState())
    }

    @Synchronized
    fun cancelled(work: UUID): Boolean = owner != work || state.value.stage == LocalModelDownloadStage.CANCELLED

    @Synchronized
    fun stale(context: Context): Boolean =
        state.value.stage in activeStages &&
            System.currentTimeMillis() - preferences(context).getLong("download_updated_at", 0L) >= ACTIVE_STATE_GRACE_MS

    @Synchronized
    fun interruptStale(context: Context) {
        if (stale(context)) {
            writeDownloadState(context, state.value.copy(
                stage = LocalModelDownloadStage.FAILED,
                message = "下载任务已中断，重新开始同一地址可续传",
            ))
        }
    }

    @Synchronized
    fun update(context: Context, downloadId: String, work: UUID, next: LocalModelDownloadState): Boolean {
        val current = state.value
        if (current.id != downloadId || current.stage !in activeStages || (owner != null && owner != work)) return false
        // An upgrade may resume an older worker whose preferences predate the WorkRequest id.
        owner = work
        writeDownloadState(context, next)
        return true
    }

    private fun readDownloadState(context: Context): LocalModelDownloadState {
        val p = preferences(context)
        val stage = p.getString("download_stage", null)
            ?.let { raw -> LocalModelDownloadStage.entries.firstOrNull { it.name == raw } }
            ?: return LocalModelDownloadState()
        return LocalModelDownloadState(
            id = p.getString("download_id", null),
            displayName = p.getString("download_name", "").orEmpty(),
            stage = stage,
            bytesDownloaded = p.getLong("download_bytes", 0),
            totalBytes = p.getLong("download_total", -1).takeIf { it > 0 },
            message = p.getString("download_message", null),
            workName = p.getString("download_work", null),
            sourceUrl = p.getString("download_source_url", null),
        )
    }

    private fun writeDownloadState(context: Context, state: LocalModelDownloadState) {
        if (state.stage == null) owner = null
        preferences(context).edit().apply {
            putString("download_owner", owner?.toString())
            if (state.id == null && state.stage == null) {
                // This preference file also stores the editable default download URL. Removing
                // the whole file would silently reset a user's custom mirror after clearing a
                // finished download notice.
                remove("download_stage")
                remove("download_id")
                remove("download_name")
                remove("download_bytes")
                remove("download_total")
                remove("download_message")
                remove("download_work")
                remove("download_source_url")
                remove("download_updated_at")
            } else {
                state.stage?.let { putString("download_stage", it.name) } ?: remove("download_stage")
                state.id?.let { putString("download_id", it) } ?: remove("download_id")
                putString("download_name", state.displayName)
                putLong("download_bytes", state.bytesDownloaded)
                putLong("download_total", state.totalBytes ?: -1)
                state.message?.let { putString("download_message", it) } ?: remove("download_message")
                state.workName?.let { putString("download_work", it) } ?: remove("download_work")
                state.sourceUrl?.let { putString("download_source_url", it) } ?: remove("download_source_url")
                putLong("download_updated_at", System.currentTimeMillis())
            }
        }.apply()
        publishDownload(state)
    }
}
