package io.github.mangi.nexo.fork.tasks

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

internal val AgentTaskWorkScheduler = TaskWorkScheduler(
    worker = AgentTaskWorker::class.java,
    deadlineWorker = AgentTaskDeadlineWorker::class.java,
    storage = ::openAutomationStore,
    wakeup = TaskWakeupLadder,
    alarm = ExactTaskAlarm,
)

internal open class AutomationDeadlineReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        ExactTaskAlarm.deliver(context, intent, AgentTaskWorkScheduler, ::goAsync)
    }
}
