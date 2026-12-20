package io.github.mangi.nexo.ui

import android.app.Application
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewRootForTest
import io.github.mangi.nexo.data.datastore.SettingsDataStore
import io.github.mangi.nexo.data.model.AppearanceGlassStyle
import io.github.mangi.nexo.data.model.AppearanceSettings
import io.github.mangi.nexo.data.model.AppearanceSkin
import io.github.mangi.nexo.data.model.ReasoningEffort
import io.github.mangi.nexo.ui.app.AgentAppShell
import io.github.mangi.nexo.ui.app.AgentAppTheme
import io.github.mangi.nexo.ui.components.AgentChatBody
import io.github.mangi.nexo.ui.model.AgentModelPickerUiState
import io.github.mangi.nexo.ui.model.ConversationPaneUiState
import io.github.mangi.nexo.ui.navigation.AppRoute
import java.time.Duration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class, qualifiers = "zh-rCN-w390dp-h844dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StartupCrashReproTest {
    @Test
    fun renderShellAndChatInClassicAndGlass() {
        val app = RuntimeEnvironment.getApplication()
        SettingsDataStore.init(app)
        io.github.mangi.nexo.data.repository.AgentMemoryRepository.init(app)
        io.github.mangi.nexo.data.repository.ProviderRepository.init(app)
        io.github.mangi.nexo.data.repository.LocalModelRepository.bind(app)
        io.github.mangi.nexo.data.repository.McpServerRepository.init(app)
        listOf(
            AppearanceSettings(skin = AppearanceSkin.CLASSIC),
            AppearanceSettings(skin = AppearanceSkin.LIQUID_GLASS, glassStyle = AppearanceGlassStyle.CLEAR),
            AppearanceSettings(skin = AppearanceSkin.LIQUID_GLASS, glassStyle = AppearanceGlassStyle.FROSTED),
        ).forEach { appearance ->
            val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
            val activity = controller.get()
            val clock = BroadcastFrameClock()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + clock)
            val recomposer = Recomposer(scope.coroutineContext)
            val view = ComposeView(activity)
            scope.launch { recomposer.runRecomposeAndApplyChanges() }
            view.setParentCompositionContext(recomposer)
            view.setContent {
                androidx.compose.runtime.CompositionLocalProvider(
                    top.yukonga.miuix.kmp.squircle.LocalSquircleEnabled provides false,
                ) {
                AgentAppTheme(appearance = appearance, applyInterfaceScale = true) {
                    AgentAppShell(
                        currentRoute = AppRoute.Home,
                        isCurrentRoute = true,
                        conversationPaneState = ConversationPaneUiState(
                            conversations = emptyList(),
                            selectedConversationId = null,
                            searchQuery = "",
                        ),
                        isConversationPaneOpen = false,
                        onBack = {},
                        onCreateProjectConversation = {},
                        onOpenConversationPane = {},
                        onDismissConversationPane = {},
                        onSearchConversations = {},
                        onConversationPaneModeChange = { _, _ -> },
                        onOpenTerminal = {},
                        onOpenBrowser = {},
                        onOpenBranches = {},
                        onSelectConversation = {},
                        onConversationTogglePin = {},
                        onConversationRename = {},
                        onConversationExport = {},
                        onConversationDelete = {},
                        onConversationSwipeDelete = {},
                        onConversationArchive = {},
                        onConversationRestore = {},
                        onConversationMoveToFolder = {},
                        onConversationDropToFolder = { _, _ -> },
                        onPanePlacement = {},
                        onOpenMeetingRoom = {},
                        onMeetingRoomRename = {},
                        onMeetingRoomTogglePin = {},
                        onMeetingRoomExport = {},
                        onMeetingRoomDelete = {},
                        onMeetingRoomArchiveChange = { _, _ -> },
                        onCreateFolder = {},
                        onRenameFolder = {},
                        onArchiveViewChange = {},
                        onOpenTools = {},
                        onOpenSkills = {},
                        onOpenCharacters = {},
                        onOpenPermissions = {},
                        onOpenSettings = {},
                        onOpenModelProviders = {},
                    ) {
                        AgentChatBody(
                            messages = emptyList(),
                            modelPickerState = AgentModelPickerUiState(),
                            isCompacting = false,
                            input = "",
                            isStreaming = false,
                            reasoningEffort = ReasoningEffort.MEDIUM,
                            availableReasoningEfforts = listOf(ReasoningEffort.MEDIUM),
                            pendingImages = emptyList(),
                            pendingFileReferences = emptyList(),
                            messageEdit = null,
                            onReasoningEffortChange = {},
                            onCompactContext = {},
                            canCompactContext = false,
                            onModelSelected = {},
                            onSubmit = { false },
                            onStop = {},
                            onAttachImage = {},
                            onRemoveImage = {},
                            onAttachFiles = {},
                            onAttachFolder = {},
                            onAttachFilePath = {},
                            onRemoveFileReference = {},
                            onEditMessage = {},
                            onCancelMessageEdit = {},
                            onDeleteMessage = {},
                            onRegenerateMessage = {},
                            onSelectReplyCandidate = { _, _ -> },
                            onSuggestionClick = {},
                            onRunTraceClick = {},
                            onOpenBrowser = {},
                            onNewConversation = {},
                        )
                    }
                }
                }
            }
            activity.setContentView(view)
            repeat(20) {
                Snapshot.sendApplyNotifications()
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
                clock.sendFrame(System.nanoTime())
                findRoot(activity.window.decorView)?.measureAndLayoutForTest()
            }
            val bitmap = android.graphics.Bitmap.createBitmap(1080, 2200, android.graphics.Bitmap.Config.ARGB_8888)
            val canvas = android.graphics.Canvas(bitmap)
            activity.window.decorView.draw(canvas)
            recomposer.cancel()
            scope.cancel()
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun renderAgentAppRootClassInitAndOverlaysDoNotCrash() {
        Class.forName("io.github.mangi.nexo.ui.app.AgentAppRootKt")
        val app = RuntimeEnvironment.getApplication()
        SettingsDataStore.init(app)
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        val activity = controller.get()
        val clock = BroadcastFrameClock()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + clock)
        val recomposer = Recomposer(scope.coroutineContext)
        val view = ComposeView(activity)
        scope.launch { recomposer.runRecomposeAndApplyChanges() }
        view.setParentCompositionContext(recomposer)
        view.setContent {
            androidx.compose.runtime.CompositionLocalProvider(
                top.yukonga.miuix.kmp.squircle.LocalSquircleEnabled provides false,
            ) {
                AgentAppTheme(
                    appearance = AppearanceSettings(
                        skin = AppearanceSkin.LIQUID_GLASS,
                        glassStyle = AppearanceGlassStyle.CLEAR,
                    ),
                    applyInterfaceScale = true,
                ) {
                    io.github.mangi.nexo.ui.components.NexoFluidSegmentedTabs(
                        tabs = listOf("全透晶玻", "柔雾毛玻璃"),
                        selectedTabIndex = 0,
                        onTabSelected = {},
                    )
                    io.github.mangi.nexo.ui.components.NexoGlassSheetSurface {
                        top.yukonga.miuix.kmp.basic.Text("Sheet")
                    }
                    io.github.mangi.nexo.ui.components.NexoGlassDialog(
                        show = true,
                        title = "Dialog",
                        onDismissRequest = {},
                    ) {
                        top.yukonga.miuix.kmp.basic.Text("Body")
                    }
                }
            }
        }
        activity.setContentView(view)
        repeat(10) {
            Snapshot.sendApplyNotifications()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
            clock.sendFrame(System.nanoTime())
            findRoot(activity.window.decorView)?.measureAndLayoutForTest()
        }
        recomposer.cancel()
        scope.cancel()
        controller.pause().stop().destroy()
    }

    private fun findRoot(view: android.view.View): ViewRootForTest? {
        if (view is ViewRootForTest) return view
        if (view is android.view.ViewGroup) for (index in 0 until view.childCount) {
            findRoot(view.getChildAt(index))?.let { return it }
        }
        return null
    }
}
