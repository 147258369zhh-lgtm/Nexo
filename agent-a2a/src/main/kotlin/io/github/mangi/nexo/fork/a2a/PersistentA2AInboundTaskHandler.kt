package io.github.mangi.nexo.fork.a2a

import io.github.mangi.nexo.agent.capability.NexoToolEffectClassifier
import io.github.mangi.nexo.agent.runtime.AgentRuntimeWire
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.fork.a2a.A2AInboundText.extractPrompt
import io.github.mangi.nexo.fork.a2a.A2AInboundText.extractText
import io.github.mangi.nexo.fork.a2a.A2AInboundText.toTaskState
import io.github.mangi.nexo.fork.a2a.A2AInboundText.validateIdentifier
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * Persists inbound tasks, deduplicates retried message ids, and supports A2A polling and cancellation.
 * `returnImmediately=false` keeps the traditional synchronous response; `true` returns SUBMITTED
 * and the peer uses GetTask or long-poll style repeated reads to obtain the terminal result.
 */
class PersistentA2AInboundTaskHandler(
    private val dao: A2ADao,
    private val executor: A2AInboundExecutor,
    private val clock: () -> Long = System::currentTimeMillis,
    private val idFactory: () -> String = { UUID.randomUUID().toString() },
    scope: CoroutineScope? = null,
) : A2AInboundTaskHandler {
    override val persistentTasks: Boolean = true
    private val reader = A2AInboundTaskReader(dao)
    private val ownedJob = if (scope == null) SupervisorJob() else null
    private val workerScope = scope ?: CoroutineScope(checkNotNull(ownedJob) + Dispatchers.IO)
    private data class Turn(val id: String, val number: Int, val message: String?)
    private fun A2AInboundTaskEntity.turn() = Turn(taskId, continuationCount, continuationMessageId)
    private val lifecycle = Any()
    private val jobs = mutableMapOf<Turn, Job>()
    private val runningTurns = mutableSetOf<Turn>()
    @Volatile private var closed = false
    private val recoveryStarted = AtomicBoolean(false)

    /**
     * Restores tasks persisted by a previous process. INPUT_REQUIRED/AUTH_REQUIRED tasks stay
     * waiting for their peer instead of being replayed or failed. A complete artifact from a crash
     * between artifact persistence and terminal-state persistence is adopted directly. A WORKING
     * row has lost its in-memory pause identity, so it is failed for manual verification instead of
     * being scheduled again, which would repeat any side effect the previous process completed.
     */
    override suspend fun recoverPendingTasks(): Int {
        if (closed || !recoveryStarted.compareAndSet(false, true)) return 0
        return try {
            recoverRows()
        } catch (failure: Throwable) {
            recoveryStarted.set(false)
            throw failure
        }
    }

    private suspend fun recoverRows(): Int {
        var recovered = 0
        dao.pendingInboundTasks().forEach { task ->
            if (task.state.toTaskState().isInterrupted) {
                // Waiting rows are durable by definition: the continuation carries the next turn.
                if (task.accessJson == null) {
                    dao.setInboundTaskAccess(
                        taskId = task.taskId,
                        accessJson = A2A_JSON.encodeToString(A2AToolAccess.readOnly(RECOVERED_PEER_ID)),
                        updatedAt = clock(),
                    )
                }
                recovered++
                return@forEach
            }
            if (task.state == A2ATaskState.WORKING.name) {
                val saved = reader.savedAnswer(task.taskId)
                if (saved != null) {
                    dao.transitionInboundTask(
                        taskId = task.taskId,
                        expectedState = A2ATaskState.WORKING.name,
                        newState = A2ATaskState.COMPLETED.name,
                        statusMessage = null,
                        answer = saved,
                        updatedAt = clock(),
                    )
                } else {
                    // The paused call identity only ever lived in this process's memory.
                    failUnverifiableResume(task)
                }
                recovered++
                return@forEach
            }
            schedule(task, recoveredAccess(task))
            recovered++
        }
        return recovered
    }

    override suspend fun sendMessage(
        request: A2ASendMessageRequest,
        access: A2AToolAccess,
    ): A2ASendMessageResponse {
        if (closed) throw A2AProtocolException("A2A endpoint stopped")
        val message = request.message
        require(message.role == A2ARole.USER) { "Inbound messages must use ROLE_USER" }
        validateIdentifier(message.messageId, "messageId")

        message.taskId?.takeIf(String::isNotBlank)?.let { taskId ->
            return continueInboundTask(message, taskId, access, request)
        }

        // A retried HTTP request with the same message id must never execute twice.
        dao.inboundTaskByRequestMessage(message.messageId)?.let { existing ->
            requireTaskOwner(existing, access.peerId)
            return A2ASendMessageResponse(task = reader.toTask(existing, historyLength = null))
        }
        // Allocate identifiers only after deduplication so retries cannot consume IDs or fail
        // because a now-unchanged part of the request is malformed.
        val prompt = extractPrompt(message)
        val contextId = message.contextId?.takeIf(String::isNotBlank) ?: idFactory()
        validateIdentifier(contextId, "contextId")
        dao.inboundTasksByContext(contextId).forEach { requireTaskOwner(it, access.peerId) }
        val now = clock()
        val task = A2AInboundTaskEntity(
            taskId = idFactory(),
            requestMessageId = message.messageId,
            contextId = contextId,
            prompt = prompt,
            state = A2ATaskState.SUBMITTED.name,
            statusMessage = null,
            answer = null,
            createdAt = now,
            updatedAt = now,
            accessJson = A2A_JSON.encodeToString(access),
        )
        val inserted = dao.insertInboundTask(task)
        val stored = dao.inboundTaskByRequestMessage(message.messageId)
            ?: throw A2AProtocolException("Unable to persist inbound A2A task")
        // Another concurrent retry won the unique message-id insert. Reuse its task.
        if (inserted <= 0 || stored.taskId != task.taskId) {
            requireTaskOwner(stored, access.peerId)
            return A2ASendMessageResponse(task = reader.toTask(stored, historyLength = null))
        }
        if (request.configuration?.returnImmediately == true) {
            schedule(stored, access)
            return A2ASendMessageResponse(task = reader.toTask(stored, historyLength = null))
        }
        execute(stored, access)
        return A2ASendMessageResponse(
            task = reader.toTask(requireNotNull(dao.inboundTask(stored.taskId)), historyLength = null),
        )
    }

    /**
     * Accepts a follow-up message already bound to [taskId]. The original prompt is never rerun:
     * the follow-up becomes the next turn, deduplicated by its message id, and the stored grant is
     * the ceiling for any resumed work.
     */
    private suspend fun continueInboundTask(
        message: A2AMessage,
        taskId: String,
        access: A2AToolAccess,
        request: A2ASendMessageRequest,
    ): A2ASendMessageResponse {
        validateIdentifier(taskId, "taskId")
        val task = dao.inboundTask(taskId) ?: throw A2AProtocolException("Unknown A2A task")
        requireTaskOwner(task, access.peerId)
        message.contextId?.takeIf(String::isNotBlank)?.let { contextId ->
            if (contextId != task.contextId) {
                throw A2AProtocolException("Continuation contextId does not match the task")
            }
        }
        if (message.messageId == task.requestMessageId) {
            return A2ASendMessageResponse(task = reader.toTask(task, historyLength = null))
        }
        dao.inboundContinuation(message.messageId)?.let { existing ->
            if (existing.taskId != taskId) {
                throw A2AProtocolException("messageId is already bound to another task")
            }
            return A2ASendMessageResponse(
                task = reader.toTask(requireNotNull(dao.inboundTask(taskId)), historyLength = null),
            )
        }

        val state = task.state.toTaskState()
        if (state.isTerminal) {
            throw A2AProtocolException("Task is ${task.state} and cannot accept new input")
        }
        if (state == A2ATaskState.SUBMITTED || state == A2ATaskState.WORKING) {
            throw A2AProtocolException("Task is still ${task.state}; retry after it stops")
        }
        if (!state.isInterrupted) {
            throw A2AProtocolException("Task cannot accept continuation input in ${task.state}")
        }

        val text = extractText(message)
        if (state == A2ATaskState.INPUT_REQUIRED && text.isBlank()) {
            throw A2AProtocolException("The continuation message contains no text")
        }
        val storedAccess = storedAccess(task, access.peerId)
        val requestedTools = requestedToolsFrom(message.metadata)
        val unapprovedTools = requestedTools.orEmpty() - storedAccess.allowedTools
        val now = clock()
        if (access.peerId != storedAccess.peerId || unapprovedTools.isNotEmpty()) {
            dao.rejectInboundContinuationForAuthorization(
                continuation = continuationEntity(
                    task,
                    message.messageId,
                    text,
                    CONTINUATION_AUTH_REQUIRED,
                    now,
                ),
                // The peer owns the old request but must not learn this device's tool inventory
                // or recovery details from the status projection.
                statusMessage = GENERIC_AUTHORIZATION_MESSAGE,
                updatedAt = now,
            )
            return A2ASendMessageResponse(
                task = reader.toTask(requireNotNull(dao.inboundTask(taskId)), historyLength = null),
            )
        }

        if (state == A2ATaskState.AUTH_REQUIRED) {
            val missingTools = storedAccess.allowedTools - access.allowedTools
            if (missingTools.isNotEmpty()) {
                dao.rejectInboundContinuationForAuthorization(
                    continuation = continuationEntity(
                        task,
                        message.messageId,
                        text,
                        CONTINUATION_AUTH_REQUIRED,
                        now,
                    ),
                    statusMessage = GENERIC_AUTHORIZATION_MESSAGE,
                    updatedAt = now,
                )
                return A2ASendMessageResponse(
                    task = reader.toTask(requireNotNull(dao.inboundTask(taskId)), historyLength = null),
                )
            }
            val continuation = continuationEntity(task, message.messageId, text, APPROVAL_PENDING, now)
            dao.rejectInboundContinuationForAuthorization(
                continuation = continuation,
                statusMessage = "Waiting for this device's owner to approve the continuation.",
                updatedAt = now,
            )
            return A2ASendMessageResponse(task = reader.toTask(requireNotNull(dao.inboundTask(taskId)), historyLength = null))
        }

        // Never widen the original grant, even if the peer's local tier was raised meanwhile.
        val grantedAccess = storedAccess.copy(allowedTools = storedAccess.allowedTools intersect access.allowedTools)
        val acceptedContinuation = dao.acceptInboundContinuation(
            continuationEntity(task, message.messageId, text, CONTINUATION_ACCEPTED, now),
            updatedAt = now,
        )
        if (!acceptedContinuation) {
            val existing = dao.inboundContinuation(message.messageId)
            if (existing != null && existing.taskId != taskId) {
                throw A2AProtocolException("messageId is already bound to another task")
            }
            val current = requireNotNull(dao.inboundTask(taskId))
            if (existing != null || current.state.toTaskState().isTerminal) {
                return A2ASendMessageResponse(task = reader.toTask(current, historyLength = null))
            }
            throw A2AProtocolException("Task is no longer waiting for continuation input")
        }
        val accepted = requireNotNull(dao.inboundTask(taskId))
        if (request.configuration?.returnImmediately == true) {
            schedule(accepted, grantedAccess)
            return A2ASendMessageResponse(task = reader.toTask(accepted, historyLength = null))
        }
        execute(accepted, grantedAccess)
        return A2ASendMessageResponse(
            task = reader.toTask(requireNotNull(dao.inboundTask(taskId)), historyLength = null),
        )
    }

    fun observeAuthorizationRequiredTasks() = dao.observeAuthorizationRequiredInboundTasks()

    suspend fun decideAuthorization(taskId: String, approve: Boolean, currentAccess: A2AToolAccess): Boolean {
        val task = dao.inboundTask(taskId) ?: return false
        if (task.state != A2ATaskState.AUTH_REQUIRED.name) return false
        val stored = storedAccess(task, currentAccess.peerId)
        if (stored.peerId != currentAccess.peerId) return false
        if (!currentAccess.allowedTools.containsAll(stored.allowedTools)) return false
        val effective = stored.copy(allowedTools = stored.allowedTools intersect currentAccess.allowedTools)
        // Only a durable, still-pending continuation may be decided. The first turn records one
        // when it pauses; without it there is nothing safe to resume and the decision fails closed.
        val pending = dao.inboundContinuations(taskId).lastOrNull { it.outcome == APPROVAL_PENDING } ?: return false
        if (pending.contextId != task.contextId) return false
        val now = clock()
        val decision = if (approve) "APPROVED" else "REJECTED"
        val approval = A2AInboundApprovalEntity(taskId, pending.messageId, grantFingerprint(stored), grantFingerprint(currentAccess), decision, now)
        if (!approve) {
            val rejected = dao.decideInboundApproval(approval, false, pending.input, now)
            if (rejected) dao.saveInboundApprovalSummary(taskId, null, null, 0, now)
            return rejected
        }
        if (stored.allowedTools.any { it !in currentAccess.allowedTools }) {
            return false
        }
        // The grant is anchored to the exact call that was waiting when the turn paused. Without
        // a verified record the only alternative would be replaying completed side effects.
        val summary = A2AInboundApprovalSummary.decode(
            json = task.approvalSummaryJson,
            digest = task.approvalSummaryDigest,
            chars = task.approvalSummaryChars,
            expectedSlots = setOf(pending.messageId, localApprovalContinuationId(task)),
        )
        if (summary == null) {
            failUnverifiableResume(task, expectedState = A2ATaskState.AUTH_REQUIRED.name)
            return false
        }
        // Re-anchor the ledger to the slot the owner actually approved.
        val anchored = summary.copy(slot = pending.messageId).encoded()
        if (!dao.decideInboundApproval(
                approval = approval,
                approved = true,
                input = pending.input,
                updatedAt = now,
                approvalSummaryJson = anchored.json,
                approvalSummaryDigest = anchored.digest,
                approvalSummaryChars = anchored.chars,
            )
        ) {
            return false
        }
        // The run keeps the task's original grant as its ceiling. The fingerprint check is bound
        // to the wider grant the owner decision was made against, so a broader local policy does
        // not silently invalidate the approval while a changed policy does.
        execute(
            task = requireNotNull(dao.inboundTask(taskId)),
            access = effective,
            approvalFingerprintAccess = currentAccess,
        )
        return true
    }

    private fun grantFingerprint(access: A2AToolAccess): String = java.security.MessageDigest.getInstance("SHA-256")
        .digest((access.peerId + "|" + access.allowedTools.sorted().joinToString(",")).toByteArray())
        .joinToString("") { "%02x".format(it) }

    private fun continuationEntity(
        task: A2AInboundTaskEntity,
        messageId: String,
        input: String,
        outcome: String,
        now: Long,
    ): A2AInboundContinuationEntity = A2AInboundContinuationEntity(
        messageId = messageId,
        taskId = task.taskId,
        contextId = task.contextId,
        input = input,
        outcome = outcome,
        acceptedAt = now,
    )

    /**
     * Stops the task instead of rerunning the Runtime when its paused turn cannot be verified.
     * The peer only learns that the task failed; the local record is dropped so nothing else can
     * mistake it for a resumable turn.
     */
    private suspend fun failUnverifiableResume(
        task: A2AInboundTaskEntity,
        expectedState: String = A2ATaskState.WORKING.name,
    ) {
        val now = clock()
        dao.saveInboundApprovalSummary(taskId = task.taskId, json = null, digest = null, chars = 0, updatedAt = now)
        dao.transitionInboundTask(
            taskId = task.taskId,
            expectedState = expectedState,
            newState = A2ATaskState.FAILED.name,
            statusMessage = RESUME_UNAVAILABLE_MESSAGE,
            answer = null,
            updatedAt = now,
        )
    }

    /** Stable, bounded slot id for a locally paused turn of this task and continuation index. */
    private fun localApprovalContinuationId(task: A2AInboundTaskEntity): String =
        "local-approval:" + UUID.nameUUIDFromBytes(
            "${task.taskId}:${task.continuationCount}".toByteArray(Charsets.UTF_8),
        )

    private fun storedAccess(task: A2AInboundTaskEntity, fallbackPeerId: String): A2AToolAccess =
        task.accessJson
            ?.let { json -> runCatching { A2A_JSON.decodeFromString<A2AToolAccess>(json) }.getOrNull() }
            ?: A2AToolAccess.readOnly(fallbackPeerId)

    private fun recoveredAccess(task: A2AInboundTaskEntity): A2AToolAccess =
        storedAccess(task, RECOVERED_PEER_ID)

    /** Optional permission request carried by a continuation message. */
    private fun requestedToolsFrom(metadata: JsonObject?): Set<String>? {
        val element = metadata?.get(A2A_REQUESTED_TOOLS_KEY) ?: return null
        val array = element as? JsonArray
            ?: throw A2AProtocolException("metadata.$A2A_REQUESTED_TOOLS_KEY must be an array")
        return array.mapNotNull { part ->
            part.jsonPrimitive.contentOrNull?.trim()?.takeIf(String::isNotEmpty)
        }.toSet()
    }

    override suspend fun getTask(taskId: String, historyLength: Int?): A2ATask {
        validateIdentifier(taskId, "taskId")
        val task = dao.inboundTask(taskId) ?: throw A2AProtocolException("Unknown A2A task")
        return reader.toTask(task, historyLength)
    }

    override suspend fun authorizeTask(taskId: String, peerId: String) {
        val task = dao.inboundTask(taskId) ?: throw A2AProtocolException("Unknown A2A task")
        requireTaskOwner(task, peerId)
    }

    private fun requireTaskOwner(task: A2AInboundTaskEntity, peerId: String) {
        val owner = task.accessJson?.let { runCatching { A2A_JSON.decodeFromString<A2AToolAccess>(it).peerId }.getOrNull() }
        if (owner != peerId) throw A2AProtocolException("Unknown A2A task")
    }

    override suspend fun cancelTask(taskId: String): A2ATask {
        validateIdentifier(taskId, "taskId")
        val task = dao.inboundTask(taskId) ?: throw A2AProtocolException("Unknown A2A task")
        val state = task.state.toTaskState()
        if (state.isTerminal) return reader.toTask(task, historyLength = null)

        synchronized(lifecycle) { jobs.filterKeys { it.id == taskId }.values.toList() }.forEach(Job::cancel)
        dao.cancelInboundTaskIfActive(
            taskId = taskId,
            statusMessage = "Canceled by the remote peer",
            updatedAt = clock(),
        )
        executor.cancel(taskId)
        return reader.toTask(requireNotNull(dao.inboundTask(taskId)), historyLength = null)
    }

    override fun close() {
        val (pending, turns) = synchronized(lifecycle) {
            if (closed) return
            closed = true
            jobs.values.toList() to (jobs.keys + runningTurns)
        }
        pending.forEach(Job::cancel)
        ownedJob?.cancel()
        turns.map { it.id }.distinct().forEach(executor::cancel)
        if (turns.isNotEmpty()) runBlocking(Dispatchers.IO) {
            turns.forEach { cancelTurn(it) }
        }
    }

    private suspend fun cancelTurn(turn: Turn) {
        dao.cancelInboundTurn(turn.id, turn.number, turn.message, clock())
    }

    private suspend fun schedule(task: A2AInboundTaskEntity, access: A2AToolAccess) {
        val turn = task.turn()
        val job = synchronized(lifecycle) {
            if (turn in jobs || turn in runningTurns) return
            if (closed) null else workerScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                execute(task, access)
            }.also { jobs[turn] = it }
        }
        if (job == null) {
            cancelTurn(turn)
            return
        }
        job.invokeOnCompletion { synchronized(lifecycle) { jobs.remove(turn, job) } }
        if (!job.start() && job.isCancelled) cancelTurn(turn)
    }

    private suspend fun execute(
        task: A2AInboundTaskEntity,
        access: A2AToolAccess,
        approvalFingerprintAccess: A2AToolAccess = access,
    ) {
        val turn = task.turn()
        val admitted = synchronized(lifecycle) {
            if (closed) false else if (runningTurns.add(turn)) true else return
        }
        if (!admitted) {
            cancelTurn(turn)
            return
        }
        try {
            currentCoroutineContext().ensureActive()
            dispatchTurn(task, access, approvalFingerprintAccess)
        } catch (cancellation: CancellationException) {
            try {
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { cancelTurn(turn) }
            } catch (cleanup: Exception) {
                cancellation.addSuppressed(cleanup)
            }
            throw cancellation
        } finally {
            synchronized(lifecycle) { runningTurns.remove(turn) }
        }
    }

    private suspend fun dispatchTurn(
        task: A2AInboundTaskEntity,
        access: A2AToolAccess,
        approvalFingerprintAccess: A2AToolAccess,
    ) {
        if (task.state == A2ATaskState.SUBMITTED.name) {
            val transitioned = dao.transitionInboundTask(
                taskId = task.taskId,
                expectedState = A2ATaskState.SUBMITTED.name,
                newState = A2ATaskState.WORKING.name,
                statusMessage = null,
                answer = null,
                updatedAt = clock(),
            )
            if (transitioned == 0) return
        } else if (task.state != A2ATaskState.WORKING.name) return
        try {
            // Cancel or another recovery owner may have won after the approval transaction and
            // before this dispatcher obtained the task. Never start Runtime from a stale snapshot.
            val current = dao.inboundTask(task.taskId) ?: return
            if (current.state != A2ATaskState.WORKING.name ||
                current.continuationCount != task.continuationCount ||
                current.continuationMessageId != task.continuationMessageId
            ) return
            val followingUp = task.continuationCount > 0 && !task.continuationMessageId.isNullOrBlank()
            val continuationInput = task.continuationInput?.trim().orEmpty()
            val localApproval: AgentRuntimeWire.A2ALocalApprovalGrant?
            val resumeSummary: A2AInboundApprovalSummary?
            if (followingUp) {
                val approvalRow = dao.inboundApproval(task.taskId)
                // followingUp already proved the id is present and non-blank.
                val approvedContinuation = dao.inboundContinuation(requireNotNull(task.continuationMessageId))
                if (approvedContinuation == null ||
                    approvedContinuation.outcome !in setOf(CONTINUATION_ACCEPTED, "APPROVED")
                ) {
                    failUnverifiableResume(task)
                    return
                }
                val approvalRequired = approvedContinuation.outcome == "APPROVED"
                val matches = approvalRow != null && approvalRow.decision == "APPROVED" && approvalRequired &&
                    approvalRow.messageId == task.continuationMessageId &&
                    approvalRow.originalGrantFingerprint == grantFingerprint(storedAccess(task, access.peerId)) &&
                    approvalRow.currentGrantFingerprint == grantFingerprint(approvalFingerprintAccess)
                val summary = if (matches) A2AInboundApprovalSummary.decode(
                    json = task.approvalSummaryJson,
                    digest = task.approvalSummaryDigest,
                    chars = task.approvalSummaryChars,
                    expectedSlot = requireNotNull(approvalRow).messageId,
                ) else null
                if ((approvalRequired || matches) && summary == null) {
                    // Approved but unverifiable: never rebuild the turn from the prompt alone.
                    failUnverifiableResume(task)
                    return
                }
                if (approvalRequired && !matches) {
                    // Approval metadata, continuation identity or the effective grant changed.
                    failUnverifiableResume(task)
                    return
                }
                resumeSummary = summary
                localApproval = if (matches) {
                    dao.clearInboundApproval(task.taskId)
                    val row = requireNotNull(approvalRow)
                    val verified = checkNotNull(summary)
                    val allowedTools = runtimeAllowedTools(access)
                    AgentRuntimeWire.A2ALocalApprovalGrant(
                        taskId = task.taskId,
                        messageId = row.messageId,
                        continuationCount = task.continuationCount,
                        allowedTools = allowedTools,
                        allowedToolEffects = allowedTools.associateWith {
                            NexoToolEffectClassifier.classify(it).name
                        }.mapTo(mutableSetOf()) { (tool, effect) -> "$tool=$effect" },
                        originalGrantFingerprint = row.originalGrantFingerprint,
                        currentGrantFingerprint = row.currentGrantFingerprint,
                        pendingTool = verified.tool,
                        pendingEffect = verified.effect,
                        pendingArgumentsDigest = verified.argumentsDigest,
                    )
                } else null
            } else {
                resumeSummary = null
                localApproval = null
            }
            // Pre-ownership SUBMITTED rows can resume their own prompt read-only.
            // Never attach another task's conversation to an unidentified peer.
            val history = if (task.accessJson == null && !followingUp) {
                emptyList()
            } else {
                dao.inboundHistory(task, followingUp) { previous ->
                    requireTaskOwner(previous, access.peerId)
                }
            }
            if (dao.inboundTask(task.taskId)?.state != A2ATaskState.WORKING.name) return
            // Atomic fence immediately before Runtime starts. The approval transaction writes
            // WORKING first, so a remote cancel (or a recovery owner) that terminalized the row
            // after that transaction but before this dispatcher resumes wins the CAS and no
            // Runtime call happens. The executor repeats the state check as a second guard.
            if (dao.claimInboundTaskWorking(taskId = task.taskId, updatedAt = clock()) == 0) return
            if (dao.inboundTask(task.taskId)?.state != A2ATaskState.WORKING.name) return
            currentCoroutineContext().ensureActive()
            if (closed) throw CancellationException("Endpoint stopped")
            val outcome = executor.executeOutcome(
                A2AInboundExecutionRequest(
                    taskId = task.taskId,
                    contextId = task.contextId,
                    prompt = if (followingUp) {
                        continuationInput.ifBlank { A2A_CONTINUATION_FALLBACK_PROMPT }
                    } else {
                        task.prompt
                    },
                    history = history,
                    access = access,
                    continuation = followingUp,
                    continuationCount = task.continuationCount,
                    localApproval = localApproval,
                    settledCalls = resumeSummary?.settledCalls.orEmpty(),
                ),
            )
            currentCoroutineContext().ensureActive()
            when (outcome) {
                is A2AInboundExecutionOutcome.Completed -> {
                    val answer = outcome.answer.trim()
                    if (answer.isBlank()) throw A2AProtocolException("The local Agent returned an empty answer")
                    val artifact = A2AArtifact(
                        artifactId = "${task.taskId}-result",
                        name = "Agent response",
                        parts = listOf(A2APart(text = answer, mediaType = "text/plain")),
                    )
                    dao.completeInboundTurn(
                        A2AInboundArtifactEntity(
                            taskId = task.taskId,
                            artifactId = artifact.artifactId,
                            rawJson = A2A_JSON.encodeToString(artifact),
                            receivedAt = clock(),
                        ),
                        answer,
                    )
                }
                is A2AInboundExecutionOutcome.InputRequired -> {
                    dao.transitionInboundTask(
                        taskId = task.taskId,
                        expectedState = A2ATaskState.WORKING.name,
                        newState = A2ATaskState.INPUT_REQUIRED.name,
                        statusMessage = outcome.prompt.trim()
                            .ifBlank { "The local Agent needs more input to continue." }
                            .take(MAX_STATUS_CHARS),
                        answer = null,
                        updatedAt = clock(),
                    )
                }
                is A2AInboundExecutionOutcome.AuthRequired -> {
                    val statusMessage = outcome.reason.trim()
                        .ifBlank { "Authorization is required to continue this task." }
                        .take(MAX_STATUS_CHARS)
                    // Only a pause that names the exact still-unexecuted call can be approved
                    // later; anything else could only be resumed by replaying the whole turn.
                    val summary = A2AInboundApprovalSummary.fromPause(
                        slot = localApprovalContinuationId(task),
                        pause = outcome.pause,
                    )
                    if (summary == null) {
                        failUnverifiableResume(task)
                        return
                    }
                    val stored = summary.encoded()
                    // Park the exact paused turn with its own one-shot local approval slot. The
                    // owner decision must consume a real continuation; if the slot cannot be
                    // recorded the turn fails closed instead of advertising an unusable approval.
                    val pending = continuationEntity(
                        task = task,
                        messageId = localApprovalContinuationId(task),
                        input = "",
                        outcome = APPROVAL_PENDING,
                        now = clock(),
                    )
                    if (!dao.pauseInboundTurnForAuthorization(
                            continuation = pending,
                            statusMessage = statusMessage,
                            updatedAt = clock(),
                            approvalSummaryJson = stored.json,
                            approvalSummaryDigest = stored.digest,
                            approvalSummaryChars = stored.chars,
                        )
                    ) {
                        dao.transitionInboundTask(
                            taskId = task.taskId,
                            expectedState = A2ATaskState.WORKING.name,
                            newState = A2ATaskState.FAILED.name,
                            statusMessage = RESUME_UNAVAILABLE_MESSAGE,
                            answer = null,
                            updatedAt = clock(),
                        )
                    }
                }
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Throwable) {
            AndroidAgentLogger.warn("A2A inbound turn failed: type=${failure.javaClass.simpleName}")
            dao.transitionInboundTask(
                taskId = task.taskId,
                expectedState = A2ATaskState.WORKING.name,
                newState = A2ATaskState.FAILED.name,
                statusMessage = GENERIC_EXECUTION_FAILURE_MESSAGE,
                answer = null,
                updatedAt = clock(),
            )
        }
    }

    companion object {
        private const val MAX_STATUS_CHARS = 2_000
        private const val RECOVERED_PEER_ID = "recovered-task"
        private const val A2A_REQUESTED_TOOLS_KEY = "nexo.requestedTools"
        private const val CONTINUATION_ACCEPTED = "ACCEPTED"
        private const val CONTINUATION_AUTH_REQUIRED = "AUTH_REQUIRED"
        private const val APPROVAL_PENDING = "AUTH_REQUIRED_PENDING"
        private const val GENERIC_AUTHORIZATION_MESSAGE =
            "Authorization required: the device owner must review this continuation."
        private const val GENERIC_EXECUTION_FAILURE_MESSAGE =
            "Local Agent execution failed; review the task on the device."
        private const val RESUME_UNAVAILABLE_MESSAGE =
            "本机暂停记录缺失、损坏或超出上限，无法安全续跑；本次未重新执行 Runtime。" +
                "请在设备上核对已完成的操作后再处理。"
    }
}
