package io.github.mangi.nexo.agent.runtime

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.view.View
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import io.github.mangi.nexo.agent.approval.PluginChatAudit
import io.github.mangi.nexo.agent.device.RootAccess
import io.github.mangi.nexo.agent.overlay.AgentHapticFeedback
import io.github.mangi.nexo.agent.overlay.AgentOverlayPhase
import io.github.mangi.nexo.agent.overlay.AgentOverlayState
import io.github.mangi.nexo.agent.overlay.AgentOverlayStatus
import io.github.mangi.nexo.agent.overlay.AgentOverlayVisibilityPolicy
import io.github.mangi.nexo.agent.overlay.OverlayHost
import io.github.mangi.nexo.agent.overlay.RuntimeCapsuleOverlayController
import io.github.mangi.nexo.agent.overlay.applyEvent
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayController
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplaySnapshot
import io.github.mangi.nexo.config.Prefs
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.NexoUiPresence
import io.github.mangi.nexo.core.safeLogType
import io.github.mangi.nexo.data.repository.NexoExecutionStore
import io.github.zhh_lgtm.nexo.kernel.api.RunId
import io.github.zhh_lgtm.nexo.run.RuntimeIngressQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * 模块进程内的通用 Agent Runtime（全协程执行、单事实源 [RunJournal]、零 `runBlocking`）。
 *
 * 悬浮胶囊、虚拟屏控制条与结果卡统一委托给 [RuntimeCapsuleOverlayController] 与 [OverlayHost]；
 * IPC 投递与结果持久化委托给 [RuntimeServiceIpcSupport]；请求准备与审批恢复委托给
 * [RuntimeServiceApprovalAndPrep]。
 */
internal open class AgentRuntimeService : Service(), LifecycleOwner, SavedStateRegistryOwner {

    private val lifecycleRegistry = LifecycleRegistry(this)
    private val savedStateRegistryController = SavedStateRegistryController.create(this)

