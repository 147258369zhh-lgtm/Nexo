package io.github.mangi.nexo.hook.breeno

import android.os.Handler
import android.os.Looper
import io.github.mangi.nexo.system.hooks.R
import io.github.mangi.nexo.agent.model.RuntimeModelPreferences
import io.github.mangi.nexo.agent.runtime.AgentAppContext
import io.github.mangi.nexo.agent.runtime.AgentExternalArchivePayload
import io.github.mangi.nexo.agent.runtime.AgentRuntimeClient
import io.github.mangi.nexo.agent.runtime.AgentRuntimeWire
import io.github.mangi.nexo.agent.runtime.RunProcessingConstraint
import io.github.mangi.nexo.config.Prefs
import io.github.mangi.nexo.core.ModuleLogger
import io.github.mangi.nexo.core.safeLogType
import io.github.mangi.nexo.data.model.ReasoningEffort
import io.github.zhh_lgtm.nexo.kernel.api.HookModuleId
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Future
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject

/**
 * Pure forwarding bridge connecting the thin [BreenoHooks] shell to [AgentRuntimeClient],
 * handling streaming dispatch, pending result recovery, and bounded ACK drains.
 */
internal object BreenoForwardingBridge {
    private const val BREENO_HANDOFF_SOURCE = "breeno"
    private const val BREENO_ARCHIVE_TITLE_CHARS = 20
    private const val AGENT_BRIDGE_THREADS = 3
    private const val AGENT_BRIDGE_QUEUE_CAPACITY = 16
    private const val PENDING_ACK_BATCH_SIZE = 8
    private const val PENDING_ACK_RETRY_ATTEMPTS = 6
    private const val PENDING_ACK_RETRY_DELAY_MS = 750L

    private val agentBridgeThreadId = AtomicInteger()
    private val modelExecutor = ThreadPoolExecutor(
        AGENT_BRIDGE_THREADS,
        AGENT_BRIDGE_THREADS,
        30L,
        TimeUnit.SECONDS,
        ArrayBlockingQueue(AGENT_BRIDGE_QUEUE_CAPACITY),
        { runnable ->
            Thread(runnable, "Nexo-AgentBridge-${agentBridgeThreadId.incrementAndGet()}").apply { isDaemon = true }
        },
        ThreadPoolExecutor.AbortPolicy(),
    ).apply { allowCoreThreadTimeOut(true) }

    private val pendingDrainRunning = AtomicBoolean(false)
    private val pendingAckDrainRunning = AtomicBoolean(false)
    private val pendingAckRetryScheduled = AtomicBoolean(false)
    private val pendingAckRetryBudget = BoundedRetryBudget(PENDING_ACK_RETRY_ATTEMPTS)
    private val activeAgentRun = AtomicReference<ActiveAgentRun?>()

