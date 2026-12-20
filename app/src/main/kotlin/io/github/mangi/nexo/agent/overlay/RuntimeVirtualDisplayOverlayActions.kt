package io.github.mangi.nexo.agent.overlay

import io.github.mangi.nexo.core.RuntimeThemeHost
import android.content.Context
import android.os.Handler
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.runtime.GuiControlCoordinator
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayController
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayGestureTarget
import io.github.mangi.nexo.agent.virtualdisplay.matches
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplaySnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Handles async virtual-display control actions invoked from the runtime overlay capsule and result card. */
internal class RuntimeVirtualDisplayOverlayActions(
    private val context: Context,
    private val serviceScope: CoroutineScope,
    private val mainHandler: Handler,
    private val guiControl: GuiControlCoordinator,
    private val currentSnapshot: () -> VirtualDisplaySnapshot,
    private val updateSnapshot: (VirtualDisplaySnapshot) -> Unit,
    private val onRequestResume: () -> Unit,
    private val onCloseFullPreview: () -> Unit,
    private val onDismissResult: (String?) -> Unit,
    private val isDestroyed: () -> Boolean,
) {
    val pendingTakeoverRunId: MutableState<String?> = mutableStateOf(null)
    private var virtualOperation: Job? = null

    val hasActiveOperation: Boolean get() = virtualOperation?.isActive == true

    fun clearPendingTakeoverIfOwnerChanged(ownerRunId: String?) {
        if (ownerRunId != pendingTakeoverRunId.value && pendingTakeoverRunId.value != null) {
            pendingTakeoverRunId.value = null
        }
    }

    fun takeOver(runId: String?, snapshot: VirtualDisplaySnapshot) {
        val lease = snapshot.lease?.takeIf { it.ownerRunId == runId && snapshot.canTryInput } ?: return
        if (pendingTakeoverRunId.value != null || hasActiveOperation) return
        val wasPaused = guiControl.state.value.userPaused
        if (!guiControl.pauseForUser(lease.ownerRunId)) return
        pendingTakeoverRunId.value = lease.ownerRunId
        virtualOperation = serviceScope.launch {
            try {
                val ready = withTimeoutOrNull(TAKEOVER_READY_TIMEOUT_MS) {
                    guiControl.state.first { it.ownerRunId != runId || (it.userPaused && !it.accessibilityWaiting) }
                }
                if (ready != null && ready.ownerRunId == runId && ready.userPaused && !ready.accessibilityWaiting &&
                    currentSnapshot().lease == lease && currentSnapshot().canTryInput
                ) {
                    val controlling = withContext(Dispatchers.IO) {
                        VirtualDisplayController.expandForUser(manualTakeover = true, lease = lease)
                    }
                    if (!controlling && !wasPaused && guiControl.state.value.ownerRunId == runId) onRequestResume()
                } else if (guiControl.state.value.ownerRunId == runId) {
                    if (!wasPaused) guiControl.resumeForUser()
                    showToast(R.string.vd_input_rejected)
                }
            } finally {
                pendingTakeoverRunId.value = null
            }
        }
    }

    fun resumeAuto(runId: String?, snapshot: VirtualDisplaySnapshot) {
        val lease = snapshot.lease?.takeIf { it.ownerRunId == runId } ?: return
        if (hasActiveOperation) return
        virtualOperation = serviceScope.launch {
            val returned = withContext(Dispatchers.IO) { VirtualDisplayController.setUserControlling(false, lease) }
            if (returned && guiControl.state.value.ownerRunId == runId) onRequestResume()
            else if (!returned) showToast(R.string.vd_input_rejected)
        }
    }

    /** Mode B: mark session expanded for user preview/takeover. */
    fun expandPreview(snapshot: VirtualDisplaySnapshot, manualTakeover: Boolean = false) {
        val lease = snapshot.lease ?: return
        // A pending takeover expands atomically after the GUI pause has been acknowledged.
        if (pendingTakeoverRunId.value == lease.ownerRunId) return
        serviceScope.launch(Dispatchers.IO) {
            VirtualDisplayController.expandForUser(manualTakeover = manualTakeover, lease = lease)
        }
    }

    /** One-tap return from Mode B / NeedsIntervention back to Mode A silent background bar. */
    fun returnToBackground(runId: String?, snapshot: VirtualDisplaySnapshot) {
        val lease = snapshot.lease ?: run {
            onCloseFullPreview()
            return
        }
        if (hasActiveOperation) return
        virtualOperation = serviceScope.launch {
            val returned = withContext(Dispatchers.IO) {
                VirtualDisplayController.returnToBackground(lease = lease)
            }
            onCloseFullPreview()
            if (returned && runId != null && guiControl.state.value.ownerRunId == runId &&
                (snapshot.userControlling || guiControl.state.value.userPaused)
            ) {
                onRequestResume()
            }
        }
    }

    /** Mark a [NeedsIntervention] prompt completed and resume Mode A background execution. */
    fun completeIntervention(runId: String?, snapshot: VirtualDisplaySnapshot, returnToBackground: Boolean = true) {
        val lease = snapshot.lease ?: return
        if (hasActiveOperation) return
        virtualOperation = serviceScope.launch {
            val resolved = withContext(Dispatchers.IO) {
                VirtualDisplayController.resolveIntervention(returnToBackground = returnToBackground, lease = lease)
            }
            if (returnToBackground) onCloseFullPreview()
            if (resolved && runId != null && guiControl.state.value.ownerRunId == runId) {
                onRequestResume()
            }
        }
    }

    fun dispatchGesture(
        target: VirtualDisplayGestureTarget,
        x1: Float, y1: Float, x2: Float, y2: Float,
        swipeMs: Int?, longPress: Boolean,
    ) {
        if (!target.matches(currentSnapshot()) || hasActiveOperation) return
        // Admission must not wait on the session lock on the composition/UI thread.
        serviceScope.launch(Dispatchers.IO) {
            val accepted = VirtualDisplayController.dispatchUserGesture(target, x1, y1, x2, y2, swipeMs, longPress) { action ->
                guiControl.withUserAction(target.lease.ownerRunId, block = action)
            }
            if (!accepted) mainHandler.post { showToast(R.string.vd_input_rejected) }
        }
    }

    fun moveToMainDisplay(runId: String?, snapshot: VirtualDisplaySnapshot) {
        val lease = snapshot.lease?.takeIf { it.ownerRunId == runId } ?: return
        val resumeOnFailure = !snapshot.userControlling && !guiControl.state.value.userPaused
        if (hasActiveOperation || !guiControl.pauseForUser(lease.ownerRunId)) return
        virtualOperation = serviceScope.launch {
            val moved = withContext(Dispatchers.IO) {
                var result = false
                val admitted = guiControl.withUserAction(lease.ownerRunId) {
                    result = VirtualDisplayController.handoffToMainDisplay(context, lease = lease)
                }
                admitted && result
            }
            if (moved) {
                onCloseFullPreview()
            } else {
                val current = VirtualDisplayController.snapshotForRun(lease.ownerRunId)
                if (resumeOnFailure && current?.failureReason != "HANDOFF_UNCONFIRMED" &&
                    guiControl.state.value.ownerRunId == runId
                ) onRequestResume()
                showToast(
                    if (current?.failureReason == "HANDOFF_UNCONFIRMED") R.string.vd_move_unknown
                    else R.string.vd_move_unavailable,
                )
            }
        }
    }

    fun retry(runId: String?, snapshot: VirtualDisplaySnapshot) {
        val owner = runId?.takeIf { it == snapshot.ownerRunId } ?: return
        val wasPaused = guiControl.state.value.userPaused
        if (hasActiveOperation || !guiControl.pauseForUser(owner)) return
        virtualOperation = serviceScope.launch {
            val success = withContext(Dispatchers.IO) {
                var retried = false
                val admitted = guiControl.withUserAction(owner) {
                    retried = VirtualDisplayController.retry(context, owner, snapshot.sessionId)
                }
                admitted && retried
            }
            if (!wasPaused && guiControl.state.value.ownerRunId == owner) onRequestResume()
            if (!success) showToast(R.string.vd_unavailable)
        }
    }

    fun chooseSession(controlRunId: String?, sessionId: String) {
        val runId = controlRunId?.takeIf(String::isNotBlank) ?: return
        val before = currentSnapshot().lease?.takeIf { it.ownerRunId == runId } ?: return
        val alreadyPaused = guiControl.state.value.userPaused || currentSnapshot().userControlling
        if (hasActiveOperation || !guiControl.pauseForUser(runId)) return
        virtualOperation = serviceScope.launch {
            val chosen = withContext(Dispatchers.IO) {
                var result: VirtualDisplaySnapshot? = null
                guiControl.withUserAction(runId) {
                    if (VirtualDisplayController.validate(before)) {
                        VirtualDisplayController.setUserControlling(false, before)
                        val lease = VirtualDisplayController.chooseSession(runId, sessionId)
                        result = VirtualDisplayController.snapshotFor(lease)
                    }
                }
                result
            }
            if (chosen != null && guiControl.state.value.ownerRunId == runId) updateSnapshot(chosen)
            else showToast(R.string.vd_input_rejected)
            if (!alreadyPaused && guiControl.state.value.ownerRunId == runId) onRequestResume()
        }
    }

    fun openFromResult(runId: String?, snapshot: VirtualDisplaySnapshot) {
        val activeRunId = runId.orEmpty()
        if (activeRunId.isBlank() || snapshot.previewOwnerRunId != activeRunId || hasActiveOperation) return
        virtualOperation = serviceScope.launch {
            val moved = withContext(Dispatchers.IO) {
                var done = false
                guiControl.withIdleUserAction {
                    val lease = VirtualDisplayController.claimLease(activeRunId, snapshot.sessionId)
                    if (lease != null) {
                        try { done = VirtualDisplayController.handoffToMainDisplay(context, lease = lease) }
                        finally { if (!done) VirtualDisplayController.releaseLease(lease) }
                    }
                }
                done
            }
            if (moved) onDismissResult(runId) else showToast(R.string.vd_move_unavailable)
        }
    }

    fun cancel() {
        virtualOperation?.cancel()
        virtualOperation = null
        pendingTakeoverRunId.value = null
    }

    private fun showToast(message: Int) {
        if (!isDestroyed()) RuntimeThemeHost.notifyUser(context.getString(message), false)
    }

    private companion object {
        const val TAKEOVER_READY_TIMEOUT_MS = 4_000L
    }
}
