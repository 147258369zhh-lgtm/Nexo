package io.github.mangi.nexo.fork.tasks

internal val ProactiveGeofenceHelper = AutomationGeofences(
    receiver = AutomationSystemReceiver::class.java,
    storage = ::openAutomationStore,
    dispatch = AgentTaskWorkScheduler::signal,
)
