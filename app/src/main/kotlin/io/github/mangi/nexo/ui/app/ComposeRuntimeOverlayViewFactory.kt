package io.github.mangi.nexo.ui.app

import android.content.Context
import android.view.View
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.graphics.Color
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import io.github.mangi.nexo.ui.overlay.AgentOverlayCapsule
import io.github.mangi.nexo.ui.overlay.AgentOverlayGlow
import io.github.mangi.nexo.ui.overlay.AgentResultCard
import io.github.mangi.nexo.ui.overlay.VirtualDisplayStageSection
import io.github.mangi.nexo.agent.runtime.RuntimeOverlayViewFactory
import io.github.mangi.nexo.core.RuntimeThemeHost
import io.github.mangi.nexo.data.model.AppearanceSettings
import io.github.mangi.nexo.data.repository.AppearanceSettingsRepository
import top.yukonga.miuix.kmp.squircle.LocalSquircleEnabled
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal object ComposeRuntimeOverlayViewFactory : RuntimeOverlayViewFactory {
    override fun createGlow(
        context: Context,
        owner: SavedStateRegistryOwner,
        content: () -> RuntimeOverlayViewFactory.Glow,
    ): View = createView(context, owner) {
        val glow = content()
        AgentOverlayGlow(state = glow.state, corners = glow.corners, virtualDisplay = glow.virtualDisplay)
    }

    override fun createCapsule(
        context: Context,
        owner: SavedStateRegistryOwner,
        bindings: RuntimeOverlayViewFactory.CapsuleBindings,
    ): View = createView(context, owner) {
        val gui by bindings.guiState.collectAsStateWithLifecycle()
        val controlRunId = bindings.shownRunId() ?: gui.ownerRunId
        val snapshot = bindings.virtualDisplay()
        val preview = remember(snapshot.sessionId, snapshot.active) {
            if (snapshot.active) bindings.previewSource(snapshot.sessionId) else null
        }
        val displaySessions = controlRunId?.let(bindings.displaySessions).orEmpty()
        val paused = gui.userPaused && gui.ownerRunId == controlRunId && !gui.accessibilityWaiting
        val pendingRunId = bindings.pendingTakeoverRunId()
        val pending = pendingRunId != null && pendingRunId == controlRunId
        val canPause = controlRunId != null && gui.ownerRunId == controlRunId && !gui.accessibilityWaiting
        val pauseRun = { bindings.onPause(controlRunId) }
        val stopRun = { bindings.onStop(controlRunId) }
        val selectDisplay: (String) -> Unit = { bindings.onSelectSession(controlRunId, it) }
        val takeover = { bindings.onTakeOver(controlRunId, snapshot) }
        val resume = { bindings.onResumeAuto(controlRunId, snapshot) }
        val move = { bindings.onMove(controlRunId, snapshot) }
        val retry = { bindings.onRetry(controlRunId, snapshot) }
        val returnToBackground = { bindings.onReturnToBackground(controlRunId, snapshot) }
        val completeIntervention = { bindings.onCompleteIntervention(controlRunId, snapshot) }
        if (bindings.fullPreview() && snapshot.visible) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.36f))
                    .padding(horizontal = 6.dp, vertical = 4.dp),
            ) {
                VirtualDisplayStageSection(snapshot, displaySessions, MiuixTheme.colorScheme.primary, paused, pending,
                    expandedPreview = true, preview = preview, onPause = pauseRun,
                    onResume = { bindings.onResumeFullPreview(canPause, snapshot) },
                    onTakeOver = takeover, onResumeAuto = resume, onTogglePreview = { bindings.onPreview(false) },
                    onMove = move, onRetry = retry, onSelectSession = selectDisplay, onGesture = bindings.onGesture,
                    onReturnToBackground = returnToBackground, onCompleteIntervention = completeIntervention,
                    modifier = Modifier.fillMaxSize(), onStop = stopRun, canPause = canPause)
            }
            return@createView
        }
        val compact = bindings.compactState()
        AgentOverlayCapsule(
            state = compact.state,
            expanded = compact.expanded,
            yielded = compact.yielded,
            onToggleExpanded = bindings.onToggleExpanded,
            onCollapsedSettled = bindings.onCollapsedSettled,
            onPause = pauseRun,
            onResume = { bindings.onResumeCapsule(controlRunId, snapshot) },
            onStop = stopRun,
            onSupplementModeChange = bindings.onSupplementModeChange,
            onSupplement = { bindings.onSupplement(controlRunId, it) },
            virtualDisplay = snapshot,
            virtualDisplaySessions = displaySessions,
            onSelectVirtualDisplay = selectDisplay,
            onTakeOverVirtualDisplay = takeover,
            onResumeVirtualDisplay = resume,
            onEnlargeVirtualDisplay = { bindings.onPreview(true) },
            onMoveVirtualDisplay = move,
            onRetryVirtualDisplay = retry,
            onVirtualDisplayGesture = bindings.onGesture,
            onReturnToBackgroundVirtualDisplay = returnToBackground,
            onCompleteVirtualDisplayIntervention = completeIntervention,
            virtualDisplayPreview = preview,
            virtualDisplayPaused = paused,
            virtualDisplayTakeoverPending = pending,
            canPauseVirtualDisplay = canPause,
            onDragBy = bindings.onDragBy,
            onDragEnd = bindings.onDragEnd,
        )
    }

    override fun createResultCard(
        context: Context,
        owner: SavedStateRegistryOwner,
        content: () -> RuntimeOverlayViewFactory.ResultCard,
    ): View = createView(context, owner) {
        val card = content()
        AgentResultCard(
            state = card.state,
            onClose = card.onClose,
            onOpenNexo = card.onOpenNexo,
            hasVirtualDisplayApp = card.hasVirtualDisplayApp,
            onOpenVirtualApp = card.onOpenVirtualApp,
        )
    }

    private fun createView(context: Context, owner: SavedStateRegistryOwner, content: @Composable () -> Unit): View =
        ComposeView(context).apply {
            setViewTreeLifecycleOwner(owner)
            setViewTreeSavedStateRegistryOwner(owner)
            setContent {
                val appearance by AppearanceSettingsRepository.settingsFlow().collectAsStateWithLifecycle(initialValue = AppearanceSettings())
                RuntimeThemeHost.Content(appearance = appearance) {
                    CompositionLocalProvider(LocalSquircleEnabled provides false) {
                        content()
                    }
                }
            }
        }
}
