package io.github.mangi.nexo.agent.virtualdisplay

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import io.github.mangi.nexo.agent.device.RootAccess
import io.github.zhh_lgtm.nexo.kernel.api.VirtualDisplayInterventionReason
import io.github.zhh_lgtm.nexo.kernel.api.VirtualDisplayTransitionRecord
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject

enum class VirtualDisplayBridgeInput { NOT_SENT, SENT, UNKNOWN }

data class VirtualDisplayBridgeReply(val body: JSONObject?)

fun VirtualDisplayBridgeReply?.inputOutcome(): VirtualDisplayBridgeInput = when {
    this == null -> VirtualDisplayBridgeInput.NOT_SENT
    body?.optBoolean("ok") == true -> VirtualDisplayBridgeInput.SENT
    body?.optString("code") == "UNKNOWN_CMD" -> VirtualDisplayBridgeInput.NOT_SENT
    else -> VirtualDisplayBridgeInput.UNKNOWN
}

/**
 * Multi-session virtual display facade routing session-scoped operations, leases,
 * Mode A/Mode B transitions, and explicit intervention states to the owning [VirtualDisplaySessionController].
 */
object VirtualDisplayController : RunDisplaySessions {
    interface Host {
        fun enabled(): Boolean
        fun accessibilityAvailable(context: Context?): Boolean
        fun currentPackage(context: Context?, displayId: Int): String?
        fun gesture(
            context: Context?, target: VirtualDisplayGestureTarget,
            x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int, swipe: Boolean,
        ): io.github.mangi.nexo.agent.accessibility.NodeActionResult?
    }

    @Volatile internal var host: Host? = null
        private set

    @Synchronized
    fun bind(value: Host) {
        check(host == null || host === value)
        host = value
    }

    private data class RunGuiControlHooks(
        val pause: () -> Boolean,
        val resume: () -> Unit,
    )

    private val runGuiControlHooks = ConcurrentHashMap<String, RunGuiControlHooks>()
    private val primary = VirtualDisplaySessionController()
    // Preserved field/method names for VirtualDisplaySessionTest reflection seams.
    private val registry = VirtualDisplaySessionRegistry()
    private val runControllers = ConcurrentHashMap<String, VirtualDisplaySessionController>()
    private val controllers = ConcurrentHashMap<String, VirtualDisplaySessionController>().apply {
        put(primary.registryKey, primary)
    }
    internal const val MAX_SESSIONS_PER_RUN = 3
    internal const val MAX_SESSIONS = 6

    private val allocationLock = Any()
    private val selectionLock = Any()
    private val snapshotScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val snapshotJobs = ConcurrentHashMap<VirtualDisplaySessionController, Job>()
    private val idleCleanup = Executors.newSingleThreadScheduledExecutor { action ->
        Thread(action, "nexo-vd-idle-cleanup").apply { isDaemon = true }
    }
    @Volatile private var selectedController: VirtualDisplaySessionController = primary
    @Volatile private var requestedOwnerRunId: String? = null
    private val mutableSnapshots = MutableStateFlow(VirtualDisplaySnapshot.Inactive)
    val snapshots: StateFlow<VirtualDisplaySnapshot> = mutableSnapshots.asStateFlow()
    val primaryForTest: VirtualDisplaySessionController get() = primary

    init {
        observe(primary)
        idleCleanup.scheduleWithFixedDelay({
            controllers.values.toList().forEach { controller ->
                if (controller.releaseIfIdle(SystemClock.elapsedRealtime(), 120_000L)) cleanupReleased(controller)
            }
        }, 60L, 60L, TimeUnit.SECONDS)
    }

