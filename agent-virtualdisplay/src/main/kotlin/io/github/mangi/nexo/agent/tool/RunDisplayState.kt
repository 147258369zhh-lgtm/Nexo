package io.github.mangi.nexo.agent.tool

import io.github.mangi.nexo.agent.virtualdisplay.RunDisplaySessions
import android.view.Display
import io.github.mangi.nexo.agent.virtualdisplay.CanvasRoutingPolicy
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayLease
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayLaunchResult
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplaySnapshot
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONObject

class DisplayOwnedByAnotherRunException : IllegalStateException(
    "虚拟屏正由另一个运行使用；本次未操作屏幕，请等待该运行结束或由用户释放。",
)

/** Per-run ownership and routing. Queued gestures retain their exact original lease. */
class RunDisplayState(
    private val browserRunId: String,
    private val sessions: RunDisplaySessions,
    private val virtualDisplayEnabled: () -> Boolean,
    private val clearObservation: () -> Unit,
    private val updateDisplayLease: (VirtualDisplayLease?) -> Unit,
    private val publish: (VirtualDisplaySnapshot) -> Unit,
    private val onLost: () -> Nothing,
) {
    @Volatile
    var activeDisplayId: Int = Display.DEFAULT_DISPLAY
        private set
    private val ownedDisplayLeases = ConcurrentHashMap<String, VirtualDisplayLease>()
    @Volatile
    var activeDisplayLease: VirtualDisplayLease? = null
        private set(value) {
            field = value
            if (value != null) {
                ownedDisplayLeases[value.sessionId] = value
                sessions.snapshotFor(value)?.let(publish)
            }
        }

    fun selectMainDisplay() {
        activeDisplayId = Display.DEFAULT_DISPLAY
        activeDisplayLease = null
        updateDisplayLease(null)
    }

    fun releaseGui() {
        try {
            releaseLeases()
        } finally {
            updateDisplayLease(null)
        }
    }

    @Synchronized
    fun releaseLeases() {
        // A late close of an old executor must not drop a newer session of the same Run.
        ownedDisplayLeases.values.forEach(sessions::releaseLease)
        ownedDisplayLeases.clear()
        activeDisplayLease = null
    }

    fun refreshLaunchObservation() = sessions.refreshLaunchObservation(activeDisplayLease)

    fun isCurrentLease(lease: VirtualDisplayLease): Boolean =
        sessions.validate(lease) && sessions.currentLease(browserRunId) == lease

    fun isCurrentFrame(lease: VirtualDisplayLease?, generation: Long, width: Int?, height: Int?): Boolean =
        AgentScreenObservationPolicy.isPublishedObservationOnCurrentDisplay(
            publishedLease = lease,
            activeDisplayId = activeDisplayId,
            activeLease = activeDisplayLease,
            virtualDisplayEnabled = virtualDisplayEnabled,
            currentSnapshot = sessions::snapshotFor,
            publishedManualInputGeneration = generation,
            publishedWidth = width,
            publishedHeight = height,
        )

    fun currentActiveDisplayId(): Int {
        val id = activeDisplayId
        if (!CanvasRoutingPolicy.isVirtualDisplay(id)) return Display.DEFAULT_DISPLAY
        val lease = reacquireActiveDisplayLease()
        // Recovery may hand the replacement session a new numeric displayId, so trust the lease.
        if (virtualDisplayEnabled() && lease != null &&
            lease.ownerRunId == browserRunId && sessions.validate(lease)
        ) {
            activeDisplayId = lease.displayId
            return lease.displayId
        }
        clearObservation()
        activeDisplayLease = null
        updateDisplayLease(null)
        onLost()
    }

    /** Snapshot the exact lease for one gesture; the service revalidates it when dispatching. */
    fun displayLeaseForAction(displayId: Int): VirtualDisplayLease? =
        if (!CanvasRoutingPolicy.isVirtualDisplay(displayId)) null else activeDisplayLease?.takeIf {
            it.ownerRunId == browserRunId && it.displayId == displayId
        }

    /**
     * Lease for a display this Run already drives. A health recovery recreates the session under the
     * same owner, so reacquire only while this Run still owns the display; an owner transfer stays
     * rejected. Callers must keep using the lease they already handed to a queued action.
     */
    fun currentDisplaySnapshot(): VirtualDisplaySnapshot =
        activeDisplayLease?.let(sessions::snapshotFor)
            ?: sessions.snapshotForRun(browserRunId)
            ?: VirtualDisplaySnapshot.Inactive

    fun selectRequestedSession(args: JSONObject): String? {
        val sessionId = args.optString("session_id").trim()
        if (sessionId.isBlank()) return null
        if (args.optBoolean("new_session")) return errorResult("INVALID_ARGUMENT", "new_session 与 session_id 不能同时使用")
        val lease = sessions.chooseSession(browserRunId, sessionId)
            ?: return errorResult("DISPLAY_LEASE_EXPIRED", "该虚拟屏不存在、已恢复替换或不属于当前运行，请使用当前运行返回的 session_id")
        if (activeDisplayLease != lease) clearObservation()
        activeDisplayLease = lease
        activeDisplayId = lease.displayId
        updateDisplayLease(lease)
        return null
    }

    fun addDisplaySessions(result: JSONObject): JSONObject =
        addDisplaySessions(sessions, result, browserRunId, activeDisplayLease)

    fun reacquireActiveDisplayLease(): VirtualDisplayLease? {
        if (!virtualDisplayEnabled()) return activeDisplayLease
        val lease = activeDisplayLease
        if (lease != null && sessions.validate(lease)) {
            val selected = sessions.currentLease(browserRunId)
            if (selected != null && selected != lease) {
                clearObservation()
                activeDisplayLease = selected
                activeDisplayId = selected.displayId
                updateDisplayLease(selected)
                return selected
            }
            return lease
        }
        // Renew only a lease this Run already held for a session that was replaced; never claim a
        // display this Run never used, and never follow an owner transfer.
        if (lease == null || lease.ownerRunId != browserRunId) return lease
        val renewed = sessions.currentLease(browserRunId)
            ?.takeIf { it.ownerRunId == browserRunId && sessions.validate(it) } ?: return lease
        if (renewed != lease) clearObservation()
        activeDisplayLease = renewed
        activeDisplayId = renewed.displayId
        updateDisplayLease(renewed)
        return renewed
    }

    /** The launch may have created a fresh session, so take the lease this Run just established. */
    private fun resolveLeaseAfterLaunch(previous: VirtualDisplayLease?): VirtualDisplayLease? {
        val current = sessions.currentLease(browserRunId)
        if (current != null) return current.takeIf { it.ownerRunId == browserRunId }
        return previous?.takeIf(sessions::validate)
    }

    /** A failed attempt by a non-owner cannot replace the active Run's observation state. */
    fun preservePublishedObservationUntilOwnerRejects() {
        val vd = currentDisplaySnapshot()
        if (vd.active && CanvasRoutingPolicy.isVirtualDisplay(activeDisplayId) &&
            vd.ownerRunId.isNotBlank() && vd.ownerRunId != browserRunId
        ) return
        clearObservation()
    }

    /** Reject before a protected tool reads or acts on another Run's display. */
    fun requireAccessibleDisplayIfActive(expectedDisplayId: Int? = null) {
        val vd = currentDisplaySnapshot()
        if (!vd.active || expectedDisplayId != null && vd.displayId != expectedDisplayId) return
        val lease = reacquireActiveDisplayLease()
        if (lease == null || lease.ownerRunId != browserRunId || !sessions.validate(lease)) {
            clearObservation()
            throw DisplayOwnedByAnotherRunException()
        }
    }

    fun finishVirtualLaunch(result: VirtualDisplayLaunchResult, previous: VirtualDisplayLease?): VirtualDisplaySnapshot? {
        val id = result.acceptedDisplayId?.takeIf(CanvasRoutingPolicy::isVirtualDisplay) ?: return null
        // Pin the actual destination even if the display is lost between accepting launch and observing.
        activeDisplayId = id
        activeDisplayLease = resolveLeaseAfterLaunch(previous)?.takeIf { it.displayId == id }
        updateDisplayLease(activeDisplayLease)
        return result.snapshot
    }

    private fun errorResult(code: String, message: String): String =
        JSONObject()
            .put("ok", false)
            .put("code", code)
            .put("message", message)
            .toString()
}