    fun startAgentRequest(
        logger: ModuleLogger,
        classLoader: ClassLoader,
        targets: BreenoTargets?,
        request: BreenoTextRequest,
        prompt: String,
        logSource: String,
    ): Boolean {
        val requestKey = BreenoHookTrackers.agentRequestKey(request, prompt)
        if (!BreenoHookTrackers.markAgentRequestStarted(requestKey)) {
            logger.debug { "Breeno custom model duplicate skipped: source=$logSource, promptChars=${prompt.length}" }
            return true
        }
        var scheduled = false
        return runCatching {
            val renderRequest = request.copy(text = prompt)
            val streamRenderer = BreenoDirectiveAdapter.BreenoStreamRenderer(logger, classLoader, targets, renderRequest)
            val runState = ActiveAgentRun(streamRenderer)
            val backgroundTask = Runnable {
                if (!runState.awaitActivation() || activeAgentRun.get() !== runState) return@Runnable
                var ackRunId: String? = null
                val modelResponse = runCatching {
                    val baseConfig = RuntimeModelPreferences.loadConfig()
                    val config = request.thinkingEnabledOverride?.let {
                        baseConfig.copy(thinkingEnabled = it, reasoningEffort = ReasoningEffort.fromLegacy(it))
                    } ?: baseConfig
                    val context = AgentAppContext.resolve()
                    if (!Prefs.isEnabled(Prefs.Keys.AGENT_CUSTOM_MODEL)) {
                        error(BreenoDirectiveAdapter.injected(context, R.string.injected_breeno_custom_model_disabled, "Enable Breeno custom models in Nexo settings first"))
                    }
                    context ?: error(BreenoDirectiveAdapter.injected(null, R.string.injected_breeno_context_unavailable, "Breeno context is unavailable"))
                    val images = when (val resolution = BreenoRequestImages.resolve(context, request.imageSnapshot)) {
                        is BreenoRequestImages.Resolution.Success -> resolution.images
                        is BreenoRequestImages.Resolution.Failure -> {
                            logger.warnThrottled("breeno_${resolution.code.value}") {
                                "图片处理失败: code=${resolution.code.value}, images=${resolution.imageCount}"
                            }
                            error(BreenoDirectiveAdapter.localizedImageFailure(context, resolution))
                        }
                    }
                    val result = AgentRuntimeClient(context, logger).run(
                        request = AgentRuntimeWire.RunRequest(
                            runId = request.runId,
                            prompt = prompt,
                            config = config,
                            onDeviceOnly = RunProcessingConstraint.fromUserText(prompt),
                            images = images,
                            history = request.history,
                            handoff = request.toRuntimeHandoff(prompt),
                        ),
                    ) { event ->
                        if (activeAgentRun.get() === runState) streamRenderer.onEvent(event)
                    }
                    ackRunId = result.runId.ifBlank { null }
                    if (!result.ok) {
                        error(result.error ?: BreenoDirectiveAdapter.injected(context, R.string.injected_runtime_failed, "Agent Runtime failed"))
                    }
                    io.github.mangi.nexo.agent.model.AgentModelResponse.Text(content = result.content, reasoningContent = result.reasoningContent)
                }.getOrElse { throwable ->
                    io.github.mangi.nexo.agent.model.AgentModelResponse.Text(
                        BreenoDirectiveAdapter.injected(
                            AgentAppContext.resolve(),
                            R.string.injected_breeno_failed,
                            "Breeno custom model failed: %1\$s",
                            throwable.message ?: throwable.javaClass.simpleName,
                        ),
                    )
                }
                Handler(Looper.getMainLooper()).post {
                    deliverAgentResult(logger, classLoader, targets, runState, streamRenderer, request, prompt, ackRunId, modelResponse)
                }
            }
            val future = FutureTask(backgroundTask, Unit)
            runState.future = future
            try {
                modelExecutor.execute(future)
            } catch (throwable: RejectedExecutionException) {
                runState.cancelBeforeActivation()
                future.cancel(false)
                streamRenderer.cancel()
                throw throwable
            }
            scheduled = true
            val previousRun = activeAgentRun.getAndSet(runState)
            try {
                previousRun?.cancel(logger)
            } finally {
                runState.activate()
            }
            logger.info("Breeno forwarding takeover: source=$logSource, promptChars=${prompt.length}, images=${request.imageSnapshot.inputCount}")
            true
        }.getOrElse { throwable ->
            if (!scheduled) BreenoHookTrackers.startedAgentRequests.remove(requestKey)
            logger.error("Breeno: 转发请求失败，放行原请求，type=${throwable.safeLogType()}")
            scheduled
        }
    }

    fun schedulePendingResultDrains(logger: ModuleLogger, classLoader: ClassLoader, targets: BreenoTargets?) {
        val handler = Handler(Looper.getMainLooper())
        longArrayOf(800L, 2_500L, 6_000L, 15_000L, 30_000L).forEach { delayMs ->
            handler.postDelayed({
                if (Prefs.isHookModuleEnabled(HookModuleId.BREENO_TAKEOVER)) {
                    drainPendingRuntimeResults(logger, classLoader, targets)
                }
            }, delayMs)
        }
    }

