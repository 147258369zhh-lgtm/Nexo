package io.github.mangi.nexo.ui

import android.app.Application
import android.view.WindowManager
import androidx.lifecycle.Lifecycle
import io.github.mangi.nexo.agent.overlay.runtimeOverlayStage
import org.robolectric.Shadows.shadowOf
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.findViewTreeSavedStateRegistryOwner
import io.github.mangi.nexo.agent.overlay.AgentOverlayState
import io.github.mangi.nexo.agent.runtime.GuiControlCoordinator
import io.github.mangi.nexo.agent.runtime.RuntimeOverlayViewFactory
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplaySnapshot
import io.github.mangi.nexo.ui.app.ComposeRuntimeOverlayViewFactory
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class ComposeRuntimeOverlayViewFactoryTest {
    @Test
    fun independentWindowCanComposeBothChildrenAfterDetachAndRecreate() {
        val app = RuntimeEnvironment.getApplication()
        val owner = object : SavedStateRegistryOwner {
            override val lifecycle = LifecycleRegistry(this)
            val controller = SavedStateRegistryController.create(this)
            override val savedStateRegistry = controller.savedStateRegistry
        }
        owner.controller.performRestore(null)
        owner.lifecycle.currentState = Lifecycle.State.RESUMED
        val wm = app.getSystemService(WindowManager::class.java)
        repeat(2) {
            val stage = runtimeOverlayStage(app, owner)
            assertSame(owner, stage.findViewTreeLifecycleOwner())
            assertSame(owner, stage.findViewTreeSavedStateRegistryOwner())
            var composed = 0
            repeat(2) {
                stage.addView(ComposeView(app).apply {
                    setContent { androidx.compose.runtime.SideEffect { composed++ } }
                })
            }
            val params = WindowManager.LayoutParams().apply {
                type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                width = 300
                height = 200
            }
            wm.addView(stage, params)
            try {
                shadowOf(android.os.Looper.getMainLooper()).idle()
                assertTrue(stage.isAttachedToWindow)
                assertTrue(composed >= 2)
            } finally {
                wm.removeViewImmediate(stage)
            }
            assertTrue(!stage.isAttachedToWindow)
        }
        owner.lifecycle.currentState = Lifecycle.State.DESTROYED
    }

    @Test
    fun viewsUseTheWindowContextAndShareStateOwnersWithoutReadingRunBeforeComposition() {
        val context = RuntimeEnvironment.getApplication()
        val owner = object : SavedStateRegistryOwner {
            override val lifecycle = LifecycleRegistry(this)
            override val savedStateRegistry = SavedStateRegistryController.create(this).savedStateRegistry
        }
        var contentReads = 0
        val glow = ComposeRuntimeOverlayViewFactory.createGlow(context, owner) {
            contentReads++
            error("Glow state must only be read inside composition")
        }
        val card = ComposeRuntimeOverlayViewFactory.createResultCard(context, owner) {
            contentReads++
            error("Result callbacks must capture the displayed run inside composition")
        }

        listOf(glow, card).forEach { view ->
            assertTrue(view is ComposeView)
            assertSame(context, view.context)
            assertSame(owner, view.findViewTreeLifecycleOwner())
            assertSame(owner, view.findViewTreeSavedStateRegistryOwner())
        }
        assertEquals(0, contentReads)
    }

    @Test
    fun capsuleViewSharesOwnersAndBindsTextSupplementWithoutAnyVoiceBindings() {
        val context = RuntimeEnvironment.getApplication()
        val owner = object : SavedStateRegistryOwner {
            override val lifecycle = LifecycleRegistry(this)
            override val savedStateRegistry = SavedStateRegistryController.create(this).savedStateRegistry
        }
        var stateReads = 0
        val bindings = RuntimeOverlayViewFactory.CapsuleBindings(
            guiState = MutableStateFlow(GuiControlCoordinator.State()),
            shownRunId = { stateReads++; "run-1" },
            virtualDisplay = { stateReads++; VirtualDisplaySnapshot.Inactive },
            previewSource = { null },
            displaySessions = { emptyList() },
            pendingTakeoverRunId = { null },
            fullPreview = { false },
            compactState = { stateReads++; RuntimeOverlayViewFactory.CompactState(AgentOverlayState.Initial, expanded = false, yielded = false) },
            onToggleExpanded = {},
            onCollapsedSettled = {},
            onPause = {},
            onResumeFullPreview = { _, _ -> },
            onResumeCapsule = { _, _ -> },
            onStop = {},
            onSupplementModeChange = {},
            onSupplement = { _, _ -> },
            onSelectSession = { _, _ -> },
            onTakeOver = { _, _ -> },
            onResumeAuto = { _, _ -> },
            onPreview = {},
            onMove = { _, _ -> },
            onRetry = { _, _ -> },
            onGesture = { _, _, _, _, _, _, _ -> },
        )
        val capsule = ComposeRuntimeOverlayViewFactory.createCapsule(context, owner, bindings)
        assertTrue(capsule is ComposeView)
        assertSame(context, capsule.context)
        assertSame(owner, capsule.findViewTreeLifecycleOwner())
        assertSame(owner, capsule.findViewTreeSavedStateRegistryOwner())
        assertEquals(0, stateReads)
        assertTrue(RuntimeOverlayViewFactory.CapsuleBindings::class.java.declaredFields.none { it.name.contains("voice", ignoreCase = true) })
    }
}