    private fun observe(controller: VirtualDisplaySessionController) {
        snapshotJobs.computeIfAbsent(controller) {
            snapshotScope.launch {
                controller.snapshots.collect { snapshot ->
                    if (snapshot.active && snapshot.sessionId.isNotBlank()) registry.register(controller)
                    synchronized(selectionLock) {
                        if (snapshot.active && requestedOwnerRunId == snapshot.ownerRunId &&
                            runControllers[snapshot.ownerRunId] === controller
                        ) {
                            if (selectedController !== controller) selectedController.previewSource.requestHeight(0)
                            selectedController = controller
                        }
                        if (selectedController === controller) mutableSnapshots.value = snapshot
                    }
                }
            }
        }
    }

    private fun select(controller: VirtualDisplaySessionController): VirtualDisplaySessionController {
        synchronized(selectionLock) {
            if (selectedController !== controller) selectedController.previewSource.requestHeight(0)
            selectedController = controller
            mutableSnapshots.value = controller.snapshots.value
        }
        observe(controller)
        return controller
    }

    private fun controllerForRun(runId: String): VirtualDisplaySessionController? = synchronized(allocationLock) {
        if (runId.isBlank()) return primary
        runControllers[runId]?.let { existing ->
            if ((!existing.snapshots.value.active || existing.snapshots.value.ownerRunId.isBlank() || existing.snapshots.value.ownerRunId == runId) &&
                existing.claimRunOwnership(runId)
            ) return existing
        }
        val primarySnapshot = primary.snapshots.value
        val reserved = runControllers.filterKeys { it != runId }.values.filter {
            it.snapshots.value.ownerRunId.isNotBlank() || it.snapshots.value.lifecycle == VirtualDisplayLifecycle.STARTING
        }.toSet()
        val controller = when {
            primary !in reserved && (!primarySnapshot.active || primarySnapshot.ownerRunId.isBlank() || primarySnapshot.ownerRunId == runId) -> primary
            else -> registry.activeSessions().lastOrNull { it !in reserved && it.snapshots.value.ownerRunId.isBlank() }
                ?: controllers.values.firstOrNull { it !in reserved && !it.snapshots.value.active && it.snapshots.value.ownerRunId.isBlank() }
                ?: if (controllers.size < MAX_SESSIONS) VirtualDisplaySessionController() else return null
        }
        check(controller.claimRunOwnership(runId)) { "Display allocation ownership changed" }
        runControllers.entries.removeIf { it.key != runId && it.value === controller }
        runControllers[runId] = controller
        controllers[controller.registryKey] = controller
        observe(controller)
        return controller
    }

    private fun additionalController(runId: String): VirtualDisplaySessionController? = synchronized(allocationLock) {
        if (runId.isBlank()) return null
        val existing = (controllers.values + registry.activeSessions()).distinct()
        if (existing.count { it.snapshots.value.ownerRunId == runId } >= MAX_SESSIONS_PER_RUN) return null
        val idle = existing.firstOrNull {
            it.snapshots.value.ownerRunId.isBlank() &&
                !it.snapshots.value.userControlling && !it.snapshots.value.materializingToMain &&
                it.snapshots.value.lifecycle in setOf(VirtualDisplayLifecycle.IDLE, VirtualDisplayLifecycle.ACTIVE)
        }
        if (idle == null && existing.size >= MAX_SESSIONS) return null
        val controller = idle ?: VirtualDisplaySessionController()
        if (!controller.claimRunOwnership(runId)) return null
        controllers[controller.registryKey] = controller
        runControllers[runId] = controller
        observe(controller)
        controller
    }

    fun additionalSessionAvailable(runId: String): Boolean = synchronized(allocationLock) {
        val existing = (controllers.values + registry.activeSessions()).distinct()
        existing.count { it.snapshots.value.ownerRunId == runId } < MAX_SESSIONS_PER_RUN &&
            (existing.size < MAX_SESSIONS || existing.any {
                it.snapshots.value.ownerRunId.isBlank() &&
                    !it.snapshots.value.userControlling && !it.snapshots.value.materializingToMain &&
                    it.snapshots.value.lifecycle in setOf(VirtualDisplayLifecycle.IDLE, VirtualDisplayLifecycle.ACTIVE)
            })
    }

