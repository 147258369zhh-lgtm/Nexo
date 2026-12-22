package io.github.mangi.nexo.ui.navigation

import android.app.Application
import android.os.Bundle
import android.os.Looper
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.mangi.nexo.ui.app.SettingsNavTransition
import io.github.mangi.nexo.ui.app.nexoPageEntry
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.ViewRootForTest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.time.Duration
import org.robolectric.Shadows.shadowOf
import androidx.compose.ui.platform.ComposeView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import top.yukonga.miuix.kmp.nav.core.NavBackStack
import top.yukonga.miuix.kmp.nav.core.NavDisplay
import top.yukonga.miuix.kmp.nav.core.rememberNavBackStack

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class AgentNavigationRestorationTest {
    @Test
    fun `Activity 重建后保留完整页面栈`() {
        val first = Robolectric.buildActivity(NavigationActivity::class.java).setup().visible()
        first.get().compose()
        first.get().backStack.add(AppRoute.Settings)
        first.get().backStack.add(AppRoute.ModelProviderDetail("provider"))
        first.get().backStack.add(AppRoute.MeetingRooms(openCreateOnStart = true))
        first.get().backStack.add(AppRoute.MeetingRoom("room"))
        val savedState = Bundle()
        first.pause().saveInstanceState(savedState).stop().destroy()

        val restored = Robolectric.buildActivity(NavigationActivity::class.java)
            .create(savedState).start().resume().visible()
        try {
            restored.get().compose()

            assertEquals(
                listOf(
                    AppRoute.Home,
                    AppRoute.Settings,
                    AppRoute.ModelProviderDetail("provider"),
                    AppRoute.MeetingRooms(openCreateOnStart = true),
                    AppRoute.MeetingRoom("room"),
                ),
                restored.get().backStack.toList(),
            )
        } finally {
            restored.pause().stop().destroy()
        }
    }

    @Test
    fun `system back closes the local layer and then pops one entry at a time`() {
        val activity = Robolectric.buildActivity(NavigationActivity::class.java).setup().visible()
        try {
            val page = activity.get()
            page.compose()
            val navigator = AgentNavigator(page.backStack)
            navigator.push(AppRoute.Settings)
            page.compose()
            navigator.push(AppRoute.ModelProviderDetail("provider"))
            page.localVisible.value = true
            page.compose()

            page.onBackPressedDispatcher.onBackPressed()
            assertEquals("stack after consuming the local layer: ${page.backStack}", false, page.localVisible.value)
            assertEquals(AppRoute.ModelProviderDetail("provider"), navigator.current())
            page.compose()
            page.onBackPressedDispatcher.onBackPressed()
            assertEquals(AppRoute.Settings, navigator.current())
            page.compose()
            page.onBackPressedDispatcher.onBackPressed()
            assertEquals(AppRoute.Home, navigator.current())
        } finally {
            activity.pause().stop().destroy()
        }
    }

    @Test
    fun coveredHomePausesUiCollectorsAndResumesWithRememberedState() {
        val activity = Robolectric.buildActivity(NavigationActivity::class.java).setup().visible()
        try {
            val page = activity.get()
            page.compose()
            val remembered = page.homeToken
            assertEquals(Lifecycle.State.RESUMED, page.homeOwner.lifecycle.currentState)
            val navigator = AgentNavigator(page.backStack)
            navigator.push(AppRoute.Settings)
            page.compose()
            assertEquals(Lifecycle.State.CREATED, page.homeOwner.lifecycle.currentState)
            assertEquals(Lifecycle.State.RESUMED, page.settingsOwner.lifecycle.currentState)
            navigator.pop()
            page.compose()
            assertEquals(Lifecycle.State.RESUMED, page.homeOwner.lifecycle.currentState)
            assertSame(remembered, page.homeToken)
        } finally {
            activity.pause().stop().destroy()
        }
    }

    class NavigationActivity : ComponentActivity() {
        val localVisible = mutableStateOf(false)
        lateinit var backStack: NavBackStack
        lateinit var homeToken: Any
        lateinit var homeOwner: LifecycleOwner
        lateinit var settingsOwner: LifecycleOwner
        private lateinit var composeView: ComposeView
        private val clock = BroadcastFrameClock()
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + clock)
        private var frameNanos = 1L

        override fun onCreate(savedInstanceState: Bundle?) {
            super.onCreate(savedInstanceState)
            val recomposer = Recomposer(scope.coroutineContext)
            scope.launch { recomposer.runRecomposeAndApplyChanges() }
            composeView = ComposeView(this)
            composeView.setParentCompositionContext(recomposer)
            setContentView(composeView)
            composeView.setContent {
                backStack = rememberNavBackStack<AppRoute>(AppRoute.Home)
                NavDisplay(
                    backStack = backStack,
                    onBack = { AgentNavigator(backStack).pop() },
                    transition = SettingsNavTransition,
                ) {
                    nexoPageEntry<AppRoute.Home> {
                        val owner = LocalLifecycleOwner.current
                        val token = remember { Any() }
                        SideEffect {
                            homeOwner = owner
                            homeToken = token
                        }
                        Box {}
                    }
                    nexoPageEntry<AppRoute.Settings> {
                        val owner = LocalLifecycleOwner.current
                        SideEffect { settingsOwner = owner }
                        Box {}
                    }
                    nexoPageEntry<AppRoute.ModelProviderDetail> {
                        EntryBackHandler(enabled = localVisible.value) { localVisible.value = false }
                        Box {}
                    }
                    nexoPageEntry<AppRoute.MeetingRooms> { Box {} }
                    nexoPageEntry<AppRoute.MeetingRoom> { Box {} }
                }
            }
        }

        override fun onDestroy() {
            super.onDestroy()
            scope.cancel()
        }

        fun compose() {
            repeat(40) {
                Snapshot.sendApplyNotifications()
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
                clock.sendFrame(frameNanos.also { frameNanos += 16_000_000 })
                (composeView.getChildAt(0) as? ViewRootForTest)?.measureAndLayoutForTest()
                composeView.measure(
                    View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(640, View.MeasureSpec.EXACTLY),
                )
                composeView.layout(0, 0, 320, 640)
            }
        }
    }
}
