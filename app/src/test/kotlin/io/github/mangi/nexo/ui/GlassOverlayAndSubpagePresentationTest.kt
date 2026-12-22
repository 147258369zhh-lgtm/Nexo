package io.github.mangi.nexo.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.data.model.AppearanceGlassStyle
import io.github.mangi.nexo.data.model.AppearanceSettings
import io.github.mangi.nexo.data.model.AppearanceSkin
import io.github.mangi.nexo.data.model.AppearanceThemeMode
import io.github.mangi.nexo.ui.app.AgentAppTheme
import io.github.mangi.nexo.ui.app.LocalNexoDesignTokens
import io.github.mangi.nexo.ui.components.ConversationComposerSurface
import io.github.zhh_lgtm.nexo.ui.foundation.LocalNexoBackdrop
import io.github.mangi.nexo.ui.components.LocalNexoOverlayTracker
import io.github.mangi.nexo.ui.components.LocalNexoRootBackdrop
import io.github.mangi.nexo.ui.components.MiuixDialogActions
import io.github.mangi.nexo.ui.components.MiuixScaffold
import io.github.mangi.nexo.ui.components.MiuixScaffoldPage
import io.github.mangi.nexo.ui.components.NexoFluidSegmentedTabs
import io.github.mangi.nexo.ui.components.NexoGlassWindowHost
import io.github.mangi.nexo.ui.components.NexoSettingsCard
import io.github.mangi.nexo.ui.components.NexoSettingsDropdownPreference
import io.github.mangi.nexo.ui.components.NexoSettingsSliderPreference
import io.github.mangi.nexo.ui.components.NexoSettingsSwitchPreference
import io.github.mangi.nexo.ui.components.NexoWindowBottomSheet
import io.github.mangi.nexo.ui.components.NexoWindowDialog
import io.github.mangi.nexo.ui.components.NexoWindowListPopup
import io.github.mangi.nexo.ui.components.nexoPageAtmosphere
import java.time.Duration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import top.yukonga.miuix.kmp.basic.DropdownImpl
import top.yukonga.miuix.kmp.basic.DropdownItem
import top.yukonga.miuix.kmp.basic.ListPopupColumn
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.squircle.LocalSquircleEnabled

