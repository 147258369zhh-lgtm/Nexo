package io.github.mangi.nexo.agent.runtime

import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred

/** A live run owns one input envelope, its steering receipts and its predecessor barrier. */
open class RuntimeRunHandle<S : RuntimeExecutionSession<*>> protected constructor(
    initialRequest: AgentRuntimeWire.RunRequest,
    val session: S,
    incoming: AgentRuntimeWire.IncomingRunRequest?,
    private val onRequestIngested: () -> Unit,
) {
    val runId: String get() = session.runId
    val conversationId: String = checkNotNull(NexoRunMapper.fromLegacy(initialRequest).request.sessionId).value
    @Volatile var request: AgentRuntimeWire.RunRequest = initialRequest
        private set
    @Volatile var preparing: Boolean = true
        private set
    @Volatile var guiStatus: GuiControlStatus? = null
    private var predecessors: List<RuntimeRunHandle<*>> = emptyList()

    internal fun bindPredecessors(previous: List<RuntimeRunHandle<*>>) {
        predecessors = previous
    }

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

    internal fun signalFinished() {
        terminalFuture.complete(Unit)
        terminalDeferred.complete(Unit)
    }

    /** Signalled after durable terminal/outbox handling, not when a screen stops observing. */
    fun awaitFinished(timeoutMs: Long): Boolean = try {
        terminalFuture.get(timeoutMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
        true
    } catch (_: TimeoutException) {
        false
    }

    fun releaseIncoming() {
        if (!ingested.compareAndSet(false, true)) return
        val pending = pendingIncoming
        pendingIncoming = null
        try { pending?.close() } finally { onRequestIngested() }
    }

    fun supplement(
        text: String, queueId: String? = null, sourcePluginIds: Set<String> = emptySet(),
        sourcePluginRequestIds: Set<String> = emptySet(),
    ): AgentEvent.UserSupplementReceived? {
        val prompt = text.trim()
        if (prompt.length !in 1..12_000 || queueId != null && (queueId.isBlank() || queueId.length > 64)) return null
        // Hold the same immutable provenance for admission, duplicate matching and later archives.
        val plugins = sourcePluginIds.toSet()
        val requests = sourcePluginRequestIds.toSet()
        var previous: AgentUiHandoffPayload.Supplement? = null
        return session.steer(prompt, sourcePluginIds = plugins, sourcePluginRequestIds = requests, existing = {
            previous = queueId?.let { id -> supplements.firstOrNull { it.queueId == id } }
            previous?.takeIf { it.text == prompt && it.sourcePluginIds == plugins &&
                it.sourcePluginRequestIds == requests }
                ?.let { AgentEvent.UserSupplementReceived(it.index, it.text, it.queueId) }
        }, canAdmit = { previous == null && supplements.size < 200 }) {
            synchronized(supplementsLock) {
                val supplement = AgentUiHandoffPayload.Supplement(
                    index = nextSupplementIndex++,
                    text = prompt,
                    createdAt = System.currentTimeMillis(),
                    queueId = queueId,
                    sourcePluginIds = plugins,
                    sourcePluginRequestIds = requests,
                )
                supplements += supplement
                AgentEvent.UserSupplementReceived(supplement.index, supplement.text, queueId)
            }
        }
    }

    fun snapshotRequest(original: AgentRuntimeWire.RunRequest = this.request): AgentRuntimeWire.RunRequest {
        check(original.runId == runId) { "RUN_SNAPSHOT_OWNER_MISMATCH" }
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