    private fun controllerFor(lease: VirtualDisplayLease?, runId: String = ""): VirtualDisplaySessionController? =
        if (lease != null) registry.resolve(lease) ?: primary.takeIf { it.validate(lease) }
        else if (runId.isNotBlank()) controllerForRun(runId)
        else select(primary)

    private fun registerIfActive(controller: VirtualDisplaySessionController) {
        if (controller.snapshots.value.active) registry.register(controller)
    }

    override fun snapshotFor(lease: VirtualDisplayLease?): VirtualDisplaySnapshot? =
        lease?.let { registry.resolve(it) ?: primary.takeIf { controller -> controller.validate(it) } }?.snapshots?.value

    override fun refreshLaunchObservation(lease: VirtualDisplayLease?): VirtualDisplaySnapshot? =
        lease?.let { controllerFor(it)?.refreshLaunchObservation(it) }

    override fun snapshotForRun(runId: String): VirtualDisplaySnapshot? =
        runControllers[runId]?.snapshots?.value?.takeIf { it.ownerRunId == runId || it.previewOwnerRunId == runId }
            ?: registry.sessionsForOwner(runId).lastOrNull()?.snapshots?.value

    override fun snapshotsForRun(ownerRunId: String): List<VirtualDisplaySnapshot> =
        registry.sessionsForOwner(ownerRunId).map { it.snapshots.value }

    override fun chooseSession(ownerRunId: String, sessionId: String): VirtualDisplayLease? = synchronized(allocationLock) {
        if (ownerRunId.isBlank()) return null
        val controller = registry.resolve(sessionId)?.takeIf {
            it.snapshots.value.ownerRunId == ownerRunId ||
                (it.snapshots.value.ownerRunId.isBlank() && it.snapshots.value.previewOwnerRunId == ownerRunId)
        } ?: return null
        val lease = controller.claimLease(ownerRunId) ?: return null
        runControllers[ownerRunId] = controller
        if (requestedOwnerRunId == ownerRunId || requestedOwnerRunId == null) select(controller)
        lease
    }

    fun releaseRunLeases(ownerRunId: String): Boolean {
        var released = false
        registry.sessionsForOwner(ownerRunId).forEach { controller ->
            val lease = controller.currentLease()?.takeIf { it.ownerRunId == ownerRunId }
            if (lease != null) released = controller.releaseLease(lease) || released
        }
        return released
    }

    fun selectRun(ownerRunId: String): Boolean {
        requestedOwnerRunId = ownerRunId
        val controller = runControllers[ownerRunId]?.takeIf { it.snapshots.value.ownerRunId.isBlank() || it.snapshots.value.ownerRunId == ownerRunId }
            ?: registry.sessionsForOwner(ownerRunId).lastOrNull()
            ?: primary.takeIf { it.snapshots.value.ownerRunId == ownerRunId }
            ?: return false
        select(controller)
        return true
    }

    fun releaseOwnedByRuns(context: Context?, ownerRunIds: Set<String>) {
        ownerRunIds.forEach(runGuiControlHooks::remove)
        val ownedControllers = (registry.activeSessions() + controllers.values).distinct()
        for (controller in ownedControllers) {
            val snapshot = controller.snapshots.value
            val owner = snapshot.ownerRunId.ifBlank { snapshot.previewOwnerRunId }
            if (owner in ownerRunIds && controller.releaseForOwner(owner, context)) cleanupReleased(controller)
        }
    }

    fun releaseAll(context: Context?): Unit = synchronized(allocationLock) {
        runGuiControlHooks.clear()
        val allControllers = (registry.activeSessions() + controllers.values).distinct()
        for (controller in allControllers) {
            controller.releaseCurrent(context)
            if (controller !== primary) {
                snapshotJobs.remove(controller)?.cancel()
                controller.shutdownExecutors()
            }
            registry.unregisterController(controller)
        }
        runControllers.clear()
        controllers.clear()
        controllers[primary.registryKey] = primary
        select(primary)
    }

