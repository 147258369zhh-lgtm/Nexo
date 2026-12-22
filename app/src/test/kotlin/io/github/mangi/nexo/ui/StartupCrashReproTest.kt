package io.github.mangi.nexo.ui

import android.app.Application
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.semantics.getOrNull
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
import io.github.mangi.nexo.ui.components.LocalConversationDecisions
import io.github.mangi.nexo.ui.components.ConversationDecisionState
import io.github.zhh_lgtm.nexo.ui.chat.workflowDecisions
import org.robolectric.util.ReflectionHelpers
import io.github.mangi.nexo.ui.model.AgentModelOptionUi
import io.github.mangi.nexo.ui.model.AgentModelPickerUiState
import io.github.mangi.nexo.ui.model.ConversationPaneUiState
import io.github.mangi.nexo.ui.navigation.AppRoute
import io.github.zhh_lgtm.nexo.application.api.WorkflowMode
import io.github.zhh_lgtm.nexo.application.api.WorkflowSnapshot
import io.github.zhh_lgtm.nexo.kernel.api.GoalId
import io.github.zhh_lgtm.nexo.kernel.api.GoalSpec
import io.github.zhh_lgtm.nexo.kernel.api.GoalState
import io.github.zhh_lgtm.nexo.kernel.api.PlanDocument
import io.github.zhh_lgtm.nexo.kernel.api.PlanId
import io.github.zhh_lgtm.nexo.kernel.api.PlanStep
import io.github.zhh_lgtm.nexo.kernel.api.SessionId
import java.time.Duration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.Test
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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
    @Config(qualifiers = "zh-rCN-w320dp-h720dp-xxhdpi")
    fun renderShellAndChatInClassicAndGlass() {
        val provider = "Test provider with a deliberately very long display name for accessibility only"
        val model = AgentModelOptionUi(
            id = "fixture", providerId = "fixture", providerName = provider,
            providerSourceType = "openai", modelId = "fixture-model", displayName = "Fixture model",
            contextWindow = null, upstreamProviderName = "Another very long upstream provider name used only in test",
        )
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
        ).forEachIndexed { index, appearance ->
            val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
            val activity = controller.get()
            val clock = BroadcastFrameClock()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + clock)
            val recomposer = Recomposer(scope.coroutineContext)
            val mode = mutableStateOf(WorkflowMode.CHAT)
            val streaming = mutableStateOf(false)
            val decisions = ConversationDecisionState("fixture")
            val view = ComposeView(activity)
            scope.launch { recomposer.runRecomposeAndApplyChanges() }
            view.setParentCompositionContext(recomposer)
            view.setContent {
                androidx.compose.runtime.CompositionLocalProvider(
                    top.yukonga.miuix.kmp.squircle.LocalSquircleEnabled provides false,
                    LocalConversationDecisions provides decisions,
                ) {
                AgentAppTheme(appearance = appearance, applyInterfaceScale = true) {
                    AgentAppShell(
                        currentRoute = AppRoute.Home,
                        isCurrentRoute = true,
                        conversationPaneState = ConversationPaneUiState(
                            conversations = emptyList(),
                            selectedConversationId = decisions.id,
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
                            modelPickerState = AgentModelPickerUiState(selectedModel = model),
                            isCompacting = false,
                            input = "",
                            isStreaming = streaming.value,
                            workflowMode = mode.value,
                            workflowSnapshot = decisions.snapshot,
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
            val decor = activity.window.decorView
            val bitmap = android.graphics.Bitmap.createBitmap(decor.width, decor.height, android.graphics.Bitmap.Config.ARGB_8888)
            decor.draw(android.graphics.Canvas(bitmap))
            System.getenv("NEXO_UI_CAPTURE_DIR")?.takeIf(String::isNotBlank)?.let { directory ->
                val target = java.io.File(directory).apply { mkdirs() }
                java.io.File(target, "composer-skin-$index.png").outputStream().use {
                    bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
                }
            }
            bitmap.recycle()
            val root = checkNotNull(findRoot(decor))
            val nodes = flatten(root.semanticsOwner.unmergedRootSemanticsNode)
            fun description(node: androidx.compose.ui.semantics.SemanticsNode) =
                node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().joinToString()
            val picker = nodes.single { provider in description(it) }
            val send = nodes.single { description(it) == activity.getString(io.github.mangi.nexo.R.string.chat_send) }
            assertTrue(model.upstreamProviderName.orEmpty() in description(picker))
            val visibleText = nodes.flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }
            assertFalse(visibleText.any { provider in it.text || model.upstreamProviderName.orEmpty() in it.text })
            val pickerBounds = picker.boundsInRoot
            val sendBounds = send.boundsInRoot
            assertTrue("Avatar should be square: $pickerBounds", pickerBounds.width > 0 && pickerBounds.width == pickerBounds.height)
            assertTrue("Send should fit: $sendBounds", sendBounds.width > 0 && sendBounds.width == sendBounds.height)
            assertTrue("Buttons overlap: $pickerBounds $sendBounds", pickerBounds.right <= sendBounds.left && sendBounds.right <= decor.width)
            if (index == 0) {
                var frame = System.nanoTime()
                fun checkCard(vararg expected: String, absent: List<String> = emptyList()) {
                    repeat(24) {
                        Snapshot.sendApplyNotifications()
                        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
                        frame += 16_000_000L
                        clock.sendFrame(frame)
                        root.measureAndLayoutForTest()
                    }
                    val global = ReflectionHelpers.callStaticMethod<Any>(
                        Class.forName("android.view.WindowManagerGlobal"), "getInstance",
                    )
                    val windows = ReflectionHelpers.getField<List<android.view.View>>(global, "mViews")
                    val dialogNodes = windows.mapNotNull(::findRoot).flatMap {
                        it.measureAndLayoutForTest()
                        flatten(it.semanticsOwner.unmergedRootSemanticsNode)
                    }
                    val text = dialogNodes.flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }.map { it.text }
                    val actionLabels = setOf("调整目标与预算", "继续推进", "批准并执行", "提出修改")
                    for (label in expected.filter { it in actionLabels }) {
                        val node = dialogNodes.first { node ->
                            node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label }
                        }
                        val layouts = mutableListOf<TextLayoutResult>()
                        val getLayout = node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action
                        assertTrue("Missing layout for $label", getLayout?.invoke(layouts) == true && layouts.isNotEmpty())
                        assertFalse("Truncated action: $label", layouts.any { it.hasVisualOverflow || it.isLineEllipsized(0) })
                    }
                    expected.forEach { assertTrue("Missing $it in $text", it in text) }
                    absent.forEach { assertFalse("Unexpected $it in $text", it in text) }
                    val capture = when (expected.firstOrNull()) {
                        "批准并执行" -> "plan"
                        "持久目标详情" -> "goal"
                        else -> null
                    }
                    val window = windows.lastOrNull()
                    val directory = System.getenv("NEXO_UI_CAPTURE_DIR")
                    if (capture != null && !directory.isNullOrBlank() &&
                        window != null && window.width > 0 && window.height > 0
                    ) {
                        val preview = android.graphics.Bitmap.createBitmap(
                            window.width, window.height, android.graphics.Bitmap.Config.ARGB_8888,
                        )
                        try {
                            window.draw(android.graphics.Canvas(preview))
                            java.io.File(directory, "$capture.png").outputStream().use {
                                check(preview.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
                            }
                        } finally {
                            preview.recycle()
                        }
                    }
                }
                fun showDecision(snapshot: WorkflowSnapshot) {
                    streaming.value = false
                    decisions.snapshot = snapshot
                    decisions.items = snapshot.workflowDecisions()
                    decisions.selected = decisions.items.single().kind
                }
                streaming.value = true
                mode.value = WorkflowMode.PLAN
                checkCard("正在调研并生成计划…")
                val step = PlanStep("one", "检查项目", "", verification = "记录边界", reversible = true)
                val plan = PlanDocument(
                    PlanId("p"), null, 1, listOf(step), reviewOnly = true,
                    proposal = "## 可执行计划\n1. 检查项目\n核验：记录边界",
                )
                showDecision(WorkflowSnapshot("fixture", WorkflowMode.PLAN, checklist = plan))
                checkCard("批准并执行", "核验 · 记录边界")
                val legacy = plan.copy(
                    planId = PlanId("legacy"), steps = listOf(step.copy(verification = "核对实际结果")),
                    proposal = "旧版测试方案",
                )
                showDecision(WorkflowSnapshot("fixture", WorkflowMode.PLAN, checklist = legacy))
                checkCard(
                    "当前计划缺少结构化步骤，请补充修改后重新生成。", "旧版测试方案", "提出修改",
                    absent = listOf("批准并执行", "继续执行"),
                )
                decisions.selected = null
                decisions.items = emptyList()
                mode.value = WorkflowMode.GOAL
                decisions.snapshot = null
                streaming.value = true
                checkCard("正在启动持久目标…")
                val goal = GoalSpec(
                    GoalId("g"), SessionId("fixture"), objective = "验收目标", state = GoalState.WAITING_PLAN_APPROVAL,
                )
                showDecision(WorkflowSnapshot("fixture", WorkflowMode.GOAL, goal = goal))
                checkCard(
                    "持久目标详情", "调整目标与预算", "验收目标", "继续推进",
                    absent = listOf("验收条件", "开始推进"),
                )
                val ready = goal.copy(revision = 1, completionCriteria = listOf("汇总与实际原件一致"))
                showDecision(WorkflowSnapshot("fixture", WorkflowMode.GOAL, goal = ready))
                checkCard("持久目标详情", "验收目标", "验收条件", "1.", "汇总与实际原件一致", "继续推进")
                decisions.selected = null
                mode.value = WorkflowMode.CHAT
                checkCard("待确认目标计划 · 验收目标")
            }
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

    private fun flatten(node: androidx.compose.ui.semantics.SemanticsNode): List<androidx.compose.ui.semantics.SemanticsNode> =
        listOf(node) + node.children.flatMap(::flatten)
}
