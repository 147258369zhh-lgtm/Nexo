package io.github.mangi.nexo.agent.virtualdisplay

import io.github.zhh_lgtm.nexo.kernel.api.VirtualDisplayEvent
import io.github.zhh_lgtm.nexo.kernel.api.VirtualDisplayInterventionReason
import io.github.zhh_lgtm.nexo.kernel.api.VirtualDisplayState
import io.github.zhh_lgtm.nexo.kernel.api.VirtualDisplayStateMachine
import io.github.zhh_lgtm.nexo.kernel.api.VirtualDisplayTransitionRecord
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Coordinates the pure-Kotlin 6-state [VirtualDisplayStateMachine] with [VirtualDisplaySnapshot]
 * for Mode A (silent background) <-> Mode B (expanded preview/takeover) and [NeedsIntervention].
 */
class VirtualDisplaySessionModeManager(
    private val lock: ReentrantLock,
    private val snapshots: MutableStateFlow<VirtualDisplaySnapshot>,
    private val manualGeneration: AtomicLong,
    private val ownedByCallerLocked: (VirtualDisplayLease?, String) -> Boolean,
    private val onPauseGuiControl: (String) -> Boolean = { false },
    private val onResumeGuiControl: (String) -> Unit = {},
) {
    val stateMachine = VirtualDisplayStateMachine()
    val machineState: StateFlow<VirtualDisplayState> = stateMachine.state
    private var pausedRunIdForExpand: String? = null

    fun history(): List<VirtualDisplayTransitionRecord> = stateMachine.history()

    @Synchronized
    fun expandForUser(manualTakeover: Boolean = false, lease: VirtualDisplayLease? = null): Boolean {
        val ownerToPause = lock.withLock {
            val current = snapshots.value
            if (!current.active || current.lifecycle != VirtualDisplayLifecycle.ACTIVE) return false
            if (lease != null && current.lease != lease) return false
            if (manualTakeover && !current.canTryInput) return false
            syncFromSnapshotLocked(current)
            val res = when (stateMachine.current) {
                is VirtualDisplayState.ExpandedForUser ->
                    if (manualTakeover) stateMachine.dispatch(VirtualDisplayEvent.SetManualTakeover(true)) else null
                else -> stateMachine.dispatch(VirtualDisplayEvent.ExpandForUser(manualTakeover = manualTakeover))
            }
            if (res != null && !res.accepted) return false
            val requestedTakeover = (stateMachine.current as? VirtualDisplayState.ExpandedForUser)?.manualTakeover ?: manualTakeover
            val nextTakeover = requestedTakeover && current.canTryInput
            val bumpedGen = if (nextTakeover != current.userControlling) manualGeneration.incrementAndGet() else current.manualInputGeneration
            snapshots.value = current.copy(
                expandedForUser = true,
                userControlling = nextTakeover,
                manualInputGeneration = bumpedGen,
                // Preserve intervention context until the user explicitly resolves intervention or returns to background.
                interventionReason = current.interventionReason,
                interventionPrompt = current.interventionPrompt,
                machineState = stateMachine.current,
            )
            current.lease?.takeUnless { pausedRunIdForExpand == it.ownerRunId }
        }
        pauseIfCurrent(ownerToPause) { it.expandedForUser }
        return true
    }

    @Synchronized
    fun returnToBackground(stepSummary: String? = null, lease: VirtualDisplayLease? = null): Boolean {
        val ownerToResume = lock.withLock {
            val current = snapshots.value
            if (!current.active || current.lifecycle != VirtualDisplayLifecycle.ACTIVE) return false
            if (lease != null && current.lease != lease) return false
            syncFromSnapshotLocked(current)
            if (stateMachine.current !is VirtualDisplayState.RunningBackground) {
                if (!stateMachine.dispatch(VirtualDisplayEvent.ReturnToBackground(stepSummary)).accepted) return false
            } else if (stepSummary != null) {
                stateMachine.dispatch(VirtualDisplayEvent.StepUpdated(stepSummary = stepSummary))
            }
            val bumpedGen = if (current.userControlling) manualGeneration.incrementAndGet() else current.manualInputGeneration
            snapshots.value = current.copy(
                expandedForUser = false,
                userControlling = false,
                manualInputGeneration = bumpedGen,
                interventionReason = null,
                interventionPrompt = "",
                stepSummary = stepSummary ?: current.stepSummary,
                machineState = stateMachine.current,
            )
            pausedRunIdForExpand?.takeIf { it == current.ownerRunId }.also {
                if (it != null) pausedRunIdForExpand = null
            }
        }
        if (ownerToResume != null) runCatching { onResumeGuiControl(ownerToResume) }
        return true
    }

    @Synchronized
    fun requestIntervention(
        reason: VirtualDisplayInterventionReason,
        prompt: String = "",
        handoffToMainSuggested: Boolean = false,
        lease: VirtualDisplayLease? = null,
        ownerRunId: String = "",
    ): Boolean {
        val ownerToPause = lock.withLock {
            val current = snapshots.value
            if (!current.active || current.lifecycle != VirtualDisplayLifecycle.ACTIVE) return false
            if (!ownedByCallerLocked(lease, ownerRunId)) return false
            syncFromSnapshotLocked(current)
            if (current.needsIntervention) return true
            val res = stateMachine.dispatch(
                VirtualDisplayEvent.InterventionRequired(
                    reason = reason,
                    prompt = prompt,
                    handoffToMainSuggested = handoffToMainSuggested,
                    packageName = current.packageName,
                    appName = current.appName,
                ),
            )
            if (!res.accepted) return false
            val bumpedGen = if (current.userControlling) manualGeneration.incrementAndGet() else current.manualInputGeneration
            snapshots.value = current.copy(
                userControlling = false,
                manualInputGeneration = bumpedGen,
                interventionReason = reason,
                interventionPrompt = prompt,
                machineState = stateMachine.current,
            )
            current.lease?.takeUnless { handoffToMainSuggested || pausedRunIdForExpand == it.ownerRunId }
        }
        pauseIfCurrent(ownerToPause) { it.needsIntervention }
        return true
    }

    // GUI hooks must run outside the display lock. Ownership may change during either callback.
    private fun pauseIfCurrent(lease: VirtualDisplayLease?, required: (VirtualDisplaySnapshot) -> Boolean) {
        if (lease == null || !runCatching { onPauseGuiControl(lease.ownerRunId) }.getOrDefault(false)) return
        val retained = lock.withLock {
            val now = snapshots.value
            (now.lease == lease && required(now)).also { if (it) pausedRunIdForExpand = lease.ownerRunId }
        }
        if (!retained) onResumeGuiControl(lease.ownerRunId)
    }

    @Synchronized
    fun resolveIntervention(
        returnToBackground: Boolean = true,
        stepSummary: String? = null,
        lease: VirtualDisplayLease? = null,
    ): Boolean {
        val ownerToResume = lock.withLock {
            val current = snapshots.value
            if (!current.active || current.lifecycle != VirtualDisplayLifecycle.ACTIVE) return false
            if (lease != null && current.lease != lease) return false
            syncFromSnapshotLocked(current)
            val res = when {
                stateMachine.current is VirtualDisplayState.NeedsIntervention ->
                    stateMachine.dispatch(VirtualDisplayEvent.InterventionResolved(returnToBackground, stepSummary))
                returnToBackground && stateMachine.current !is VirtualDisplayState.RunningBackground ->
                    stateMachine.dispatch(VirtualDisplayEvent.ReturnToBackground(stepSummary))
                !returnToBackground && stateMachine.current is VirtualDisplayState.ExpandedForUser ->
                    stateMachine.dispatch(VirtualDisplayEvent.SetManualTakeover(false))
                else -> null
            }
            if (res != null && !res.accepted) return false
            val bumpedGen = if (current.userControlling) manualGeneration.incrementAndGet() else current.manualInputGeneration
            snapshots.value = current.copy(
                expandedForUser = !returnToBackground,
                userControlling = false,
                manualInputGeneration = bumpedGen,
                interventionReason = null,
                interventionPrompt = "",
                stepSummary = stepSummary ?: current.stepSummary,
                machineState = stateMachine.current,
            )
            pausedRunIdForExpand?.takeIf { returnToBackground && it == current.ownerRunId }.also {
                if (it != null) pausedRunIdForExpand = null
            }
        }
        if (ownerToResume != null) runCatching { onResumeGuiControl(ownerToResume) }
        return true
    }

    fun updateStepSummary(stepSummary: String, lease: VirtualDisplayLease? = null): Boolean = lock.withLock {
        val current = snapshots.value
        if (!current.active || current.lifecycle != VirtualDisplayLifecycle.ACTIVE) return false
        if (lease != null && current.lease != lease) return false
        syncFromSnapshotLocked(current)
        stateMachine.dispatch(VirtualDisplayEvent.StepUpdated(stepSummary = stepSummary))
        snapshots.value = current.copy(stepSummary = stepSummary, machineState = stateMachine.current)
        true
    }

    fun setUserControlling(controlling: Boolean, lease: VirtualDisplayLease?, validate: (VirtualDisplayLease?) -> Boolean): Boolean = lock.withLock {
        val current = snapshots.value
        if (!validate(lease) || (controlling && !current.canTryInput) ||
            !current.active || current.lifecycle != VirtualDisplayLifecycle.ACTIVE
        ) return false
        syncFromSnapshotLocked(current)
        if (current.userControlling != controlling) {
            if (controlling) stateMachine.dispatch(VirtualDisplayEvent.SetManualTakeover(true))
            else if (stateMachine.current is VirtualDisplayState.ExpandedForUser) stateMachine.dispatch(VirtualDisplayEvent.SetManualTakeover(false))
            snapshots.value = current.copy(
                userControlling = controlling,
                expandedForUser = if (controlling) true else current.expandedForUser,
                interventionReason = current.interventionReason,
                interventionPrompt = current.interventionPrompt,
                manualInputGeneration = manualGeneration.incrementAndGet(),
                machineState = stateMachine.current,
            )
        }
        true
    }

    fun onLeaseReleasedLocked(reason: String = "lease_released") {
        pausedRunIdForExpand = null
        stateMachine.dispatch(VirtualDisplayEvent.Release(reason))
    }

    fun transitionToStartingLocked(sessionId: String, ownerRunId: String, reason: String) {
        if (stateMachine.current is VirtualDisplayState.Starting) return
        if (!stateMachine.dispatch(VirtualDisplayEvent.StartRequested(sessionId, ownerRunId, reason)).accepted) {
            stateMachine.dispatch(VirtualDisplayEvent.Release("restart"))
            stateMachine.dispatch(VirtualDisplayEvent.StartRequested(sessionId, ownerRunId, reason))
        }
    }

    fun syncFromSnapshotLocked(current: VirtualDisplaySnapshot) {
        if (!current.active || current.lifecycle != VirtualDisplayLifecycle.ACTIVE) return
        val cur = stateMachine.current
        val needsSync = (cur !is VirtualDisplayState.RunningBackground &&
            cur !is VirtualDisplayState.ExpandedForUser &&
            cur !is VirtualDisplayState.NeedsIntervention) || cur.sessionId != current.sessionId
        if (!needsSync) return
        stateMachine.dispatch(VirtualDisplayEvent.Release("sync"))
        stateMachine.dispatch(VirtualDisplayEvent.StartRequested(current.sessionId, current.ownerRunId, "sync"))
        stateMachine.dispatch(
            VirtualDisplayEvent.DisplayReady(
                sessionId = current.sessionId,
                ownerRunId = current.ownerRunId,
                displayId = current.displayId,
                packageName = current.packageName,
                appName = current.appName,
                stepSummary = current.stepSummary,
            ),
        )
        if (current.interventionReason != null) {
            stateMachine.dispatch(VirtualDisplayEvent.InterventionRequired(current.interventionReason, current.interventionPrompt))
        } else if (current.expandedForUser || current.userControlling) {
            stateMachine.dispatch(VirtualDisplayEvent.ExpandForUser(manualTakeover = current.userControlling))
        }
    }
}
