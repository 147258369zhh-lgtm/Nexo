package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.model.AgentModelClient
import io.github.mangi.nexo.agent.overlay.AgentOverlayState
import io.github.zhh_lgtm.nexo.run.RunAdmissionRegistry
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred

/** 请求摄取前占位；同一会话直到终态提交完成都只有一个写入者。 */
internal class RuntimeRunRegistry(private val capacity: Int = MAX_ACTIVE_RUNS) {
    sealed interface Admission {
        data class Accepted(val run: Run, val replacedRuns: List<Run> = emptyList()) : Admission
        data class Duplicate(val run: Run) : Admission
        data class Rejected(val code: String, val message: String) : Admission
    }

    class Run(
        initialRequest: AgentRuntimeWire.RunRequest,
        val session: AgentRuntimeSession,
        incoming: AgentRuntimeWire.IncomingRunRequest? = null,
        private val onRequestIngested: () -> Unit = {},
    ) {
        val runId: String get() = session.runId
        val conversationId: String = checkNotNull(NexoRunMapper.fromLegacy(initialRequest).request.sessionId).value
        @Volatile var request: AgentRuntimeWire.RunRequest = initialRequest
            private set
        @Volatile var preparing: Boolean = true
            private set
        @Volatile var guiStatus: GuiControlStatus? = null
        var overlayState: AgentOverlayState = AgentOverlayState.Initial
        var hasExecutedForegroundTool: Boolean = false
        var completedContext: CompletedContext? = null
        internal var predecessors: List<Run> = emptyList()
        private val terminalFuture = CompletableFuture<Unit>()
        private val terminalDeferred = CompletableDeferred<Unit>()
        private val executionClaimed = AtomicBoolean(false)

        // Either the worker or a preflight failure owns the only terminal commit. Cancelling
        // ingestion may settle it early, but can never let its late callback launch a worker.
        fun claimExecution(): Boolean = executionClaimed.compareAndSet(false, true)

        private val ingested = AtomicBoolean(false)
        private var pendingIncoming = incoming
        private val supplementsLock = Any()
        private val supplements = initialRequest.handoff?.let {
            if (it.source == AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE) AgentUiHandoffPayload.from(it.payload).supplements
            else AgentExternalArchivePayload.from(it.payload)?.supplements
        }.orEmpty().toMutableList()
        private var nextSupplementIndex = initialRequest.handoff
            ?.takeIf { it.source == AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE }
            ?.let { AgentUiHandoffPayload.from(it.payload).lastSupplementIndex + 1 }
            ?: ((supplements.maxOfOrNull { it.index } ?: 0) + 1)

        fun prepared(request: AgentRuntimeWire.RunRequest) {
            check(request.runId == runId)
            check(NexoRunMapper.fromLegacy(request).request.sessionId?.value == conversationId)
            this.request = request
            preparing = false
            releaseIncoming()
        }

        /** 外部助手替换自己的请求时，先等已取消前任排空，不能与其工具清理并行写会话。 */
        fun awaitPredecessors() {
            if (predecessors.isEmpty()) return
            val worker = Thread.currentThread()
            val cancellation = session.controller.register(worker::interrupt)
            try {
                predecessors.forEach { previous -> previous.terminalFuture.get() }
            } catch (_: InterruptedException) {
                worker.interrupt()
                throw AgentRunCancelledException()
            } finally {
                cancellation.close()
                predecessors = emptyList()
            }
            session.controller.throwIfCancelled()
        }

        /** 协程版前任排空等待，零阻塞线程。 */
        suspend fun awaitPredecessorsSuspend() {
            if (predecessors.isEmpty()) return
            val currentJob = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]
            val cancellation = session.controller.register { currentJob?.cancel() }
            try {
                predecessors.forEach { previous -> previous.terminalDeferred.await() }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                if (session.controller.isCancelled) throw AgentRunCancelledException()
                throw cancelled
            } finally {
                cancellation.close()
                predecessors = emptyList()
            }
            session.controller.throwIfCancelled()
        }

        internal fun finished() {
            terminalFuture.complete(Unit)
            terminalDeferred.complete(Unit)
        }