    private fun deliverAgentResult(
        logger: ModuleLogger,
        classLoader: ClassLoader,
        targets: BreenoTargets?,
        runState: ActiveAgentRun,
        streamRenderer: BreenoDirectiveAdapter.BreenoStreamRenderer,
        request: BreenoTextRequest,
        prompt: String,
        ackRunId: String?,
        modelResponse: io.github.mangi.nexo.agent.model.AgentModelResponse.Text,
    ) {
        if (activeAgentRun.get() !== runState) {
            streamRenderer.cancel()
            ackRuntimeResult(logger, ackRunId ?: request.runId)
            return
        }
        val deliveredRunId = ackRunId ?: request.runId
        var deliveryMarked = false
        runCatching {
            if (!BreenoHookTrackers.markRunDelivered(deliveredRunId)) {
                streamRenderer.cancel()
                if (BreenoHookTrackers.acknowledgeableRuntimeRunIds.contains(deliveredRunId)) {
                    ackRuntimeResult(logger, deliveredRunId)
                } else if (ackRunId != null) {
                    persistHistoryAndAck(logger, classLoader, targets, request.copy(text = prompt), modelResponse, deliveredRunId)
                }
                return@runCatching
            }
            deliveryMarked = true
            val roomId = request.roomId.ifBlank { BreenoHistoryAdapter.currentRoomId(classLoader, targets) }
            val injectedRequest = request.copy(text = prompt, roomId = roomId)
            BreenoHookTrackers.rememberInjectedAnswer(injectedRequest, modelResponse.content)
            if (!streamRenderer.finish(modelResponse, injectedRequest)) {
                BreenoDirectiveAdapter.injectStreamTextCard(classLoader, targets, injectedRequest, modelResponse.content, modelResponse.reasoningContent)
            }
            if (ackRunId == null) {
                BreenoHistoryAdapter.persistChatHistory(logger, classLoader, targets, injectedRequest, modelResponse)
            } else {
                persistHistoryAndAck(logger, classLoader, targets, injectedRequest, modelResponse, deliveredRunId)
            }
            logger.info("Breeno custom model injected: content=${modelResponse.content.length}")
        }.onFailure { throwable ->
            if (deliveryMarked) BreenoHookTrackers.handledRuntimeRunIds.remove(deliveredRunId)
            logger.error("Breeno: 注入自定义模型响应失败，type=${throwable.safeLogType()}")
        }
        activeAgentRun.compareAndSet(runState, null)
    }

    private fun drainPendingRuntimeResults(logger: ModuleLogger, classLoader: ClassLoader, targets: BreenoTargets?) {
        if (!pendingDrainRunning.compareAndSet(false, true)) return
        val context = AgentAppContext.resolve()
        if (context == null) {
            pendingDrainRunning.set(false)
            return
        }
        val accepted = executeAgentBackground(logger, "breeno_pending_drain_rejected") {
            val completedRuns = runCatching { AgentRuntimeClient(context, logger).drainCompletedRuns() }.getOrElse {
                logger.warnThrottled("breeno_pending_drain_failed") { "Breeno: 拉取 Agent 未交付结果失败，type=${it.safeLogType()}" }
                emptyList()
            }
            val breenoRuns = completedRuns.filter { it.handoff.source == BREENO_HANDOFF_SOURCE }
            if (breenoRuns.isEmpty()) {
                pendingDrainRunning.set(false)
            } else {
                Handler(Looper.getMainLooper()).post {
                    try {
                        breenoRuns.forEach { injectCompletedRun(logger, classLoader, targets, it) }
                    } finally {
                        pendingDrainRunning.set(false)
                    }
                }
            }
        }
        if (!accepted) pendingDrainRunning.set(false)
    }

    private fun injectCompletedRun(
        logger: ModuleLogger,
        classLoader: ClassLoader,
        targets: BreenoTargets?,
        completedRun: AgentRuntimeWire.CompletedRun,
    ) {
        val runId = completedRun.result.runId.ifBlank { completedRun.handoff.id }
        val request = textRequestFromHandoff(completedRun.handoff, runId) ?: return
        val result = completedRun.result
        val content = if (result.ok) {
            result.content
        } else {
            BreenoDirectiveAdapter.injected(
                AgentAppContext.resolve(),
                R.string.injected_breeno_failed,
                "Breeno custom model failed: %1\$s",
                result.error ?: BreenoDirectiveAdapter.injected(AgentAppContext.resolve(), R.string.injected_runtime_failed, "Agent Runtime failed"),
            )
        }
        val response = io.github.mangi.nexo.agent.model.AgentModelResponse.Text(content = content, reasoningContent = if (result.ok) result.reasoningContent else "")
        var deliveryMarked = false
        runCatching {
            if (!BreenoHookTrackers.markRunDelivered(runId)) {
                if (BreenoHookTrackers.acknowledgeableRuntimeRunIds.contains(runId)) ackRuntimeResult(logger, runId)
                else persistHistoryAndAck(logger, classLoader, targets, request, response, runId)
                return@runCatching
            }
            deliveryMarked = true
            BreenoHookTrackers.rememberInjectedAnswer(request, content)
            BreenoDirectiveAdapter.injectStreamTextCard(classLoader, targets, request, response.content, response.reasoningContent)
            persistHistoryAndAck(logger, classLoader, targets, request, response, runId)
        }.onFailure { throwable ->
            if (deliveryMarked) BreenoHookTrackers.handledRuntimeRunIds.remove(runId)
            logger.error("Breeno: 注入未交付 Agent 结果失败，type=${throwable.safeLogType()}")
        }
    }

