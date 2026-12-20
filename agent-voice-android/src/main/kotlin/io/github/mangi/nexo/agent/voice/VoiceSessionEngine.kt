package io.github.mangi.nexo.agent.voice

import android.content.Context
import android.media.audiofx.AcousticEchoCanceler
import io.github.mangi.nexo.agent.model.LocalEngineSlotArbiter
import io.github.mangi.nexo.agent.model.LocalVoiceReservation
import io.github.mangi.nexo.agent.model.LocalVoiceSlotMode
import io.github.mangi.nexo.agent.overlay.OverlayHost
import io.github.mangi.nexo.agent.overlay.OverlaySurface
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.zhh_lgtm.nexo.kernel.api.*
import io.github.zhh_lgtm.nexo.kernel.api.VoiceSessionSnapshot as KernelVoiceSessionSnapshot
import io.github.zhh_lgtm.nexo.kernel.api.VoiceSessionState as KernelVoiceSessionState
import io.github.zhh_lgtm.nexo.voice.BARGE_IN_FADE_MS
import io.github.zhh_lgtm.nexo.voice.BargeInMonitor
import io.github.zhh_lgtm.nexo.voice.SpeechAudioCapture
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class VoiceSurfaceAttachmentResult(
    val accepted: Boolean,
    val surface: VoiceSessionSurface,
    val ownerId: String,
    val reason: String? = null,
)

data class VoiceSessionEngineSnapshot(
    val session: KernelVoiceSessionSnapshot = KernelVoiceSessionSnapshot(),
    val activeOwnerId: String? = null,
    val activeOverlaySurface: OverlaySurface? = null,
    val bargeInArmed: Boolean = false,
    val bargeInDetail: String = "",
    val aecAvailable: Boolean = false,
    val aecActive: Boolean = false,
    val audioLeaseActive: Boolean = false,
    val localVoiceReservation: LocalVoiceReservation? = null,
    val localSpeechReadiness: Map<LocalSpeechKind, LocalSpeechRuntimePhase> = emptyMap(),
    val lastRejectionReason: String? = null,
) {
    val state: KernelVoiceSessionState get() = session.state
    val surface: VoiceSessionSurface? get() = session.surface
}

/**
 * Single canonical voice session engine shared by chat-page voice and system-assistant overlay.
 * Unifies [VoiceSessionStateMachine], single-surface mutual exclusion, barge-in + AEC coordination,
 * audio focus leases, [LocalEngineSlotArbiter] voice reservations, and [OverlayHost] voice guards.
 */
