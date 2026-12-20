package io.github.mangi.nexo.agent.runtime

import io.github.zhh_lgtm.nexo.run.AgentRunProgressPolicy
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Messenger
import android.view.View
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import io.github.mangi.nexo.agent.device.RootAccess
import io.github.mangi.nexo.application.metrics.RunMetricsActions
import io.github.mangi.nexo.application.model.NexoModelCatalog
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
import io.github.mangi.nexo.data.repository.RuntimeConfigRepository
import io.github.zhh_lgtm.nexo.kernel.api.RunId
import io.github.zhh_lgtm.nexo.run.RuntimeIngressQueue
import java.util.concurrent.Executors
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * 模块进程内的通用 Agent Runtime（全协程执行、单事实源 [RunJournal]、零 `runBlocking`）。
 *
 * 悬浮胶囊、虚拟屏控制条与结果卡统一委托给 [RuntimeCapsuleOverlayController] 与 [OverlayHost]；
 * IPC 投递与结果持久化委托给 [RuntimeServiceIpcSupport]；请求准备与审批恢复分别委托给
 * [RuntimeServiceAdmission] 和 [RuntimeApprovalSuspensions]。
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
    private val incomingHandler = RuntimeServiceHandler(
        owner = this,
        dispatch = { owner, message -> owner.commands.handleIncomingMessage(message) },
        isStopped = { owner -> owner.destroyed },
        onInvalid = { failure ->
            AndroidAgentLogger.warnThrottled("runtime_invalid_message") {
                "Agent runtime rejected malformed message: type=${failure.safeLogType()}"
            }
        },
    )
    private val serviceMessenger = Messenger(incomingHandler)

    private val recoveryTarget by lazy {
        RuntimeRecoveryTarget(serviceMessenger.binder, ingress) { handleApprovalDecision(it, recovering = true) }
    }
    private val runs = processRuns
    private val runContextResolver by lazy { NexoRunContextResolver(this) }
    private val runApplicationApi by lazy {
        NexoRunApplicationApi(NexoExecutionStore.get(this), runs, ::cancelRun).also { api ->
            api.configureBackupGuard(this)
            api.configureModelPrices { config -> AgentTokenPriceStore(this).resolve(config.providerId, config.model) }
        }
    }
    private val guiControl = GuiControlCoordinator()
    private val serviceScope by lazy {
        io.github.mangi.nexo.NexoApp.scopeFor(application).service("AgentRuntimeService")
    }
    private val destroyed: Boolean get() = ingress.isStopped
    private val ipc: RuntimeServiceIpcSupport<RuntimeServiceRun> by lazy {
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

    private val admission: RuntimeServiceAdmission<RuntimeServiceRun> by lazy {
        RuntimeServiceAdmission(
            ingress = ingress,
            runs = runs,
            serviceScope = serviceScope,
            mainHandler = mainHandler,
            ipc = ipc,
            applicationApi = { runApplicationApi },
            resolveContext = { runContextResolver.resolve(it) },
            models = RuntimeRequestModels(
                oem = RuntimeConfigRepository::oemRuntimeConfigFor,
                oauth = RuntimeConfigRepository::oauthRuntimeConfigFor,
                primary = NexoModelCatalog::currentPrimaryRuntimeConfig,
                floatingAssistant = RuntimeConfigRepository::floatingAssistantRuntimeConfig,
            ),
            sessions = RuntimeSessionFactory(
                context = this,
                runs = runs,
                ipc = ipc,
                createController = { AgentRunController() },
                requireLocalProcessing = { id -> RecoveredRunInputStore(this).use { it.requireLocalProcessing(id) } },
                telemetry = { request, projectId ->
                    AgentRunTelemetry(
                        request,
                        projectId = projectId,
                        onSnapshot = RunMetricsActions.ingest(this)::record,
                        priceResolver = { provider, model -> AgentTokenPriceStore(this).resolve(provider, model) },
                    )
                },
                gateway = { runtimeGateway(this) },
                releaseExecution = { AgentExecutionService.release(it) },
                onSlotReleased = { activeInstance?.let { active -> active.mainHandler.post { active.onRunSlotReleased() } } },
                createRun = ::RuntimeServiceRun,
            ),
            localPermissions = { AgentRuntimePolicy.permissions(Prefs.localAgentPreferences()) },
            rootGranted = { RootAccess.isGranted },
            acquireExecution = { id, fallback, stop -> AgentExecutionService.acquire(this, id, fallback, stop) },
            keepAlive = { startService(Intent(this, AgentRuntimeService::class.java).setAction(ACTION_KEEP_ALIVE)) },
            cancelRun = ::cancelRun,
            execution = execution,
            publishExecutionState = ::publishExecutionState,
        )
    }

    private val execution: RuntimeServiceExecution<RuntimeServiceRun> by lazy {
        RuntimeServiceExecution(
            context = this,
            logger = AndroidAgentLogger,
            approvals = approvals,
            dispatchDecision = { handleApprovalDecision(it) },
            execute = ::executeRun,
            onSuspended = ::onRunSuspended,
            onTerminal = ::postTerminalOverlay,
            serviceScope = serviceScope,
            mainHandler = mainHandler,
            ipc = ipc,
            runs = runs,
            isStopped = { destroyed },
            onKeepScreenChanged = ::updateKeepScreenOn,
        )
    }

    private val commands: RuntimeServiceCommands<RuntimeServiceRun> by lazy {
        RuntimeServiceCommands(
            context = this,
            serviceScope = serviceScope,
            mainHandler = mainHandler,
            ingress = ingress,
            runs = runs,
            ipc = ipc,
            approvals = approvals,
            cancelExecution = { id, reason -> runApplicationApi.cancel(id, reason) },
            handleApprovalDecision = { handleApprovalDecision(it) },
            ingestRunRequest = { incoming, reply, local -> admission.ingestRunRequest(incoming, reply, local) },
            publishExecutionState = ::publishExecutionState,
        )
    }

    private val controls = RuntimeServiceControls(
        runs, ingress, mainHandler, { guiControl.state.value }, { displayedRun },
        completed = { it.completedContext }, start = { admission.startRun(it) },
    )
    private var displayedRun: RuntimeServiceRun? = null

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
        ingress.dispatchRuntimeIngress("runtime_reconcile_ledger_failed") { ledger.reconcileAbandoned(this) }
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
                override fun onStop(runId: String?) = controls.requestStop(runId, ::cancelRun, ::dismissAndStop)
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
        val ownersToRelease = controls.ownersToRelease(liveRuns, displaySnapshot.ownerRunId, displaySnapshot.previewOwnerRunId)
        if (activeInstance === this) activeInstance = null
        setKeepScreenOn(false)
        if (liveRuns.isNotEmpty()) execution.stop(liveRuns)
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

    private suspend fun handleApprovalDecision(payload: AgentRuntimeWire.ApprovalDecisionPayload, recovering: Boolean = false): Boolean =
        approvals.dispatchDecision(this, payload, ingress, { request, reply -> admission.admitPreparedRun(request, reply) }, recovering)

    private fun onRunSlotReleased() {
        if (destroyed) return
        publishExecutionState()
        updateKeepScreenOn()
        if (runs.all().isEmpty() && displayedRun == null && !guiControl.state.value.userPaused) stopSelf()
    }

    private suspend fun executeRun(run: RuntimeServiceRun): RuntimeExecutionOutcome<EntrySurfaceGuard> =
        AgentRuntimeRunExecutor(
            context = this,
            guiControl = guiControl,
            currentPermissions = { AgentRuntimePolicy.permissions(Prefs.localAgentPreferences()) },
            snapshotRequest = run::snapshotRequest,
            onAcceptedEvent = { event, _ -> handleAcceptedRunEvent(run, event) },
            persistArtifacts = ipc::persistRunArtifacts,
        ).execute(run.session, run.request)

    private fun onRunSuspended(run: RuntimeServiceRun) {
        if (displayedRun === run) {
            displayedRun = null
            if (::overlayController.isInitialized) overlayController.removeOverlayWindows()
        }
        updateKeepScreenOn()
        publishExecutionState()
    }

    private fun handleAcceptedRunEvent(run: RuntimeServiceRun, event: AgentEvent) {
        if (event is AgentEvent.GuiControlChanged) controls.recordControl(run, event)
        mainHandler.post {
            if (destroyed) return@post
            val guiState = guiControl.state.value
            val ownsGui = guiState.ownerRunId == run.runId
            if (event is AgentEvent.GuiControlChanged && event.status == GuiControlStatus.Acquired &&
                controls.canDisplay(run, guiState)) {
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
        run: RuntimeServiceRun,
        result: AgentRuntimeWire.RunResult,
        completedContext: CompletedRunContext? = null,
    ) {
        mainHandler.post {
            if (destroyed) return@post
            run.completedContext = completedContext
            val guiState = guiControl.state.value
            if (!controls.canDisplay(run, guiState)) return@post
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

    private fun cancelRun(runId: String) {
        execution.cancel(runId) { run ->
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
        controls.supplement(
            runId, text,
            clearFocus = { overlayController.setCapsuleInputMode(focusable = false) },
            received = { active, event ->
                AndroidAgentLogger.info("Agent runtime supplement received: index=${event.index}, chars=${event.text.length}")
                active.overlayState = active.overlayState.applyEvent(event)
                state.value = active.overlayState
            },
            finishing = { state.value = state.value.copy(status = AgentOverlayStatus.Finishing) },
            unavailable = { state.value = state.value.copy(status = AgentOverlayStatus.ContinuationUnavailable) },
        )
    }

    private fun suppressQuietProgressOverlay(run: RuntimeServiceRun?): Boolean {
        val control = guiControl.state.value
        return AgentRunProgressPolicy.hideAmbientOverlay(
            quiet = run?.request?.quietProgress == true || (run != null && AgentExecutionService.isPromoted(run.runId)),
            needsUserControl = control.userPaused || control.accessibilityWaiting || virtualDisplayState.value.visible ||
                (control.ownerRunId == run?.runId && !AgentExecutionService.hasVisibleControlNotification()),
        )
    }

    private fun syncActiveRunOverlayVisibility(run: RuntimeServiceRun?) {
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
        setKeepScreenOn(controls.keepScreenOn())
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

    private fun bindDisplayedRun(run: RuntimeServiceRun) {
        if (displayedRun === run) return
        displayedRun?.completedContext = null
        displayedRun = run
        overlayController.bindDisplayedRun(run.runId)
    }

    private fun publishExecutionState() {
        val progress = controls.progress()
        val run = progress.visibleRun
        val paused = progress.visiblePaused || run?.session?.controller?.isPaused == true
        val status = if (paused) AgentOverlayStatus.Paused else run?.overlayState?.status
        val action = progress.quietRunId?.let { RunProgressPresentation.GuiAction(it, progress.userPaused) }
            ?: run?.let { RunProgressPresentation.GuiAction(it.runId, paused) }
        AgentExecutionService.updateRunStatus(
            this, status, activeRunCount = progress.activeCount,
            quietGuiControl = action,
            progressCurrent = run?.overlayState?.round ?: 0,
            modelName = run?.request?.config?.let { it.modelDisplayName.ifBlank { it.model } }.orEmpty(),
        )
    }

    private fun dismissResult(run: RuntimeServiceRun?) {
        if (controls.canDismissResult(run)) dismissAndStop()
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

    companion object : AndroidRunGateway.LiveService {
        private val processRuns = RuntimeRunRegistry<RuntimeServiceRun>()
        private val ledger = RuntimeLedgerCoordinator(processRuns) { context, now, activeRoots ->
            NexoExecutionStore.get(context).reconcileAbandonedRuns(now, activeRoots)
        }
        override val approvals by lazy { RuntimeApprovalSuspensions(RuntimeConfigRepository::oauthRuntimeConfigFor) }

        override fun submitFromGateway(request: AgentRuntimeWire.RunRequest): Boolean =
            activeInstance?.takeIf { !it.destroyed }?.also { it.admission.startRun(request) } != null

        // The service is exported. An external bind may reconcile abandoned work, but it must
        // never initiate a replay. Only Nexo's initial in-process recovery calls this entry.
        internal fun reconcileAbandoned(context: Context) = ledger.reconcileAbandoned(context)

        internal suspend fun reconcileLedger(context: Context) {
            ledger.restore(context, RuntimeApprovalRecovery::restoreBound) { activeInstance?.recoveryTarget }
        }

        override fun findLiveRun(canonicalId: RunId, rawRunId: String): RuntimeServiceRun? =
            ledger.findLive(canonicalId, rawRunId)

        override fun cancelLiveRun(runId: String) {
            val instance = activeInstance ?: return
            instance.mainHandler.post { instance.cancelRun(runId) }
        }

        override suspend fun dispatchApprovalDecisionIfActive(payload: AgentRuntimeWire.ApprovalDecisionPayload): Boolean {
            val instance = activeInstance ?: return false
            return instance.handleApprovalDecision(payload)
        }

        @Volatile
        private var activeInstance: AgentRuntimeService? = null

        private val keepScreenOnState = MutableStateFlow(false)
        val keepScreenOn = keepScreenOnState.asStateFlow()

        internal fun onQuietGuiAction(action: RunProgressPresentation.GuiAction) {
            val instance = activeInstance ?: return
            if (!instance.controls.acceptsQuietAction(action.runId, action.resume)) {
                val progress = instance.controls.progress()
                val run = progress.visibleRun ?: return
                if (progress.quietRunId != null || run.runId != action.runId || run.session.isTerminal) return
                val controller = run.session.controller
                if (instance.guiControl.state.value.ownerRunId != run.runId) {
                    if (controller.isPaused != action.resume) return
                    if (action.resume) controller.resume() else controller.pause()
                    instance.publishExecutionState()
                    return
                }
                if (progress.visiblePaused != action.resume) return
            }
            if (action.resume) {
                if (instance.overlayController.hasActiveVirtualOperation) return
                val snapshot = instance.virtualDisplayState.value
                if (snapshot.userControlling) instance.overlayController.resumeVirtualDisplay(action.runId, snapshot)
                else instance.requestResume()
            } else instance.requestPause(action.runId)
        }

        internal fun onNexoUiVisibilityChanged() {
            val instance = activeInstance ?: return
            instance.mainHandler.post { instance.handleNexoUiVisibilityChanged() }
        }

        private const val ACTION_KEEP_ALIVE = "io.github.mangi.nexo.agent.runtime.KEEP_ALIVE"
    }
}
