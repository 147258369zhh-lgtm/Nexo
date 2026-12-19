package io.github.mangi.nexo.agent.model

import io.github.zhh_lgtm.nexo.kernel.api.RunBudget
import io.github.zhh_lgtm.nexo.run.RunBudgetGuard
import io.github.zhh_lgtm.nexo.run.RunBudgetOwner
import io.github.zhh_lgtm.nexo.run.SoftRunBudgetLimit

typealias AgentRunBudgetGuard = RunBudgetGuard

/** Maps core safety limits to the existing model error contract. */
fun AgentRunBudgetGuard(
    budget: RunBudget,
    initialRound: Int = 1,
    clockNanos: () -> Long = System::nanoTime,
    approveSoftLimit: (SoftRunBudgetLimit) -> Boolean = { false },
    approveHardLimit: (SoftRunBudgetLimit) -> Boolean = { false },
): AgentRunBudgetGuard = RunBudgetGuard(
    budget, { code, message -> AgentModelFailure(code, false, message) }, initialRound,
    clockNanos, approveSoftLimit, approveHardLimit,
)

/** A child exhausting a shared limit stops its parent with the same error. */
fun AgentRunBudgetGuard.beforeChildToolCall(parent: RunBudgetOwner) {
    try { beforeToolCall() }
    catch (failure: AgentModelFailure) { parent.abort(failure); throw failure }
}