    private fun persistHistoryAndAck(
        logger: ModuleLogger,
        classLoader: ClassLoader,
        targets: BreenoTargets?,
        request: BreenoTextRequest,
        response: io.github.mangi.nexo.agent.model.AgentModelResponse.Text,
        runId: String,
    ) {
        if (runId.isBlank()) {
            BreenoHistoryAdapter.persistChatHistory(logger, classLoader, targets, request, response)
            return
        }
        if (!BreenoHookTrackers.historyPersistenceInFlight.add(runId)) return
        BreenoHistoryAdapter.persistChatHistory(logger, classLoader, targets, request, response) { saved ->
            BreenoHookTrackers.historyPersistenceInFlight.remove(runId)
            if (saved) ackRuntimeResult(logger, runId)
        }
    }

    private fun ackRuntimeResult(logger: ModuleLogger, runId: String) {
        if (runId.isBlank()) return
        BreenoHookTrackers.handledRuntimeRunIds.add(runId)
        BreenoHookTrackers.acknowledgeableRuntimeRunIds.add(runId)
        pendingAckRetryBudget.reset()
        if (BreenoHookTrackers.pendingRuntimeAcks.enqueue(runId) == PendingAckState.EnqueueResult.OVERFLOW) {
            logger.warnThrottled("breeno_ack_pending_overflow") { "Breeno: 待确认结果已达上限，将从 Runtime 持久队列恢复" }
        }
        scheduleRuntimeAckDrain(logger)
    }

    private fun scheduleRuntimeAckDrain(logger: ModuleLogger) {
        if (!BreenoHookTrackers.pendingRuntimeAcks.hasWork()) return
        if (!pendingAckDrainRunning.compareAndSet(false, true)) return
        try {
            modelExecutor.execute { drainRuntimeAcks(logger) }
        } catch (_: RejectedExecutionException) {
            pendingAckDrainRunning.set(false)
            scheduleRuntimeAckRetry(logger)
        }
    }

    private fun drainRuntimeAcks(logger: ModuleLogger) {
        var deferRemainingWork = false
        try {
            val context = AgentAppContext.resolve() ?: run { deferRemainingWork = true; return }
            val client = AgentRuntimeClient(context, logger)
            var processed = 0
            while (processed < PENDING_ACK_BATCH_SIZE) {
                val runId = BreenoHookTrackers.pendingRuntimeAcks.poll() ?: break
                val acked = runCatching { client.ackResult(runId) }.getOrDefault(false)
                if (acked) {
                    processed++
                    pendingAckRetryBudget.reset()
                } else {
                    BreenoHookTrackers.pendingRuntimeAcks.enqueue(runId)
                    deferRemainingWork = true
                    break
                }
            }
            if (BreenoHookTrackers.pendingRuntimeAcks.pendingCount() == 0 && BreenoHookTrackers.pendingRuntimeAcks.takeRescanRequest()) {
                val completedRuns = runCatching { client.drainCompletedRuns() }.getOrElse {
                    BreenoHookTrackers.pendingRuntimeAcks.requestRescan()
                    deferRemainingWork = true
                    emptyList()
                }
                val ackableRuns = completedRuns.asSequence()
                    .filter { it.handoff.source == BREENO_HANDOFF_SOURCE }
                    .map { it.result.runId.ifBlank { it.handoff.id } }
                    .filter { BreenoHookTrackers.acknowledgeableRuntimeRunIds.contains(it) }
                    .distinct()
                    .take(PENDING_ACK_BATCH_SIZE)
                    .toList()
                ackableRuns.forEach { recoveredRunId ->
                    if (!runCatching { client.ackResult(recoveredRunId) }.getOrDefault(false)) {
                        BreenoHookTrackers.pendingRuntimeAcks.enqueue(recoveredRunId)
                        deferRemainingWork = true
                    }
                }
                if (ackableRuns.isNotEmpty() && !deferRemainingWork) BreenoHookTrackers.pendingRuntimeAcks.clearRescanRequests()
                else deferRemainingWork = BreenoHookTrackers.pendingRuntimeAcks.hasWork()
            }
        } finally {
            pendingAckDrainRunning.set(false)
            if (BreenoHookTrackers.pendingRuntimeAcks.hasWork()) {
                if (deferRemainingWork || BreenoHookTrackers.pendingRuntimeAcks.pendingCount() == 0) scheduleRuntimeAckRetry(logger)
                else scheduleRuntimeAckDrain(logger)
            } else {
                pendingAckRetryBudget.reset()
            }
        }
    }

