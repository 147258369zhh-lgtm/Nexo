package io.github.mangi.nexo.agent.runtime

import android.content.Context
import android.os.Bundle
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import io.github.mangi.nexo.core.AgentLogger
import io.github.mangi.nexo.core.safeLogType
import io.github.zhh_lgtm.nexo.kernel.api.NexoProduct
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 入口进程侧的 Runtime 客户端。
 * 提供协程原生 `*Suspend` 方法（基于 [AgentRuntimeConnection] + [CompletableDeferred]）
 * 与无 `CountDownLatch` 的兼容同步方法（基于 [CompletableFuture]），零 `runBlocking`。
 */
class AgentRuntimeClient(
    private val context: Context,
    private val logger: AgentLogger,
    private val connection: AgentRuntimeConnection = sharedConnection,
) {
    sealed interface AttachOutcome {
        data class Completed(val result: AgentRuntimeWire.RunResult) : AttachOutcome
        data object NotActive : AttachOutcome
        data object Unavailable : AttachOutcome
    }

    sealed interface ActiveRunQuery {
        data class Known(val runId: String?) : ActiveRunQuery
        data object Unavailable : ActiveRunQuery
    }

    sealed interface ActiveRunsQuery {
        data class Known(val runs: List<AgentRuntimeWire.ActiveRunSnapshot>) : ActiveRunsQuery {
            val runIds: Set<String> get() = runs.mapTo(linkedSetOf()) { it.runId }
        }
        data object Unavailable : ActiveRunsQuery
    }

    sealed interface CompletedRunsQuery {
        data class Known(val runs: List<AgentRuntimeWire.CompletedRun>) : CompletedRunsQuery
        data object Unavailable : CompletedRunsQuery
    }

    enum class SupplementOutcome { ACCEPTED, NOT_ACCEPTING, UNAVAILABLE }

    suspend fun runSuspend(
        request: AgentRuntimeWire.RunRequest,
        onEvent: (AgentEvent) -> Unit,
        controller: RunLifecycle? = null,
    ): AgentRuntimeWire.RunResult {
        val resultSignal = CompletableDeferred<Unit>()
        val resultRef = AgentResultMailbox()
        val preparedImagesRef = AtomicReference<AgentRuntimeImageTransfer.PreparedImages?>()
        val clientMessenger = Messenger(RuntimeClientHandler(
            onEvent = onEvent,
            onResult = { result -> resultRef.set(result); resultSignal.complete(Unit) },
            onRequestIngested = { preparedImagesRef.getAndSet(null)?.close() },
        ))
        var lease: AgentRuntimeConnection.Lease? = null
        var startRequested = false
        var cancellation: AutoCloseable? = null
        val deathRecipient = IBinder.DeathRecipient { resultSignal.complete(Unit) }
        try {
            controller?.throwIfStopped()
            val caller = currentCoroutineContext()
            val connected = connection.acquireSuspend(context, logger) ?: return bindFailedResult(request)
            lease = connected
            caller.ensureActive()
            val serviceMessenger = connected.messenger
            connected.binder.linkToDeath(deathRecipient, 0)
            val msg = Message.obtain(null, AgentRuntimeWire.MSG_START_RUN)
            msg.replyTo = clientMessenger
            val preparedImages = AgentRuntimeImageTransfer.prepare(context, request.images)
            preparedImagesRef.set(preparedImages)
            msg.data = AgentRuntimeWire.toBundle(request, preparedImages.images, context.cacheDir)
            AgentWireText.send(serviceMessenger, msg) {
                controller?.throwIfStopped()
                // Preparation is synchronous. Recheck here so AgentWireText still closes the payload.
                caller.ensureActive()
                startRequested = true
            }
            cancellation = controller?.register {
                runCatching {
                    serviceMessenger.send(Message.obtain(null, AgentRuntimeWire.MSG_CANCEL).apply {
                        data = AgentRuntimeWire.ackBundle(request.runId)
                    })
                }
            }
            var missingActiveChecks = 0
            while (withTimeoutOrNull(RESULT_RECONCILE_SECONDS * 1_000L) { resultSignal.await() } == null) {
                recoverCompletedResultSuspend(serviceMessenger, request)?.let { return it }
                val active = queryActiveRunsSuspend()
                if (active is ActiveRunsQuery.Known && request.runId !in active.runIds) {
                    missingActiveChecks += 1
                    if (missingActiveChecks >= 2) {
                        recoverCompletedResultSuspend(serviceMessenger, request)?.let { return it }
                        return disconnectedResult(request)
                    }
                } else {
                    missingActiveChecks = 0
                }
            }
            val delivered = resultRef.get()?.let(AgentRuntimeWire::runResultFromBundle)
            if (delivered != null && delivered.contextSnapshotRef.isBlank() && delivered.failureCode != "RUN_ALREADY_TERMINAL") {
                return delivered
            }
            return recoverCompletedResultSuspend(serviceMessenger, request) ?: delivered ?: disconnectedResult(request)
        } catch (cancelled: CancellationException) {
            if (startRequested) runCatching {
                lease?.messenger?.send(Message.obtain(null, AgentRuntimeWire.MSG_CANCEL).apply {
                    data = AgentRuntimeWire.ackBundle(request.runId)
                })
            }
            throw cancelled
        } catch (throwable: Throwable) {
            logger.warn("Agent runtime start request failed: type=${throwable.safeLogType()}")
            if (startRequested) recoverCompletedResultSuspend(lease?.messenger, request)?.let { return it }
            return sendFailedResult(request, startRequested, throwable)
        } finally {
            cancellation?.close()
            resultRef.close()
            preparedImagesRef.getAndSet(null)?.close()
            runCatching { lease?.binder?.unlinkToDeath(deathRecipient, 0) }
            lease?.close()
        }
    }

    /** Hold the ordinary runtime binding until recovery has finished admission. */
    suspend fun withBoundRuntime(action: suspend (IBinder) -> Boolean): Boolean =
        withSuspendMessenger(false) { service -> action(service.binder) }

    suspend fun sendApprovalDecisionSuspend(payload: AgentRuntimeWire.ApprovalDecisionPayload): Boolean {
        val response = CompletableDeferred<Boolean>()
        val reply = Messenger(RuntimeControlHandler(AgentRuntimeWire.MSG_APPROVAL_DECISION_RESPONSE) { data ->
            if (AgentRuntimeWire.runIdFromBundle(data) == payload.runId) {
                response.complete(data.getBoolean("accepted", false))
            }
        })
        return withSuspendMessenger(false) { service ->
            service.send(Message.obtain(null, AgentRuntimeWire.MSG_APPROVAL_DECISION).apply {
                replyTo = reply
                data = AgentRuntimeWire.approvalDecisionToBundle(payload)
            })
            withTimeoutOrNull(RESPONSE_TIMEOUT_SECONDS * 1_000L) { response.await() } ?: false
        }
    }

    suspend fun cancelRunSuspend(runId: String): Boolean {
        if (runId.isBlank()) return false
        return withSuspendMessenger(false) { service ->
            service.send(Message.obtain(null, AgentRuntimeWire.MSG_CANCEL).apply {
                data = AgentRuntimeWire.ackBundle(runId)
            })
            true
        }
    }

    suspend fun controlRunSuspend(runId: String, command: String): Boolean {
        if (runId.isBlank() || command !in setOf("pause", "resume")) return false
        val response = CompletableDeferred<Boolean>()
        val reply = Messenger(RuntimeControlHandler(AgentRuntimeWire.MSG_RUN_CONTROL_RESPONSE) { data ->
            if (AgentRuntimeWire.runIdFromBundle(data) == runId) {
                response.complete(data.getBoolean("accepted", false))
            }
        })
        return withSuspendMessenger(false) { service ->
            service.send(Message.obtain(null, AgentRuntimeWire.MSG_RUN_CONTROL).apply {
                replyTo = reply
                data = AgentRuntimeWire.ackBundle(runId).apply { putString("command", command) }
            })
            withTimeoutOrNull(RESPONSE_TIMEOUT_SECONDS * 1_000L) { response.await() } ?: false
        }
    }

    suspend fun supplementSuspend(
        runId: String, text: String, queueId: String? = null,
        sourcePluginIds: Set<String> = emptySet(), sourcePluginRequestIds: Set<String> = emptySet(),
    ): SupplementOutcome {
        if (runId.isBlank() || text.trim().length !in 1..12_000) return SupplementOutcome.NOT_ACCEPTING
        val received = CompletableDeferred<Boolean>()
        val reply = Messenger(RuntimeControlHandler(AgentRuntimeWire.MSG_SUPPLEMENT_RESPONSE) { data ->
            if (AgentRuntimeWire.runIdFromBundle(data) == runId) {
                received.complete(data.getBoolean("accepted", false))
            }
        })
        return withSuspendMessenger(SupplementOutcome.UNAVAILABLE) { service ->
            service.send(Message.obtain(null, AgentRuntimeWire.MSG_SUPPLEMENT).apply {
                replyTo = reply
                data = supplementBundle(runId, text, queueId, sourcePluginIds, sourcePluginRequestIds)
            })
            when (withTimeoutOrNull(RESPONSE_TIMEOUT_SECONDS * 1_000L) { received.await() }) {
                null -> SupplementOutcome.UNAVAILABLE
                true -> SupplementOutcome.ACCEPTED
                false -> SupplementOutcome.NOT_ACCEPTING
            }
        }
    }

    suspend fun queryActiveRunsSuspend(): ActiveRunsQuery {
        val response = CompletableDeferred<ActiveRunsQuery>()
        val clientMessenger = Messenger(RuntimeActiveRunsHandler { response.complete(it) })
        return withSuspendMessenger<ActiveRunsQuery>(ActiveRunsQuery.Unavailable) { service ->
            service.send(Message.obtain(null, AgentRuntimeWire.MSG_QUERY_ACTIVE_RUNS).apply { replyTo = clientMessenger })
            withTimeoutOrNull(RESPONSE_TIMEOUT_SECONDS * 1_000L) { response.await() }
                ?: ActiveRunsQuery.Unavailable
        }
    }

    fun run(request: AgentRuntimeWire.RunRequest, onEvent: (AgentEvent) -> Unit): AgentRuntimeWire.RunResult =
        run(request, onEvent, controller = null)

    fun run(
        request: AgentRuntimeWire.RunRequest,
        onEvent: (AgentEvent) -> Unit,
        controller: RunLifecycle?,
    ): AgentRuntimeWire.RunResult = runWithDelivery(request, onEvent, controller).result

    /** Local transport failures do not prove that the service has a terminal result to consume. */
    internal class Delivery(val result: AgentRuntimeWire.RunResult, private val fromService: Boolean) {
        fun canAcknowledgeModelTask(runId: String): Boolean = fromService &&
            runId.isNotBlank() && result.runId == runId && result.operation == AgentRuntimeWire.OP_MODEL_TASK &&
            result.contextSnapshotRef.isBlank() && result.pause == null &&
            result.failureCode !in admissionFailures

        private companion object {
            val admissionFailures = setOf(
                "RUN_ALREADY_TERMINAL", "RUN_RECOVERY_REQUIRED", "RUN_ID_CONFLICT", "RUN_INPUT_REQUIRED",
                "BACKUP_IN_PROGRESS", "DATA_RESTORE_PENDING", "RUN_METADATA_MISMATCH", "GOAL_EDIT_IN_PROGRESS",
                "CONVERSATION_BUSY", "RUN_CAPACITY_REACHED",
            )
        }
    }

    internal fun runWithDelivery(
        request: AgentRuntimeWire.RunRequest,
        onEvent: (AgentEvent) -> Unit,
        controller: RunLifecycle?,
    ): Delivery {
        val resultSignal = CompletableFuture<Unit>()
        val resultRef = AgentResultMailbox()
        val preparedImagesRef = AtomicReference<AgentRuntimeImageTransfer.PreparedImages?>()
        val clientMessenger = Messenger(RuntimeClientHandler(
            onEvent = onEvent,
            onResult = { result -> resultRef.set(result); resultSignal.complete(Unit) },
            onRequestIngested = { preparedImagesRef.getAndSet(null)?.close() },
        ))
        var lease: AgentRuntimeConnection.Lease? = null
        var startRequested = false
        var cancellation: AutoCloseable? = null
        val deathRecipient = IBinder.DeathRecipient { resultSignal.complete(Unit) }
        try {
            controller?.throwIfStopped()
            val connected = connection.acquire(context, logger) ?: return Delivery(bindFailedResult(request), false)
            lease = connected
            val serviceMessenger = connected.messenger
            connected.binder.linkToDeath(deathRecipient, 0)
            val msg = Message.obtain(null, AgentRuntimeWire.MSG_START_RUN)
            msg.replyTo = clientMessenger
            val preparedImages = AgentRuntimeImageTransfer.prepare(context, request.images)
            preparedImagesRef.set(preparedImages)
            msg.data = AgentRuntimeWire.toBundle(request, preparedImages.images, context.cacheDir)
            AgentWireText.send(serviceMessenger, msg) {
                controller?.throwIfStopped()
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                startRequested = true
            }
            cancellation = controller?.register {
                runCatching {
                    serviceMessenger.send(Message.obtain(null, AgentRuntimeWire.MSG_CANCEL).apply {
                        data = AgentRuntimeWire.ackBundle(request.runId)
                    })
                }
            }
            while (!awaitFuture(resultSignal, RESULT_RECONCILE_SECONDS, TimeUnit.SECONDS)) {
                recoverCompletedResultViaService(serviceMessenger, request)?.let { return Delivery(it, true) }
            }
            val delivered = resultRef.get()?.let(AgentRuntimeWire::runResultFromBundle)
            if (delivered != null && delivered.contextSnapshotRef.isBlank() && delivered.failureCode != "RUN_ALREADY_TERMINAL") {
                return Delivery(delivered, true)
            }
            val resolved = recoverCompletedResultViaService(serviceMessenger, request) ?: delivered
            return if (resolved != null) Delivery(resolved, true) else Delivery(disconnectedResult(request), false)
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            if (startRequested) runCatching {
                lease?.messenger?.send(Message.obtain(null, AgentRuntimeWire.MSG_CANCEL).apply {
                    data = AgentRuntimeWire.ackBundle(request.runId)
                })
            }
            return Delivery(AgentRuntimeWire.RunResult(
                request.runId, false, "", "Agent Runtime 等待被中断",
                contextSnapshotRef = if (startRequested) request.runId else "",
                operation = request.operation, rewriteTargetMessageId = request.rewriteTargetMessageId,
            ), false)
        } catch (throwable: Throwable) {
            logger.warn("Agent runtime start request failed: type=${throwable.safeLogType()}")
            if (startRequested) lease?.messenger?.let { recoverCompletedResultViaService(it, request) }?.let { return Delivery(it, true) }
            return Delivery(sendFailedResult(request, startRequested, throwable), false)
        } finally {
            cancellation?.close()
            resultRef.close()
            preparedImagesRef.getAndSet(null)?.close()
            runCatching { lease?.binder?.unlinkToDeath(deathRecipient, 0) }
            lease?.close()
        }
    }

    private suspend fun recoverCompletedResultSuspend(
        service: Messenger?,
        request: AgentRuntimeWire.RunRequest,
    ): AgentRuntimeWire.RunResult? {
        val handoff = request.handoff ?: return null
        val probe = AgentRuntimeWire.CompletedRun(
            handoff = handoff,
            result = AgentRuntimeWire.RunResult(request.runId, false, "", operation = request.operation),
            createdAt = 0L,
        )
        val viaExisting = service?.let { active ->
            try {
                readCompletedResultSuspend(active, probe)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                logger.warn("Runtime recovery retry: type=${failure.safeLogType()}")
                null
            }
        }
        val recovered = viaExisting ?: withSuspendMessenger(null) { fresh ->
            readCompletedResultSuspend(fresh, probe)
        }
        return recovered?.takeIf {
            it.runId == request.runId && it.operation == request.operation && it.contextSnapshotRef.isBlank()
        }
    }

    private suspend fun readCompletedResultSuspend(
        service: Messenger,
        completed: AgentRuntimeWire.CompletedRun,
    ): AgentRuntimeWire.RunResult? = AgentResultMailbox().use { mailbox ->
        val received = CompletableDeferred<Unit>()
        val receiver = Messenger(RuntimeClientHandler(onEvent = {}, onResult = {
            mailbox.set(it)
            received.complete(Unit)
        }, onRequestIngested = {}))
        withContext(Dispatchers.IO) { sendResultRead(service, receiver, completed) }
        if (withTimeoutOrNull(RESPONSE_TIMEOUT_SECONDS * 1_000L) { received.await() } == null) return@use null
        val bundle = mailbox.get() ?: return@use null
        AgentRuntimeWire.runResultFromBundle(bundle).takeIf {
            it.runId == completed.result.runId && it.contextSnapshotRef.isBlank()
        }
    }

    private fun recoverCompletedResultViaService(
        service: Messenger,
        request: AgentRuntimeWire.RunRequest,
    ): AgentRuntimeWire.RunResult? {
        val handoff = request.handoff ?: return null
        val probe = AgentRuntimeWire.CompletedRun(
            handoff = handoff,
            result = AgentRuntimeWire.RunResult(request.runId, false, "", operation = request.operation),
            createdAt = 0L,
        )
        return try {
            readCompletedResult(service, probe)?.takeIf { it.operation == request.operation }
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        } catch (failure: Exception) {
            logger.warn("Runtime recovery retry: type=${failure.safeLogType()}")
            null
        }
    }

    fun cancelRun(runId: String) {
        if (runId.isBlank()) return
        withRuntimeMessenger(Unit) { serviceMessenger ->
            serviceMessenger.send(Message.obtain(null, AgentRuntimeWire.MSG_CANCEL).apply {
                data = AgentRuntimeWire.ackBundle(runId)
            })
        }
    }

    fun saveOwnerGoal(conversationId: String, expectedRunId: String?, edit: io.github.mangi.nexo.agent.workflow.OwnerGoalEdit) {
        val requestId = java.util.UUID.randomUUID().toString()
        val response = CompletableFuture<String?>()
        val target = Messenger(RuntimeControlHandler(AgentRuntimeWire.MSG_SAVE_OWNER_GOAL_RESPONSE) { data ->
            if (data.getString(RuntimeGoalEditCommand.REQUEST_ID) == requestId) {
                response.complete(data.getString(RuntimeGoalEditCommand.ERROR))
            }
        })
        val error = withRuntimeMessenger<String?>(RuntimeGoalEditCommand.UNAVAILABLE) { service ->
            service.send(Message.obtain(null, AgentRuntimeWire.MSG_SAVE_OWNER_GOAL).apply {
                replyTo = target
                data = RuntimeGoalEditCommand.encode(conversationId, expectedRunId, edit, requestId)
            })
            try {
                response.get(RuntimeGoalEditCommand.TIMEOUT_MS + 2_000, TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                RuntimeGoalEditCommand.UNAVAILABLE
            }
        }
        check(error == null) { error ?: RuntimeGoalEditCommand.UNAVAILABLE }
    }

    fun controlRun(runId: String, command: String): Boolean {
        if (runId.isBlank() || command !in setOf("pause", "resume")) return false
        val response = CompletableFuture<Boolean>()
        val reply = Messenger(RuntimeControlHandler(AgentRuntimeWire.MSG_RUN_CONTROL_RESPONSE) { data ->
            if (AgentRuntimeWire.runIdFromBundle(data) == runId) {
                response.complete(data.getBoolean("accepted", false))
            }
        })
        return withRuntimeMessenger(false) { service ->
            service.send(Message.obtain(null, AgentRuntimeWire.MSG_RUN_CONTROL).apply {
                replyTo = reply
                data = AgentRuntimeWire.ackBundle(runId).apply { putString("command", command) }
            })
            try {
                response.get(RESPONSE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            } catch (_: TimeoutException) {
                false
            }
        }
    }

    fun supplement(
        runId: String, text: String, queueId: String? = null, sourcePluginIds: Set<String> = emptySet(),
        sourcePluginRequestIds: Set<String> = emptySet(),
    ): SupplementOutcome {
        if (runId.isBlank() || text.trim().length !in 1..12_000) return SupplementOutcome.NOT_ACCEPTING
        val received = CompletableFuture<Boolean>()
        val reply = Messenger(RuntimeControlHandler(AgentRuntimeWire.MSG_SUPPLEMENT_RESPONSE) { data ->
            if (AgentRuntimeWire.runIdFromBundle(data) == runId) {
                received.complete(data.getBoolean("accepted", false))
            }
        })
        return withRuntimeMessenger(SupplementOutcome.UNAVAILABLE) { service ->
            service.send(Message.obtain(null, AgentRuntimeWire.MSG_SUPPLEMENT).apply {
                replyTo = reply
                data = supplementBundle(runId, text, queueId, sourcePluginIds, sourcePluginRequestIds)
            })
            try {
                if (received.get(RESPONSE_TIMEOUT_SECONDS, TimeUnit.SECONDS)) SupplementOutcome.ACCEPTED
                else SupplementOutcome.NOT_ACCEPTING
            } catch (_: TimeoutException) {
                SupplementOutcome.UNAVAILABLE
            }
        }
    }

    fun ackResult(runId: String): Boolean {
        if (runId.isBlank()) return false
        return withRuntimeMessenger(false) { serviceMessenger ->
            serviceMessenger.send(Message.obtain(null, AgentRuntimeWire.MSG_ACK_RESULT).apply {
                data = AgentRuntimeWire.ackBundle(runId)
            })
            true
        }
    }

    fun drainCompletedRuns(): List<AgentRuntimeWire.CompletedRun> = when (val query = queryCompletedRuns()) {
        is CompletedRunsQuery.Known -> query.runs
        CompletedRunsQuery.Unavailable -> emptyList()
    }

    fun queryCompletedRuns(source: String? = null): CompletedRunsQuery =
        withRuntimeMessenger<CompletedRunsQuery>(CompletedRunsQuery.Unavailable) { serviceMessenger ->
            val resolved = linkedMapOf<String, AgentRuntimeWire.CompletedRun>()
            var after: AgentRuntimeWire.CompletedRun? = null
            while (true) {
                val page = readDrainPage(serviceMessenger, source, after)
                    ?: return@withRuntimeMessenger CompletedRunsQuery.Unavailable
                if (page.isEmpty()) break
                if (page.size > AgentRuntimeWire.RESULT_PAGE_SIZE) return@withRuntimeMessenger CompletedRunsQuery.Unavailable
                for (completed in page) {
                    val id = completed.result.runId
                    if (!RuntimeResultPaging.follows(after, completed) || id in resolved ||
                        (!source.isNullOrBlank() && source != completed.handoff.source)
                    ) return@withRuntimeMessenger CompletedRunsQuery.Unavailable
                    val full = if (completed.result.contextSnapshotRef.isBlank()) completed else {
                        val read = readCompletedResult(serviceMessenger, completed)
                            ?: return@withRuntimeMessenger CompletedRunsQuery.Unavailable
                        completed.copy(result = read)
                    }
                    resolved[id] = full
                    // A short page may be a Binder budget split. Only an explicit empty page ends the query.
                    after = completed
                }
            }
            CompletedRunsQuery.Known(resolved.values.toList())
        }

    private fun inAppTransport(): Boolean =
        context.packageName == connection.applicationId &&
            context.applicationInfo.uid == android.os.Process.myUid()

    private fun sendResultRead(service: Messenger, receiver: Messenger, completed: AgentRuntimeWire.CompletedRun) {
        val query = RuntimeResultPaging.ownerQuery(completed, if (inAppTransport()) context.cacheDir else null)
        val code = if (RuntimeResultPaging.hasOwnerDescriptor(query)) {
            AgentRuntimeWire.MSG_READ_CONTEXT_RESULT_FD
        } else AgentRuntimeWire.MSG_READ_CONTEXT_RESULT
        AgentWireText.send(service, Message.obtain(null, code).apply {
            replyTo = receiver
            data = query
        })
    }

    private fun readDrainPage(
        service: Messenger,
        source: String?,
        after: AgentRuntimeWire.CompletedRun?,
    ): List<AgentRuntimeWire.CompletedRun>? = AgentResultMailbox().use { mailbox ->
        val received = CompletableFuture<Unit>()
        val receiver = Messenger(RuntimeDrainHandler { bundle ->
            mailbox.set(bundle)
            received.complete(Unit)
        })
        service.send(Message.obtain(null, AgentRuntimeWire.MSG_DRAIN_RESULTS).apply {
            data = AgentRuntimeWire.completedResultsQueryBundle(source, after).apply {
                if (inAppTransport()) putBoolean(RuntimeResultPaging.ACCEPT_HEADERS, true)
            }
            replyTo = receiver
        })
        if (!awaitFuture(received, RESPONSE_TIMEOUT_SECONDS, TimeUnit.SECONDS)) return@use null
        AgentRuntimeWire.completedRunsFromBundle(mailbox.get() ?: return@use null)
    }

    private fun readCompletedResult(
        service: Messenger,
        completed: AgentRuntimeWire.CompletedRun,
    ): AgentRuntimeWire.RunResult? = AgentResultMailbox().use { mailbox ->
        val received = CompletableFuture<Unit>()
        val receiver = Messenger(RuntimeClientHandler(onEvent = {}, onResult = {
            mailbox.set(it)
            received.complete(Unit)
        }, onRequestIngested = {}))
        sendResultRead(service, receiver, completed)
        if (!awaitFuture(received, RESPONSE_TIMEOUT_SECONDS, TimeUnit.SECONDS)) return@use null
        val bundle = mailbox.get() ?: return@use null
        AgentRuntimeWire.runResultFromBundle(bundle).takeIf {
            it.runId == completed.result.runId && it.contextSnapshotRef.isBlank()
        }
    }

    fun queryActiveRun(): ActiveRunQuery {
        val response = CompletableFuture<ActiveRunQuery>()
        val clientMessenger = Messenger(RuntimeActiveRunHandler { response.complete(it) })
        return withRuntimeMessenger<ActiveRunQuery>(ActiveRunQuery.Unavailable) { serviceMessenger ->
            serviceMessenger.send(Message.obtain(null, AgentRuntimeWire.MSG_QUERY_ACTIVE_RUN).apply { replyTo = clientMessenger })
            try {
                response.get(RESPONSE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            } catch (_: TimeoutException) {
                ActiveRunQuery.Unavailable
            }
        }
    }

    fun queryActiveRuns(): ActiveRunsQuery {
        val response = CompletableFuture<ActiveRunsQuery>()
        val clientMessenger = Messenger(RuntimeActiveRunsHandler { response.complete(it) })
        return withRuntimeMessenger<ActiveRunsQuery>(ActiveRunsQuery.Unavailable) { serviceMessenger ->
            serviceMessenger.send(Message.obtain(null, AgentRuntimeWire.MSG_QUERY_ACTIVE_RUNS).apply { replyTo = clientMessenger })
            try {
                response.get(RESPONSE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            } catch (_: TimeoutException) {
                ActiveRunsQuery.Unavailable
            }
        }
    }

    fun attachRun(
        runId: String,
        onReplay: ((List<AgentEvent>) -> Unit)? = null,
        onEvent: (AgentEvent) -> Unit,
    ): AttachOutcome {
        if (runId.isBlank()) return AttachOutcome.NotActive
        val terminalSignal = CompletableFuture<Unit>()
        val attachSignal = CompletableFuture<Boolean?>()
        val resultRef = AgentResultMailbox()
        val clientMessenger = Messenger(RuntimeAttachHandler(
            runId = runId,
            onReplay = onReplay,
            onEvent = onEvent,
            onAttachResponse = { attached ->
                attachSignal.complete(attached)
                if (!attached) terminalSignal.complete(Unit)
            },
            onResult = { result ->
                resultRef.set(result)
                attachSignal.complete(true)
                terminalSignal.complete(Unit)
            },
        ))
        var lease: AgentRuntimeConnection.Lease? = null
        val deathRecipient = IBinder.DeathRecipient {
            attachSignal.complete(null)
            terminalSignal.complete(Unit)
        }
        try {
            val connected = connection.acquire(context, logger) ?: return AttachOutcome.Unavailable
            lease = connected
            connected.binder.linkToDeath(deathRecipient, 0)
            connected.messenger.send(Message.obtain(null, AgentRuntimeWire.MSG_ATTACH_RUN).apply {
                replyTo = clientMessenger
                data = AgentRuntimeWire.ackBundle(runId)
            })
            val attached = try {
                attachSignal.get(RESPONSE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            } catch (_: TimeoutException) {
                return AttachOutcome.Unavailable
            }
            while (!awaitFuture(terminalSignal, RESULT_RECONCILE_SECONDS, TimeUnit.SECONDS)) {
                val active = queryActiveRuns()
                if (active is ActiveRunsQuery.Known && runId !in active.runIds) return AttachOutcome.NotActive
            }
            resultRef.get()?.let { return AttachOutcome.Completed(AgentRuntimeWire.runResultFromBundle(it)) }
            return if (attached == false) AttachOutcome.NotActive else AttachOutcome.Unavailable
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            return AttachOutcome.Unavailable
        } catch (throwable: Throwable) {
            logger.warn("Agent runtime attach failed: type=${throwable.safeLogType()}")
            return AttachOutcome.Unavailable
        } finally {
            resultRef.close()
            runCatching { lease?.binder?.unlinkToDeath(deathRecipient, 0) }
            lease?.close()
        }
    }

    private fun supplementBundle(
        runId: String, text: String, queueId: String?,
        sourcePluginIds: Set<String>, sourcePluginRequestIds: Set<String>,
    ): Bundle = AgentRuntimeWire.ackBundle(runId).apply {
        putString("supplement_text", text.trim())
        putString("queue_id", queueId)
        if (sourcePluginIds.isNotEmpty()) putStringArrayList("source_plugin_ids", ArrayList(sourcePluginIds))
        if (sourcePluginRequestIds.isNotEmpty()) putStringArrayList("source_plugin_request_ids", ArrayList(sourcePluginRequestIds))
    }

    private fun bindFailedResult(request: AgentRuntimeWire.RunRequest) = AgentRuntimeWire.RunResult(
        request.runId, false, "", "Agent Runtime 服务绑定失败",
        operation = request.operation, rewriteTargetMessageId = request.rewriteTargetMessageId,
    )

    private fun disconnectedResult(request: AgentRuntimeWire.RunRequest) = AgentRuntimeWire.RunResult(
        request.runId, false, "", "Agent Runtime 服务连接已断开", contextSnapshotRef = request.runId,
        operation = request.operation, rewriteTargetMessageId = request.rewriteTargetMessageId,
    )

    private fun sendFailedResult(request: AgentRuntimeWire.RunRequest, startRequested: Boolean, throwable: Throwable) =
        AgentRuntimeWire.RunResult(
            runId = request.runId,
            contextSnapshotRef = if (startRequested) request.runId else "",
            ok = false, content = "",
            error = when (throwable) {
                is AgentRunCancelledException -> "已停止"
                is AgentRuntimeWire.PayloadTooLargeException -> throwable.message
                is AgentRuntimeImageTransfer.ImageTransferException -> throwable.message
                else -> "Agent Runtime 请求发送失败（${throwable.safeLogType()}）"
            },
            operation = request.operation, rewriteTargetMessageId = request.rewriteTargetMessageId,
        )

    private fun awaitFuture(future: CompletableFuture<Unit>, timeout: Long, unit: TimeUnit): Boolean = try {
        future.get(timeout, unit)
        true
    } catch (_: TimeoutException) {
        false
    }

    private suspend fun <T> withSuspendMessenger(defaultValue: T, block: suspend (Messenger) -> T): T {
        var lease: AgentRuntimeConnection.Lease? = null
        return try {
            val connected = connection.acquireSuspend(context, logger) ?: return defaultValue
            lease = connected
            currentCoroutineContext().ensureActive()
            block(connected.messenger)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (throwable: Throwable) {
            logger.warn("Agent runtime service call failed: type=${throwable.safeLogType()}")
            defaultValue
        } finally {
            lease?.close()
        }
    }

    private fun <T> withRuntimeMessenger(defaultValue: T, block: (Messenger) -> T): T {
        var lease: AgentRuntimeConnection.Lease? = null
        return try {
            val connected = connection.acquire(context, logger) ?: return defaultValue
            lease = connected
            block(connected.messenger)
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            defaultValue
        } catch (throwable: Throwable) {
            logger.warn("Agent runtime service call failed: type=${throwable.safeLogType()}")
            defaultValue
        } finally {
            lease?.close()
        }
    }

    private companion object {
        // The caller may be an OEM process, so its own package is not the service owner.
        val sharedConnection by lazy { AgentRuntimeConnection(NexoProduct.APPLICATION_ID) }
        const val RESPONSE_TIMEOUT_SECONDS = 8L
        const val RESULT_RECONCILE_SECONDS = 5L
    }
}
