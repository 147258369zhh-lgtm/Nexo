package io.github.mangi.nexo.fork.meeting

import android.content.Context
import io.github.mangi.nexo.agent.artifact.NexoArtifactBus
import io.github.mangi.nexo.agent.terminal.TerminalPrivateStorage
import io.github.mangi.nexo.fork.tasks.AgentTaskDatabase
import io.github.mangi.nexo.fork.tasks.AgentTaskWorkScheduler
import io.github.mangi.nexo.fork.tasks.AutomationRepository
import io.github.zhh_lgtm.nexo.kernel.api.ArtifactBus
import java.io.File

internal fun MeetingOutcomeHandoffService(
    context: Context,
    artifactBus: ArtifactBus = NexoArtifactBus.shared,
    workspaceRootProvider: () -> File = {
        TerminalPrivateStorage.workspace(context.applicationContext.filesDir)
    },
    scheduleRefresher: suspend (Context) -> Unit = { ctx ->
        runCatching { AgentTaskWorkScheduler.refreshNextDeadline(ctx) }
    },
    clock: () -> Long = System::currentTimeMillis,
): MeetingOutcomeHandoffService = MeetingOutcomeHandoffService(
    context = context,
    meetings = MeetingRepository,
    automation = { AutomationRepository(AgentTaskDatabase.get(it)) },
    artifactBus = artifactBus,
    workspaceRootProvider = workspaceRootProvider,
    scheduleRefresher = scheduleRefresher,
    clock = clock,
)
