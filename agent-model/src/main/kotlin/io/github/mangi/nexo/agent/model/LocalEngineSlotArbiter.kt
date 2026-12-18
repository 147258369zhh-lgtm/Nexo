package io.github.mangi.nexo.agent.model

import android.content.ComponentCallbacks2
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Central coordinator for all isolated local engine processes (`:litert`, `:gguf`, `:mnn`, `:embedding`)
 * and local voice slot reservations.
 *
 * Guarantees:
 * - Lazy 0-process / 0-RAM cold start: constructor spawns nothing.
 * - Strict single active text-LLM slot: evicts and reaps the prior text process before loading another.
 * - Centralized idle auto-release for both text-LLM and embedding engines down to 0 active processes.
 * - Coordinated `EXCLUSIVE` / `COOPERATIVE` voice reservations and strict memory-relief order.
 */
class LocalEngineSlotArbiter(
    private val hosts: Map<LocalEngineKind, LocalEngineHost>,
    private val scope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
    private val delayFn: suspend (Long) -> Unit = { delay(it) },
    private val isTightMemory: () -> Boolean = { false },
    private val isLowMemory: () -> Boolean = isTightMemory,
    private val processReaper: (Int) -> Unit = {},
    private val onVoiceEvict: suspend (level: Int, includeExclusive: Boolean) -> Unit = { _, _ -> },
    private val defaultTextIdleTimeoutMs: Long = DEFAULT_TEXT_IDLE_TIMEOUT_MS,
    private val defaultEmbeddingIdleTimeoutMs: Long = DEFAULT_EMBEDDING_IDLE_TIMEOUT_MS,
    private val stopHostTimeoutMs: Long = DEFAULT_STOP_HOST_TIMEOUT_MS,
) {
    private val slotMutex = Mutex()
    private val memoryReliefMutex = Mutex()
    private val mutableState = MutableStateFlow(LocalEngineArbiterState())
    val state: StateFlow<LocalEngineArbiterState> = mutableState.asStateFlow()

    private var activeTextSlot: LocalEngineStatus? = null
    private var activeEmbeddingSlot: LocalEngineStatus? = null
    private val voiceLeases = mutableListOf<LocalVoiceReservation>()
    private val inUseCounts = mutableMapOf<LocalEngineSlotClass, Int>()
    private val idleJobs = mutableMapOf<LocalEngineSlotClass, Job>()
    private val idleTokens = mutableMapOf<LocalEngineSlotClass, Long>()
    private var tokenSeq = 0L
    private var voiceSeq = 0L

    suspend fun acquireText(
        kind: LocalEngineKind,
        recordId: String,
        launchKind: NativeLaunchKind = NativeLaunchKind.USER,
        idleTimeoutMs: Long? = null,
    ): LocalEngineStatus {
        require(kind.slotClass == LocalEngineSlotClass.TEXT_LLM) {
            "Expected TEXT_LLM engine kind, got $kind"
        }
        return slotMutex.withLock {
            rejectIfVoiceExclusiveLocked()
            if (isTightMemory()) {
                evictEmbeddingLocked()
            }
            val current = activeTextSlot
            val targetHost = requireNotNull(hosts[kind]) { "Local engine host unavailable: $kind" }
            if (current != null && current.kind == kind && current.recordId == recordId &&
                targetHost.activeRecordId() == recordId
            ) {
                val refreshed = current.copy(
                    hostPid = targetHost.activeHostPid() ?: current.hostPid,
                    lastActivityAtMs = clock(),
                    idleTimeoutMs = resolveIdleTimeoutMs(kind, targetHost, idleTimeoutMs),
                )
                activeTextSlot = refreshed
                publishStateLocked()
                if (inUseCountLocked(LocalEngineSlotClass.TEXT_LLM) == 0) {
                    armIdleTimerLocked(LocalEngineSlotClass.TEXT_LLM, kind, recordId, refreshed.idleTimeoutMs)
                }
                return@withLock refreshed
            }
            // Strictly evict and reap any active text engine (cross-engine or different model) BEFORE warmUp.
            evictOtherOrDifferentTextLocked(targetKind = kind, targetRecordId = recordId)
            val warmed = targetHost.warmUp(recordId, launchKind)
            val resolvedTimeout = resolveIdleTimeoutMs(kind, targetHost, idleTimeoutMs)
            val status = LocalEngineStatus(
                kind = kind,
                phase = if (warmed.phase == LocalEnginePhase.STOPPED) LocalEnginePhase.READY else warmed.phase,
                recordId = recordId,
                hostPid = warmed.hostPid ?: targetHost.activeHostPid(),
                estimatedRamBytes = warmed.estimatedRamBytes.takeIf { it > 0L }
                    ?: targetHost.estimatedRamBytes(recordId),
                lastActivityAtMs = clock(),
                idleTimeoutMs = resolvedTimeout,
                message = warmed.message,
            )
            activeTextSlot = status
            publishStateLocked()
            if (inUseCountLocked(LocalEngineSlotClass.TEXT_LLM) == 0) {
                armIdleTimerLocked(LocalEngineSlotClass.TEXT_LLM, kind, recordId, resolvedTimeout)
            }
            status
        }
    }

    suspend fun acquireEmbedding(
        recordId: String,
        launchKind: NativeLaunchKind = NativeLaunchKind.USER,
        idleTimeoutMs: Long? = null,
    ): LocalEngineStatus = slotMutex.withLock {
        rejectIfVoiceExclusiveLocked()
        if (isTightMemory() && inUseCountLocked(LocalEngineSlotClass.TEXT_LLM) == 0) {
            evictTextLocked(force = false)
        }
        val host = requireNotNull(hosts[LocalEngineKind.EMBEDDING]) {
            "Local engine host unavailable: ${LocalEngineKind.EMBEDDING}"
        }
        val current = activeEmbeddingSlot
        if (current != null && current.recordId == recordId && host.activeRecordId() == recordId) {
            val refreshed = current.copy(
                hostPid = host.activeHostPid() ?: current.hostPid,
                lastActivityAtMs = clock(),
                idleTimeoutMs = resolveIdleTimeoutMs(LocalEngineKind.EMBEDDING, host, idleTimeoutMs),
            )
            activeEmbeddingSlot = refreshed
            publishStateLocked()
            if (inUseCountLocked(LocalEngineSlotClass.EMBEDDING) == 0) {
                armIdleTimerLocked(LocalEngineSlotClass.EMBEDDING, LocalEngineKind.EMBEDDING, recordId, refreshed.idleTimeoutMs)
            }
            return@withLock refreshed
        }
        if (current != null || host.activeRecordId() != null) {
            evictEmbeddingLocked()
        }
        val warmed = host.warmUp(recordId, launchKind)
        val resolvedTimeout = resolveIdleTimeoutMs(LocalEngineKind.EMBEDDING, host, idleTimeoutMs)
        val status = LocalEngineStatus(
            kind = LocalEngineKind.EMBEDDING,
            phase = if (warmed.phase == LocalEnginePhase.STOPPED) LocalEnginePhase.READY else warmed.phase,
            recordId = recordId,
            hostPid = warmed.hostPid ?: host.activeHostPid(),
            estimatedRamBytes = warmed.estimatedRamBytes.takeIf { it > 0L }
                ?: host.estimatedRamBytes(recordId),
            lastActivityAtMs = clock(),
            idleTimeoutMs = resolvedTimeout,
            message = warmed.message,
        )
        activeEmbeddingSlot = status
        publishStateLocked()
        if (inUseCountLocked(LocalEngineSlotClass.EMBEDDING) == 0) {
            armIdleTimerLocked(LocalEngineSlotClass.EMBEDDING, LocalEngineKind.EMBEDDING, recordId, resolvedTimeout)
        }
        status
    }

    /**
     * Prepares the slot for an inference call that loads/runs its engine directly (e.g. BudgetedAgentProvider
     * or LocalEmbeddingRuntime.embed), enforcing single-slot eviction and pausing idle auto-release.
     */
    suspend fun acquireForInference(kind: LocalEngineKind, recordId: String) = slotMutex.withLock {
        rejectIfVoiceExclusiveLocked()
        when (kind.slotClass) {
            LocalEngineSlotClass.TEXT_LLM -> {
                if (isTightMemory()) evictEmbeddingLocked()
                evictOtherOrDifferentTextLocked(targetKind = kind, targetRecordId = recordId)
            }
            LocalEngineSlotClass.EMBEDDING -> {
                if (isTightMemory() && inUseCountLocked(LocalEngineSlotClass.TEXT_LLM) == 0) {
                    evictTextLocked(force = false)
                }
                val activeId = activeEmbeddingSlot?.recordId ?: hosts[LocalEngineKind.EMBEDDING]?.activeRecordId()
                if (activeId != null && activeId != recordId) {
                    evictEmbeddingLocked()
                }
            }
            LocalEngineSlotClass.VOICE -> Unit
        }
        beginUseLocked(kind, recordId)
    }

    suspend fun releaseAfterInference(
        kind: LocalEngineKind,
        recordId: String,
        idleTimeoutMs: Long? = null,
    ) = endUse(kind, recordId, idleTimeoutMs)

    suspend fun beginUse(kind: LocalEngineKind, recordId: String) = slotMutex.withLock {
        beginUseLocked(kind, recordId)
    }

    suspend fun endUse(
        kind: LocalEngineKind,
        recordId: String,
        idleTimeoutMs: Long? = null,
    ) = slotMutex.withLock {
        val slotClass = kind.slotClass
        val nextCount = (inUseCountLocked(slotClass) - 1).coerceAtLeast(0)
        inUseCounts[slotClass] = nextCount
        val host = hosts[kind]
        val liveRecordId = host?.activeRecordId()
        if (host != null && liveRecordId != null) {
            val resolvedTimeout = resolveIdleTimeoutMs(kind, host, idleTimeoutMs)
            val current = slotOfLocked(slotClass)
            val updated = LocalEngineStatus(
                kind = kind,
                phase = if (nextCount > 0) LocalEnginePhase.BUSY else LocalEnginePhase.READY,
                recordId = liveRecordId,
                hostPid = host.activeHostPid() ?: current?.hostPid,
                estimatedRamBytes = host.estimatedRamBytes(liveRecordId).takeIf { it > 0L }
                    ?: current?.estimatedRamBytes ?: 0L,
                lastActivityAtMs = clock(),
                idleTimeoutMs = resolvedTimeout,
            )
            setSlotLocked(slotClass, updated)
            publishStateLocked()
            if (nextCount == 0) {
                armIdleTimerLocked(slotClass, kind, liveRecordId, resolvedTimeout)
            }
        } else {
            val current = slotOfLocked(slotClass)
            if (current != null && current.kind == kind && current.recordId == recordId) {
                setSlotLocked(slotClass, null)
                cancelIdleTimerLocked(slotClass)
                publishStateLocked()
            }
        }
    }

    fun activeHostPid(kind: LocalEngineKind, recordId: String? = null): Int? {
        val host = hosts[kind]
        val livePid = host?.takeIf { recordId == null || it.activeRecordId() == recordId }?.activeHostPid()
        if (livePid != null && livePid > 0) return livePid
        val snapshot = state.value
        val tracked = when (kind.slotClass) {
            LocalEngineSlotClass.TEXT_LLM -> snapshot.activeText
            LocalEngineSlotClass.EMBEDDING -> snapshot.activeEmbedding
            LocalEngineSlotClass.VOICE -> null
        }
        return tracked?.takeIf { it.kind == kind && (recordId == null || it.recordId == recordId) }?.hostPid
    }

    suspend fun stop(kind: LocalEngineKind, recordId: String? = null) = slotMutex.withLock {
        val host = hosts[kind] ?: return@withLock
        val slotClass = kind.slotClass
        val tracked = slotOfLocked(slotClass)?.takeIf { it.kind == kind }
        val activeId = host.activeRecordId() ?: tracked?.recordId
        if (recordId != null && activeId != null && activeId != recordId) return@withLock
        cancelIdleTimerLocked(slotClass)
        val released = stopHostAndReap(host, recordId, tracked?.hostPid)
        if (released) {
            if (tracked != null || slotOfLocked(slotClass)?.kind == kind) setSlotLocked(slotClass, null)
            inUseCounts[slotClass] = 0
        }
        publishStateLocked()
    }

    suspend fun stopAll() = slotMutex.withLock {
        evictTextLocked(force = true)
        evictEmbeddingLocked()
        publishStateLocked()
    }

    suspend fun reserveVoice(
        ownerId: String,
        mode: LocalVoiceSlotMode = LocalVoiceSlotMode.COOPERATIVE,
        estimatedRamBytes: Long = 0L,
    ): LocalVoiceReservation = slotMutex.withLock {
        if (mode == LocalVoiceSlotMode.EXCLUSIVE) {
            evictTextLocked(force = true)
            evictEmbeddingLocked()
        } else if (isTightMemory()) {
            evictEmbeddingLocked()
        }
        voiceLeases.removeAll { it.ownerId == ownerId }
        val reservation = LocalVoiceReservation(
            id = "voice-${++voiceSeq}",
            ownerId = ownerId,
            mode = mode,
            estimatedRamBytes = estimatedRamBytes.coerceAtLeast(0L),
            reservedAtMs = clock(),
        )
        voiceLeases += reservation
        publishStateLocked()
        reservation
    }

    suspend fun releaseVoice(reservation: LocalVoiceReservation) = releaseVoice(reservation.id)

    suspend fun releaseVoice(reservationId: String) = slotMutex.withLock {
        if (voiceLeases.removeAll { it.id == reservationId }) {
            publishStateLocked()
        }
    }

    suspend fun releaseVoiceByOwner(ownerId: String) = slotMutex.withLock {
        if (voiceLeases.removeAll { it.ownerId == ownerId }) {
            publishStateLocked()
        }
    }

    suspend fun onPrimaryModelChanged(isLocalBuiltIn: Boolean, providerId: String?) = slotMutex.withLock {
        val current = activeTextSlot ?: return@withLock
        if (inUseCountLocked(LocalEngineSlotClass.TEXT_LLM) > 0) return@withLock
        val host = hosts[current.kind] ?: return@withLock
        if (host.isBusy()) return@withLock
        val shouldRelease = !isLocalBuiltIn ||
            (providerId != null && current.kind.providerId != providerId)
        if (shouldRelease) {
            evictTextLocked(force = false)
            publishStateLocked()
        }
    }

    /**
     * Strict memory pressure relief order:
     * 1. EMBEDDING
     * 2. Voice (shielded when reserved unless [includeExclusive] is true; invoked outside [slotMutex]
     *    so voice teardown can safely release reservations without self-deadlocking)
     * 3. TEXT_LLM (last, honoring [critical] and Android 14-17 background/UI-hidden trim levels)
     */
    suspend fun onMemoryPressure(
        level: Int,
        critical: Boolean = false,
        includeExclusive: Boolean = critical || LocalModelMemoryTrimPolicy.isCritical(level),
    ) = memoryReliefMutex.withLock {
        val effectiveCritical = critical || LocalModelMemoryTrimPolicy.isCritical(level)
        val backgroundTrim = LocalModelMemoryTrimPolicy.isBackgroundTrim(level)
        val uiHiddenTrim = LocalModelMemoryTrimPolicy.isUiHidden(level)

        // Step 1: Evict embedding first.
        val voiceEvictDecision = slotMutex.withLock {
            if (activeEmbeddingSlot != null || hosts[LocalEngineKind.EMBEDDING]?.activeRecordId() != null) {
                if (effectiveCritical || inUseCountLocked(LocalEngineSlotClass.EMBEDDING) == 0) {
                    evictEmbeddingLocked()
                    publishStateLocked()
                }
            }
            val pressureRemains = isLowMemory() ||
                effectiveCritical ||
                backgroundTrim ||
                (uiHiddenTrim && isTightMemory())
            if (!pressureRemains) return@withLock null
            when {
                voiceLeases.isEmpty() -> includeExclusive
                includeExclusive -> true
                else -> null
            }
        }

        // Step 2: Evict voice outside slotMutex so voice cleanup can call releaseVoiceByOwner safely.
        if (voiceEvictDecision != null) {
            try {
                onVoiceEvict(level, voiceEvictDecision)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                // Keep going to Step 3 under critical pressure so a voice error cannot block text eviction.
                if (!effectiveCritical) return@withLock
            }
        }

        // Step 3: Evict text LLM last when memory pressure remains or critical/background trim demands it.
        slotMutex.withLock {
            if (voiceEvictDecision == true && includeExclusive && voiceLeases.isNotEmpty()) {
                voiceLeases.clear()
                publishStateLocked()
            }
            val stillPressured = isLowMemory() ||
                effectiveCritical ||
                backgroundTrim ||
                (uiHiddenTrim && isTightMemory())
            if (!stillPressured) return@withLock

            val textSlot = activeTextSlot
            val textHost = textSlot?.let { hosts[it.kind] }
                ?: hosts.values.firstOrNull { it.kind.slotClass == LocalEngineSlotClass.TEXT_LLM && it.activeRecordId() != null }
            if (textHost != null) {
                val busy = inUseCountLocked(LocalEngineSlotClass.TEXT_LLM) > 0 || textHost.isBusy()
                if (effectiveCritical || !busy) {
                    cancelIdleTimerLocked(LocalEngineSlotClass.TEXT_LLM)
                    val released = stopHostAndReap(
                        host = textHost,
                        recordId = null,
                        fallbackPid = textSlot?.hostPid,
                        stopAction = { textHost.releaseForMemory(effectiveCritical) },
                    )
                    if (released) {
                        activeTextSlot = null
                        inUseCounts[LocalEngineSlotClass.TEXT_LLM] = 0
                    }
                    publishStateLocked()
                }
            }
        }
    }

    private fun beginUseLocked(kind: LocalEngineKind, recordId: String) {
        val slotClass = kind.slotClass
        cancelIdleTimerLocked(slotClass)
        inUseCounts[slotClass] = inUseCountLocked(slotClass) + 1
        val host = hosts[kind]
        val existing = slotOfLocked(slotClass)
        val status = LocalEngineStatus(
            kind = kind,
            phase = LocalEnginePhase.BUSY,
            recordId = recordId,
            hostPid = host?.activeHostPid() ?: existing?.takeIf { it.kind == kind }?.hostPid,
            estimatedRamBytes = host?.estimatedRamBytes(recordId)?.takeIf { it > 0L }
                ?: existing?.takeIf { it.kind == kind }?.estimatedRamBytes ?: 0L,
            lastActivityAtMs = clock(),
            idleTimeoutMs = existing?.idleTimeoutMs ?: defaultTimeoutFor(slotClass),
        )
        setSlotLocked(slotClass, status)
        publishStateLocked()
    }

    private suspend fun evictOtherOrDifferentTextLocked(targetKind: LocalEngineKind, targetRecordId: String) {
        val tracked = activeTextSlot
        if (tracked != null && (tracked.kind != targetKind || tracked.recordId != targetRecordId)) {
            evictTextHostLocked(hosts[tracked.kind], tracked.hostPid)
            activeTextSlot = null
            cancelIdleTimerLocked(LocalEngineSlotClass.TEXT_LLM)
            publishStateLocked()
        }
        // Also guard against any untracked resident text engine.
        for ((kind, host) in hosts) {
            if (kind.slotClass != LocalEngineSlotClass.TEXT_LLM) continue
            val residentId = host.activeRecordId() ?: continue
            if (kind != targetKind || residentId != targetRecordId) {
                evictTextHostLocked(host, host.activeHostPid())
                if (activeTextSlot?.kind == kind) activeTextSlot = null
                cancelIdleTimerLocked(LocalEngineSlotClass.TEXT_LLM)
                publishStateLocked()
            }
        }
    }

    private suspend fun evictTextLocked(force: Boolean) {
        val tracked = activeTextSlot
        if (tracked != null) {
            val host = hosts[tracked.kind]
            if (host != null && (force || !host.isBusy())) {
                evictTextHostLocked(host, tracked.hostPid)
                activeTextSlot = null
                cancelIdleTimerLocked(LocalEngineSlotClass.TEXT_LLM)
                inUseCounts[LocalEngineSlotClass.TEXT_LLM] = 0
            }
        }
        for ((kind, host) in hosts) {
            if (kind.slotClass != LocalEngineSlotClass.TEXT_LLM) continue
            if (host.activeRecordId() != null && (force || !host.isBusy())) {
                evictTextHostLocked(host, host.activeHostPid())
                if (activeTextSlot?.kind == kind) activeTextSlot = null
                cancelIdleTimerLocked(LocalEngineSlotClass.TEXT_LLM)
                inUseCounts[LocalEngineSlotClass.TEXT_LLM] = 0
            }
        }
    }

    private suspend fun evictTextHostLocked(host: LocalEngineHost?, fallbackPid: Int?) {
        if (host == null) return
        stopHostAndReap(host, recordId = null, fallbackPid = fallbackPid)
    }

    private suspend fun evictEmbeddingLocked() {
        cancelIdleTimerLocked(LocalEngineSlotClass.EMBEDDING)
        val host = hosts[LocalEngineKind.EMBEDDING]
        val tracked = activeEmbeddingSlot
        if (host != null && (tracked != null || host.activeRecordId() != null)) {
            stopHostAndReap(host, recordId = null, fallbackPid = tracked?.hostPid)
        }
        activeEmbeddingSlot = null
        inUseCounts[LocalEngineSlotClass.EMBEDDING] = 0
    }

    private suspend fun stopHostAndReap(
        host: LocalEngineHost,
        recordId: String?,
        fallbackPid: Int?,
        stopAction: suspend () -> Unit = { host.stop(recordId) },
    ): Boolean {
        val pid = host.activeHostPid() ?: fallbackPid
        var completed = false
        var timedOut = false
        try {
            val finished = withTimeoutOrNull(stopHostTimeoutMs) {
                stopAction()
                true
            }
            if (finished == null) {
                timedOut = true
            } else {
                completed = true
            }
        } finally {
            withContext(NonCancellable) {
                val stillActive = runCatching { host.activeRecordId() }.getOrNull()
                if (timedOut || !completed || stillActive == null) {
                    reapPidSafe(pid)
                }
            }
        }
        return timedOut || runCatching { host.activeRecordId() }.getOrNull() == null
    }

    private fun armIdleTimerLocked(
        slotClass: LocalEngineSlotClass,
        expectedKind: LocalEngineKind,
        expectedRecordId: String,
        timeoutMs: Long,
    ) {
        cancelIdleTimerLocked(slotClass)
        val token = ++tokenSeq
        idleTokens[slotClass] = token
        idleJobs[slotClass] = scope.launch {
            try {
                delayFn(timeoutMs.coerceAtLeast(1L))
                slotMutex.withLock {
                    if (idleTokens[slotClass] != token) return@withLock
                    if (inUseCountLocked(slotClass) > 0) return@withLock
                    val current = slotOfLocked(slotClass) ?: return@withLock
                    if (current.kind != expectedKind || current.recordId != expectedRecordId) return@withLock
                    val host = hosts[expectedKind] ?: return@withLock
                    if (host.isBusy()) return@withLock
                    val released = stopHostAndReap(host, expectedRecordId, current.hostPid)
                    if (released) {
                        setSlotLocked(slotClass, null)
                        idleJobs.remove(slotClass)
                        publishStateLocked()
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                // Idle unload failure should not crash the arbiter scope.
            }
        }
    }

    private fun cancelIdleTimerLocked(slotClass: LocalEngineSlotClass) {
        idleTokens[slotClass] = ++tokenSeq
        idleJobs.remove(slotClass)?.cancel()
    }

    private fun rejectIfVoiceExclusiveLocked() {
        if (voiceLeases.any { it.mode == LocalVoiceSlotMode.EXCLUSIVE }) {
            throw LocalEngineSlotRejectedException(
                code = "VOICE_SLOT_RESERVED",
                message = "本地语音独占槽位正在运行，已暂停启动本地模型引擎",
            )
        }
    }

    private fun resolveIdleTimeoutMs(
        kind: LocalEngineKind,
        host: LocalEngineHost,
        overrideMs: Long?,
    ): Long = overrideMs?.takeIf { it > 0L }
        ?: host.idleTimeoutMs().takeIf { it > 0L }
        ?: defaultTimeoutFor(kind.slotClass)

    private fun defaultTimeoutFor(slotClass: LocalEngineSlotClass): Long = when (slotClass) {
        LocalEngineSlotClass.EMBEDDING -> defaultEmbeddingIdleTimeoutMs
        else -> defaultTextIdleTimeoutMs
    }

    private fun slotOfLocked(slotClass: LocalEngineSlotClass): LocalEngineStatus? = when (slotClass) {
        LocalEngineSlotClass.TEXT_LLM -> activeTextSlot
        LocalEngineSlotClass.EMBEDDING -> activeEmbeddingSlot
        LocalEngineSlotClass.VOICE -> null
    }

    private fun setSlotLocked(slotClass: LocalEngineSlotClass, value: LocalEngineStatus?) {
        when (slotClass) {
            LocalEngineSlotClass.TEXT_LLM -> activeTextSlot = value
            LocalEngineSlotClass.EMBEDDING -> activeEmbeddingSlot = value
            LocalEngineSlotClass.VOICE -> Unit
        }
    }

    private fun inUseCountLocked(slotClass: LocalEngineSlotClass): Int =
        inUseCounts[slotClass] ?: 0

    private fun reapPidSafe(pid: Int?) {
        if (pid != null && pid > 0) {
            runCatching { processReaper(pid) }
        }
    }

    private fun publishStateLocked() {
        mutableState.value = LocalEngineArbiterState(
            activeText = activeTextSlot,
            activeEmbedding = activeEmbeddingSlot,
            voiceReservations = voiceLeases.toList(),
        )
    }

    companion object {
        const val DEFAULT_TEXT_IDLE_TIMEOUT_MS = 10L * 60_000L
        const val DEFAULT_EMBEDDING_IDLE_TIMEOUT_MS = 5L * 60_000L
        const val DEFAULT_STOP_HOST_TIMEOUT_MS = 3_500L
    }
}