    private fun scheduleRuntimeAckRetry(logger: ModuleLogger) {
        if (!BreenoHookTrackers.pendingRuntimeAcks.hasWork()) return
        if (!pendingAckRetryScheduled.compareAndSet(false, true)) return
        if (!pendingAckRetryBudget.tryAcquire()) {
            pendingAckRetryScheduled.set(false)
            return
        }
        val posted = Handler(Looper.getMainLooper()).postDelayed({
            pendingAckRetryScheduled.set(false)
            scheduleRuntimeAckDrain(logger)
        }, PENDING_ACK_RETRY_DELAY_MS)
        if (!posted) pendingAckRetryScheduled.set(false)
    }

    private fun executeAgentBackground(logger: ModuleLogger, rejectionKey: String, task: () -> Unit): Boolean = try {
        modelExecutor.execute { task() }
        true
    } catch (_: RejectedExecutionException) {
        logger.warnThrottled(rejectionKey) { "Breeno: Agent 后台队列已满，已跳过非关键任务" }
        false
    }

    private fun BreenoTextRequest.toRuntimeHandoff(userText: String): AgentRuntimeWire.EntryHandoff =
        AgentRuntimeWire.EntryHandoff(
            id = runId,
            source = BREENO_HANDOFF_SOURCE,
            dismissEntrySurfaceOnForegroundOperation = true,
            payload = AgentExternalArchivePayload(
                userText = userText,
                conversationKey = sessionId.ifBlank { roomId }.ifBlank { originalRecordId }.ifBlank { recordId }.ifBlank { runId },
                title = archiveTitle(userText),
                thinkingEnabled = thinkingEnabledOverride,
                reasoningEffort = thinkingEnabledOverride?.let(ReasoningEffort::fromLegacy),
                adapterPayload = JSONObject()
                    .put("recordId", recordId)
                    .put("originalRecordId", originalRecordId)
                    .put("sessionId", sessionId)
                    .put("roomId", roomId)
                    .apply { thinkingEnabledOverride?.let { put("thinkingEnabledOverride", it) } },
            ).toJson(),
        )

    private fun archiveTitle(userText: String): String {
        val firstLine = userText.lineSequence().firstOrNull().orEmpty().trim()
        return if (firstLine.isBlank()) "小布对话" else "小布：${firstLine.take(BREENO_ARCHIVE_TITLE_CHARS)}"
    }

    private fun textRequestFromHandoff(handoff: AgentRuntimeWire.EntryHandoff, runId: String): BreenoTextRequest? {
        if (handoff.source != BREENO_HANDOFF_SOURCE) return null
        return runCatching {
            val archivePayload = AgentExternalArchivePayload.from(handoff.payload)
            val payload = if (archivePayload != null) {
                BreenoTextRequestPayload(archivePayload.userText, archivePayload.adapterPayload)
            } else {
                val legacy = JSONObject(handoff.payload)
                BreenoTextRequestPayload(legacy.optString("userText"), legacy)
            }
            val recordId = payload.adapterPayload.optString("recordId")
            val override = if (payload.adapterPayload.has("thinkingEnabledOverride") &&
                !payload.adapterPayload.isNull("thinkingEnabledOverride")
            ) payload.adapterPayload.optBoolean("thinkingEnabledOverride") else null
            BreenoTextRequest(
                runId = runId.ifBlank { handoff.id },
                text = payload.userText,
                imageSnapshot = BreenoRequestImages.Empty,
                recordId = recordId,
                originalRecordId = payload.adapterPayload.optString("originalRecordId").ifBlank { recordId },
                sessionId = payload.adapterPayload.optString("sessionId"),
                roomId = payload.adapterPayload.optString("roomId"),
                thinkingEnabledOverride = override,
            )
        }.getOrNull()
    }

    private class ActiveAgentRun(private val renderer: BreenoDirectiveAdapter.BreenoStreamRenderer) {
        private val activationGate = TaskAdmissionGate()
        @Volatile var future: Future<*>? = null
        fun awaitActivation(): Boolean = activationGate.awaitAdmission()
        fun activate() = activationGate.admit()
        fun cancelBeforeActivation() = activationGate.cancel()
        fun cancel(logger: ModuleLogger) {
            activationGate.cancel()
            renderer.cancel()
            future?.let { task ->
                task.cancel(true)
                (task as? Runnable)?.let(modelExecutor::remove)
            }
            logger.debug { "Breeno active Agent run replaced" }
        }
    }
}
