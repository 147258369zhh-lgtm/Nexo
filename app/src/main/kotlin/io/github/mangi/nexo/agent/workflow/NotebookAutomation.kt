package io.github.mangi.nexo.agent.workflow

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import io.github.mangi.nexo.agent.permission.AgentPermissionPolicy
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.mangi.nexo.fork.tasks.AgentTaskDatabase
import io.github.mangi.nexo.fork.tasks.AgentTaskWorkScheduler
import io.github.mangi.nexo.fork.tasks.AutomationRepository
import io.github.mangi.nexo.fork.tasks.ProactiveProposalRepository
import io.github.mangi.nexo.fork.tasks.emitNotebookReminderProposal

internal val NotebookAutomation = NotebookAutomationScheduler(NotebookAutoWorker::class.java)

internal class NotebookAutoWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result = NotebookAutomation.run(applicationContext, inputData, runAttemptCount) {
        val ctx = applicationContext
        val notes = NotebookRepository(ctx)
        val ai = NotebookAi(ctx, notes)
        NotebookAutoOrganizer(
            notes = notes,
            transcribe = ai::transcribe,
            planAutomatic = { source, folders ->
                val controller = AgentRunController()
                try { ai.planAutomatic(source, folders, controller) } finally { controller.cancel() }
            },
            hasFullAccess = { AgentPermissionPolicy.effectiveMode() == AgentPermissionMode.FULL_ACCESS },
            schedule = { key, quote, time, zone ->
                AutomationRepository(AgentTaskDatabase.get(ctx)).createNotebookReminder(key, quote, time, zone)
            },
            propose = { id, quote, time, zone ->
                ProactiveProposalRepository.forContext(ctx).emitNotebookReminderProposal(id, quote, time, zone)
            },
            refreshNextDeadline = { AgentTaskWorkScheduler.refreshNextDeadline(ctx) },
        )
    }
}
