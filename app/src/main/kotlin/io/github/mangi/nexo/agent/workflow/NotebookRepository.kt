package io.github.mangi.nexo.agent.workflow

import android.content.Context
import io.github.mangi.nexo.data.repository.NexoBackupOperations
import io.github.mangi.nexo.fork.meeting.MeetingRepository
import java.io.File

internal class NotebookRepository(
    context: Context,
    database: NotebookDatabase = NotebookDatabase.get(context),
    clock: () -> Long = System::currentTimeMillis,
) : NotebookStore(context, database, database.notebook(), clock) {
    private val app = context.applicationContext

    override suspend fun <T> withBackupLock(block: suspend () -> T): T =
        NexoBackupOperations.exclusive(block = block)

    override suspend fun meetingOrigin(room: String, text: String): Boolean? =
        MeetingRepository.notebookOnDeviceOnly(app, room, text)

    override suspend fun onSaved(id: String) {
        NotebookAutomation.onSaved(app, id)
    }

    override fun repairRecording(file: File) = repairNotebookRecording(file)

    suspend fun saveComposerRecording(pcm: ByteArray): NotepadEntry {
        require(pcm.isNotEmpty() && pcm.size % 2 == 0 && pcm.size <= NOTEBOOK_MAX_PCM_BYTES) { "没有可保存的录音" }
        return createRecording { file -> NotebookWavWriter(file).use { it.append(pcm) } }
    }
}
