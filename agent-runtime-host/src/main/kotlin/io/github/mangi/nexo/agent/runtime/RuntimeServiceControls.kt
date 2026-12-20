package io.github.mangi.nexo.agent.runtime

import android.os.Handler
import io.github.zhh_lgtm.nexo.run.AgentRunProgressPolicy
import io.github.zhh_lgtm.nexo.run.RuntimeIngressQueue

/** Resolves control requests against live sessions. The Android service owns the windows. */
class RuntimeServiceControls<R : RuntimeRunHandle<AgentRuntimeSession>>(
    private val runs: RuntimeRunRegistry<R>,
    private val ingress: RuntimeIngressQueue,
    private val mainHandler: Handler,
    private val guiState: () -> GuiControlCoordinator.State,
    private val displayed: () -> R?,
    private val completed: (R) -> CompletedRunContext?,
    private val start: (AgentRuntimeWire.RunRequest) -> Unit,
) {
    @Volatile private var lastGuiOwnerRunId: String? = null

    fun recordControl(run: R, event: AgentEvent.GuiControlChanged) {
        run.guiStatus = event.status
        if (event.status == GuiControlStatus.Acquired) lastGuiOwnerRunId = run.runId
    }

    fun canDisplay(run: R, state: GuiControlCoordinator.State): Boolean =
        lastGuiOwnerRunId == run.runId && !state.userPaused &&
            (state.ownerRunId == null || state.ownerRunId == run.runId)

    fun canDismissResult(run: R?): Boolean =
        run != null && displayed() === run && lastGuiOwnerRunId == run.runId &&
            guiState().ownerRunId == null && !guiState().userPaused

    fun ownersToRelease(liveRuns: List<R>, ownerId: String, previewId: String): Set<String> {
        val owners = liveRuns.mapTo(linkedSetOf()) { it.runId }
        ownerId.takeIf(String::isNotBlank)?.let(owners::add)
        previewId.takeIf(String::isNotBlank)?.let(owners::add)
        displayed()?.runId?.let(owners::add)
        return owners
    }

    fun requestStop(runId: String?, cancel: (String) -> Unit, dismiss: () -> Unit) {
        fun dismissIfIdle() {
            if (!guiState().userPaused && displayed()?.runId == runId && guiState().ownerRunId == null) dismiss()
        }
        if (runId == null) return dismissIfIdle()
        ingress.dispatchRuntimeIngress("runtime_stop_ingress_failed") {
            val exists = runs.get(runId) != null
            mainHandler.post {
                if (exists) cancel(runId) else dismissIfIdle()
            }
        }
    }

    fun supplement(
        runId: String?,
        text: String,
        clearFocus: () -> Unit,
        received: (R, AgentEvent.UserSupplementReceived) -> Unit,
        finishing: () -> Unit,
        unavailable: () -> Unit,
    ) {
        val prompt = text.trim()
        if (prompt.isBlank()) return
        val run = displayed()?.takeIf { it.runId == runId } ?: return
        if (guiState().userPaused && guiState().ownerRunId == null) return
        clearFocus()
        runs.get(run.runId)?.let { active ->
            val event = active.supplement(prompt)
            if (event != null) return received(active, event)
            if (!active.session.isTerminal) return finishing()
        }
        val context = completed(run) ?: return
        if (context.request.operation != AgentRuntimeWire.OP_CHAT ||
            context.request.handoff?.source != AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE) return unavailable()
        start(AgentContinuationBuilder.build(context.request, context.response, prompt))
    }

    fun keepScreenOn(): Boolean {
        val state = guiState()
        val session = state.ownerRunId?.let(runs::get)?.session
        return !state.userPaused && session != null && !session.isTerminal &&
            !session.controller.isCancelled && !session.controller.isPaused
    }

    private fun controlRun(state: GuiControlCoordinator.State): R? =
        state.ownerRunId?.let(runs::get) ?: displayed()?.takeIf { state.userPaused }

    fun acceptsQuietAction(runId: String, resume: Boolean): Boolean {
        val state = guiState()
        val run = controlRun(state) ?: return false
        return run.runId == runId && run.request.quietProgress && resume == state.userPaused
    }

    data class Progress<R>(
        val visibleRun: R?,
        val visiblePaused: Boolean,
        val activeCount: Int,
        val quietRunId: String?,
        val userPaused: Boolean,
    )

    fun progress(): Progress<R> {
        val state = guiState()
        val active = runs.all().filterNot { it.session.isTerminal }
        val visible = AgentRunProgressPolicy.visibleRun(
            active, state.ownerRunId, id = { it.runId }, quiet = { it.request.quietProgress },
        )
        val quiet = controlRun(state)?.takeIf { it.request.quietProgress && (!it.session.isTerminal || state.userPaused) }
        return Progress(
            visible, visible != null && visible.runId == state.ownerRunId && state.userPaused,
            active.size, quiet?.runId, state.userPaused,
        )
    }
}