    override val lifecycle: Lifecycle get() = lifecycleRegistry
    override val savedStateRegistry: SavedStateRegistry
        get() = savedStateRegistryController.savedStateRegistry

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ingressIo = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "agent-runtime-ingress") }
    private val ingress = RuntimeIngressQueue(ingressIo)
    private val serviceMessenger = Messenger(IncomingHandler(this))

    private val runs = processRuns
    private val runContextResolver by lazy { NexoRunContextResolver(this) }
    private val runApplicationApi by lazy {
        NexoRunApplicationApi(NexoExecutionStore.get(this), runs, ::cancelRun).also { api ->
            api.configureBackupGuard(this)
            api.configureModelPrices { config -> AgentTokenPriceStore.resolve(this, config.providerId, config.model) }
        }
    }
    private val guiControl = GuiControlCoordinator()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val destroyed: Boolean get() = ingress.isStopped
    private val ipc by lazy {
        RuntimeServiceIpcSupport(
            context = this,
            serviceScope = serviceScope,
            mainHandler = mainHandler,
            runs = runs,
            guiControl = guiControl,
            isDestroyed = { destroyed },
            cancelRun = ::cancelRun,
        )
    }

    @Volatile private var lastGuiOwnerRunId: String? = null
    private var displayedRun: RuntimeRunRegistry.Run? = null

    // Preserved for overlay screen-on test seam; actual windows are owned by overlayController.
    private var capsuleView: View? = null
    private lateinit var overlayController: RuntimeCapsuleOverlayController
    private var state: MutableState<AgentOverlayState> = mutableStateOf(AgentOverlayState.Initial)
    private val virtualDisplayState: MutableState<VirtualDisplaySnapshot>
        get() = overlayController.virtualDisplayState

    override fun onCreate() {
        super.onCreate()
        Prefs.initLocal(this)
        activeInstance = this
        dispatchRuntimeIngress("runtime_reconcile_ledger_failed") { reconcileLedger(this) }
        savedStateRegistryController.performRestore(null)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)

        overlayController = RuntimeCapsuleOverlayController(
            context = this,
            owner = this,
            serviceScope = serviceScope,
            mainHandler = mainHandler,
            guiControl = guiControl,
            callbacks = object : RuntimeCapsuleOverlayController.Callbacks {
                override fun shownRunId(): String? = displayedRun?.runId
                override fun onPause(runId: String?) = requestPause(runId)
                override fun onResume() = requestResume()
                override fun onStop(runId: String?) = requestStop(runId)
                override fun onSupplement(runId: String?, text: String) = requestSupplement(runId, text)
                override fun onDismissResult(runId: String?) = dismissResult(displayedRun?.takeIf { it.runId == runId } ?: displayedRun)
                override fun onKeepScreenOnChanged(enabled: Boolean) {
                    keepScreenOnState.value = enabled
                    capsuleView?.keepScreenOn = enabled
                }
            },
            overlayHost = OverlayHost.shared,
        )
        state = overlayController.state

        serviceScope.launch { guiControl.state.collect(::applyGuiControlState) }
        serviceScope.launch {
            VirtualDisplayController.snapshots.collect { snapshot ->
                val visibilityChanged = overlayController.onVirtualDisplaySnapshot(snapshot, displayedRun?.runId)
                if (visibilityChanged) displayedRun?.let(::syncActiveRunOverlayVisibility)
            }
        }
    }

    override fun onBind(intent: Intent): IBinder? {
        if (intent.action != AgentRuntimeWire.ACTION_BIND) return null
        return serviceMessenger.binder
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action != ACTION_KEEP_ALIVE || runs.all().isEmpty()) {
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    override fun onUnbind(intent: Intent?): Boolean {
        if (runs.all().isNotEmpty()) {
            AndroidAgentLogger.debug { "Agent runtime client unbound while run is active; detached run continues" }
        }
        return false
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::overlayController.isInitialized) overlayController.onConfigurationChanged()
    }

    override fun onDestroy() {
        ingress.shutdown()
        val liveRuns = runs.all()
        val displaySnapshot = VirtualDisplayController.snapshots.value
        val ownersToRelease = liveRuns.mapTo(linkedSetOf()) { it.runId }
        displaySnapshot.ownerRunId.takeIf(String::isNotBlank)?.let(ownersToRelease::add)
        displaySnapshot.previewOwnerRunId.takeIf(String::isNotBlank)?.let(ownersToRelease::add)
        displayedRun?.runId?.let(ownersToRelease::add)
        if (activeInstance === this) activeInstance = null
        setKeepScreenOn(false)
        liveRuns.forEach { run ->
            run.session.controller.cancel()
            failBeforeExecution(run, "Agent Runtime 服务已停止")
        }
        displayedRun = null
        serviceScope.cancel()
        AgentExecutionService.updateRunStatus(this, null, activeRunCount = 0)
        ipc.shutdown()
        mainHandler.removeCallbacksAndMessages(null)
        VirtualDisplayController.releaseOwnedByRuns(this, ownersToRelease)
        if (::overlayController.isInitialized) overlayController.destroy()
        capsuleView = null
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        super.onDestroy()
    }

    private class IncomingHandler(service: AgentRuntimeService) : Handler(Looper.getMainLooper()) {
        private val owner = java.lang.ref.WeakReference(service)

        override fun handleMessage(msg: Message) {
            val service = owner.get()
            if (service == null || service.destroyed) {
                if (msg.what == AgentRuntimeWire.MSG_START_RUN) AgentRuntimeWire.closeImageDescriptors(msg.data)
                return
            }
            try {
                service.handleIncomingMessage(msg)
            } catch (failure: Exception) {
                runCatching { AgentRuntimeWire.closeImageDescriptors(msg.data) }
                AndroidAgentLogger.warnThrottled("runtime_invalid_message") {
                    "Agent runtime rejected malformed message: type=${failure.safeLogType()}"
                }
            }
        }
    }

    private fun handleIncomingMessage(msg: Message) {
        val isNexo = AgentRuntimeCallerPolicy.isNexoUid(msg.sendingUid, Process.myUid())
        val externalSource = if (isNexo) null else ipc.externalHandoffSource(msg.sendingUid)
        if (!isNexo && externalSource == null) {
            if (msg.what == AgentRuntimeWire.MSG_START_RUN) AgentRuntimeWire.closeImageDescriptors(msg.data)
            return
        }
        when (msg.what) {
            AgentRuntimeWire.MSG_START_RUN -> handleStartRunMessage(msg, externalSource, isNexo)
            AgentRuntimeWire.MSG_CANCEL -> {
                val runId = msg.data?.let(AgentRuntimeWire::runIdFromBundle).orEmpty()
                if (runId.isNotBlank()) dispatchRuntimeIngress("runtime_cancel_ingress_failed") {
                    runs.get(runId)?.takeIf {
                        AgentRuntimeCallerPolicy.mayAccessRun(externalSource, it.request.handoff?.source)
                    }?.let { run ->
                        runApplicationApi.cancel(NexoRunMapper.fromLegacy(run.request).request.runId, "user_request")
                    }
                }
            }
            AgentRuntimeWire.MSG_ACK_RESULT -> {
                val runId = AgentRuntimeWire.runIdFromBundle(msg.data ?: return)
                ipc.dispatchResultIoSuspend {
                    val live = runs.get(runId)
                    if (AgentRuntimeCallerPolicy.mayAccessRun(externalSource, live?.request?.handoff?.source)) {
                        AgentRuntimeResultStore.remove(this@AgentRuntimeService, runId)
                    } else {
                        AgentRuntimeResultStore.remove(this@AgentRuntimeService, runId, externalSource)
                    }
                }
            }
            AgentRuntimeWire.MSG_READ_CONTEXT_RESULT -> {
                val runId = AgentRuntimeWire.runIdFromBundle(msg.data ?: return)
                val owner = msg.data.getString("context_owner").orEmpty()
                val replyTo = msg.replyTo
                ipc.dispatchResultIoSuspend {
                    val target = AgentRuntimeResultStore.readOwned(this@AgentRuntimeService, runId, owner)
                        ?.takeIf { AgentRuntimeCallerPolicy.mayAccessRun(externalSource, it.handoff.source) }
                    ipc.sendResultNow(
                        replyTo,
                        target?.result ?: AgentRuntimeWire.RunResult(runId, false, "", "完整运行结果不可用", contextSnapshotRef = runId),
                    )
                }
            }
            AgentRuntimeWire.MSG_DRAIN_RESULTS -> ipc.sendDrainedResults(
                msg.replyTo,
                msg.data?.getBoolean("complete_result_refs") == true,
                externalSource ?: msg.data?.getString("handoff_source"),
                msg.data?.getLong(AgentRuntimeWire.KEY_RESULT_AFTER_CREATED_AT, Long.MIN_VALUE) ?: Long.MIN_VALUE,
                msg.data?.getString(AgentRuntimeWire.KEY_RESULT_AFTER_RUN_ID).orEmpty(),
            )
            AgentRuntimeWire.MSG_QUERY_ACTIVE_RUN -> ipc.sendActiveRun(msg.replyTo, externalSource)
            AgentRuntimeWire.MSG_QUERY_ACTIVE_RUNS -> ipc.sendActiveRuns(msg.replyTo, externalSource)
            AgentRuntimeWire.MSG_SUPPLEMENT -> if (isNexo) handleSupplementMessage(msg)
            AgentRuntimeWire.MSG_RUN_CONTROL -> if (isNexo) handleRunControlMessage(msg)
            AgentRuntimeWire.MSG_SAVE_OWNER_GOAL -> if (isNexo) {
                val data = msg.data ?: return
                val replyTo = msg.replyTo ?: return
                ipc.saveOwnerGoal(data, replyTo)
            }
            AgentRuntimeWire.MSG_APPROVAL_DECISION -> if (isNexo) {
                val payload = msg.data?.let(AgentRuntimeWire::approvalDecisionFromBundle) ?: return
                val replyTo = msg.replyTo
                serviceScope.launch(Dispatchers.IO) {
                    val accepted = handleApprovalDecision(payload)
                    runCatching {
                        replyTo?.send(Message.obtain(null, AgentRuntimeWire.MSG_APPROVAL_DECISION_RESPONSE).apply {
                            data = AgentRuntimeWire.ackBundle(payload.runId).apply { putBoolean("accepted", accepted) }
                        })
                    }
                }
            }
            AgentRuntimeWire.MSG_ATTACH_RUN -> {
                val runId = AgentRuntimeWire.runIdFromBundle(msg.data ?: return)
                val replyTo = msg.replyTo
                dispatchRuntimeIngress(
                    operation = "runtime_attach_ingress_failed",
                    onRejected = { ipc.sendAttachRunResponse(runId, replyTo, attached = false) },
                ) {
                    if (!AgentRuntimeCallerPolicy.mayAccessRun(externalSource, runs.get(runId)?.request?.handoff?.source)) {
                        ipc.sendAttachRunResponse(runId, replyTo, attached = false)
                    } else ipc.attachRun(runId = runId, replyTo = replyTo)
                }
            }
        }
    }

    private fun handleStartRunMessage(msg: Message, externalSource: String?, isNexo: Boolean) {
        val data = msg.data ?: run {
            ipc.finishWithFailure("Agent Runtime 请求缺少消息体", msg.replyTo)
            return
        }
        val incoming = runCatching { AgentRuntimeWire.incomingRunRequestFromBundle(data) }.getOrElse { throwable ->
            AndroidAgentLogger.warnThrottled("runtime_invalid_start_request") {
                "Agent runtime rejected invalid start request: type=${throwable.safeLogType()}"
            }
            ipc.finishWithFailure("Agent Runtime 请求格式无效", msg.replyTo)
            return
        }
        val request = incoming.request
        if (request.runId.isBlank() || (request.operation != AgentRuntimeWire.OP_COMPACT && !request.resumeFromApproval &&
                request.prompt.isBlank() && incoming.images.isEmpty() && !incoming.hasDeferredPrompt)) {
            incoming.close()
            ipc.finishWithFailure("Agent Runtime 请求缺少 runId 或用户输入", msg.replyTo)
            return
        }
        if (!AgentRuntimeCallerPolicy.mayStartRun(externalSource, request.handoff?.source, request.operation)) {
            incoming.close()
            ipc.finishWithFailure("Agent Runtime 请求来源不匹配", msg.replyTo)
            return
        }
        submitStartRun(incoming, msg.replyTo, isNexo)
    }

    private fun handleRunControlMessage(msg: Message) {
        val data = msg.data ?: return
        val runId = AgentRuntimeWire.runIdFromBundle(data)
        val run = runs.get(runId)
        val accepted = run != null && !run.preparing && !run.session.isTerminal && when (data.getString("command")) {
            "pause" -> { run.session.controller.pause(); true }
            "resume" -> { run.session.controller.resume(); true }
            else -> false
        }
        runCatching { msg.replyTo?.send(Message.obtain(null, AgentRuntimeWire.MSG_RUN_CONTROL_RESPONSE).apply {
            this.data = AgentRuntimeWire.ackBundle(runId).apply { putBoolean("accepted", accepted) }
        }) }
    }

    private fun handleSupplementMessage(msg: Message) {
        val id = AgentRuntimeWire.runIdFromBundle(msg.data)
        val text = msg.data.getString("supplement_text").orEmpty().trim()
        val queueId = msg.data.getString("queue_id")
        val sourcePluginIds = msg.data.getStringArrayList("source_plugin_ids").orEmpty().toSet()
        val sourcePluginRequests = msg.data.getStringArrayList("source_plugin_request_ids").orEmpty().toSet()
        val replyTo = msg.replyTo
        dispatchRuntimeIngress(
            operation = "runtime_supplement_ingress_failed",
            onRejected = {
                runCatching {
                    replyTo?.send(Message.obtain(null, AgentRuntimeWire.MSG_SUPPLEMENT_RESPONSE).apply {
                        data = AgentRuntimeWire.ackBundle(id).apply { putBoolean("accepted", false) }
                    })
                }
            },
        ) {
            val run = runs.get(id)
            val receipt = run?.takeIf { text.length in 1..12_000 }
                ?.supplement(text, queueId, sourcePluginIds, sourcePluginRequests)
            val accepted = receipt != null
            if (receipt != null) {
                PluginChatAudit.linkRun(
                    applicationContext, NexoRunMapper.canonicalRunId(id).value, sourcePluginRequests, "supplement", receipt.index,
                )
            }
            if (accepted) mainHandler.post(::publishExecutionState)
            runCatching {
                replyTo?.send(Message.obtain(null, AgentRuntimeWire.MSG_SUPPLEMENT_RESPONSE).apply {
                    data = AgentRuntimeWire.ackBundle(id).apply { putBoolean("accepted", accepted) }
                })
            }
        }
    }

    private suspend fun handleApprovalDecision(payload: AgentRuntimeWire.ApprovalDecisionPayload): Boolean =
        RuntimeServiceApprovalAndPrep.handleApprovalDecision(
            context = this,
            payload = payload,
            suspendedRequests = suspendedRequests,
            startResumedRun = { resumed ->
                startRun(resumed, RuntimeServiceApprovalAndPrep.takeSuspendedReply(suspendedReplyMessengers, payload.runId, resumed.resumedFromRunId))
            },
        ).also { if (!payload.approved) RuntimeServiceApprovalAndPrep.clearSuspendedReply(suspendedReplyMessengers, payload.runId) }

    private fun submitStartRun(incoming: AgentRuntimeWire.IncomingRunRequest, replyTo: Messenger?, isNexoProcess: Boolean) {
        ingress.submitStart(
            closeRequest = incoming::close,
            onStopped = { point ->
                if (point == RuntimeIngressQueue.StopPoint.AFTER_ENQUEUE) ipc.sendRequestIngestedTo(replyTo, incoming.request.runId)
                ipc.sendResultNow(replyTo, AgentRuntimeWire.RunResult(incoming.request.runId, false, "", "Agent Runtime 服务已停止"))
            },
            onFailed = { failure ->
                AndroidAgentLogger.warnThrottled("runtime_ingress_failed") {
                    "Agent runtime ingress failed: type=${failure.safeLogType()}"
                }
                if (destroyed) ipc.sendResultNow(replyTo, AgentRuntimeWire.RunResult(incoming.request.runId, false, "", "Agent Runtime 服务已停止"))
                else ipc.sendResultTo(replyTo, AgentRuntimeWire.RunResult(incoming.request.runId, false, "", "Agent Runtime 无法受理请求"))
            },
        ) { ingestRunRequest(incoming, replyTo, isNexoProcess) }
    }

    private fun dispatchRuntimeIngress(operation: String, onRejected: () -> Unit = {}, block: () -> Unit) = ingress.dispatch(
        onRejected = onRejected,
        onDispatchRejected = { AndroidAgentLogger.info("Agent runtime ingress deferred after service stop") },
        onFailed = { failure ->
            AndroidAgentLogger.warnThrottled(operation) { "Agent runtime ingress operation failed: type=${failure.safeLogType()}" }
        },
        operation = block,
    )

    private fun ingestRunRequest(incoming: AgentRuntimeWire.IncomingRunRequest, replyTo: Messenger?, isNexoProcess: Boolean) {
        val entry = incoming.request
        val admitted = if (isNexoProcess) entry else entry.copy(config = entry.config.forHookSnapshot())
        val run = admitRun(admitted, replyTo, incoming) ?: return
        serviceScope.launch(Dispatchers.IO) {
            val prepared = runCatching {
                RuntimeServiceApprovalAndPrep.prepareIncomingRequest(incoming, run, isNexoProcess)
            }
            mainHandler.post {
                run.releaseIncoming()
                if (destroyed || !runs.contains(run)) return@post
                if (run.session.controller.isCancelled) {
                    failBeforeExecution(run, "已停止")
                    return@post
                }
                prepared.fold(
                    onSuccess = { request ->
                        val permissions = AgentRuntimePolicy.permissions(Prefs.localAgentPreferences())
                        run.prepared(request.copy(config = AgentRuntimePolicy.constrain(request.config, permissions)))
                        executePreparedRun(run)
                    },
                    onFailure = { throwable ->
                        AndroidAgentLogger.warnThrottled("runtime_request_prepare_failed") {
                            "Agent runtime request preparation failed: type=${throwable.safeLogType()}"
                        }
                        failBeforeExecution(
                            run,
                            when (throwable) {
                                is AgentRuntimeImageTransfer.ImageTransferException -> throwable.message ?: "Agent Runtime 无法读取图片"
                                is RuntimeServiceApprovalAndPrep.RuntimeConfigUnavailableException -> "请先在 Nexo 中配置可用的模型"
                                else -> "Agent Runtime 无法准备请求"
                            },
                        )
                    },
                )
            }
        }
    }

    private fun startRun(request: AgentRuntimeWire.RunRequest, replyTo: Messenger? = null) {
        dispatchRuntimeIngress(
            operation = "runtime_start_ingress_failed",
            onRejected = { ipc.sendResultNow(replyTo, AgentRuntimeWire.RunResult(request.runId, false, "", "Agent Runtime 服务已停止")) },
        ) {
            val run = admitRun(request, replyTo) ?: return@dispatchRuntimeIngress
            run.prepared(request)
            executePreparedRun(run)
        }
    }

    private fun admitRun(
        request: AgentRuntimeWire.RunRequest,
        replyTo: Messenger?,
        incoming: AgentRuntimeWire.IncomingRunRequest? = null,
    ): RuntimeRunRegistry.Run? {
        if (destroyed) {
            incoming?.close()
            ipc.sendRequestIngestedTo(replyTo, request.runId)
            ipc.sendResultNow(replyTo, AgentRuntimeWire.RunResult(request.runId, false, "", "Agent Runtime 服务已停止"))
            return null
        }
        val admission = try {
            runApplicationApi.admit(request, resolveContext = runContextResolver::resolve) { durableExecution ->
                RuntimeServiceApprovalAndPrep.buildAdmittedRun(
                    context = this,
                    request = request,
                    replyTo = replyTo,
                    incoming = incoming,
                    durableExecution = durableExecution,
                    runApplicationApi = runApplicationApi,
                    runs = runs,
                    ipc = ipc,
                    onSlotReleased = { activeInstance?.let { active -> active.mainHandler.post { active.onRunSlotReleased() } } },
                )
            }
        } catch (failure: Exception) {
            incoming?.close()
            ipc.sendRequestIngestedTo(replyTo, request.runId)
            AndroidAgentLogger.error("Canonical run admission failed: type=${failure.safeLogType()}")
            ipc.sendResultTo(replyTo, AgentRuntimeWire.RunResult(request.runId, false, "", "执行记录无法保存，本次任务未启动"))
            return null
        }

        if (destroyed) {
            when (admission) {
                is RuntimeRunRegistry.Admission.Accepted -> {
                    admission.run.session.controller.cancel()
                    failBeforeExecution(admission.run, "Agent Runtime 服务已停止")
                }
                else -> {
                    incoming?.close()
                    ipc.sendRequestIngestedTo(replyTo, request.runId)
                    ipc.sendResultNow(replyTo, AgentRuntimeWire.RunResult(request.runId, false, "", "Agent Runtime 服务已停止"))
                }
            }
            return null
        }

        val run = when (admission) {
            is RuntimeRunRegistry.Admission.Accepted -> admission.run.also {
                if (replyTo != null) liveReplyMessengers[request.runId] = replyTo
            }
            is RuntimeRunRegistry.Admission.Duplicate -> {
                incoming?.close()
                ipc.sendRequestIngestedTo(replyTo, request.runId)
                if (replyTo != null) {
                    val attached = admission.run.session.attach(
                        eventSink = { event -> ipc.sendEventTo(replyTo, event) },
                        resultSink = { result -> ipc.sendResultTo(replyTo, result) },
                    )
                    if (!attached) ipc.sendResultTo(replyTo, AgentRuntimeWire.RunResult(
                        request.runId, false, "", "任务已结束，请恢复完整结果",
                        contextSnapshotRef = request.runId, operation = request.operation,
                    ))
                }
                return null
            }
            is RuntimeRunRegistry.Admission.Rejected -> {
                incoming?.close()
                ipc.sendRequestIngestedTo(replyTo, request.runId)
                AndroidAgentLogger.debug { "Agent runtime request rejected: code=${admission.code}" }
                ipc.sendResultTo(replyTo, AgentRuntimeWire.RunResult(
                    request.runId, false, "", admission.message, failureCode = admission.code,
                    operation = request.operation, rewriteTargetMessageId = request.rewriteTargetMessageId,
                ))
                return null
            }
        }

        val isBackgroundTaskRun =
            request.handoff?.source == AgentRuntimeWire.SCHEDULED_TASK_HANDOFF_SOURCE ||
                request.handoff?.source == AgentRuntimeWire.A2A_HANDOFF_SOURCE ||
                request.modelSessionId.startsWith("scheduled-task:")
        val allowBoundFallback = RootAccess.isGranted || isBackgroundTaskRun
        val executionHeld = AgentExecutionService.acquire(this, "run:${request.runId}", allowBoundFallback = allowBoundFallback) {
            mainHandler.post { cancelRun(request.runId) }
        }
        if (!executionHeld && !allowBoundFallback) {
            failBeforeExecution(run, "无法启动后台执行服务，请返回 Nexo 后重试")
            return null
        }
        admission.replacedRuns.forEach { cancelRun(it.runId) }
        runCatching {
            startService(Intent(this, AgentRuntimeService::class.java).setAction(ACTION_KEEP_ALIVE))
        }.onFailure { throwable ->
            AndroidAgentLogger.warnThrottled("runtime_keep_alive_start_failed") {
                "Agent runtime keep-alive start failed: type=${throwable.safeLogType()}"
            }
        }
        publishExecutionState()
        return run
    }

    private fun onRunSlotReleased() {
        if (destroyed) return
        publishExecutionState()
        updateKeepScreenOn()
        if (runs.all().isEmpty() && displayedRun == null && !guiControl.state.value.userPaused) stopSelf()
    }

    private fun failBeforeExecution(run: RuntimeRunRegistry.Run, message: String) {
        if (!run.claimExecution()) return
        run.releaseIncoming()
        val result = AgentRuntimeWire.RunResult(
            run.runId, false, "", message,
            operation = run.request.operation, rewriteTargetMessageId = run.request.rewriteTargetMessageId,
        )
        ipc.dispatchResultIoSuspend {
            run.session.completeSuspend(result) { publishResult ->
                runCatching { ipc.persistRunArtifacts(run.snapshotRequest(), publishResult, emptyList()) }
                    .onFailure { throwable ->
                        AndroidAgentLogger.error("Agent runtime preparation result persistence failed: type=${throwable.safeLogType()}")
                    }
            }
        }
    }

    private fun executePreparedRun(run: RuntimeRunRegistry.Run) {
        if (!runs.contains(run) || !run.claimExecution()) return
        val screenOnBinding = run.session.controller.register { mainHandler.post(::updateKeepScreenOn) }
        serviceScope.launch(Dispatchers.IO) {
            try {
                if (destroyed) run.session.controller.cancel()
                executeRun(run)
            } catch (cancelled: CancellationException) {
                run.session.cancel("已停止")
            } catch (failure: Exception) {
                AndroidAgentLogger.error("Runtime execution failed: type=${failure.safeLogType()}")
                run.session.cancel("执行意外中止，请核对运行记录")
            } finally {
                screenOnBinding.close()
            }
        }
    }

    private suspend fun executeRun(run: RuntimeRunRegistry.Run) {
        val outcome = AgentRuntimeRunExecutor(
            context = this,
            guiControl = guiControl,
            currentPermissions = ::currentRuntimePermissions,
            snapshotRequest = run::snapshotRequest,
            onAcceptedEvent = { event, _ -> handleAcceptedRunEvent(run, event) },
            persistArtifacts = ipc::persistRunArtifacts,
        ).execute(run.session, run.request)

        if (outcome.suspendedForApproval) {
            val snap = run.snapshotRequest()
            val canonicalId = NexoRunMapper.canonicalRunId(run.runId).value
            suspendedRequests[run.runId] = snap
            suspendedRequests[canonicalId] = snap
            SuspendedRunRequestStore.save(this, snap)
            liveReplyMessengers.remove(run.runId)?.let { liveReply ->
                suspendedReplyMessengers[run.runId] = liveReply
                suspendedReplyMessengers[canonicalId] = liveReply
                snap.resumedFromRunId?.takeIf(String::isNotBlank)?.let { suspendedReplyMessengers[it] = liveReply }
            }
            mainHandler.post {
                if (destroyed) return@post
                if (displayedRun === run) {
                    displayedRun = null
                    if (::overlayController.isInitialized) overlayController.removeOverlayWindows()
                }
                updateKeepScreenOn()
                publishExecutionState()
            }
            return
        }
        if (!outcome.shouldUpdateHost) {
            liveReplyMessengers.remove(run.runId)
            return
        }
        liveReplyMessengers.remove(run.runId)
        postTerminalOverlay(
            run = run,
            result = outcome.result,
            completedContext = outcome.response?.let { completedResponse ->
                outcome.completedRequest?.let { completedRequest ->
                    RuntimeRunRegistry.CompletedContext(request = completedRequest, response = completedResponse)
                }
            },
        )
    }

    private fun handleAcceptedRunEvent(run: RuntimeRunRegistry.Run, event: AgentEvent) {
        if (event is AgentEvent.GuiControlChanged) {
            run.guiStatus = event.status
            if (event.status == GuiControlStatus.Acquired) lastGuiOwnerRunId = run.runId
        }
        mainHandler.post {
            if (destroyed) return@post
            val guiState = guiControl.state.value
            val ownsGui = guiState.ownerRunId == run.runId
            if (event is AgentEvent.GuiControlChanged && event.status == GuiControlStatus.Acquired &&
                !guiState.userPaused && lastGuiOwnerRunId == run.runId && (ownsGui || guiState.ownerRunId == null)) {
                bindDisplayedRun(run)
            }
            if (AgentOverlayVisibilityPolicy.shouldRecordForegroundExecution(event, true)) {
                run.hasExecutedForegroundTool = true
            }
            runCatching {
                run.overlayState = run.overlayState.applyEvent(event)
                if (displayedRun === run && ownsGui && !run.session.isTerminal) {
                    state.value = run.overlayState
                    syncActiveRunOverlayVisibility(run)
                }
                publishExecutionState()
            }.onFailure { throwable ->
                AndroidAgentLogger.warnThrottled("runtime_overlay_event_failed") {
                    "Agent runtime overlay event failed: type=${throwable.safeLogType()}"
                }
            }
        }
    }

    private fun postTerminalOverlay(
        run: RuntimeRunRegistry.Run,
        result: AgentRuntimeWire.RunResult,
        completedContext: RuntimeRunRegistry.CompletedContext? = null,
    ) {
        mainHandler.post {
            if (destroyed) return@post
            run.completedContext = completedContext
            val guiState = guiControl.state.value
            if (lastGuiOwnerRunId != run.runId || guiState.userPaused ||
                (guiState.ownerRunId != null && guiState.ownerRunId != run.runId)) return@post
            bindDisplayedRun(run)
            updateKeepScreenOn()
            runCatching {
                val finalState = if (result.ok) {
                    state.value.copy(
                        phase = AgentOverlayPhase.FINISHED,
                        status = AgentOverlayStatus.ResultReady,
                        detailText = result.content.trim().ifBlank { state.value.detailText },
                    )
                } else {
                    AgentOverlayState(
                        phase = AgentOverlayPhase.FAILED,
                        status = if (result.error == "已停止") AgentOverlayStatus.Stopped else AgentOverlayStatus.RunFailed,
                        detailText = result.error.orEmpty(),
                    )
                }
                val shouldShowCard = AgentOverlayVisibilityPolicy.shouldShowResultCard(
                    hasExecutedForegroundTool = run.hasExecutedForegroundTool,
                    handoffSource = run.request.handoff?.source,
                    nexoUiInForeground = NexoUiPresence.isForeground,
                )
                overlayController.enterFinalState(finalState, run.runId, run.request.handoff, shouldShowCard)
            }.onFailure { throwable ->
                AndroidAgentLogger.warnThrottled("runtime_terminal_overlay_failed") {
                    "Agent runtime terminal overlay failed: type=${throwable.safeLogType()}"
                }
            }
        }
    }

    private fun requestStop(runId: String?) {
        if (runId == null) {
            if (!guiControl.state.value.userPaused && displayedRun?.runId == null && guiControl.state.value.ownerRunId == null) {
                dismissAndStop()
            }
            return
        }
        dispatchRuntimeIngress("runtime_stop_ingress_failed") {
            val exists = runs.get(runId) != null
            mainHandler.post {
                if (exists) cancelRun(runId)
                else if (!guiControl.state.value.userPaused && displayedRun?.runId == runId && guiControl.state.value.ownerRunId == null) {
                    dismissAndStop()
                }
            }
        }
    }

    private fun cancelRun(runId: String) {
        if (runId.isBlank()) return
        val run = runs.get(runId) ?: return
        if (run.preparing) {
            run.session.controller.cancel()
            failBeforeExecution(run, "已停止")
            return
        }
        val session = run.session
        if (!session.isTerminal) {
            session.controller.cancel()
            run.overlayState = run.overlayState.copy(status = AgentOverlayStatus.Stopping)
            if (displayedRun === run && !guiControl.state.value.userPaused) state.value = run.overlayState
            updateKeepScreenOn()
            publishExecutionState()
        }
    }

    private fun requestPause(runId: String?) {
        if (runId != null) guiControl.pauseForUser(runId)
    }

    private fun requestResume() {
        guiControl.resumeForUser()
    }

    private fun requestSupplement(runId: String?, text: String) {
        val supplementText = text.trim()
        if (supplementText.isBlank()) return
        val run = displayedRun?.takeIf { it.runId == runId } ?: return
        if (guiControl.state.value.userPaused && guiControl.state.value.ownerRunId == null) return
        overlayController.setCapsuleInputMode(focusable = false)
        runs.get(run.runId)?.let { active ->
            val event = active.supplement(supplementText)
            if (event == null) {
                if (!active.session.isTerminal) {
                    state.value = state.value.copy(status = AgentOverlayStatus.Finishing)
                    return
                }
            } else {
                AndroidAgentLogger.info("Agent runtime supplement received: index=${event.index}, chars=${event.text.length}")
                active.overlayState = active.overlayState.applyEvent(event)
                state.value = active.overlayState
                return
            }
        }
        val completed = run.completedContext ?: return
        if (completed.request.operation != AgentRuntimeWire.OP_CHAT ||
            completed.request.handoff?.source != AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE) {
            state.value = state.value.copy(status = AgentOverlayStatus.ContinuationUnavailable)
            return
        }
        startRun(AgentContinuationBuilder.build(completed.request, completed.response, supplementText))
    }

    private fun suppressQuietProgressOverlay(run: RuntimeRunRegistry.Run?): Boolean {
        val control = guiControl.state.value
        return RunProgressPresentation.hideAmbientOverlay(
            quiet = run?.request?.quietProgress == true,
            needsUserControl = control.userPaused || control.accessibilityWaiting || virtualDisplayState.value.visible ||
                (control.ownerRunId == run?.runId && !AgentExecutionService.hasVisibleControlNotification()),
        )
    }

    private fun syncActiveRunOverlayVisibility(run: RuntimeRunRegistry.Run?) {
        val suppressInUi = AgentOverlayVisibilityPolicy.shouldSuppressOverlayInNexoUi(
            handoffSource = run?.request?.handoff?.source,
            nexoUiInForeground = NexoUiPresence.isForeground,
            virtualDisplayActive = virtualDisplayState.value.visible,
        )
        if (suppressQuietProgressOverlay(run) || suppressInUi) {
            overlayController.setAllowInForeground(false)
            overlayController.removeAmbientWindows()
        } else {
            overlayController.showOverlay(allowInForeground = !suppressInUi && NexoUiPresence.isForeground)
        }
    }

    private fun handleNexoUiVisibilityChanged() {
        if (destroyed) return
        OverlayHost.shared.onForegroundChanged(NexoUiPresence.isForeground)
        val run = displayedRun ?: return
        val suppress = AgentOverlayVisibilityPolicy.shouldSuppressOverlayInNexoUi(
            handoffSource = run.request.handoff?.source,
            nexoUiInForeground = NexoUiPresence.isForeground,
            virtualDisplayActive = virtualDisplayState.value.visible,
        )
        if (overlayController.isResultCardVisible) {
            if (suppress) dismissResult(run)
            return
        }
        val guiState = guiControl.state.value
        val activeGuiRun = guiState.userPaused || (guiState.ownerRunId == run.runId && !run.session.isTerminal)
        if (!activeGuiRun) return
        if (suppress || suppressQuietProgressOverlay(run)) {
            overlayController.setAllowInForeground(false)
            overlayController.removeAmbientWindows()
        } else {
            state.value = run.overlayState
            overlayController.showOverlay(allowInForeground = !suppress && NexoUiPresence.isForeground)
        }
    }

    private fun updateKeepScreenOn() {
        val guiState = guiControl.state.value
        val session = guiState.ownerRunId?.let(runs::get)?.session
        setKeepScreenOn(
            !guiState.userPaused && session != null && !session.isTerminal &&
                !session.controller.isCancelled && !session.controller.isPaused,
        )
    }

    private fun setKeepScreenOn(enabled: Boolean) {
        keepScreenOnState.value = enabled
        capsuleView?.keepScreenOn = enabled
        if (::overlayController.isInitialized) overlayController.setKeepScreenOn(enabled)
    }

    private fun applyGuiControlState(guiState: GuiControlCoordinator.State) {
        if (destroyed) return
        val owner = guiState.ownerRunId?.let(runs::get)
        if (owner != null && displayedRun !== owner) {
            bindDisplayedRun(owner)
            if (!owner.request.quietProgress) AgentHapticFeedback.perform(this, AgentHapticFeedback.Type.RUN_STARTED)
        }
        overlayController.clearPendingVirtualTakeoverIfOwnerChanged(guiState.ownerRunId)
        when {
            guiState.userPaused -> {
                state.value = (owner?.overlayState ?: AgentOverlayState.Initial).copy(
                    phase = AgentOverlayPhase.PAUSED,
                    status = AgentOverlayStatus.Paused,
                    detailText = "手机操作已暂停",
                )
                owner?.overlayState = state.value
                syncActiveRunOverlayVisibility(owner ?: displayedRun)
            }
            owner != null -> {
                if (owner.overlayState.phase == AgentOverlayPhase.PAUSED) {
                    owner.overlayState = owner.overlayState.copy(
                        phase = AgentOverlayPhase.RUNNING,
                        status = AgentOverlayStatus.Continuing,
                        detailText = "",
                    )
                }
                state.value = owner.overlayState
                syncActiveRunOverlayVisibility(owner)
            }
            else -> overlayController.removeAmbientWindows()
        }
        updateKeepScreenOn()
        publishExecutionState()
    }

    private fun bindDisplayedRun(run: RuntimeRunRegistry.Run) {
        if (displayedRun === run) return
        displayedRun?.completedContext = null
        displayedRun = run
        overlayController.bindDisplayedRun(run.runId)
    }

    private fun publishExecutionState() {
        val guiState = guiControl.state.value
        val activeRuns = runs.all().filterNot { it.session.isTerminal }
        val visibleRun = RunProgressPresentation.visibleRun(activeRuns, guiState.ownerRunId, id = { it.runId }, quiet = { it.request.quietProgress })
        val status = if (visibleRun != null && visibleRun.runId == guiState.ownerRunId && guiState.userPaused) {
            AgentOverlayStatus.Paused
        } else visibleRun?.overlayState?.status
        val guiRun = guiState.ownerRunId?.let(runs::get) ?: displayedRun?.takeIf { guiState.userPaused }
        AgentExecutionService.updateRunStatus(
            this, status, activeRunCount = activeRuns.size,
            quietGuiControl = guiRun?.takeIf { it.request.quietProgress && (!it.session.isTerminal || guiState.userPaused) }
                ?.let { RunProgressPresentation.GuiAction(it.runId, resume = guiState.userPaused) },
        )
    }

    private fun dismissResult(run: RuntimeRunRegistry.Run?) {
        if (run != null && displayedRun === run && lastGuiOwnerRunId == run.runId &&
            guiControl.state.value.ownerRunId == null && !guiControl.state.value.userPaused) {
            dismissAndStop()
        }
    }

    private fun dismissAndStop() {
        val dismissedRunId = displayedRun?.runId
        displayedRun?.completedContext = null
        displayedRun = null
        dismissedRunId?.let(VirtualDisplayController::selectRun)
        if (::overlayController.isInitialized) overlayController.removeOverlayWindows()
        if (runs.all().isEmpty() && !guiControl.state.value.userPaused) {
            VirtualDisplayController.releaseAll(this)
            stopSelf()
        }
    }

    private fun currentRuntimePermissions(): AgentRuntimePolicy.Permissions =
        AgentRuntimePolicy.permissions(Prefs.localAgentPreferences())

    companion object {
        private val processRuns = RuntimeRunRegistry()
        private val suspendedRequests = ConcurrentHashMap<String, AgentRuntimeWire.RunRequest>()
        private val liveReplyMessengers = ConcurrentHashMap<String, Messenger>()
        private val suspendedReplyMessengers = ConcurrentHashMap<String, Messenger>()

        internal fun submitFromGateway(request: AgentRuntimeWire.RunRequest): Boolean =
            activeInstance?.takeIf { !it.destroyed }?.also { it.startRun(request) } != null

        internal fun reconcileLedger(context: Context) = processRuns.reconcileLedger { activeRoots ->
            NexoExecutionStore.get(context).reconcileAbandonedRuns(System.currentTimeMillis(), activeRoots)
        }

        internal fun findLiveRun(canonicalId: RunId, rawRunId: String): RuntimeRunRegistry.Run? =
            processRuns.get(rawRunId) ?: processRuns.all().firstOrNull {
                NexoRunMapper.canonicalRunId(it.runId) == canonicalId
            }

        internal fun cancelLiveRun(runId: String) {
            val instance = activeInstance ?: return
            instance.mainHandler.post { instance.cancelRun(runId) }
        }

        internal suspend fun dispatchApprovalDecisionIfActive(payload: AgentRuntimeWire.ApprovalDecisionPayload): Boolean {
            val instance = activeInstance ?: return false
            return instance.handleApprovalDecision(payload)
        }

        @Volatile
        private var activeInstance: AgentRuntimeService? = null

        private val keepScreenOnState = MutableStateFlow(false)
        val keepScreenOn = keepScreenOnState.asStateFlow()

        internal fun onQuietGuiAction(action: RunProgressPresentation.GuiAction) {
            val instance = activeInstance ?: return
            val state = instance.guiControl.state.value
            val run = state.ownerRunId?.let(instance.runs::get) ?: instance.displayedRun?.takeIf { state.userPaused }
            if (run?.runId != action.runId || !run.request.quietProgress || action.resume != state.userPaused) return
            if (action.resume) {
                if (instance.overlayController.hasActiveVirtualOperation) return
                val snapshot = instance.virtualDisplayState.value
                if (snapshot.userControlling) instance.overlayController.resumeVirtualDisplay(run.runId, snapshot)
                else instance.requestResume()
            } else instance.requestPause(run.runId)
        }

        internal fun onNexoUiVisibilityChanged() {
            val instance = activeInstance ?: return
            instance.mainHandler.post { instance.handleNexoUiVisibilityChanged() }
        }

        private const val ACTION_KEEP_ALIVE = "io.github.mangi.nexo.agent.runtime.KEEP_ALIVE"
    }
}
