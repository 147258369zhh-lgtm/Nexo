package io.github.mangi.nexo.ui.components

import io.github.zhh_lgtm.nexo.ui.foundation.NexoNumberColumn
import io.github.zhh_lgtm.nexo.ui.foundation.NexoSingleLineText
import io.github.zhh_lgtm.nexo.ui.foundation.NexoNotice
import io.github.zhh_lgtm.nexo.ui.foundation.NexoNoticeHost
import io.github.zhh_lgtm.nexo.ui.foundation.attachNexoNotices
import android.app.Application
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.height
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import io.github.mangi.nexo.data.model.AppearanceGlassStyle
import io.github.mangi.nexo.data.model.AppearanceSettings
import io.github.mangi.nexo.data.model.AppearanceSkin
import io.github.mangi.nexo.data.model.AppearanceThemeMode
import io.github.mangi.nexo.ui.app.AgentAppTheme
import io.github.mangi.nexo.ui.app.LocalNexoThemeTokens
import io.github.mangi.nexo.ui.model.PermissionHealthItemUi
import io.github.mangi.nexo.ui.model.PermissionHealthUiState
import io.github.mangi.nexo.ui.model.PermissionStatusUi
import java.time.Duration
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.blur.LayerBackdrop
import top.yukonga.miuix.kmp.squircle.LocalSquircleEnabled
import top.yukonga.miuix.kmp.theme.MiuixTheme

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class, qualifiers = "zh-rCN-w390dp-h844dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NexoControlsUnificationTest {

    @Test
    fun settingsThemePreservesCanonicalSurfacePaletteAndMeetsWcagAaContrast() {
        val configs = listOf(
            AppearanceSettings(skin = AppearanceSkin.CLASSIC, themeMode = AppearanceThemeMode.LIGHT, blurEnabled = false),
            AppearanceSettings(skin = AppearanceSkin.CLASSIC, themeMode = AppearanceThemeMode.DARK, blurEnabled = false),
            AppearanceSettings(skin = AppearanceSkin.LIQUID_GLASS, glassStyle = AppearanceGlassStyle.CLEAR, themeMode = AppearanceThemeMode.LIGHT, blurEnabled = false),
            AppearanceSettings(skin = AppearanceSkin.LIQUID_GLASS, glassStyle = AppearanceGlassStyle.FROSTED, themeMode = AppearanceThemeMode.DARK, blurEnabled = false),
        )
        configs.forEach { appearance ->
            var expectedCanvas: Color? = null
            var actualBg: Color? = null
            var summaryColor: Color? = null
            var actionsColor: Color? = null
            var cardColor: Color? = null
            renderInTheme(appearance) {
                expectedCanvas = LocalNexoThemeTokens.current.surface.canvas
                cardColor = LocalNexoThemeTokens.current.surface.card.copy(alpha = 1f)
                NexoSettingsTheme {
                    actualBg = MiuixTheme.colorScheme.background
                    summaryColor = MiuixTheme.colorScheme.onSurfaceVariantSummary
                    actionsColor = MiuixTheme.colorScheme.onSurfaceVariantActions
                }
            }
            assertEquals("Settings background must not diverge from canonical canvas ($appearance)", expectedCanvas, actualBg)
            val summaryContrast = contrastRatio(requireNotNull(summaryColor), requireNotNull(cardColor))
            val actionContrast = contrastRatio(requireNotNull(actionsColor), requireNotNull(cardColor))
            assertTrue("Summary contrast $summaryContrast < 4.5 for $appearance", summaryContrast >= 4.5)
            assertTrue("Action contrast $actionContrast < 3.0 for $appearance", actionContrast >= 3.0)
        }
    }

    @Test
    fun classicSkinSkipsTopBarBackdropAllocationEvenWhenBlurIsEnabled() {
        var classicBackdrop: LayerBackdrop? = null
        renderInTheme(
            AppearanceSettings(
                skin = AppearanceSkin.CLASSIC,
                themeMode = AppearanceThemeMode.LIGHT,
                blurEnabled = true,
            ),
        ) {
            classicBackdrop = rememberTopBarBackdrop()
        }
        assertNull("Classic skin must not allocate full-viewport top-bar LayerBackdrop", classicBackdrop)
    }

    @Test
    fun dialogActionsAndUnifiedControlsRenderWithDiyScalingKnobs() {
        val appearance = AppearanceSettings(
            skin = AppearanceSkin.CLASSIC,
            themeMode = AppearanceThemeMode.LIGHT,
            blurEnabled = false,
            cornerRadiusScale = 1.3f,
            buttonCornerScale = 1.35f,
            buttonHeightScale = 1.18f,
            switchScale = 1.15f,
            inputCornerScale = 0.65f,
            rowVerticalPaddingDp = 18f,
            dialogCornerRadiusDp = 18f,
            dividerThicknessDp = 1.2f,
            dividerAlphaScale = 1.5f,
        )
        renderInTheme(
            appearance = appearance,
            inspect = { nodes ->
                val cancelBounds = findClickableButtonBounds(nodes, "取消操作")
                val confirmBounds = findClickableButtonBounds(nodes, "确认操作")
                assertTrue("Cancel button must be laid out", cancelBounds.height > 0f)
                assertTrue("Confirm button must be laid out", confirmBounds.height > 0f)
                assertEquals(
                    "Cancel and Confirm dialog buttons must have identical height",
                    cancelBounds.height,
                    confirmBounds.height,
                    1.0f,
                )
                assertEquals(
                    "Cancel and Confirm dialog buttons must have identical width in equal-weight row",
                    cancelBounds.width,
                    confirmBounds.width,
                    1.0f,
                )
            },
        ) {
            NexoSettingsTheme {
                Column(Modifier.fillMaxWidth()) {
                    NexoSettingsCard {
                        NexoSettingsSwitchPreference(
                            checked = true,
                            onCheckedChange = {},
                            title = "缩放开关",
                        )
                        NexoSettingsDropdownPreference(
                            items = listOf("紧凑", "标准"),
                            selectedIndex = 0,
                            title = "下拉行高",
                            onSelectedIndexChange = {},
                        )
                        DetailListRow(
                            title = "详情行标题",
                            subtitle = "副标题可读性",
                            value = "一段较长的右侧状态摘要用于验证宽度约束",
                            onClick = {},
                        )
                    }
                    NexoChoiceChip(text = "芯片标签", selected = true, onClick = {})
                    NexoStatusPill(text = "状态胶囊", tone = NexoStatusTone.Positive)
                    NexoButton(onClick = {}) { Text("标准按钮") }
                    NexoTextField(value = "输入文本", onValueChange = {}, label = "标题")
                    MiuixDialogActions(
                        confirmText = "确认操作",
                        cancelText = "取消操作",
                        onCancel = {},
                        onConfirm = {},
                    )
                }
            }
        }
    }

    @Test
    fun narrowRowsKeepTheNumberColumnAndButtonsReachableInBothSkins() {
        val label = "WorkBuddy 国内 · 主号 · 超长模型名称".repeat(4)
        for (skin in listOf(AppearanceSkin.CLASSIC, AppearanceSkin.LIQUID_GLASS)) {
            renderInTheme(
                AppearanceSettings(skin = skin, blurEnabled = false),
                capture = "compact-$skin",
                inspect = { nodes ->
                    fun bounds(value: String) = nodes.first { node ->
                        node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == value }
                    }.boundsInRoot
                    val right = bounds("77 个模型")
                    assertEquals(right.right, bounds("3 个模型").right, 1f)
                    assertTrue(bounds(label).right <= right.left + 1f)
                    assertTrue("long = " + bounds(label) + ", short = " + bounds("短标题"), bounds(label).height <= bounds("短标题").height + 1f)
                    assertTrue(findClickableButtonBounds(nodes, "删除").height >= 48 * 3f)
                },
            ) {
                NexoSettingsTheme {
                    Column(Modifier.width(288.dp).background(MiuixTheme.colorScheme.background)) {
                        for ((name, count) in listOf(label to "77 个模型", "短标题" to "3 个模型")) {
                            androidx.compose.foundation.layout.Row(Modifier.fillMaxWidth()) {
                                NexoSingleLineText(name, Modifier.weight(1f))
                                NexoNumberColumn(count)
                            }
                        }
                        NexoButton(onClick = {}, minHeight = 28.dp) { NexoSingleLineText("删除") }
                        MiuixDialogActions(confirmText = "确认", cancelText = "取消", onCancel = {}, onConfirm = {})
                    }
                }
            }
        }
    }

    @Test
    fun artifactVersionsAndStageFitNarrowWindows() {
        for (skin in listOf(AppearanceSkin.CLASSIC, AppearanceSkin.LIQUID_GLASS)) {
            renderInTheme(AppearanceSettings(skin = skin, blurEnabled = false), capture = "canvas-$skin",
                inspect = { nodes ->
                    val close = findClickableButtonBounds(nodes, "关闭")
                    val first = findClickableButtonBounds(nodes, "v1")
                    val second = findClickableButtonBounds(nodes, "v2")
                    assertTrue(close.right <= 288 * 3f && close.height >= 48 * 3f)
                    assertTrue(first.bottom <= second.bottom && first.right <= second.left)
                    assertTrue(findClickableButtonBounds(nodes, "点击接管").bottom <= close.top)
                }) {
                androidx.compose.foundation.layout.Box(Modifier.width(288.dp).background(MiuixTheme.colorScheme.background)) {
                    io.github.zhh_lgtm.nexo.ui.chat.BrowserTraceStage(null, "测试网页", listOf("打开首页", "选择链接"), {})
                    io.github.zhh_lgtm.nexo.ui.chat.ArtifactCanvasSurface("长标题".repeat(24), {},
                        io.github.zhh_lgtm.nexo.ui.chat.ArtifactSelection(listOf("a", "b"), "a", {})) {
                        NexoSingleLineText("报告内容")
                    }
                }
            }
        }
    }

    @Test
    fun permissionHealthCardKeepsRowsClickableAndInsideNarrowWidthForBothSkins() {
        val opened = mutableListOf<String>()
        val state = PermissionHealthUiState(
            items = listOf(
                "accessibility" to "无障碍",
                "exact_alarm" to "精确闹钟",
                "all_files" to "所有文件访问",
                "overlay" to "悬浮窗",
                "background" to "电池白名单",
                "notifications" to "通知",
                "live_updates" to "Live Updates",
            ).map { (id, title) ->
                PermissionHealthItemUi(id, title, "测试状态", PermissionStatusUi.Missing, "设置")
            },
        )
        for (skin in listOf(AppearanceSkin.CLASSIC, AppearanceSkin.LIQUID_GLASS)) {
            renderInTheme(AppearanceSettings(skin = skin, blurEnabled = false), capture = "health-$skin",
                inspect = { nodes ->
                    val alarm = findClickableButtonBounds(nodes, "精确闹钟")
                    val liveUpdates = findClickableButtonBounds(nodes, "Live Updates")
                    assertTrue("Exact alarm target is too small for $skin: $alarm", alarm.height >= 48 * 3f)
                    assertTrue("Exact alarm row exceeds 288dp for $skin: $alarm", alarm.right <= 288 * 3f)
                    assertTrue("Last row exceeds 288dp for $skin: $liveUpdates", liveUpdates.right <= 288 * 3f)
                    assertTrue("Last row should follow alarm row for $skin", liveUpdates.top > alarm.top)
                    val alarmNode = nodes.first { node ->
                        node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "精确闹钟" }
                    }
                    val alarmClick = generateSequence(alarmNode) { it.parent }
                        .mapNotNull { it.config.getOrNull(SemanticsActions.OnClick) }
                        .first()
                    assertTrue("Exact alarm click was not handled for $skin", requireNotNull(alarmClick.action).invoke())
                }) {
                Column(Modifier.width(288.dp).height(1600.dp).background(MiuixTheme.colorScheme.background)) {
                    PermissionHealthCard(state) { opened += it }
                }
            }
        }
        assertEquals(listOf("exact_alarm", "exact_alarm"), opened)
    }

    @Test
    fun cookieAuthorizationAndMeetingActionsFitNarrowWindows() {
        for (skin in listOf(AppearanceSkin.CLASSIC, AppearanceSkin.LIQUID_GLASS)) {
            val selections = mutableListOf<Boolean>()
            renderInTheme(AppearanceSettings(skin = skin, blurEnabled = false), capture = "login-$skin",
                inspect = { nodes ->
                    val save = findClickableButtonBounds(nodes, "完成并保存凭证")
                    val desktop = findClickableButtonBounds(nodes, "桌面版")
                    val task = findClickableButtonBounds(nodes, "任务分工")
                    val blind = findClickableButtonBounds(nodes, "平行盲出对比")
                    assertTrue(save.right <= 288 * 3f && save.height >= 48 * 3f)
                    assertTrue(desktop.right <= save.left && desktop.bottom <= task.top)
                    assertTrue(task.left >= 0 && task.height >= 48 * 3f)
                    assertTrue(blind.right <= 288 * 3f && blind.height >= 48 * 3f)
                    assertTrue(task.right <= blind.left && task.width == blind.width)
                    for (label in listOf("任务分工", "平行盲出对比")) {
                        val node = nodes.first { it.config.getOrNull(SemanticsProperties.Text).orEmpty().any { text -> text.text == label } }
                        val clickable = generateSequence(node) { it.parent }
                            .first { it.config.getOrNull(SemanticsActions.OnClick) != null }
                        assertEquals(label == "平行盲出对比", clickable.config.getOrNull(SemanticsProperties.Selected))
                        assertEquals(androidx.compose.ui.semantics.Role.RadioButton, clickable.config.getOrNull(SemanticsProperties.Role))
                        assertTrue(requireNotNull(clickable.config.getOrNull(SemanticsActions.OnClick)?.action).invoke())
                    }
                }) {
                Column(Modifier.width(288.dp).background(MiuixTheme.colorScheme.background)) {
                    io.github.zhh_lgtm.nexo.ui.providers.CookieLoginToolbar(
                        io.github.zhh_lgtm.nexo.ui.providers.CookieLoginHeader(
                            "网页会话登录".repeat(8), "仅保存 example.com 的登录凭证", true, true, false, 45,
                        ), false, {}, {}, {}, {}, {},
                    )
                    io.github.zhh_lgtm.nexo.ui.chat.MeetingModeSelector(true, true) { selections += it }
                }
            }
            assertEquals(listOf(false, true), selections)
        }
    }

    @Test
    fun assistantWakeCapsuleRendersWithinScreenAndReceivesSpeechUpdates() {
        var finished = 0
        var reads = 0
        renderInTheme(AppearanceSettings(skin = AppearanceSkin.CLASSIC), capture = "assistant-wake",
            inspect = { nodes ->
                val bounds = findClickableButtonBounds(nodes, "正在聆听")
                assertTrue(bounds.height >= 48 * 3f)
                assertTrue(bounds.left > 0 && bounds.right < 390 * 3f)
            }) {
            io.github.zhh_lgtm.nexo.ui.automation.AssistantWakeSurface(
                true, true, false, true, { 0.4f }, { reads++; floatArrayOf(0.3f, 0.8f, 0.2f) },
                Color.Black, Color.White, Color.Gray, { finished++ }, {},
            )
        }
        assertEquals(1, finished)
        assertTrue(reads > 0)
    }

    @Test fun overlayFeedbackIsIsolatedAndExpires() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        NexoNotice.show(context, "私有登录提示")
        NexoNotice.showOverlay(context, "接管未成功")
        renderInTheme(AppearanceSettings(), inspect = { nodes ->
            val texts = nodes.flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }.map { it.text }
            assertTrue("接管未成功" in texts)
            assertEquals("私有登录提示", NexoNotice.latestText)
        }) { NexoNoticeHost(overlay = true) }
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(5))
        assertNull(NexoNotice.latestText)
        renderInTheme(AppearanceSettings(), inspect = { nodes ->
            assertTrue(nodes.none { node -> node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "接管未成功" } })
        }) { NexoNoticeHost(overlay = true) }
    }

    @Test fun legacyWindowShowsLoginFeedback() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        // Match the native rendering harness below. The default window recomposer can be
        // waiting on a Choreographer frame even after the Robolectric looper has idled.
        val clock = BroadcastFrameClock()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + clock)
        val recomposer = Recomposer(scope.coroutineContext)
        var attached: ComposeView? = null
        try {
            scope.launch { recomposer.runRecomposeAndApplyChanges() }
            val activity = controller.get()
            activity.setContentView(View(activity))
            activity.attachNexoNotices()
            val container = activity.findViewById<ViewGroup>(android.R.id.content)
            val host = container.getChildAt(container.childCount - 1) as ComposeView
            attached = host
            host.setParentCompositionContext(recomposer)
            val decor = activity.window.decorView
            // ComposeViewContext observes ViewTreeObserver. Robolectric's decor callback alone
            // does not deliver the separate observer event normally sent by ViewRootImpl.
            fun visibleWithFocus(focused: Boolean): Boolean {
                controller.windowFocusChanged(focused)
                org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(
                    decor.viewTreeObserver, "dispatchOnWindowFocusChange",
                    org.robolectric.util.ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType!!, focused),
                )
                val root = requireNotNull(findRoot(host))
                repeat(12) {
                    Snapshot.sendApplyNotifications()
                    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
                    clock.sendFrame(SystemClock.uptimeMillis() * 1_000_000L)
                    root.measureAndLayoutForTest()
                }
                assertEquals("尚未检测到登录信息", NexoNotice.latestText)
                val nodes = mutableListOf<SemanticsNode>()
                collectNodes(root.semanticsOwner.unmergedRootSemanticsNode, nodes)
                return nodes.any { node ->
                    node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "尚未检测到登录信息" }
                }
            }
            NexoNotice.show(activity, "尚未检测到登录信息")
            assertTrue("Focused private notice", visibleWithFocus(true))
            assertFalse("Hide on focus loss", visibleWithFocus(false))
            assertTrue("Restore before expiry", visibleWithFocus(true))
        } finally {
            attached?.disposeComposition()
            recomposer.cancel()
            scope.cancel()
            controller.pause().stop().destroy()
        }
    }

    private fun renderInTheme(
        appearance: AppearanceSettings,
        capture: String? = null,
        inspect: (List<SemanticsNode>) -> Unit = {},
        content: @androidx.compose.runtime.Composable () -> Unit,
    ) {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        val activity = controller.get()
        val clock = BroadcastFrameClock()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + clock)
        val recomposer = Recomposer(scope.coroutineContext)
        val view = ComposeView(activity)
        try {
            scope.launch { recomposer.runRecomposeAndApplyChanges() }
            view.setParentCompositionContext(recomposer)
            view.setContent {
                CompositionLocalProvider(LocalSquircleEnabled provides false) {
                    AgentAppTheme(appearance = appearance, applyInterfaceScale = false) {
                        content()
                    }
                }
            }
            activity.setContentView(view)
            var root: ViewRootForTest? = null
            repeat(if (capture == "assistant-wake") 24 else 12) {
                Snapshot.sendApplyNotifications()
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
                clock.sendFrame(SystemClock.uptimeMillis() * 1_000_000L)
                root = findRoot(activity.window.decorView)
                root?.measureAndLayoutForTest()
            }
            val collected = mutableListOf<SemanticsNode>()
            root?.semanticsOwner?.unmergedRootSemanticsNode?.let { collectNodes(it, collected) }
            capture?.let { name ->
                val image = android.graphics.Bitmap.createBitmap(view.width, view.height, android.graphics.Bitmap.Config.ARGB_8888)
                view.draw(android.graphics.Canvas(image))
                val file = java.io.File("build/reports/nexo-controls/$name.png")
                requireNotNull(file.parentFile).mkdirs()
                file.outputStream().use { image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
                image.recycle()
            }
            inspect(collected)
        } finally {
            view.disposeComposition()
            recomposer.cancel()
            scope.cancel()
            controller.pause().stop().destroy()
        }
    }

    private fun findClickableButtonBounds(nodes: List<SemanticsNode>, text: String) =
        generateSequence(
            nodes.first { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == text }
            },
        ) { it.parent }.first { it.config.getOrNull(SemanticsActions.OnClick) != null }.boundsInRoot

    private fun collectNodes(node: SemanticsNode, out: MutableList<SemanticsNode>) {
        out += node
        node.children.forEach { collectNodes(it, out) }
    }

    private fun findRoot(view: View): ViewRootForTest? {
        if (view is ViewRootForTest) return view
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                findRoot(view.getChildAt(index))?.let { return it }
            }
        }
        return null
    }

    private fun contrastRatio(foreground: Color, background: Color): Double {
        val l1 = foreground.luminance().toDouble()
        val l2 = background.luminance().toDouble()
        return (max(l1, l2) + 0.05) / (min(l1, l2) + 0.05)
    }
}
