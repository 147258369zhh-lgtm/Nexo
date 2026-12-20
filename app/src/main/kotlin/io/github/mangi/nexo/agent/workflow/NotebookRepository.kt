package io.github.mangi.nexo.agent.workflow

import io.github.mangi.nexo.storage.NexoCoreDatabase
import android.content.Context
import io.github.mangi.nexo.data.repository.NexoBackupOperations
import io.github.mangi.nexo.fork.meeting.MeetingRepository

internal class NotebookRepository(
    context: Context,
    database: NexoCoreDatabase = NexoCoreDatabase.get(context),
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
}