/**
 * 验证全透晶玻（CLEAR）与柔雾毛玻璃（FROSTED）在明暗双主题下：
 * 1. 二级页面带 aboveContent 的真实滚动骨架渲染无异常；
 * 2. 二级对话框/底部抽屉叠加三级弹窗与下拉列表时可在宿主窗口同层安全渲染；
 * 3. 软件画布快照绘制完全安全。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class, qualifiers = "zh-rCN-w390dp-h844dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GlassOverlayAndSubpagePresentationTest {

    @Test
    fun stackedLevel2AndLevel3OverlaysRenderAcrossClearAndFrostedLightAndDark() {
        val configs = listOf(
            AppearanceSettings(
                skin = AppearanceSkin.LIQUID_GLASS,
                glassStyle = AppearanceGlassStyle.CLEAR,
                themeMode = AppearanceThemeMode.LIGHT,
                blurEnabled = true,
            ),
            AppearanceSettings(
                skin = AppearanceSkin.LIQUID_GLASS,
                glassStyle = AppearanceGlassStyle.FROSTED,
                themeMode = AppearanceThemeMode.DARK,
                blurEnabled = true,
            ),
        )

        configs.forEach { appearance ->
            val texts = renderAndCollectTexts(appearance) {
                NexoGlassWindowHost {
                    MiuixScaffoldPage(
                        title = "二级子页面",
                        onBack = {},
                        aboveContent = {
                            NexoFluidSegmentedTabs(
                                tabs = listOf("全部", "已启用"),
                                selectedTabIndex = 0,
                                onTabSelected = {},
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                            )
                        },
                    ) {
                        item(key = "settings-card") {
                            NexoSettingsCard {
                                NexoSettingsDropdownPreference(
                                    items = listOf("选项一", "选项二"),
                                    selectedIndex = 0,
                                    title = "子页面下拉设置",
                                    onSelectedIndexChange = {},
                                )
                            }
                        }
                    }

                    NexoWindowDialog(
                        show = true,
                        title = "二级配置弹窗",
                        summary = "校验同窗浮层宿主光学层叠",
                        onDismissRequest = {},
                    ) {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text("二级弹窗正文")
                            MiuixDialogActions(
                                confirmText = "确认",
                                onCancel = {},
                                onConfirm = {},
                            )
                        }
                    }

                    NexoWindowDialog(
                        show = true,
                        title = "三级确认弹窗",
                        onDismissRequest = {},
                    ) {
                        Text("三级弹窗正文")
                    }

                    NexoWindowListPopup(
                        show = true,
                        onDismissRequest = {},
                    ) {
                        ListPopupColumn {
                            DropdownImpl(
                                item = DropdownItem(text = "三级菜单项", selected = true),
                                optionSize = 1,
                                isSelected = true,
                                index = 0,
                                onSelectedIndexChange = {},
                            )
                        }
                    }
                }
            }

            assertTrue("缺少二级页面标题: $texts", texts.any { "二级子页面" in it })
            assertTrue("缺少二级弹窗标题: $texts", texts.any { "二级配置弹窗" in it })
            assertTrue("缺少三级弹窗标题: $texts", texts.any { "三级确认弹窗" in it })
            assertTrue("缺少三级下拉选项: $texts", texts.any { "三级菜单项" in it })
        }
    }

    @Test
    fun bottomSheetOverlayRendersInGlassWindowHostAndFallsBackSafely() {
        val appearance = AppearanceSettings(
            skin = AppearanceSkin.FROST_GLASS,
            glassStyle = AppearanceGlassStyle.FROSTED,
            themeMode = AppearanceThemeMode.LIGHT,
            blurEnabled = true,
        )
        val texts = renderAndCollectTexts(appearance) {
            NexoGlassWindowHost {
                NexoWindowBottomSheet(
                    show = true,
                    title = "二级底部面板",
                    onDismissRequest = {},
                ) {
                    Text("底部面板光学内容")
                }
            }
        }
        assertTrue("缺少底部面板标题: $texts", texts.any { "二级底部面板" in it })
        assertTrue("缺少底部面板内容: $texts", texts.any { "底部面板光学内容" in it })
    }

    @Test
    fun opaqueWorkflowSheetDoesNotSampleOrRevealContentBehindIt() {
        for (theme in listOf(AppearanceThemeMode.LIGHT, AppearanceThemeMode.DARK)) {
            val appearance = AppearanceSettings(
                skin = AppearanceSkin.LIQUID_GLASS,
                glassStyle = AppearanceGlassStyle.CLEAR,
                themeMode = theme,
                blurEnabled = true,
            )
            fun sample(background: Color): Pair<Int, Int> {
                var point: Offset? = null
                var pixels: Pair<Int, Int>? = null
                var trackerCount = -1
                val texts = renderAndCollectTexts(appearance, inspectBitmap = { bitmap ->
                    val center = checkNotNull(point)
                    pixels = bitmap.getPixel(center.x.toInt(), center.y.toInt()) to
                        bitmap.getPixel(bitmap.width / 2, bitmap.height / 4)
                }) {
                    NexoGlassWindowHost {
                        val tracker = LocalNexoOverlayTracker.current
                        NexoWindowBottomSheet(show = true, title = "Workflow", opaqueSurface = true) {
                            trackerCount = checkNotNull(tracker).activeCount
                            Box(Modifier.fillMaxWidth().height(64.dp).onGloballyPositioned { coordinates ->
                                point = coordinates.positionInWindow() + Offset(
                                    coordinates.size.width / 2f, coordinates.size.height / 2f,
                                )
                            })
                        }
                        Box(Modifier.fillMaxSize().background(background))
                    }
                }
                assertTrue(texts.contains("Workflow"))
                assertEquals("Opaque sheets should not activate full-screen backdrop capture", 0, trackerCount)
                return checkNotNull(pixels)
            }
            val magenta = sample(Color.Magenta)
            val green = sample(Color.Green)
            assertTrue("Fixture backgrounds must be visibly different", magenta.second != green.second)
            assertEquals("The underlying page color must not leak into the sheet ($theme)",
                magenta.first, green.first)
        }
    }

    @Test
    fun composerApprovalMenuMasksTheConversationInLightAndDarkSkins() {
        for (theme in listOf(AppearanceThemeMode.LIGHT, AppearanceThemeMode.DARK)) {
            for (skin in listOf(AppearanceSkin.CLASSIC, AppearanceSkin.LIQUID_GLASS)) {
                val appearance = AppearanceSettings(skin = skin, glassStyle = AppearanceGlassStyle.CLEAR,
                    themeMode = theme, blurEnabled = true)
                fun sample(background: Color): Pair<Int, Int> {
                    var point: Offset? = null
                    var pixels: Pair<Int, Int>? = null
                    val texts = renderAndCollectTexts(appearance, frames = 60, inspectBitmap = { bitmap ->
                        val p = checkNotNull(point) { "Composer popup was not placed ($theme/$skin)" }
                        pixels = bitmap.getPixel(p.x.toInt(), p.y.toInt()) to bitmap.getPixel(bitmap.width / 2, bitmap.height / 4)
                    }) {
                        NexoGlassWindowHost {
                            Box(Modifier.fillMaxSize().background(background), contentAlignment = Alignment.BottomStart) {
                                io.github.mangi.nexo.ui.components.ComposerPopup(show = true, anchorTopPx = 1500,
                                    maxHeight = 240.dp, onDismiss = {}, opaqueSurface = true) {
                                    Column {
                                        Text("运行与审批")
                                        Box(Modifier.fillMaxWidth().height(56.dp).onGloballyPositioned { coordinates ->
                                            point = coordinates.positionInWindow() + Offset(coordinates.size.width / 2f,
                                                coordinates.size.height / 2f)
                                        })
                                    }
                                }
                            }
                        }
                    }
                    assertTrue(texts.contains("运行与审批"))
                    return checkNotNull(pixels)
                }
                val magenta = sample(Color.Magenta)
                val green = sample(Color.Green)
                assertTrue("Fixture must vary the background", magenta.second != green.second)
                assertEquals("Background must not leak through approval ($theme/$skin)", magenta.first, green.first)
            }
        }
    }

    @Test
    fun clearAndFrostedTokensDifferentiateTransparencyAndBlurRadius() {
        val clearTexts = mutableListOf<Float>()
        val frostedTexts = mutableListOf<Float>()
        renderAndCollectTexts(
            AppearanceSettings(skin = AppearanceSkin.LIQUID_GLASS, glassStyle = AppearanceGlassStyle.CLEAR),
        ) {
            val tokens = LocalNexoDesignTokens.current
            clearTexts += tokens.glassAlpha
            clearTexts += tokens.blurRadius.value
        }
        renderAndCollectTexts(
            AppearanceSettings(skin = AppearanceSkin.FROST_GLASS, glassStyle = AppearanceGlassStyle.FROSTED),
        ) {
            val tokens = LocalNexoDesignTokens.current
            frostedTexts += tokens.glassAlpha
            frostedTexts += tokens.blurRadius.value
        }
        assertTrue("全透晶玻应比柔雾毛玻璃更通透", clearTexts[0] < frostedTexts[0])
        assertTrue("柔雾毛玻璃模糊半径应大于全透晶玻", frostedTexts[1] > clearTexts[1])
    }

    @Test
    fun switchSliderCompactDropdownAndFiveLevelOverlaysRenderAndTrackLifecycle() {
        var idleTrackerCount = -1
        renderAndCollectTexts(
            AppearanceSettings(skin = AppearanceSkin.FROST_GLASS, glassStyle = AppearanceGlassStyle.FROSTED, themeMode = AppearanceThemeMode.LIGHT),
        ) {
            NexoGlassWindowHost {
                idleTrackerCount = LocalNexoOverlayTracker.current?.activeCount ?: -1
                MiuixScaffoldPage(title = "控件页", onBack = {}) {
                    item {
                        NexoSettingsCard {
                            NexoSettingsSwitchPreference(checked = true, onCheckedChange = {}, title = "拟态开关")
                            NexoSettingsSliderPreference(title = "透光强度", value = 0.72f, onValueChange = {}, valueText = "72%")
                        }
                    }
                }
            }
        }
        assertTrue("闲置无浮层时 activeCount 必须为 0，实际=$idleTrackerCount", idleTrackerCount == 0)

        var activeTrackerCount = 0
        var popupWidthPx = 0
        val texts = renderAndCollectTexts(
            AppearanceSettings(skin = AppearanceSkin.LIQUID_GLASS, glassStyle = AppearanceGlassStyle.CLEAR, themeMode = AppearanceThemeMode.DARK),
        ) {
            NexoGlassWindowHost {
                NexoWindowDialog(show = true, title = "二级弹窗", onDismissRequest = {}) { Text("L2") }
                NexoWindowDialog(show = true, title = "三级弹窗", onDismissRequest = {}) { Text("L3") }
                NexoWindowDialog(show = true, title = "四级弹窗", onDismissRequest = {}) { Text("L4") }
                NexoWindowDialog(show = true, title = "五级弹窗", onDismissRequest = {}) {
                    activeTrackerCount = LocalNexoOverlayTracker.current?.activeCount ?: 0
                    Text("L5")
                }
                NexoWindowListPopup(show = true, onDismissRequest = {}) {
                    Box(modifier = Modifier.onGloballyPositioned { popupWidthPx = it.size.width }) {
                        ListPopupColumn {
                            DropdownImpl(
                                item = DropdownItem(text = "全透晶玻", selected = true),
                                optionSize = 1,
                                isSelected = true,
                                index = 0,
                                onSelectedIndexChange = {},
                            )
                        }
                    }
                }
            }
        }
        assertTrue("开启多层浮层时 activeCount 应大于 0，实际=$activeTrackerCount", activeTrackerCount > 0)
        assertTrue("下拉菜单宽度应保持紧凑而非铺满整屏 (实际=${popupWidthPx}px)", popupWidthPx in 1..860)
        assertTrue("缺少五级嵌套弹窗: $texts", texts.any { "五级弹窗" in it })
    }

    @Test
    fun backdropScopeGuardsAgainstUnrecordedHostAndScaffoldSelfSampling() {
        var idleRootBackdropNull = false
        var scaffoldContentBackdropNull = false
        var backdropBoxBottom = 0
        var composerBottom = 0
        renderAndCollectTexts(
            AppearanceSettings(
                skin = AppearanceSkin.LIQUID_GLASS,
                glassStyle = AppearanceGlassStyle.CLEAR,
                themeMode = AppearanceThemeMode.LIGHT,
                blurEnabled = true,
            ),
        ) {
            NexoGlassWindowHost {
                idleRootBackdropNull = LocalNexoRootBackdrop.current == null
                MiuixScaffold(title = "子页", onBack = {}) { _, _, _ ->
                    scaffoldContentBackdropNull = LocalNexoBackdrop.current == null
                    val messageBackdrop = rememberLayerBackdrop()
                    Box(modifier = Modifier.fillMaxSize()) {
                        Box(
                            modifier = Modifier
                                .matchParentSize()
                                .layerBackdrop(messageBackdrop)
                                .nexoPageAtmosphere()
                                .onGloballyPositioned { backdropBoxBottom = it.size.height },
                        )
                        Box(
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .fillMaxWidth()
                                .onGloballyPositioned { composerBottom = it.size.height },
                        ) {
                            CompositionLocalProvider(LocalNexoBackdrop provides messageBackdrop) {
                                ConversationComposerSurface {
                                    Text("会议室输入框")
                                }
                            }
                        }
                    }
                }
            }
        }
        assertTrue("未弹出任何浮层时 LocalNexoRootBackdrop 必须为 null 防止采样未挂载层", idleRootBackdropNull)
        assertTrue("MiuixScaffold 内容内部不应暴露宿主 backdrop 触发自采样", scaffoldContentBackdropNull)
        assertTrue("底栏必须位于 backdrop 覆盖高度内 (composer=$composerBottom, backdrop=$backdropBoxBottom)", composerBottom in 1..backdropBoxBottom)
    }

    private fun renderAndCollectTexts(
        appearance: AppearanceSettings,
        frames: Int = 16,
        inspectBitmap: (Bitmap) -> Unit = {},
        content: @androidx.compose.runtime.Composable () -> Unit,
    ): List<String> {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        val activity = controller.get()
        val clock = BroadcastFrameClock()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + clock)
        val recomposer = Recomposer(scope.coroutineContext)
        val view = ComposeView(activity)
        scope.launch { recomposer.runRecomposeAndApplyChanges() }
        view.setParentCompositionContext(recomposer)
        view.setContent {
            CompositionLocalProvider(LocalSquircleEnabled provides false) {
                AgentAppTheme(appearance = appearance, applyInterfaceScale = true) {
                    content()
                }
            }
        }
        activity.setContentView(view)
        var root: ViewRootForTest? = null
        repeat(frames) {
            Snapshot.sendApplyNotifications()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
            clock.sendFrame(android.os.SystemClock.uptimeMillis() * 1_000_000L)
            root = findRoot(activity.window.decorView)
            root?.measureAndLayoutForTest()
        }
        val decor = activity.window.decorView
        val bitmap = Bitmap.createBitmap(decor.width, decor.height, Bitmap.Config.ARGB_8888)
        activity.window.decorView.draw(Canvas(bitmap))
        inspectBitmap(bitmap)
        val collected = mutableListOf<String>()
        root?.semanticsOwner?.rootSemanticsNode?.let { collectTexts(it, collected) }
        recomposer.cancel()
        scope.cancel()
        controller.pause().stop().destroy()
        return collected
    }

    private fun collectTexts(node: SemanticsNode, out: MutableList<String>) {
        node.config.getOrNull(SemanticsProperties.Text)?.forEach { out += it.text }
        node.children.forEach { collectTexts(it, out) }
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
}
