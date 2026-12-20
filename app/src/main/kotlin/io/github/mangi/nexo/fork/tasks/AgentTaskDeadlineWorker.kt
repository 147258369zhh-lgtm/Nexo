package io.github.mangi.nexo.fork.tasks

import android.content.Context
import androidx.work.WorkerParameters

/** A short, idempotent wake-up. Deadline replacement never cancels the execution worker. */
internal class AgentTaskDeadlineWorker(context: Context, parameters: WorkerParameters) : TaskDeadlineWorker(
    context, parameters, AgentTaskWorkScheduler, ::openAutomationStore,
)
