package io.github.mangi.nexo.fork.tasks

import android.content.Context
import java.time.ZoneId

/** Host-only wiring. Preview never receives the live workflow executor. */
internal fun AutomationDryRunEngine(
    context: Context,
    stateProvider: suspend (AutomationCondition) -> AutomationState = { condition ->
        AutomationTriggers.conditionState(context.applicationContext, condition)
    },
    stepExecutor: DeterministicStepExecutor = DeterministicStepExecutor(context.applicationContext),
    wakeupProbes: WakeupProbes = TaskWakeupLadder.defaultProbes(context.applicationContext),
    clock: () -> Long = System::currentTimeMillis,
    zoneId: ZoneId = ZoneId.systemDefault(),
): AutomationDryRunEngine = AutomationDryRunEngine(
    stateProvider = stateProvider,
    evaluatePolicy = stepExecutor::evaluatePolicy,
    executeReadOnly = stepExecutor::executeReadOnly,
    wakeupPlan = { now -> TaskWakeupLadder.resolve(context.applicationContext, wakeupProbes, now) },
    clock = clock,
    zoneId = zoneId,
)
