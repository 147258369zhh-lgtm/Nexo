package io.github.mangi.nexo.agent.runtime

import io.github.zhh_lgtm.nexo.run.RunAdmissionRegistry

/** 请求摄取前占位；同一会话直到终态提交完成都只有一个写入者。 */
class RuntimeRunRegistry<R : RuntimeRunHandle<*>>(private val capacity: Int = MAX_ACTIVE_RUNS) {
    sealed interface Admission<out T> {
        data class Accepted<T>(val run: T, val replacedRuns: List<T> = emptyList()) : Admission<T>
        data class Duplicate<T>(val run: T) : Admission<T>
        data class Rejected(val code: String, val message: String) : Admission<Nothing>
    }

    private val admission = RunAdmissionRegistry<R>(capacity, { it.runId }, { it.conversationId })

    /** Pin the intended run and block only this conversation's admission until the edit settles. */
    fun reserveGoalEdit(conversationId: String, expectedRunId: String?): RunAdmissionRegistry.GoalEditReservation<R> =
        admission.reserveGoalEdit(conversationId) { run ->
            run.runId == expectedRunId && run.request.handoff?.source == AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE
        }

    fun admit(request: AgentRuntimeWire.RunRequest, create: () -> R): Admission<R> = when (val result = admission.admit(
        runId = request.runId,
        conversationId = { checkNotNull(NexoRunMapper.fromLegacy(request).request.sessionId).value },
        sameCommand = { existing, conversationId ->
            val sameCommand = request.operation != AgentRuntimeWire.OP_DIRECT_MEDIA ||
                (existing.request.operation == request.operation &&
                    existing.request.directMediaArguments == request.directMediaArguments && existing.request.handoff == request.handoff)
            sameCommand && existing.conversationId == conversationId && existing.request.handoff?.source == request.handoff?.source
        },
        mayReplace = { previous ->
            val handoff = request.handoff
            val source = handoff?.source
            source != null && source != AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE &&
                source != RuntimeDirectMediaActions.SOURCE &&
                AgentExternalArchivePayload.from(handoff.payload) != null &&
                previous.all { it.request.handoff?.source == source }
        },
        onAccepted = { run, previous -> run.bindPredecessors(previous) },
        create = create,
    )) {
        is RunAdmissionRegistry.Admission.Accepted -> Admission.Accepted(result.run, result.predecessors)
        is RunAdmissionRegistry.Admission.Duplicate -> Admission.Duplicate(result.run)
        is RunAdmissionRegistry.Admission.Rejected -> when (result.reason) {
            RunAdmissionRegistry.Rejection.GOAL_EDIT_IN_PROGRESS ->
                Admission.Rejected("GOAL_EDIT_IN_PROGRESS", "正在保存目标，请保存完成后再运行")
            RunAdmissionRegistry.Rejection.RUN_ID_CONFLICT ->
                Admission.Rejected("RUN_ID_CONFLICT", "运行标识与已有会话不一致，请重新发起任务")
            RunAdmissionRegistry.Rejection.CONVERSATION_BUSY ->
                Admission.Rejected("CONVERSATION_BUSY", "当前会话仍有任务在运行，请等待完成或停止后再试")
            RunAdmissionRegistry.Rejection.CAPACITY_REACHED ->
                Admission.Rejected("RUN_CAPACITY_REACHED", "同时运行的任务已达上限，请等待任务完成后再试")
        }
    }

    fun get(runId: String): R? = admission.get(runId)

    fun all(): List<R> = admission.all()

    /** Hold the admission fence until reconciliation finishes classifying old ledger entries. */
    fun reconcileLedger(reconcile: (Set<io.github.zhh_lgtm.nexo.kernel.api.RunId>) -> Unit) = admission.reconcile { active ->
        reconcile(active.mapTo(hashSetOf(), NexoRunMapper::canonicalRunId))
    }

    fun contains(run: R): Boolean = admission.contains(run)

    fun finish(runId: String, session: RuntimeExecutionSession<*>): R? =
        admission.finish(runId, matches = { it.session === session }, onFinished = { it.signalFinished() })

    // 不持登记锁读取 Session 状态，终态发布回调会反向移除登记。
    fun snapshots(): List<AgentRuntimeWire.ActiveRunSnapshot> = all()
        .filterNot { it.session.isTerminal }
        .map { it.snapshot() }

    companion object {
        const val MAX_ACTIVE_RUNS = 8
    }
}
