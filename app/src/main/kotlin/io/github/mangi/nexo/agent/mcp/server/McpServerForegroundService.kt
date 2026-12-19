package io.github.mangi.nexo.agent.mcp.server

import io.github.mangi.nexo.BuildConfig
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.workflow.NotebookRepository
import io.github.mangi.nexo.agent.workflow.NotepadEntry

internal val McpServerHost = LocalMcpHost(McpServerForegroundService::class.java)

internal class McpServerForegroundService : LocalMcpService() {
    override val host = McpServerHost
    override val notificationIcon = R.drawable.ic_notification
    override val versionName = BuildConfig.VERSION_NAME

    override suspend fun saveNote(entry: NotepadEntry) {
        NotebookRepository(applicationContext).save(entry)
    }
}