    fun isBackendAvailable(rootAvailable: Boolean, lsposedAvailable: Boolean) =
        primary.isBackendAvailable(rootAvailable, lsposedAvailable)

    fun previewSource(sessionId: String): VirtualDisplayPreviewSource? =
        (registry.resolve(sessionId) ?: selectedController.takeIf { it.snapshots.value.sessionId == sessionId })?.previewSource

    fun retry(context: Context, owner: String, sessionId: String): Boolean =
        virtualDisplayEnabled() && (runControllers[owner]?.retry(context, owner, sessionId) ?: false)

    fun currentLease() = selectedController.currentLease()

    override fun currentLease(ownerRunId: String) = snapshotForRun(ownerRunId)?.lease
        ?: primary.currentLease()?.takeIf { it.ownerRunId == ownerRunId }

    override fun validate(lease: VirtualDisplayLease?) = if (lease == null) false else
        (registry.resolve(lease) ?: primary.takeIf { it.validate(lease) })?.validate(lease) == true

    /** Explicit 6-state dual-mode transitions. */
    fun expandForUser(manualTakeover: Boolean = false, lease: VirtualDisplayLease? = null): Boolean =
        (controllerFor(lease) ?: if (lease == null) selectedController else null)?.expandForUser(manualTakeover, lease) ?: false

    fun returnToBackground(stepSummary: String? = null, lease: VirtualDisplayLease? = null): Boolean =
        (controllerFor(lease) ?: if (lease == null) selectedController else null)?.returnToBackground(stepSummary, lease) ?: false

    fun requestIntervention(
        reason: VirtualDisplayInterventionReason,
        prompt: String = "",
        handoffToMainSuggested: Boolean = false,
        lease: VirtualDisplayLease? = null,
        ownerRunId: String = "",
    ): Boolean = controllerFor(lease, ownerRunId)?.requestIntervention(reason, prompt, handoffToMainSuggested, lease, ownerRunId) ?: false

    fun resolveIntervention(
        returnToBackground: Boolean = true,
        stepSummary: String? = null,
        lease: VirtualDisplayLease? = null,
    ): Boolean = (controllerFor(lease) ?: if (lease == null) selectedController else null)
        ?.resolveIntervention(returnToBackground, stepSummary, lease) ?: false

    fun updateStepSummary(stepSummary: String, lease: VirtualDisplayLease? = null): Boolean =
        (controllerFor(lease) ?: if (lease == null) selectedController else null)?.updateStepSummary(stepSummary, lease) ?: false

    fun stateHistory(lease: VirtualDisplayLease? = null): List<VirtualDisplayTransitionRecord> =
        (controllerFor(lease) ?: selectedController).stateHistory()

    fun recordFocusObservation(
        lease: VirtualDisplayLease?,
        observation: VirtualDisplayFocusObservation,
        observedAtElapsedMs: Long = SystemClock.elapsedRealtime(),
    ) = controllerFor(lease)?.recordFocusObservation(lease, observation, observedAtElapsedMs) ?: false

    fun dispatchIfSessionCurrent(expected: VirtualDisplaySnapshot, dispatch: () -> Unit) =
        controllerFor(expected.lease)?.dispatchIfSessionCurrent(expected, dispatch) ?: false

    fun dispatchIfLeaseCurrent(lease: VirtualDisplayLease?, dispatch: () -> Unit) =
        controllerFor(lease)?.dispatchIfLeaseCurrent(lease, dispatch) ?: false

    fun canDispatchAgentInput(lease: VirtualDisplayLease?): Boolean =
        controllerFor(lease)?.canDispatchAgentInput(lease) ?: false

    fun leaseRejectionCode(lease: VirtualDisplayLease?): String =
        controllerFor(lease)?.leaseRejectionCode(lease) ?: "DISPLAY_LEASE_EXPIRED"

