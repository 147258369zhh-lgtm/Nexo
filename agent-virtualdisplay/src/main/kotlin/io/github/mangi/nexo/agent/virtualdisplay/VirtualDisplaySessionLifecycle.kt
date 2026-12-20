package io.github.mangi.nexo.agent.virtualdisplay

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.Display
import io.github.mangi.nexo.agent.device.DeviceToolContract
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import io.github.zhh_lgtm.nexo.kernel.api.VirtualDisplayEvent
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Encapsulates virtual-display creation, app/URI launching, main-display handoff,
 * screenshot copy capture, and bounded auto-recovery for [VirtualDisplaySessionController].
 */
internal class VirtualDisplaySessionLifecycle(
    private val host: Host,
    private val lock: ReentrantLock,
    private val snapshots: MutableStateFlow<VirtualDisplaySnapshot>,
    private val modeManager: VirtualDisplaySessionModeManager,
    private val framePipeline: VirtualDisplayFramePipeline,
    private val transport: VirtualDisplayBackendTransport,
    private val audioFocus: VirtualDisplayAudioFocusManager,
    private val launchHealth: VirtualDisplayLaunchAndHealth,
    private val manualGeneration: AtomicLong,
    private val sessionSequence: AtomicLong,
    private val releaseGeneration: AtomicLong,
    private val healthScheduleGeneration: AtomicLong,
) {
    interface Host {
        val registryKey: String
        var disposed: Boolean
        var activeDisplayId: Int
        var displayWidth: Int
        var displayHeight: Int
        var displayDensityDpi: Int
        var currentSessionId: String
        var controllerContext: Context?
        var rootAvailability: () -> Boolean
        fun latestFullBitmap(): Bitmap?
        fun validate(lease: VirtualDisplayLease?): Boolean
        fun ownedByCallerLocked(lease: VirtualDisplayLease?, ownerRunId: String): Boolean
        fun claimRunOwnership(runId: String): Boolean
        fun dispatchIfSessionCurrent(expected: VirtualDisplaySnapshot, dispatch: () -> Unit): Boolean
        fun reservationStamp(): Pair<Long, Long>
        fun <T> withRunReservation(ownerRunId: String, expected: Pair<Long, Long>, action: () -> T): T?
        fun isCurrentDisplayHealthyLocked(context: Context): Boolean
        fun releaseResourcesLocked(context: Context?, rootAvailable: () -> Boolean, restoreAudio: Boolean)
        fun release(context: Context?, rootAvailable: () -> Boolean, ownerRunId: String, lease: VirtualDisplayLease?)
    }

    fun ensureVirtualDisplay(
        context: Context,
        rootAvailable: () -> Boolean,
        ownerRunId: String,
        expectedLease: VirtualDisplayLease?,
    ): Int? {
        val appContext = context.applicationContext
        lock.withLock {
            if (host.disposed) return null
            if (expectedLease != null && !host.validate(expectedLease)) return null
            host.controllerContext = appContext
            host.rootAvailability = rootAvailable
            if (host.isCurrentDisplayHealthyLocked(appContext)) {
                if (!authorizeOwnerLocked(ownerRunId)) return null
                return host.activeDisplayId
            }
            if (!authorizeOwnerLocked(ownerRunId)) return null
        }
        val (width, height, densityDpi) = VirtualDisplayFramePipeline.resolvePhysicalDisplayMetrics(appContext)
        lock.withLock {
            if (host.disposed) return null
            if (expectedLease != null && !host.validate(expectedLease)) return null
            if (host.isCurrentDisplayHealthyLocked(appContext)) {
                if (!authorizeOwnerLocked(ownerRunId)) return null
                return host.activeDisplayId
            }
            host.releaseResourcesLocked(appContext, rootAvailable, restoreAudio = !launchHealth.recoveryInFlight)
            host.currentSessionId = "vd-${host.registryKey}-${sessionSequence.incrementAndGet()}"
            transport.resetStateLocked()
            modeManager.transitionToStartingLocked(host.currentSessionId, ownerRunId, "ensure_display")
            snapshots.value = VirtualDisplaySnapshot(
                width = width, height = height, sessionId = host.currentSessionId, ownerRunId = ownerRunId,
                lifecycle = VirtualDisplayLifecycle.STARTING, recoveryAttempt = launchHealth.recoveryAttempt,
                machineState = modeManager.stateMachine.current,
            )

            val resources = framePipeline.startLocked(width, height) ?: run {
                publishCreateFailedLocked(appContext, rootAvailable, width, height, ownerRunId, "FRAME_SOURCE_CREATE_FAILED")
                return null
            }
            host.displayWidth = width
            host.displayHeight = height
            host.displayDensityDpi = densityDpi

            fun createInProcess(flags: List<Int>): Int? {
                val session = host.currentSessionId
                val creation = transport.tryCreateInProcessVirtualDisplay(
                    appContext, resources.reader, resources.handler, width, height, densityDpi, flags,
                ) { candidate, paused, stopped ->
                    val probe = lock.withLock {
                        val current = snapshots.value
                        if (current.sessionId != session || framePipeline.currentReaderLocked() !== resources.reader ||
                            !current.active || !transport.isInProcessDisplayLocked(candidate)
                        ) return@withLock null
                        modeManager.stateMachine.dispatch(VirtualDisplayEvent.SurfacePauseChanged(paused))
                        snapshots.value = current.copy(
                            surfacePaused = paused,
                            manualInputGeneration = manualGeneration.incrementAndGet(),
                            machineState = modeManager.stateMachine.current,
                        )
                        VirtualDisplayHealthProbe(session, current.displayId, healthScheduleGeneration.get())
                    } ?: return@tryCreateInProcessVirtualDisplay
                    if (stopped) {
                        launchHealth.executeOnHealthExecutor {
                            requestRecovery(appContext, host.rootAvailability, "DISPLAY_OR_BRIDGE_LOST", probe)
                        }
                    }
                } ?: return null
                val id = creation.display.display?.displayId ?: Display.INVALID_DISPLAY
                if (!CanvasRoutingPolicy.isVirtualDisplay(id)) {
                    runCatching { creation.display.release() }
                    return null
                }
                transport.markInProcessLocked(creation.display, creation.flagProfile)
                host.activeDisplayId = id
                publishActiveLocked()
                scheduleHealthCheckLocked(appContext, rootAvailable)
                AndroidAgentLogger.info("Virtual display created in-process: displayId=$id profile=${creation.flagProfile.wireValue} size=${width}x$height")
                return id
            }

            createInProcess(CanvasRoutingPolicy.FLAG_CANDIDATES.dropLast(1))?.let { return it }

            if (rootAvailable()) {
                val rootDisplay = transport.tryCreateRootBridgedVirtualDisplay(
                    appContext, resources.reader.surface, width, height, densityDpi, rootAvailable,
                )
                if (rootDisplay != null && CanvasRoutingPolicy.isVirtualDisplay(rootDisplay.displayId)) {
                    host.activeDisplayId = rootDisplay.displayId
                    transport.markRootBridgeLocked(rootDisplay.flagProfile)
                    publishActiveLocked()
                    scheduleHealthCheckLocked(appContext, rootAvailable)
                    AndroidAgentLogger.info("Virtual display created via root bridge: displayId=${rootDisplay.displayId} profile=${rootDisplay.flagProfile.wireValue} size=${width}x$height")
                    return rootDisplay.displayId
                }
            }

            createInProcess(listOf(CanvasRoutingPolicy.CAPTURE_COMPAT_FLAGS))?.let { return it }
            publishCreateFailedLocked(appContext, rootAvailable, width, height, ownerRunId, "VIRTUAL_DISPLAY_CREATE_FAILED")
            AndroidAgentLogger.warn("Virtual display creation failed after compatibility fallbacks")
            return null
        }
    }

    fun launchAppOnVirtualDisplay(
        context: Context,
        packageName: String,
        appName: String,
        launchIntent: Intent,
        rootAvailable: () -> Boolean,
        ownerRunId: String,
        lease: VirtualDisplayLease?,
    ): Int? {
        val requested = VirtualDisplayLaunchSnapshot.App(packageName, appName, Intent(launchIntent))
        val displayId = acquireDisplayForLaunch(context, requested, rootAvailable, ownerRunId, lease) ?: return null
        val appContext = context.applicationContext
        val launchSession = activeLaunchSessionLocked(displayId, ownerRunId) ?: return null
        var launched = false
        val sessionCurrent = host.dispatchIfSessionCurrent(launchSession) {
            launchHealth.lastLaunch = requested
            audioFocus.mutePackageAudioFocusIfPossible(appContext, packageName, rootAvailable)
            var outcome = launchHealth.launchInProcess(
                appContext, displayId, Intent(launchIntent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED),
            )
            if (outcome == VirtualDisplayLaunchOutcome.REJECTED && rootAvailable()) {
                outcome = launchIntent.component?.flattenToShortString()?.let { component ->
                    launchHealth.launchFromRoot(
                        "am start --user ${DeviceToolContract.appUserId(appContext)} --display $displayId -n ${DeviceToolContract.quote(component)}",
                        rootAvailable,
                    )
                } ?: VirtualDisplayLaunchOutcome.REJECTED
            }
            if (outcome != VirtualDisplayLaunchOutcome.SENT) {
                markLaunchFailedLocked(outcome)
                return@dispatchIfSessionCurrent
            }
            markLaunchAcceptedLocked(appName, packageName, reuseCurrentFrame = true)
            if (!launchHealth.recoveryInFlight) launchHealth.recoveryAttempt = 0
            launched = true
        }
        return displayId.takeIf { sessionCurrent && launched }
    }

    fun openUriOnVirtualDisplay(
        context: Context,
        intent: Intent,
        targetLabel: String,
        rootAvailable: () -> Boolean,
        ownerRunId: String,
        lease: VirtualDisplayLease?,
    ): Int? {
        val requested = VirtualDisplayLaunchSnapshot.Uri(
            intent.resolveActivity(context.packageManager)?.packageName.orEmpty(),
            targetLabel.ifBlank { launchHealth.uriDisplayName(intent) },
            Intent(intent),
        )
        val displayId = acquireDisplayForLaunch(context, requested, rootAvailable, ownerRunId, lease) ?: return null
        val appContext = context.applicationContext
        val launchSession = activeLaunchSessionLocked(displayId, ownerRunId) ?: return null
        var launched = false
        val sessionCurrent = host.dispatchIfSessionCurrent(launchSession) {
            launchHealth.lastLaunch = requested
            var outcome = launchHealth.launchInProcess(appContext, displayId, Intent(intent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            if (outcome == VirtualDisplayLaunchOutcome.REJECTED && rootAvailable()) {
                outcome = intent.dataString?.let { uri ->
                    launchHealth.launchFromRoot(
                        "am start --user ${DeviceToolContract.appUserId(appContext)} --display $displayId -a android.intent.action.VIEW -d ${DeviceToolContract.quote(uri)}",
                        rootAvailable,
                    )
                } ?: VirtualDisplayLaunchOutcome.REJECTED
            }
            if (outcome != VirtualDisplayLaunchOutcome.SENT) {
                markLaunchFailedLocked(outcome)
                return@dispatchIfSessionCurrent
            }
            markLaunchAcceptedLocked(targetLabel, requested.packageName)
            if (!launchHealth.recoveryInFlight) launchHealth.recoveryAttempt = 0
            launched = true
        }
        return displayId.takeIf { sessionCurrent && launched }
    }

    fun handoffToMainDisplay(
        context: Context,
        rootAvailable: () -> Boolean,
        ownerRunId: String,
        lease: VirtualDisplayLease?,
    ): Boolean {
        val snapshot = lock.withLock {
            val before = snapshots.value
            if (!virtualDisplayEnabled() || !before.active || !CanvasRoutingPolicy.isVirtualDisplay(before.displayId)) return false
            if (!host.ownedByCallerLocked(lease, ownerRunId)) return false
            val authorized = if (before.ownerRunId.isBlank() && ownerRunId.isNotBlank()) before.copy(ownerRunId = ownerRunId) else before
            if (before.materializingToMain || before.failureReason == "HANDOFF_UNCONFIRMED") return false
            authorized.copy(materializingToMain = true, failureReason = null).also { snapshots.value = it }
        }
        val appContext = context.applicationContext
        var moved = false
        val current = try {
            host.dispatchIfSessionCurrent(snapshot) {
                val outcome = transport.moveVirtualTaskToMainDisplay(appContext, snapshot.displayId, snapshot.packageName, rootAvailable)
                moved = outcome == VirtualDisplayMoveResult.MOVED
                if (moved) {
                    snapshots.value = snapshots.value.copy(frame = framePipeline.currentPreviewBitmap(), userControlling = false)
                    audioFocus.restoreMutedPackages(appContext, host.controllerContext, rootAvailable)
                } else {
                    snapshots.value = snapshots.value.copy(
                        materializingToMain = false,
                        userControlling = snapshot.userControlling && outcome != VirtualDisplayMoveResult.UNCONFIRMED,
                        failureReason = if (outcome == VirtualDisplayMoveResult.UNCONFIRMED) "HANDOFF_UNCONFIRMED" else "HANDOFF_UNAVAILABLE",
                    )
                }
            }
        } catch (failure: Exception) {
            lock.withLock {
                val cur = snapshots.value
                if (cur.sessionId == snapshot.sessionId) {
                    snapshots.value = cur.copy(materializingToMain = false, userControlling = false, failureReason = "HANDOFF_UNCONFIRMED")
                }
            }
            if (failure is kotlinx.coroutines.CancellationException) throw failure
            AndroidAgentLogger.warn("Virtual display handoff failed: ${failure.safeLogType()}")
            false
        }
        if (!current || !moved) return false
        // MOVED is only returned after verifying the task on DEFAULT_DISPLAY.
        host.release(appContext, rootAvailable, "", snapshot.lease)
        return moved
    }

    fun captureScreenshotBitmap(
        waitUpToMs: Long,
        expectedDisplayId: Int?,
        expectedSessionId: String?,
        ownerRunId: String,
        lease: VirtualDisplayLease?,
    ): Bitmap? {
        val deadline = SystemClock.elapsedRealtime() + waitUpToMs.coerceIn(0L, 2_000L)
        val session = expectedSessionId ?: snapshots.value.sessionId
        val requestedOwner = snapshots.value.ownerRunId
        while (true) {
            val bitmap = try { lock.withLock {
                val current = snapshots.value
                if (!current.active || current.lifecycle != VirtualDisplayLifecycle.ACTIVE || current.sessionId != session ||
                    (expectedDisplayId != null && current.displayId != expectedDisplayId)
                ) return null
                if (!host.ownedByCallerLocked(lease, ownerRunId) || current.surfacePaused || current.materializingToMain ||
                    current.failureReason == "HANDOFF_UNCONFIRMED"
                ) return null
                if (current.ownerRunId.isBlank() && ownerRunId.isNotBlank()) {
                    snapshots.value = current.copy(ownerRunId = ownerRunId)
                }
                val frame = host.latestFullBitmap()?.let { it to framePipeline.pictureGenerationLocked() }
                if (frame == null) {
                    val remaining = deadline - SystemClock.elapsedRealtime()
                    if (remaining <= 0L) return null
                    framePipeline.awaitFrameLocked(minOf(remaining, 30L))
                }
                frame
            } } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return null
            }
            if (bitmap != null) {
                val copy = runCatching { bitmap.first.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull() ?: return null
                val stillCurrent = lock.withLock {
                    val latest = snapshots.value
                    bitmap.second == framePipeline.pictureGenerationLocked() && latest.sessionId == session && latest.active &&
                        !latest.surfacePaused && !latest.materializingToMain && latest.failureReason != "HANDOFF_UNCONFIRMED" &&
                        (lease == null || latest.lease == lease) && latest.ownerRunId == ownerRunId.ifBlank { requestedOwner }
                }
                if (stillCurrent) return copy
                copy.recycle()
                return null
            }
        }
    }

    fun retry(context: Context, owner: String, sessionId: String): Boolean {
        val plan = lock.withLock {
            val current = snapshots.value
            if (host.disposed || !virtualDisplayEnabled() || owner.isBlank() || current.ownerRunId != owner ||
                current.sessionId != sessionId || launchHealth.recoveryInFlight || current.materializingToMain ||
                current.failureReason !in RETRYABLE_FAILURE_REASONS
            ) return false
            if (current.failureReason == "NO_FIRST_FRAME" && launchHealth.lastLaunch == null) return false
            Triple(launchHealth.lastLaunch, host.reservationStamp(), host.rootAvailability)
        }
        return host.withRunReservation(owner, plan.second) {
            val root = plan.third
            if (snapshots.value.active && snapshots.value.failureReason in setOf("NO_FIRST_FRAME", "NO_TARGET_WINDOW")) {
                host.releaseResourcesLocked(context, root, restoreAudio = true)
                modeManager.stateMachine.dispatch(VirtualDisplayEvent.RecoveryStarted(launchHealth.recoveryAttempt + 1, "retry"))
                snapshots.value = snapshots.value.copy(
                    active = false, lifecycle = VirtualDisplayLifecycle.RECOVERING,
                    userControlling = false, lastFrameAtElapsedMs = 0, machineState = modeManager.stateMachine.current,
                )
            }
            when (val launch = plan.first) {
                is VirtualDisplayLaunchSnapshot.App -> launchAppOnVirtualDisplay(context, launch.packageName, launch.appName, launch.intent, root, owner, null)
                is VirtualDisplayLaunchSnapshot.Uri -> openUriOnVirtualDisplay(context, launch.intent, launch.appName, root, owner, null)
                null -> ensureVirtualDisplay(context, root, owner, null)
            } != null
        } ?: false
    }

    private fun authorizeOwnerLocked(ownerRunId: String): Boolean {
        if (ownerRunId.isNotBlank() && !host.claimRunOwnership(ownerRunId)) return false
        if (ownerRunId.isBlank() && snapshots.value.ownerRunId.isNotBlank()) return false
        return true
    }

    private fun acquireDisplayForLaunch(
        context: Context,
        requested: VirtualDisplayLaunchSnapshot,
        rootAvailable: () -> Boolean,
        ownerRunId: String,
        expectedLease: VirtualDisplayLease?,
    ): Int? {
        return if (expectedLease != null) {
            if (ownerRunId.isNotBlank() && ownerRunId != expectedLease.ownerRunId) return null
            if (!host.validate(expectedLease)) return null
            ensureVirtualDisplay(context, rootAvailable, expectedLease.ownerRunId, expectedLease)
        } else {
            ensureVirtualDisplay(context, rootAvailable, ownerRunId, null)
        } ?: run {
            lock.withLock {
                val current = snapshots.value
                if (current.ownerRunId == ownerRunId && current.lifecycle == VirtualDisplayLifecycle.FAILED) {
                    launchHealth.lastLaunch = requested
                    snapshots.value = current.copy(appName = requested.appName, packageName = requested.packageName)
                }
            }
            null
        }
    }

    private fun activeLaunchSessionLocked(displayId: Int, ownerRunId: String): VirtualDisplaySnapshot? = lock.withLock {
        snapshots.value.takeIf { current ->
            current.active && current.lifecycle == VirtualDisplayLifecycle.ACTIVE &&
                current.displayId == displayId && (ownerRunId.isBlank() || current.ownerRunId == ownerRunId)
        }
    }

    private fun markLaunchFailedLocked(outcome: VirtualDisplayLaunchOutcome) {
        snapshots.value = snapshots.value.copy(
            failureReason = if (outcome == VirtualDisplayLaunchOutcome.REJECTED) "LAUNCH_REJECTED" else "LAUNCH_UNCONFIRMED",
            userControlling = false,
            manualInputGeneration = manualGeneration.incrementAndGet(),
        )
    }

    private fun markLaunchAcceptedLocked(appName: String, packageName: String, reuseCurrentFrame: Boolean = false) {
        val current = snapshots.value
        val reusePicture = reuseCurrentFrame && packageName.isNotBlank() && current.packageName == packageName &&
            !current.awaitingTargetWindow && current.hasPicture && !current.surfacePaused && current.failureReason == null
        if (!reusePicture) framePipeline.invalidatePictureLocked()
        val resolvedAppName = appName.ifBlank { current.appName }
        modeManager.stateMachine.dispatch(VirtualDisplayEvent.StepUpdated(packageName = packageName, appName = resolvedAppName))
        snapshots.value = current.copy(
            appName = resolvedAppName, packageName = packageName,
            startedAtElapsedMs = SystemClock.elapsedRealtime(),
            lastFrameAtElapsedMs = if (reusePicture) current.lastFrameAtElapsedMs else 0L,
            userControlling = false, manualInputGeneration = manualGeneration.incrementAndGet(),
            focusObservation = VirtualDisplayFocusObservation.UNKNOWN, inputResult = null, touchEffect = null,
            awaitingTargetWindow = packageName.isNotBlank() && VirtualDisplayController.host?.accessibilityAvailable(host.controllerContext) == true,
            materializingToMain = false, failureReason = null, machineState = modeManager.stateMachine.current,
        )
    }

    private fun publishActiveLocked() {
        val current = snapshots.value
        modeManager.stateMachine.dispatch(
            VirtualDisplayEvent.DisplayReady(
                host.currentSessionId, current.ownerRunId, host.activeDisplayId, current.packageName, current.appName, current.stepSummary,
            ),
        )
        snapshots.value = current.copy(
            active = true, displayId = host.activeDisplayId, width = host.displayWidth, height = host.displayHeight,
            sessionId = host.currentSessionId, lifecycle = VirtualDisplayLifecycle.ACTIVE,
            backend = transport.currentBackend, flagProfile = transport.currentFlagProfile,
            focusObservation = VirtualDisplayFocusObservation.UNKNOWN, focusObservedAtElapsedMs = 0L,
            recoveryAttempt = launchHealth.recoveryAttempt, failureReason = null,
            startedAtElapsedMs = SystemClock.elapsedRealtime(), expandedForUser = false,
            interventionReason = null, interventionPrompt = "", machineState = modeManager.stateMachine.current,
        )
    }

    private fun publishCreateFailedLocked(
        appContext: Context,
        rootAvailable: () -> Boolean,
        width: Int,
        height: Int,
        ownerRunId: String,
        reason: String,
    ) {
        val failedSession = host.currentSessionId
        host.releaseResourcesLocked(appContext, rootAvailable, restoreAudio = !launchHealth.recoveryInFlight)
        modeManager.stateMachine.dispatch(VirtualDisplayEvent.Fail(reason, recoveryAttempt = launchHealth.recoveryAttempt))
        snapshots.value = VirtualDisplaySnapshot(
            width = width, height = height, sessionId = failedSession, ownerRunId = ownerRunId,
            lifecycle = VirtualDisplayLifecycle.FAILED, recoveryAttempt = launchHealth.recoveryAttempt,
            failureReason = reason, machineState = modeManager.stateMachine.current,
        )
    }

    private fun scheduleHealthCheckLocked(context: Context, rootAvailable: () -> Boolean) {
        launchHealth.scheduleHealthCheckLocked(context, host.currentSessionId, host.activeDisplayId) { failure, probe ->
            requestRecovery(context, rootAvailable, failure, probe)
        }
    }

    internal fun requestRecovery(
        context: Context,
        rootAvailable: () -> Boolean,
        failureReason: String,
        probe: VirtualDisplayHealthProbe,
    ) {
        var recoverySetInFlight = false
        var recoveryGeneration = -1L
        try {
            val recoveryPlan = lock.withLock {
                if (!launchHealth.isHealthProbeCurrentLocked(probe, snapshots.value) || launchHealth.recoveryInFlight) return
                val current = snapshots.value
                if (current.materializingToMain || current.failureReason in setOf("HANDOFF_UNCONFIRMED", "LAUNCH_UNCONFIRMED") || !virtualDisplayEnabled()) return
                val ownerLease = current.lease
                val now = SystemClock.elapsedRealtime()
                if (!launchHealth.canRecoverNowLocked(now)) {
                    failLocked(context, rootAvailable, current.copy(active = false), "RECOVERY_EXHAUSTED")
                    return
                }
                launchHealth.recoveryInFlight = true
                recoverySetInFlight = true
                recoveryGeneration = releaseGeneration.get()
                launchHealth.lastRecoveryAtElapsedMs = now
                launchHealth.recoveryAttempt += 1
                modeManager.stateMachine.dispatch(VirtualDisplayEvent.RecoveryStarted(launchHealth.recoveryAttempt, failureReason))
                snapshots.value = current.copy(
                    active = false, lifecycle = VirtualDisplayLifecycle.RECOVERING, recoveryAttempt = launchHealth.recoveryAttempt,
                    failureReason = failureReason, userControlling = false, touchEffect = null, machineState = modeManager.stateMachine.current,
                )
                host.releaseResourcesLocked(context, rootAvailable, restoreAudio = false)
                Triple(launchHealth.lastLaunch, recoveryGeneration, ownerLease)
            }
            AndroidAgentLogger.warn("Virtual display recovery started: reason=$failureReason")
            val (launch, generation, ownerLease) = recoveryPlan
            val recoveredDisplayId = lock.withLock {
                if (releaseGeneration.get() != generation || host.disposed) return
                ensureVirtualDisplay(context, rootAvailable, ownerLease?.ownerRunId.orEmpty(), null)
            }
            val relaunched = lock.withLock {
                if (releaseGeneration.get() != generation || host.disposed || snapshots.value.ownerRunId != ownerLease?.ownerRunId.orEmpty()) return
                if (recoveredDisplayId != null && launch != null) when (launch) {
                    is VirtualDisplayLaunchSnapshot.App -> launchAppOnVirtualDisplay(context, launch.packageName, launch.appName, launch.intent, rootAvailable, ownerLease?.ownerRunId.orEmpty(), null) != null
                    is VirtualDisplayLaunchSnapshot.Uri -> openUriOnVirtualDisplay(context, launch.intent, launch.appName, rootAvailable, ownerLease?.ownerRunId.orEmpty(), null) != null
                } else recoveredDisplayId != null
            }
            lock.withLock {
                if (releaseGeneration.get() != generation) return
                if (!relaunched) failLocked(context, rootAvailable, snapshots.value.copy(active = false), "RESTORE_FAILED")
                else AndroidAgentLogger.info("Virtual display recovery completed: displayId=$recoveredDisplayId")
            }
        } catch (failure: Throwable) {
            if (recoverySetInFlight) {
                lock.withLock {
                    if (releaseGeneration.get() == recoveryGeneration && !host.disposed &&
                        snapshots.value.lifecycle == VirtualDisplayLifecycle.RECOVERING
                    ) {
                        runCatching { failLocked(context, rootAvailable, snapshots.value.copy(active = false), "RESTORE_FAILED") }
                    }
                }
            }
            throw failure
        } finally {
            if (recoverySetInFlight) {
                lock.withLock { launchHealth.recoveryInFlight = false }
            }
        }
    }

    private fun failLocked(context: Context, rootAvailable: () -> Boolean, failedSnapshot: VirtualDisplaySnapshot, reason: String) {
        host.releaseResourcesLocked(context, rootAvailable, restoreAudio = true)
        transport.resetStateLocked()
        modeManager.stateMachine.dispatch(VirtualDisplayEvent.Fail(reason, recoveryAttempt = launchHealth.recoveryAttempt))
        snapshots.value = failedSnapshot.copy(
            active = false, displayId = failedSnapshot.displayId, lifecycle = VirtualDisplayLifecycle.FAILED,
            backend = VirtualDisplayBackend.NONE, flagProfile = VirtualDisplayFlagProfile.UNKNOWN,
            focusObservation = VirtualDisplayFocusObservation.UNKNOWN, focusObservedAtElapsedMs = 0L,
            userControlling = false, materializingToMain = false, frame = null, touchEffect = null,
            recoveryAttempt = launchHealth.recoveryAttempt, failureReason = reason, machineState = modeManager.stateMachine.current,
        )
        AndroidAgentLogger.warn("Virtual display stopped: reason=$reason")
    }

    private companion object {
        val RETRYABLE_FAILURE_REASONS = setOf(
            "NO_FIRST_FRAME", "NO_TARGET_WINDOW", "DISPLAY_OR_BRIDGE_LOST", "RESTORE_FAILED",
            "RECOVERY_EXHAUSTED", "FRAME_SOURCE_CREATE_FAILED", "VIRTUAL_DISPLAY_CREATE_FAILED", "LAUNCH_REJECTED",
        )
    }
}
