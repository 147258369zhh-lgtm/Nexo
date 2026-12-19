package io.github.mangi.nexo.fork.tasks

/** Process-local binding of WorkManager and proactive notification delivery. */
internal val AutomationEventIngress = AutomationEventRouter(
    dispatcher = AutomationTriggers::signal,
    classify = { context, pkg, title, text, subText, at ->
        ProactiveNotificationClassifier.dispatchAsync(context, pkg, title, text, subText, at)
    },
)

internal fun AutomationEventRouter.resetForTests() = syncActiveTriggerHints(emptyList())