    fun registerRunGuiControl(runId: String, pause: () -> Boolean, resume: () -> Unit): AutoCloseable {
        if (runId.isBlank()) return AutoCloseable {}
        val hooks = RunGuiControlHooks(pause, resume)
        synchronized(allocationLock) { runGuiControlHooks[runId] = hooks }
        return AutoCloseable {
            synchronized(allocationLock) {
                if (runGuiControlHooks.remove(runId, hooks)) {
                    runControllers.remove(runId)
                    // Covers launch failures before registration and replacement displays after recovery.
                    controllers.values.toList().forEach { controller ->
                        val current = controller.snapshots.value
                        if (current.ownerRunId == runId) {
                            val lease = current.lease
                            if (lease != null) controller.releaseLease(lease)
                            else if (controller.releaseForOwner(runId, null)) cleanupReleased(controller)
                        }
                    }
                }
            }
        }
    }

    fun unregisterRunGuiControl(runId: String) {
        if (runId.isBlank()) return
        runGuiControlHooks.remove(runId)
    }

    internal fun pauseGuiControlForRun(runId: String): Boolean =
        runGuiControlHooks[runId]?.let { runCatching { it.pause() }.getOrDefault(false) } ?: false

    internal fun resumeGuiControlForRun(runId: String) {
        runGuiControlHooks[runId]?.let { runCatching { it.resume() } }
    }

    fun injectTapRpc(lease: VirtualDisplayLease?, x: Int, y: Int): VirtualDisplayBridgeInput =
        controllerFor(lease)?.injectTapRpc(lease, x, y) ?: VirtualDisplayBridgeInput.NOT_SENT

    fun injectLongPressRpc(lease: VirtualDisplayLease?, x: Int, y: Int, durationMs: Int): VirtualDisplayBridgeInput =
        controllerFor(lease)?.injectLongPressRpc(lease, x, y, durationMs) ?: VirtualDisplayBridgeInput.NOT_SENT

    fun injectSwipeRpc(lease: VirtualDisplayLease?, x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): VirtualDisplayBridgeInput =
        controllerFor(lease)?.injectSwipeRpc(lease, x1, y1, x2, y2, durationMs) ?: VirtualDisplayBridgeInput.NOT_SENT

    fun injectKeyRpc(lease: VirtualDisplayLease?, keyCode: Int, meta: Int = 0): VirtualDisplayBridgeInput =
        controllerFor(lease)?.injectKeyRpc(lease, keyCode, meta) ?: VirtualDisplayBridgeInput.NOT_SENT

    fun injectPasteTextRpc(lease: VirtualDisplayLease?, text: String): VirtualDisplayBridgeInput =
        controllerFor(lease)?.injectPasteTextRpc(lease, text) ?: VirtualDisplayBridgeInput.NOT_SENT

    internal fun queryTopPackageRpc(lease: VirtualDisplayLease?): String? =
        controllerFor(lease)?.queryTopPackageRpc(lease)

    fun dispatchIfManualTargetCurrent(target: VirtualDisplayGestureTarget, dispatch: () -> Unit): Boolean =
        controllerFor(target.lease)?.dispatchIfManualTargetCurrent(target, dispatch) ?: false

    fun setUserControlling(controlling: Boolean, lease: VirtualDisplayLease? = null) =
        controllerFor(lease)?.setUserControlling(controlling, lease) ?: false

    fun currentDisplayId() = selectedController.currentDisplayId()

    fun claimRunOwnership(runId: String) = controllerForRun(runId)?.claimRunOwnership(runId) ?: false