class VoiceSessionEngine(
    private val arbiterProvider: () -> LocalEngineSlotArbiter = { LocalSpeechRuntime.arbiter },
    private val overlayHost: OverlayHost = OverlayHost.shared,
    val vendorRegistry: SpeechVendorRegistry = SpeechVendorRegistry.shared,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val monitorFactory: (Context) -> BargeInMonitor = { ctx -> SpeechBargeInMonitor(ctx) },
    private val aecAvailability: () -> Boolean = { runCatching { AcousticEchoCanceler.isAvailable() }.getOrDefault(false) },
    private val stopTimeoutMs: Long = DEFAULT_STOP_TIMEOUT_MS,
    private val monitorCloseTimeoutMs: Long = DEFAULT_MONITOR_CLOSE_TIMEOUT_MS,
) {
    private data class SurfaceReg(val surface: VoiceSessionSurface, val ownerId: String, val overlay: OverlaySurface?, val onPreempted: () -> Unit)
    private data class Detached(val monitor: BargeInMonitor? = null, val lease: SpeechAudioLease? = null, val realtime: RealtimeVoiceSession? = null, val reservation: LocalVoiceReservation? = null)

    private val lock = ReentrantLock()
    private val reservationMutex = Mutex()
    private val registrations = LinkedHashMap<String, SurfaceReg>()
    private val mutableState = MutableStateFlow(VoiceSessionEngineSnapshot(aecAvailable = aecAvailability()))
    val state: StateFlow<VoiceSessionEngineSnapshot> = mutableState.asStateFlow()

    private var activeMonitor: BargeInMonitor? = null
    private var activeLease: SpeechAudioLease? = null
    private var activeRealtimeSession: RealtimeVoiceSession? = null
    private var activeReservation: LocalVoiceReservation? = null

    fun canAttachOverlay(overlaySurface: OverlaySurface): Boolean = overlayHost.hasVoiceControls(overlaySurface)

    fun requireVoiceOverlay(overlaySurface: OverlaySurface) {
        require(overlayHost.hasVoiceControls(overlaySurface)) { "Overlay surface ${overlaySurface.name} does not support voice controls" }
    }

    fun attachSurface(
        surface: VoiceSessionSurface,
        ownerId: String,
        overlaySurface: OverlaySurface? = null,
        activateImmediately: Boolean = true,
        onPreempted: () -> Unit = {},
    ): VoiceSurfaceAttachmentResult {
        if (overlaySurface != null && !overlayHost.hasVoiceControls(overlaySurface)) {
            val reason = "OverlaySurface.${overlaySurface.name} is not voice-capable and cannot attach to VoiceSessionEngine"
            lock.withLock { mutableState.value = mutableState.value.copy(lastRejectionReason = reason) }
            return VoiceSurfaceAttachmentResult(false, surface, ownerId, reason)
        }
        var preempt: (() -> Unit)? = null
        var detached = Detached()
        lock.withLock {
            registrations[ownerId] = SurfaceReg(surface, ownerId, overlaySurface, onPreempted)
            if (activateImmediately) {
                val (cb, res) = preemptIfNeededLocked(ownerId, overlaySurface)
                preempt = cb; detached = res
                if (cb == null) mutableState.value = mutableState.value.copy(activeOwnerId = ownerId, activeOverlaySurface = overlaySurface, lastRejectionReason = null)
            }
        }
        cleanupDetachedAsync(detached)
        preempt?.invoke()
        return VoiceSurfaceAttachmentResult(true, surface, ownerId)
    }

    fun detachSurface(ownerId: String) {
        val detached = lock.withLock {
            registrations.remove(ownerId)
            when {
                mutableState.value.activeOwnerId == ownerId -> {
                    val res = detachActiveLocked(ownerFilter = ownerId, releaseSlot = true)
                    val reset = VoiceSessionStateMachine.reduce(mutableState.value.session, VoiceSessionAction.Reset).snapshot
                    mutableState.value = mutableState.value.copy(
                        session = reset, activeOwnerId = null, activeOverlaySurface = null,
                        bargeInArmed = false, bargeInDetail = "", aecActive = false, audioLeaseActive = false,
                        localVoiceReservation = activeReservation,
                    )
                    res
                }
                activeReservation?.ownerId == ownerId -> {
                    val slot = activeReservation.also { activeReservation = null }
                    mutableState.value = mutableState.value.copy(localVoiceReservation = null)
                    Detached(reservation = slot)
                }
                else -> Detached()
            }
        }
        cleanupDetachedAsync(detached)
    }

    fun dispatch(
        ownerId: String,
        surface: VoiceSessionSurface,
        action: VoiceSessionAction,
        overlaySurface: OverlaySurface? = null,
        resetIfRejected: Boolean = false,
        releaseSlotOnTerminal: Boolean = true,
    ): VoiceSessionTransitionResult = transition(ownerId, surface, action, overlaySurface, resetIfRejected, releaseSlotOnTerminal)

    private fun transition(
        ownerId: String,
        surface: VoiceSessionSurface,
        action: VoiceSessionAction,
        overlaySurface: OverlaySurface? = null,
        resetIfRejected: Boolean = false,
        releaseSlotOnTerminal: Boolean = true,
        expected: KernelVoiceSessionSnapshot? = null,
        expectedRealtime: RealtimeVoiceSession? = null,
        cleanup: (Detached) -> Unit = ::cleanupDetachedAsync,
    ): VoiceSessionTransitionResult {
        if (overlaySurface != null && !overlayHost.hasVoiceControls(overlaySurface)) {
            val reason = "OverlaySurface.${overlaySurface.name} is not voice-capable"
            val snap = lock.withLock { mutableState.value = mutableState.value.copy(lastRejectionReason = reason); mutableState.value.session }
            return VoiceSessionTransitionResult(false, snap, reason)
        }
        var preempt: (() -> Unit)? = null
        var detached = Detached()
        val result = lock.withLock {
            if ((expected != null && !ownsStartLocked(ownerId, expected)) ||
                (expectedRealtime != null && activeRealtimeSession !== expectedRealtime)
            ) {
                return@withLock VoiceSessionTransitionResult(false, mutableState.value.session, "Voice start was superseded")
            }
            val currentOwner = mutableState.value.activeOwnerId
            val activating = action is VoiceSessionAction.Start || action is VoiceSessionAction.ListeningStarted ||
                action is VoiceSessionAction.ThinkingStarted || action is VoiceSessionAction.SpeakingStarted
            if (activating && currentOwner != null && currentOwner != ownerId) {
                val (cb, res) = preemptIfNeededLocked(ownerId, overlaySurface ?: registrations[ownerId]?.overlay)
                preempt = cb; detached = res
            } else if (!activating && currentOwner != null && currentOwner != ownerId) {
                return@withLock VoiceSessionTransitionResult(false, mutableState.value.session, "Surface $ownerId does not own active session ($currentOwner)")
            }
            var reduced = VoiceSessionStateMachine.reduce(mutableState.value.session, action)
            if (!reduced.accepted && resetIfRejected) {
                val reset = VoiceSessionStateMachine.reduce(mutableState.value.session, VoiceSessionAction.Reset).snapshot
                reduced = VoiceSessionStateMachine.reduce(reset, action)
            }
            if (!reduced.accepted) {
                mutableState.value = mutableState.value.copy(lastRejectionReason = reduced.rejectionReason)
                return@withLock reduced
            }
            val next = reduced.snapshot
            val terminal = next.state.isTerminal
            if (action is VoiceSessionAction.Start && currentOwner == ownerId &&
                mutableState.value.session.transportMode == VoiceTransportMode.REALTIME_DIRECT
            ) {
                detached = detachActiveLocked(ownerFilter = ownerId, releaseSlot = true)
            }
            if (terminal) detached = mergeDetached(detached, detachActiveLocked(ownerFilter = null, releaseSlot = releaseSlotOnTerminal))
            val resolvedOverlay = overlaySurface ?: registrations[ownerId]?.overlay ?: mutableState.value.activeOverlaySurface
            mutableState.value = mutableState.value.copy(
                session = next,
                activeOwnerId = if (next.state == KernelVoiceSessionState.IDLE) null else ownerId,
                activeOverlaySurface = if (next.state == KernelVoiceSessionState.IDLE) null else resolvedOverlay,
                bargeInArmed = next.bargeInArmed,
                bargeInDetail = if (next.state == KernelVoiceSessionState.SPEAKING) mutableState.value.bargeInDetail else "",
                aecActive = if (next.state == KernelVoiceSessionState.SPEAKING) mutableState.value.aecActive else false,
                audioLeaseActive = if (terminal) false else mutableState.value.audioLeaseActive,
                localVoiceReservation = activeReservation,
                lastRejectionReason = null,
            )
            reduced
        }
        cleanup(detached)
        preempt?.invoke()
        return result
    }

    fun publishStarting(
        surface: VoiceSessionSurface, ownerId: String, transportMode: VoiceTransportMode = VoiceTransportMode.ONLINE,
        sttVendor: VoiceVendorId? = null, ttsVendor: VoiceVendorId? = null, turnId: String? = null, overlaySurface: OverlaySurface? = null,
    ) = dispatch(ownerId, surface, VoiceSessionAction.Start(surface, transportMode, sttVendor, ttsVendor, turnId = turnId), overlaySurface, resetIfRejected = true)

    fun publishListening(surface: VoiceSessionSurface, ownerId: String, sttVendor: VoiceVendorId? = null, transportMode: VoiceTransportMode? = null, turnId: String? = null): VoiceSessionTransitionResult {
        lock.withLock {
            val cur = mutableState.value
            if (cur.activeOwnerId == ownerId && cur.state == KernelVoiceSessionState.LISTENING) {
                val updated = cur.session.copy(sttVendor = sttVendor ?: cur.session.sttVendor, transportMode = transportMode ?: cur.session.transportMode, turnId = turnId ?: cur.session.turnId)
                mutableState.value = cur.copy(session = updated); return VoiceSessionTransitionResult(true, updated)
            }
        }
        return dispatch(ownerId, surface, VoiceSessionAction.ListeningStarted(surface, sttVendor, transportMode, turnId), resetIfRejected = true)
    }

    fun publishTranscribing(surface: VoiceSessionSurface, ownerId: String) = dispatch(ownerId, surface, VoiceSessionAction.TranscribingStarted)
    fun publishThinking(surface: VoiceSessionSurface, ownerId: String, turnId: String? = null) = dispatch(ownerId, surface, VoiceSessionAction.ThinkingStarted(surface, turnId), resetIfRejected = true)

    fun publishSpeaking(
        surface: VoiceSessionSurface, ownerId: String, ttsVendor: VoiceVendorId? = null,
        transportMode: VoiceTransportMode? = null, bargeInArmed: Boolean = false, turnId: String? = null,
    ): VoiceSessionTransitionResult {
        lock.withLock {
            val cur = mutableState.value
            if (cur.activeOwnerId == ownerId && cur.state == KernelVoiceSessionState.SPEAKING) {
                val armed = bargeInArmed || cur.bargeInArmed
                val updated = cur.session.copy(ttsVendor = ttsVendor ?: cur.session.ttsVendor, transportMode = transportMode ?: cur.session.transportMode, bargeInArmed = armed, turnId = turnId ?: cur.session.turnId)
                mutableState.value = cur.copy(session = updated, bargeInArmed = armed); return VoiceSessionTransitionResult(true, updated)
            }
        }
        return dispatch(ownerId, surface, VoiceSessionAction.SpeakingStarted(surface, ttsVendor, transportMode, bargeInArmed, turnId), resetIfRejected = true)
    }

    fun publishBargeInStatus(ownerId: String, surface: VoiceSessionSurface, armed: Boolean, detail: String, aecActive: Boolean = armed): Unit = lock.withLock {
        if (mutableState.value.activeOwnerId != ownerId) return
        val reduced = VoiceSessionStateMachine.reduce(mutableState.value.session, VoiceSessionAction.BargeInChanged(armed))
        if (reduced.accepted) mutableState.value = mutableState.value.copy(session = reduced.snapshot, bargeInArmed = armed, bargeInDetail = detail, aecActive = aecActive)
    }

    fun publishStopping(surface: VoiceSessionSurface, ownerId: String) = dispatch(ownerId, surface, VoiceSessionAction.StoppingStarted)
    fun publishCompleted(surface: VoiceSessionSurface, ownerId: String) = dispatch(ownerId, surface, VoiceSessionAction.Completed)
    fun publishFailed(surface: VoiceSessionSurface, ownerId: String, code: String, message: String? = null) = dispatch(ownerId, surface, VoiceSessionAction.Failed(code, message))

    fun syncFromCoordinator(ownerId: String, surface: VoiceSessionSurface, snapshot: KernelVoiceSessionSnapshot, bargeInDetail: String = "") {
        when (snapshot.state) {
            KernelVoiceSessionState.IDLE -> publishCompleted(surface, ownerId)
            KernelVoiceSessionState.STARTING -> publishStarting(surface, ownerId, snapshot.transportMode)
            KernelVoiceSessionState.LISTENING -> publishListening(surface, ownerId, snapshot.sttVendor, snapshot.transportMode)
            KernelVoiceSessionState.TRANSCRIBING -> publishTranscribing(surface, ownerId)
            KernelVoiceSessionState.THINKING -> publishThinking(surface, ownerId, snapshot.turnId)
            KernelVoiceSessionState.SPEAKING -> if (state.value.state != KernelVoiceSessionState.SPEAKING || state.value.activeOwnerId != ownerId) {
                publishSpeaking(surface, ownerId, snapshot.ttsVendor, snapshot.transportMode, snapshot.bargeInArmed)
            } else {
                publishBargeInStatus(ownerId, surface, snapshot.bargeInArmed, bargeInDetail, aecActive = snapshot.bargeInArmed && "AEC" in bargeInDetail.uppercase())
            }
            KernelVoiceSessionState.INTERRUPTED -> dispatch(ownerId, surface, VoiceSessionAction.Interrupt("coordinator"))
            KernelVoiceSessionState.STOPPING -> publishStopping(surface, ownerId)
            KernelVoiceSessionState.FAILED -> publishFailed(surface, ownerId, snapshot.errorCode ?: "FAILED", snapshot.errorMessage)
        }
    }

    fun syncLocalReadiness(states: Map<LocalSpeechKind, LocalSpeechRuntimeSnapshot>) = lock.withLock {
        mutableState.value = mutableState.value.copy(localSpeechReadiness = states.mapValues { it.value.phase })
    }

    fun armBargeIn(context: Context, ownerId: String, surface: VoiceSessionSurface, onLevel: (Float) -> Unit = {}, onTriggered: () -> Unit): Boolean {
        val monitor = lock.withLock {
            if (mutableState.value.activeOwnerId != ownerId || mutableState.value.state != KernelVoiceSessionState.SPEAKING) return false
            activeMonitor?.stop()
            monitorFactory(context).also { activeMonitor = it }
        }
        monitor.start(
            onArmed = { status ->
                val aec = status.effects.split('+').any { it.equals("AEC", ignoreCase = true) }
                if (!status.canHearUser) { lock.withLock { if (activeMonitor === monitor) activeMonitor = null }; monitor.stop() }
                publishBargeInStatus(ownerId, surface, status.canHearUser, status.reason ?: status.effects, aecActive = status.canHearUser && aec)
            },
            onLevel = onLevel, onTriggered = onTriggered,
        )
        return true
    }

    suspend fun interruptSpeaking(
        ownerId: String, surface: VoiceSessionSurface, reason: String = "barge_in", fadeMs: Int = BARGE_IN_FADE_MS,
        stopSpeaking: suspend (Int) -> Unit, resumeListening: (() -> Unit)? = null, resumeWithCapture: ((SpeechAudioCapture) -> Unit)? = null,
    ): Boolean {
        if (!dispatch(ownerId, surface, VoiceSessionAction.Interrupt(reason)).accepted) return false
        val monitorToClose = lock.withLock { activeMonitor.also { activeMonitor = null } }
        val capture = if (resumeWithCapture != null) monitorToClose?.takeSpeechCapture() else null
        dispatch(ownerId, surface, VoiceSessionAction.StoppingStarted)
        var delivered = false
        try {
            if (capture == null && monitorToClose != null) {
                monitorToClose.stop()
                withTimeoutOrNull(monitorCloseTimeoutMs) { monitorToClose.awaitStopped(monitorCloseTimeoutMs) }
            }
            val stopped = withTimeoutOrNull(stopTimeoutMs) {
                try { stopSpeaking(fadeMs) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) { AndroidAgentLogger.warn("VoiceSessionEngine stopSpeaking failed: type=${failure.javaClass.simpleName}") }
            }
            if (stopped == null) AndroidAgentLogger.warn("VoiceSessionEngine stopSpeaking timed out, forcing idle")
            // Tear down any active speaking audio lease synchronously BEFORE handing off to capture/listening
            // so async teardown can never race with or abandon focus for resumeWithCapture().
            releaseAudioLease()
            val handingOff = resumeListening != null || resumeWithCapture != null
            dispatch(ownerId, surface, VoiceSessionAction.Completed, releaseSlotOnTerminal = !handingOff)
            if (capture != null && resumeWithCapture != null) { resumeWithCapture(capture); delivered = true }
            else resumeListening?.invoke()
            return true
        } finally {
            if (capture != null && !delivered) capture.cancel()
        }
    }

    fun acquireAudioLease(
        context: Context, ownerId: String, interruptOnScreenOff: Boolean = true,
        duplexGroup: Any? = null, playback: Boolean = false, onInterrupted: () -> Unit,
    ): SpeechAudioLease {
        val created = SpeechAudioLease(
            context = context,
            interruptOnScreenOff = interruptOnScreenOff,
            duplexGroup = duplexGroup,
            interruptOnBecomingNoisy = playback,
            interrupt = onInterrupted,
        )
        runCatching { lock.withLock { activeLease.also { activeLease = created } }?.close() }
        return try {
            created.acquire(playback = playback)
            lock.withLock { mutableState.value = mutableState.value.copy(audioLeaseActive = true) }
            created
        } catch (error: Throwable) {
            lock.withLock { if (activeLease === created) activeLease = null; mutableState.value = mutableState.value.copy(audioLeaseActive = activeLease != null) }
            throw error
        }
    }

    fun releaseAudioLease() {
        val old = lock.withLock { activeLease.also { activeLease = null }.also { mutableState.value = mutableState.value.copy(audioLeaseActive = false) } }
        runCatching { old?.close() }
    }

    suspend fun reserveLocalVoiceSlot(
        ownerId: String, mode: LocalVoiceSlotMode = LocalVoiceSlotMode.COOPERATIVE, estimatedRamBytes: Long = 0L,
    ): LocalVoiceReservation = reserveSlot(ownerId, mode, estimatedRamBytes, expected = null)

    private fun ownsStartLocked(ownerId: String, expected: KernelVoiceSessionSnapshot): Boolean =
        mutableState.value.activeOwnerId == ownerId && mutableState.value.session === expected

    private suspend fun reserveSlot(
        ownerId: String, mode: LocalVoiceSlotMode, estimatedRamBytes: Long, expected: KernelVoiceSessionSnapshot?,
    ): LocalVoiceReservation = reservationMutex.withLock {
        if (expected != null && !lock.withLock { ownsStartLocked(ownerId, expected) }) {
            throw CancellationException("Voice start was superseded")
        }
        val arbiter = arbiterProvider()
        val reservation = arbiter.reserveVoice(ownerId, mode, estimatedRamBytes)
        val previous = try {
            lock.withLock {
                if (expected != null && !ownsStartLocked(ownerId, expected)) {
                    throw CancellationException("Voice start was superseded")
                }
                val prior = activeReservation
                activeReservation = reservation
                mutableState.value = mutableState.value.copy(localVoiceReservation = reservation)
                prior
            }
        } catch (failure: Throwable) {
            withContext(NonCancellable) { arbiter.releaseVoice(reservation) }
            throw failure
        }
        // Owner names can be reused before asynchronous cleanup completes. Retire only the lease we held.
        if (previous != null) withContext(NonCancellable) { arbiter.releaseVoice(previous) }
        reservation
    }

    suspend fun releaseLocalVoiceSlot(ownerId: String? = null) {
        val target = lock.withLock {
            val current = activeReservation ?: return
            if (ownerId != null && current.ownerId != ownerId) return
            activeReservation = null
            mutableState.value = mutableState.value.copy(localVoiceReservation = null)
            current
        }
        withContext(NonCancellable) { arbiterProvider().releaseVoice(target) }
    }

    suspend fun openRealtimeSession(
        surface: VoiceSessionSurface, ownerId: String, config: RealtimeVoiceSessionConfig, overlaySurface: OverlaySurface? = null,
        providerId: String? = null, reserveExclusiveLocalSlot: Boolean = false, estimatedRamBytes: Long = 0L,
    ): RealtimeVoiceSession {
        return openRealtimeSessionWithProvider(
            surface, ownerId, config, overlaySurface, vendorRegistry.resolveRealtimeProvider(providerId),
            reserveExclusiveLocalSlot, estimatedRamBytes,
        )
    }

    suspend fun openNativeRealtimeSession(
        surface: VoiceSessionSurface, ownerId: String, config: RealtimeVoiceSessionConfig,
        service: NativeRealtimeVoiceProvider.Service, model: String, apiKey: suspend () -> String,
        overlaySurface: OverlaySurface? = null, reserveExclusiveLocalSlot: Boolean = false,
        estimatedRamBytes: Long = 0L,
    ): RealtimeVoiceSession = openRealtimeSessionWithProvider(
        surface, ownerId, config, overlaySurface, NativeRealtimeVoiceProvider(service, model, scope, apiKey),
        reserveExclusiveLocalSlot, estimatedRamBytes,
    )

    private suspend fun openRealtimeSessionWithProvider(
        surface: VoiceSessionSurface, ownerId: String, config: RealtimeVoiceSessionConfig,
        overlaySurface: OverlaySurface?, provider: RealtimeVoiceProvider,
        reserveExclusiveLocalSlot: Boolean, estimatedRamBytes: Long,
    ): RealtimeVoiceSession {
        if (overlaySurface != null) requireVoiceOverlay(overlaySurface)
        if (!provider.isAvailable()) throw SpeechFailure(SpeechErrorCode.CONFIGURATION, "端到端实时语音服务不可用：${provider.displayName}")
        val start = dispatch(
            ownerId, surface,
            VoiceSessionAction.Start(surface, VoiceTransportMode.REALTIME_DIRECT, realtimeProviderId = provider.id),
            overlaySurface, resetIfRejected = true,
        )
        check(start.accepted) { start.rejectionReason ?: "Realtime start rejected" }
        var pending: RealtimeVoiceSession? = null
        return try {
            if (reserveExclusiveLocalSlot) {
                reserveSlot(ownerId, LocalVoiceSlotMode.EXCLUSIVE, estimatedRamBytes, start.snapshot)
            }
            val session = provider.openSession(config)
            pending = session
            currentCoroutineContext().ensureActive()
            lock.withLock {
                if (!ownsStartLocked(ownerId, start.snapshot)) throw CancellationException("Voice start was superseded")
                activeRealtimeSession = session
            }
            if (session is ManagedRealtimeSession) {
                session.termination.invokeOnCompletion { cause ->
                    val action = if (cause == null) VoiceSessionAction.Completed
                        else VoiceSessionAction.Failed("REALTIME_CONNECTION", "Realtime connection closed")
                    transition(ownerId, surface, action, expectedRealtime = session)
                }
            }
            session
        } catch (failure: Throwable) {
            val action = if (failure is CancellationException) VoiceSessionAction.Completed
                else VoiceSessionAction.Failed("REALTIME_OPEN_FAILED", failure.message)
            finishSession(surface, ownerId, action, start.snapshot)
            pending?.let { cleanupDetachedSuspend(Detached(realtime = it)) }
            throw failure
        }
    }

    suspend fun completeSession(surface: VoiceSessionSurface, ownerId: String) =
        finishSession(surface, ownerId, VoiceSessionAction.Completed)

    suspend fun failSession(surface: VoiceSessionSurface, ownerId: String, code: String, message: String? = null) =
        finishSession(surface, ownerId, VoiceSessionAction.Failed(code, message))

    private suspend fun finishSession(
        surface: VoiceSessionSurface, ownerId: String, action: VoiceSessionAction,
        expected: KernelVoiceSessionSnapshot? = null,
    ) {
        var detached = Detached()
        transition(ownerId, surface, action, expected = expected, cleanup = { detached = it })
        cleanupDetachedSuspend(detached)
    }

    suspend fun release() {
        val detached = lock.withLock {
            val res = detachActiveLocked(ownerFilter = null, releaseSlot = true)
            val reset = VoiceSessionStateMachine.reduce(mutableState.value.session, VoiceSessionAction.Reset).snapshot
            mutableState.value = VoiceSessionEngineSnapshot(session = reset, aecAvailable = aecAvailability(), localSpeechReadiness = mutableState.value.localSpeechReadiness)
            res
        }
        cleanupDetachedSuspend(detached)
    }

    fun releaseAsync() { scope.launch { release() } }

    private fun preemptIfNeededLocked(newOwnerId: String, newOverlay: OverlaySurface?): Pair<(() -> Unit)?, Detached> {
        val currentOwner = mutableState.value.activeOwnerId
        if (currentOwner == null || currentOwner == newOwnerId) return null to Detached()
        val cb = registrations[currentOwner]?.onPreempted
        val res = detachActiveLocked(ownerFilter = currentOwner, releaseSlot = true)
        val reset = VoiceSessionStateMachine.reduce(mutableState.value.session, VoiceSessionAction.Reset).snapshot
        mutableState.value = mutableState.value.copy(
            session = reset, activeOwnerId = newOwnerId, activeOverlaySurface = newOverlay,
            bargeInArmed = false, bargeInDetail = "", aecActive = false, audioLeaseActive = false,
            localVoiceReservation = activeReservation, lastRejectionReason = null,
        )
        return cb to res
    }

    private fun detachActiveLocked(ownerFilter: String?, releaseSlot: Boolean) = Detached(
        monitor = activeMonitor.also { activeMonitor = null }, lease = activeLease.also { activeLease = null },
        realtime = activeRealtimeSession.also { activeRealtimeSession = null },
        reservation = if (releaseSlot && (ownerFilter == null || activeReservation?.ownerId == ownerFilter)) activeReservation.also { activeReservation = null } else null,
    )

    private fun mergeDetached(a: Detached, b: Detached) = Detached(b.monitor ?: a.monitor, b.lease ?: a.lease, b.realtime ?: a.realtime, b.reservation ?: a.reservation)

    private fun cleanupDetachedAsync(d: Detached) {
        d.monitor?.let { runCatching { it.stop() } }
        d.lease?.let { runCatching { it.close() } }
        val remaining = d.copy(lease = null)
        if (remaining.monitor == null && remaining.realtime == null && remaining.reservation == null) return
        scope.launch(NonCancellable) { cleanupDetachedSuspend(remaining, monitorStopped = true) }
    }

    private suspend fun cleanupDetachedSuspend(d: Detached, monitorStopped: Boolean = false) = withContext(NonCancellable) {
        d.monitor?.let { monitor ->
            if (!monitorStopped) runCatching { monitor.stop() }
            withTimeoutOrNull(monitorCloseTimeoutMs) {
                try {
                    monitor.awaitStopped(monitorCloseTimeoutMs)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    AndroidAgentLogger.warn("Voice monitor close failed: type=${error.javaClass.simpleName}")
                }
            }
        }
        d.lease?.let { runCatching { it.close() } }
        d.reservation?.let { arbiterProvider().releaseVoice(it) }
        d.realtime?.let { session ->
            runCatching { session.close() }.onFailure {
                AndroidAgentLogger.warn("Realtime voice close failed: type=${it.javaClass.simpleName}")
            }
        }
        Unit
    }

    companion object {
        val shared: VoiceSessionEngine by lazy { VoiceSessionEngine() }
        private const val DEFAULT_STOP_TIMEOUT_MS = 1_200L
        private const val DEFAULT_MONITOR_CLOSE_TIMEOUT_MS = 600L
    }
}