        /** Signalled after durable terminal/outbox handling, not when a screen stops observing. */
        internal fun awaitFinished(timeoutMs: Long): Boolean = try {
            terminalFuture.get(timeoutMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
            true
        } catch (_: TimeoutException) {
            false
        }

        fun releaseIncoming() {
            if (!ingested.compareAndSet(false, true)) return
            pendingIncoming?.close()
            pendingIncoming = null
            onRequestIngested()
        }

        fun supplement(
            text: String, queueId: String? = null, sourcePluginIds: Set<String> = emptySet(),
            sourcePluginRequestIds: Set<String> = emptySet(),
        ): AgentEvent.UserSupplementReceived? {
            val prompt = text.trim()
            if (prompt.length !in 1..12_000 || queueId != null && (queueId.isBlank() || queueId.length > 64)) return null
            var previous: AgentUiHandoffPayload.Supplement? = null
            return session.steer(prompt, sourcePluginIds = sourcePluginIds, sourcePluginRequestIds = sourcePluginRequestIds, existing = {
                previous = queueId?.let { id -> supplements.firstOrNull { it.queueId == id } }
                previous?.takeIf { it.text == prompt && it.sourcePluginIds == sourcePluginIds &&
                    it.sourcePluginRequestIds == sourcePluginRequestIds }
                    ?.let { AgentEvent.UserSupplementReceived(it.index, it.text, it.queueId) }
            }, canAdmit = { previous == null && supplements.size < 200 }) {
                synchronized(supplementsLock) {
                    val supplement = AgentUiHandoffPayload.Supplement(
                        index = nextSupplementIndex++,
                        text = prompt,
                        createdAt = System.currentTimeMillis(),
                        queueId = queueId,
                        sourcePluginIds = sourcePluginIds,
                        sourcePluginRequestIds = sourcePluginRequestIds,
                    )
                    supplements += supplement
                    AgentEvent.UserSupplementReceived(supplement.index, supplement.text, queueId)
                }
            }
        }

        fun snapshotRequest(original: AgentRuntimeWire.RunRequest = this.request): AgentRuntimeWire.RunRequest {
            val request = if (session.controller.isOnDeviceOnly) original.copy(onDeviceOnly = true) else original
            if (request.operation == AgentRuntimeWire.OP_DIRECT_MEDIA) return request.copy(directMediaArguments = null)
            val handoff = request.handoff ?: return request
            val snapshot = synchronized(supplementsLock) { supplements.toList() }
            if (snapshot.isEmpty() && !(request.onDeviceOnly && handoff.source == AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE)) return request
            if (handoff.source != AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE) {
                val payload = AgentExternalArchivePayload.from(handoff.payload) ?: return request
                return request.copy(handoff = handoff.copy(payload = payload.copy(supplements = snapshot).toJson()))
            }
            val payload = AgentUiHandoffPayload.from(handoff.payload)
            return request.copy(handoff = handoff.copy(
                payload = payload.copy(supplements = snapshot, onDeviceOnly = if (request.onDeviceOnly) true else payload.onDeviceOnly).toJson(),
            ))
        }

        fun snapshot(): AgentRuntimeWire.ActiveRunSnapshot = AgentRuntimeWire.ActiveRunSnapshot(
            runId = runId,
            conversationId = conversationId,
            operation = request.operation,
            handoffSource = request.handoff?.source.orEmpty(),
            hostStatesJson = session.controller.hostsJson(),
            phase = when {
                session.isCommitting -> AgentRuntimeWire.RunPhase.Committing
                preparing -> AgentRuntimeWire.RunPhase.Preparing
                session.controller.waitingForApproval -> AgentRuntimeWire.RunPhase.WaitingForAuthorization
                session.controller.isPaused -> AgentRuntimeWire.RunPhase.Paused
                session.controller.waitingForUser -> AgentRuntimeWire.RunPhase.WaitingForInput
                guiStatus == GuiControlStatus.Waiting -> AgentRuntimeWire.RunPhase.WaitingForGui
                else -> AgentRuntimeWire.RunPhase.Running
            },
        )
    }

    data class CompletedContext(
        val request: AgentRuntimeWire.RunRequest,
        val response: io.github.mangi.nexo.agent.model.AgentModelResponse.Text,
    )

    private val admission = RunAdmissionRegistry(capacity, Run::runId, Run::conversationId)

    /** Pin the intended run and block only this conversation's admission until the edit settles. */
    fun reserveGoalEdit(conversationId: String, expectedRunId: String?): RunAdmissionRegistry.GoalEditReservation<Run> =
        admission.reserveGoalEdit(conversationId) { run ->
            run.runId == expectedRunId && run.request.handoff?.source == AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE
        }

    fun admit(request: AgentRuntimeWire.RunRequest, create: () -> Run): Admission = when (val result = admission.admit(
        runId = request.runId,
        conversationId = { checkNotNull(NexoRunMapper.fromLegacy(request).request.sessionId).value },
        sameCommand = { existing, conversationId ->
            val sameCommand = request.operation != AgentRuntimeWire.OP_DIRECT_MEDIA ||
                (existing.request.operation == request.operation &&
                    existing.request.directMediaArguments == request.directMediaArguments && existing.request.handoff == request.handoff)
            sameCommand && existing.conversationId == conversationId && existing.request.handoff?.source == request.handoff?.source
        },
        mayReplace = { previous ->
            val source = request.handoff?.source
            source != null && source != AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE &&
                source != RuntimeDirectMediaActions.SOURCE &&
                AgentExternalArchivePayload.from(request.handoff.payload) != null &&
                previous.all { it.request.handoff?.source == source }
        },
        onAccepted = { run, previous -> run.predecessors = previous },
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

    fun get(runId: String): Run? = admission.get(runId)

    fun all(): List<Run> = admission.all()

    /** Hold the admission fence until reconciliation finishes classifying old ledger entries. */
    fun reconcileLedger(reconcile: (Set<io.github.zhh_lgtm.nexo.kernel.api.RunId>) -> Unit) = admission.reconcile { active ->
        reconcile(active.mapTo(hashSetOf(), NexoRunMapper::canonicalRunId))
    }

    fun contains(run: Run): Boolean = admission.contains(run)

    fun finish(runId: String, session: AgentRuntimeSession): Run? =
        admission.finish(runId, matches = { it.session === session }, onFinished = Run::finished)

    // 不持登记锁读取 Session 状态，终态发布回调会反向移除登记。
    fun snapshots(): List<AgentRuntimeWire.ActiveRunSnapshot> = all()
        .filterNot { it.session.isTerminal }
        .map(Run::snapshot)

    companion object {
        const val MAX_ACTIVE_RUNS = 8
    }
}
