package io.github.mangi.nexo.agent.runtime

import android.content.Context
import io.github.mangi.nexo.agent.workflow.WorkflowRevisionStore
import io.github.mangi.nexo.data.repository.ExecutionLedger
import io.github.zhh_lgtm.nexo.run.input.RunInputForms
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import io.github.zhh_lgtm.nexo.kernel.api.UserInputPart
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Questions are committed before display and answers before waking the original tool call. */
class RunInputCoordinator<C>(
    private val currentController: () -> C?,
    private val currentInvocation: () -> ToolInvocation?,
    private val ledger: (Context) -> ExecutionLedger,
    private val openOutbox: (Context) -> RecoveredRunInputStore,
    private val additionalPending: (Context) -> List<RunInputRequest>,
    private val attachElicitation: (JSONObject) -> Unit,
    private val committedQuestion: (JSONObject, String) -> Unit,
) where C : RunLifecycle, C : AgentLoopHost {
    private val lock = Any()
    private val recoveryMutex = Mutex()
    private var recoveryVersion = 0L
    private val requests = linkedMapOf<String, Pending>()
    private val recoveredRequests = linkedMapOf<String, RunInputRequest>()
    private val mutablePending = MutableStateFlow<List<RunInputRequest>>(emptyList())
    val pending = mutablePending.asStateFlow()
    private val mutableMinimized = MutableStateFlow<Set<String>>(emptySet())
    val minimized = mutableMinimized.asStateFlow()

    fun observeConversation(conversationId: String) = pending.map { requests ->
        requests.filter { it.conversationId == conversationId }
    }.distinctUntilChanged()

    fun minimize(id: String): Boolean = synchronized(lock) {
        if (id !in requests && id !in recoveredRequests) return@synchronized false
        mutableMinimized.value = mutableMinimized.value + id
        true
    }

    fun expand(id: String): Boolean = synchronized(lock) {
        if (id !in requests && id !in recoveredRequests) return@synchronized false
        mutableMinimized.value = mutableMinimized.value - id
        true
    }

    /** Rebuilds questions that were committed before the process was reclaimed. */
    suspend fun restore(context: Context): List<Pair<RunInputRequest, String>> = withContext(Dispatchers.IO) {
        recoveryMutex.withLock {
            val appContext = context.applicationContext
            var snapshot: RecoveredInputs
            do {
                currentCoroutineContext().ensureActive()
                val version = synchronized(lock) { recoveryVersion }
                snapshot = readRecoveredInputs(appContext, ledger(appContext), openOutbox, additionalPending)
                currentCoroutineContext().ensureActive()
                val applied = synchronized(lock) {
                    // A terminal update may have committed while the ledger was being read.
                    if (version != recoveryVersion) return@synchronized false
                    val validIds = snapshot.questions.mapTo(hashSetOf()) { it.part.requestId }
                    recoveredRequests.keys.retainAll(validIds)
                    mutableMinimized.value = mutableMinimized.value.filterTo(hashSetOf()) { it in requests || it in validIds }
                    snapshot.questions.forEach { request ->
                        if (request.part.requestId !in requests) {
                            recoveredRequests[request.part.requestId] = request
                        }
                    }
                    publish()
                    true
                }
            } while (!applied)
            snapshot.dispatch
        }
    }

    fun answer(id: String, answer: String): Boolean = synchronized(lock) { requests[id] }?.let {
        val text = answer.trim()
        if (it.request.part.deadlineAtMillis?.let { deadline -> System.currentTimeMillis() > deadline } == true) {
            it.complete(RunInputPhase.TIMED_OUT)
            false
        } else if (it.request.part.questions.isNotEmpty()) {
            if (runCatching { RunInputForms.answer(it.request.part.questions, text) }.isFailure) false
            else it.complete(RunInputPhase.ANSWERED, text)
        } else if (text.isEmpty() || text.length > 4000 || !it.request.part.allowFreeText && text !in it.request.part.options) false
        else it.complete(RunInputPhase.ANSWERED, text)
    } ?: false

    fun cancel(id: String): Boolean = synchronized(lock) { requests[id] }?.complete(RunInputPhase.CANCELLED) ?: false
    fun decline(id: String): Boolean = synchronized(lock) { requests[id] }?.complete(RunInputPhase.DECLINED) ?: false

    fun execute(context: Context, arguments: JSONObject, timeoutMillis: Long? = null): JSONObject {
        val controller = currentController() ?: error("RUN_CONTEXT_REQUIRED")
        controller.throwIfCancelled()
        val (id, entry) = preparePending(context, controller, arguments, timeoutMillis)
        var binding: AutoCloseable? = null
        try {
            binding = controller.register { entry.complete(RunInputPhase.CANCELLED) }
            val started = System.nanoTime()
            while (!entry.awaitBlocking(100L)) {
                controller.throwIfStopped()
                if (timeoutMillis != null && System.nanoTime() - started >= TimeUnit.MILLISECONDS.toNanos(timeoutMillis)) entry.complete(RunInputPhase.TIMED_OUT)
            }
            entry.failure?.let { throw it }
            controller.throwIfCancelled()
            return checkNotNull(entry.result)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw AgentRunCancelledException()
        } finally {
            try { entry.complete(RunInputPhase.CANCELLED) } finally {
                binding?.close()
                removePending(id)
            }
        }
    }

    suspend fun executeSuspend(context: Context, arguments: JSONObject, timeoutMillis: Long? = null): JSONObject {
        val controller = currentController() ?: error("RUN_CONTEXT_REQUIRED")
        controller.awaitIfPaused()
        val (id, entry) = preparePending(context, controller, arguments, timeoutMillis)
        var binding: AutoCloseable? = null
        try {
            binding = controller.register { entry.complete(RunInputPhase.CANCELLED) }
            val started = System.nanoTime()
            while (!entry.done.isCompleted) {
                withTimeoutOrNull(100L) { entry.done.await() }
                if (entry.done.isCompleted) break
                controller.throwIfStopped()
                if (timeoutMillis != null && System.nanoTime() - started >= TimeUnit.MILLISECONDS.toNanos(timeoutMillis)) entry.complete(RunInputPhase.TIMED_OUT)
            }
            entry.failure?.let { throw it }
            controller.awaitIfPaused()
            return checkNotNull(entry.result)
        } finally {
            try { entry.complete(RunInputPhase.CANCELLED) } finally {
                binding?.close()
                removePending(id)
            }
        }
    }

    private fun preparePending(
        context: Context,
        controller: C,
        arguments: JSONObject,
        timeoutMillis: Long?,
    ): Pair<String, Pending> {
        val questions = RunInputForms.parse(arguments)
        val question = arguments.optString("question").trim().ifBlank { questions.firstOrNull()?.title.orEmpty() }
            .also { require(it.length in 1..2000) { "INPUT_QUESTION_INVALID" } }
        val array = arguments.optJSONArray("options") ?: JSONArray()
        require(array.length() <= 8) { "INPUT_OPTIONS_INVALID" }
        val options = (0 until array.length()).map { array.getString(it).trim().also { text ->
            require(text.length in 1..200) { "INPUT_OPTIONS_INVALID" }
        } }.also { require(it.distinct().size == it.size) { "INPUT_OPTIONS_INVALID" } }
        val freeText = if (arguments.has("allow_free_text")) arguments.getBoolean("allow_free_text") else true
        require(freeText || options.isNotEmpty() || questions.isNotEmpty()) { "INPUT_OPTIONS_REQUIRED" }
        require(timeoutMillis == null || timeoutMillis in 1..30 * 60_000L)
        if (controller.isRemoteA2AInbound) {
            val pause = AgentRunPauseException(
                AgentRuntimeWire.RunPause(
                    kind = AgentRuntimeWire.RunPause.KIND_INPUT_REQUIRED,
                    question = question,
                    options = options,
                    allowFreeText = freeText,
                ),
            )
            controller.abort(pause)
            throw pause
        }
        val owner = controller.executionIdentity ?: error("INPUT_LEDGER_UNAVAILABLE")
        val id = "input-${UUID.randomUUID()}"
        val deadline = timeoutMillis?.let { System.currentTimeMillis() + it }
        val part = UserInputPart(id, id, question, options, freeText, questions, deadline)
        val revisions = WorkflowRevisionStore(context)
        val body = JSONObject().put("request_id", id).put("run_id", owner.runId.value).put("question", question)
            .put("options", JSONArray(options)).put("allow_free_text", freeText)
            .put("source", owner.source.name)
            .put("schema_version", 2).put("deadline_at", deadline).put("questions", RunInputForms.encode(questions))
        controller.workflowPolicy?.let { workflow ->
            body.put("workflow_mode", workflow.mode.name).put("workflow_review_only", workflow.reviewOnly)
            workflow.inputGoalRevision()?.let { body.put("workflow_goal_revision", it) }
        }
        currentInvocation()?.let { invocation ->
            body.put("tool_call_id", invocation.callId).put("tool_name", invocation.toolName)
                .put("provider_id", invocation.providerId).put("model", invocation.model)
            if (invocation.messagesJson.length <= 2 * 1024 * 1024) body.put("continuation_messages", invocation.messagesJson)
            else body.put("continuation_unavailable", "context_too_large")
        }
        attachElicitation(body)
        controller.conversationId?.let { body.put("conversation_id", it) }
        controller.executionTargetId?.let { body.put("target_id", it) }
        controller.recoverySurface?.let { body.put("recovery_surface", it.name) }
        controller.recoveryActorId?.let { body.put("actor_id", it) }
        val reference = revisions.save(owner.runId.value, "input", body)
        committedQuestion(body, reference)
        controller.recordUserInput(RunInputChange(id, RunInputPhase.REQUESTED, reference))
        val entry = Pending(
            RunInputRequest(
                runId = owner.runId.value,
                source = controller.recoverySurface ?: owner.source,
                part = part,
                conversationId = controller.conversationId,
                targetId = controller.executionTargetId,
                actorId = controller.recoveryActorId,
                payloadRef = reference,
            ),
            controller,
            revisions,
            body,
            onLocalAnswer = {
                controller.requireOnDeviceProcessing()
                openOutbox(context).use { it.requireLocalProcessing(owner.runId.value) }
            },
        )
        synchronized(lock) { recoveryVersion++; recoveredRequests.remove(id); requests[id] = entry; publish() }
        return id to entry
    }

    fun finishRecovered(context: Context, id: String, phase: RunInputPhase): Boolean {
        require(phase in setOf(RunInputPhase.ANSWERED, RunInputPhase.DECLINED, RunInputPhase.CANCELLED, RunInputPhase.TIMED_OUT))
        val recovered = synchronized(lock) { recoveredRequests[id] } ?: return false
        openOutbox(context).use { store ->
            if (phase == RunInputPhase.ANSWERED) {
                if (!store.consumed(id)) return false
            } else store.consumeTerminal(context, recovered, phase)
        }
        // The outbox is authoritative; legacy markers remain for older histories only.
        recoverRow { RecoveryMarkers(context.applicationContext).markConsumed(id, phase) }
        synchronized(lock) {
            recoveryVersion++
            recoveredRequests.remove(id)
            mutableMinimized.value = mutableMinimized.value - id
            publish()
        }
        return true
    }

    private fun removePending(id: String) = synchronized(lock) {
        recoveryVersion++
        requests.remove(id)
        mutableMinimized.value = mutableMinimized.value - id
        publish()
    }

    private fun publish() {
        mutablePending.value = requests.values.filterNot { it.completing.get() }.map { it.request } +
            recoveredRequests.values
    }

    private inner class Pending(val request: RunInputRequest, private val controller: RunLifecycle,
        val revisions: WorkflowRevisionStore, val body: JSONObject, val onLocalAnswer: () -> Unit) {
        val completing = AtomicBoolean(false)
        val done = CompletableDeferred<Unit>()
        private val waitLock = ReentrantLock()
        private val waitCondition = waitLock.newCondition()
        @Volatile var failure: RuntimeException? = null
        @Volatile var result: JSONObject? = null

        fun awaitBlocking(timeoutMs: Long): Boolean {
            if (done.isCompleted) return true
            waitLock.withLock {
                if (done.isCompleted) return true
                waitCondition.await(timeoutMs, TimeUnit.MILLISECONDS)
                return done.isCompleted
            }
        }

        fun complete(phase: RunInputPhase, answer: String? = null): Boolean {
            require(phase != RunInputPhase.REQUESTED)
            if (!completing.compareAndSet(false, true)) return false
            try {
                val outcome = JSONObject().put("ok", phase == RunInputPhase.ANSWERED).put("request_id", request.part.requestId)
                    .put("status", phase.name.lowercase())
                if (answer != null && request.part.questions.isNotEmpty()) {
                    val answers = RunInputForms.answer(request.part.questions, answer)
                    outcome.put("answers", answers).put("answer", RunInputForms.summary(request.part.questions, answers))
                } else if (answer != null) outcome.put("answer", answer)
                else outcome.put("code", "INPUT_${phase.name}").put("message", if (phase == RunInputPhase.TIMED_OUT) "等待回答超时" else "用户取消了补充输入")
                if (answer != null && RunProcessingConstraint.fromAnswer(answer, request.part.allowFreeText,
                        request.part.options, outcome.optJSONArray("answers"))) onLocalAnswer()
                val reference = revisions.save(request.runId, "input", JSONObject(body.toString()).put("result", outcome))
                controller.recordUserInput(RunInputChange(request.part.requestId, phase, reference))
                result = outcome
                return true
            } catch (cause: Exception) {
                val stopped = IllegalStateException("INPUT_RESULT_UNRECORDED", cause)
                failure = stopped
                controller.abort(stopped)
                throw stopped
            } finally {
                synchronized(lock) { publish() }
                done.complete(Unit)
                waitLock.withLock { waitCondition.signalAll() }
            }
        }
    }
}