    fun claimLease(ownerRunId: String, sessionId: String? = null): VirtualDisplayLease? = synchronized(allocationLock) {
        if (sessionId != null) return chooseSession(ownerRunId, sessionId)
        val controller = runControllers[ownerRunId]?.takeIf { it.snapshots.value.ownerRunId == ownerRunId }
            ?: registry.sessionsForOwner(ownerRunId).lastOrNull()
            ?: runControllers[ownerRunId]?.takeIf { it.snapshots.value.active && it.snapshots.value.ownerRunId.isBlank() }
            ?: primary.takeIf { it.snapshots.value.active && (it.snapshots.value.ownerRunId.isBlank() || it.snapshots.value.ownerRunId == ownerRunId) }
            ?: registry.activeSessions().lastOrNull { it.snapshots.value.ownerRunId.isBlank() }
            ?: return null
        val lease = controller.claimLease(ownerRunId)
        if (lease != null) {
            runControllers.entries.removeIf { it.key != ownerRunId && it.value === controller }
            runControllers[ownerRunId] = controller
            registerIfActive(controller)
            if (requestedOwnerRunId == null || requestedOwnerRunId == ownerRunId) select(controller)
        }
        return lease
    }

    override fun releaseLease(lease: VirtualDisplayLease?): Boolean {
        if (lease == null) return false
        val controller = registry.resolve(lease) ?: primary.takeIf { it.validate(lease) } ?: return false
        return controller.releaseLease(lease)
    }

    fun ensureVirtualDisplay(
        context: Context,
        rootAvailable: () -> Boolean = { RootAccess.isGranted },
        ownerRunId: String = "",
        expectedLease: VirtualDisplayLease? = null,
    ): Int? {
        val (controller, reservation) = synchronized(allocationLock) {
            val controller = controllerFor(expectedLease, ownerRunId) ?: return null
            controller to controller.reservationStamp()
        }
        val displayId = controller.withRunReservation(ownerRunId, reservation) {
            controller.ensureVirtualDisplay(context, rootAvailable, ownerRunId, expectedLease)
        }
        registerIfActive(controller)
        return displayId
    }

    fun launchAppOnVirtualDisplay(
        context: Context,
        packageName: String,
        appName: String,
        launchIntent: Intent,
        rootAvailable: () -> Boolean = { RootAccess.isGranted },
        ownerRunId: String = "",
        lease: VirtualDisplayLease? = null,
        newSession: Boolean = false,
    ): VirtualDisplayLaunchResult {
        if (newSession && lease != null) return VirtualDisplayLaunchResult()
        val previous = runControllers[ownerRunId]
        val (controller, reservation) = synchronized(allocationLock) {
            val controller = (if (newSession) additionalController(ownerRunId) else controllerFor(lease, ownerRunId))
                ?: return VirtualDisplayLaunchResult()
            controller to controller.reservationStamp()
        }
        val result = controller.withRunReservation(ownerRunId, reservation) {
            val id = controller.launchAppOnVirtualDisplay(context, packageName, appName, launchIntent, rootAvailable, ownerRunId, lease)
            VirtualDisplayLaunchResult(id, controller.snapshots.value)
        } ?: VirtualDisplayLaunchResult()
        if (result.acceptedDisplayId != null) registerIfActive(controller)
        else if (newSession) discardFailedAdditional(context, ownerRunId, controller, previous, reservation.first)
        return result
    }

    fun openUriOnVirtualDisplay(
        context: Context,
        intent: Intent,
        targetLabel: String,
        rootAvailable: () -> Boolean = { RootAccess.isGranted },
        ownerRunId: String = "",
        lease: VirtualDisplayLease? = null,
        newSession: Boolean = false,
    ): VirtualDisplayLaunchResult {
        if (newSession && lease != null) return VirtualDisplayLaunchResult()
        val previous = runControllers[ownerRunId]
        val (controller, reservation) = synchronized(allocationLock) {
            val controller = (if (newSession) additionalController(ownerRunId) else controllerFor(lease, ownerRunId))
                ?: return VirtualDisplayLaunchResult()
            controller to controller.reservationStamp()
        }
        val result = controller.withRunReservation(ownerRunId, reservation) {
            val id = controller.openUriOnVirtualDisplay(context, intent, targetLabel, rootAvailable, ownerRunId, lease)
            VirtualDisplayLaunchResult(id, controller.snapshots.value)
        } ?: VirtualDisplayLaunchResult()
        if (result.acceptedDisplayId != null) registerIfActive(controller)
        else if (newSession) discardFailedAdditional(context, ownerRunId, controller, previous, reservation.first)
        return result
    }

    private fun discardFailedAdditional(
        context: Context,
        ownerRunId: String,
        controller: VirtualDisplaySessionController,
        previous: VirtualDisplaySessionController?,
        expectedReleaseGeneration: Long,
    ) {
        if (!controller.releaseForOwner(ownerRunId, context, expectedReleaseGeneration)) return
        cleanupReleased(controller)
        runControllers.remove(ownerRunId, controller)
        if (previous != null) runControllers.putIfAbsent(ownerRunId, previous)
    }

    fun handoffToMainDisplay(
        context: Context,
        rootAvailable: () -> Boolean = { RootAccess.isGranted },
        ownerRunId: String = "",
        lease: VirtualDisplayLease? = null,
    ): Boolean {
        val controller = controllerFor(lease, ownerRunId) ?: return false
        return controller.handoffToMainDisplay(context, rootAvailable, ownerRunId, lease).also { cleanupReleased(controller) }
    }

    fun captureScreenshotBitmap(
        waitUpToMs: Long = 450L,
        expectedDisplayId: Int? = null,
        expectedSessionId: String? = null,
        ownerRunId: String = "",
        lease: VirtualDisplayLease? = null,
    ) = controllerFor(lease, ownerRunId)?.captureScreenshotBitmap(waitUpToMs, expectedDisplayId, expectedSessionId, ownerRunId, lease)

    fun emitTapEffect(x: Int, y: Int, longPress: Boolean = false, lease: VirtualDisplayLease? = null) =
        (controllerFor(lease) ?: if (lease == null) selectedController else null)?.emitTapEffect(x, y, longPress)

    fun emitSwipeEffect(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int = 420, lease: VirtualDisplayLease? = null) =
        (controllerFor(lease) ?: if (lease == null) selectedController else null)?.emitSwipeEffect(x1, y1, x2, y2, durationMs)

    fun dispatchUserGesture(
        target: VirtualDisplayGestureTarget,
        fromX: Float, fromY: Float, toX: Float, toY: Float,
        swipeMs: Int?, longPress: Boolean,
        withControl: ((() -> Unit) -> Boolean),
    ): Boolean = controllerFor(target.lease)?.dispatchUserGesture(
        target, fromX, fromY, toX, toY, swipeMs, longPress, withControl = withControl,
    ) ?: false

    fun release(
        context: Context? = null,
        rootAvailable: () -> Boolean = { RootAccess.isGranted },
        ownerRunId: String = "",
        lease: VirtualDisplayLease? = null,
    ) {
        val controller = controllerFor(lease, ownerRunId) ?: return
        controller.release(context, rootAvailable, ownerRunId, lease)
        cleanupReleased(controller)
    }

    private fun cleanupReleased(controller: VirtualDisplaySessionController): Unit = synchronized(allocationLock) {
        if (controller.snapshots.value.active || controller.snapshots.value.ownerRunId.isNotBlank()) return
        registry.unregisterController(controller)
        if (controller !== primary) {
            controllers.remove(controller.registryKey, controller)
            snapshotJobs.remove(controller)?.cancel()
            controller.shutdownExecutors()
            if (selectedController === controller) {
                val fallback = registry.activeSessions().lastOrNull() ?: primary
                select(fallback)
            }
        }
        runControllers.entries.removeIf { it.value === controller }
    }

    fun isHealthProbeCurrentLocked(
        probe: VirtualDisplayHealthProbe,
        snapshot: VirtualDisplaySnapshot,
    ) = controllerFor(snapshot.lease)?.isHealthProbeCurrentLocked(probe, snapshot) ?: false
}
