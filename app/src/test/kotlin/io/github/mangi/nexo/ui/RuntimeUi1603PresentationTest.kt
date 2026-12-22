package io.github.mangi.nexo.ui

import io.github.mangi.nexo.ui.screens.browser.BrowserStartPage
import io.github.mangi.nexo.agent.browser.BrowserLibraryState
import io.github.mangi.nexo.agent.browser.BrowserBookmark
import io.github.mangi.nexo.agent.browser.BrowserHistoryEntry
import io.github.mangi.nexo.agent.browser.BrowserSearchEngine
import io.github.mangi.nexo.agent.browser.BrowserFaviconStore
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.platform.LocalContext
import io.github.mangi.nexo.ui.screens.metrics.AgentAdaptiveTrendCard
import io.github.mangi.nexo.ui.screens.metrics.AgentTokenSpeedLineChartCard
import io.github.zhh_lgtm.nexo.application.api.localmodel.LocalModelRuntimeSnapshot
import io.github.zhh_lgtm.nexo.application.api.localmodel.LocalModelRuntimeState
import io.github.mangi.nexo.agent.runtime.HardwareHistory
import io.github.zhh_lgtm.nexo.metrics.LocalRuntimeBackend
import io.github.zhh_lgtm.nexo.metrics.LocalRuntimeMetrics
import io.github.mangi.nexo.agent.runtime.LocalModelMetricSample
import io.github.mangi.nexo.ui.screens.metrics.LocalModelHardwareMetricsCard
import io.github.mangi.nexo.ui.screens.metrics.NexoMetricCharts
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.data.model.AppearanceSettings
import io.github.mangi.nexo.data.model.AppearanceThemeMode
import io.github.mangi.nexo.ui.app.AgentAppTheme
import io.github.mangi.nexo.ui.components.ConversationQuestionNode
import io.github.mangi.nexo.ui.components.ConversationQuestionRail
import io.github.mangi.nexo.ui.screens.metrics.AgentMetricDistributionCard
import io.github.mangi.nexo.ui.screens.metrics.AgentMetricsHeatmap
import io.github.mangi.nexo.ui.screens.metrics.MetricDistribution
import io.github.mangi.nexo.ui.screens.metrics.MetricTimeline
import io.github.mangi.nexo.ui.screens.metrics.MetricTimelineBucket
import io.github.zhh_lgtm.nexo.ui.chat.DictationWaveform
import java.io.File
import java.time.Duration
import java.time.LocalDateTime
import kotlin.math.roundToInt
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
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.squircle.LocalSquircleEnabled
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** Native rendering evidence only: no reference image or pixel equality assertions. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class, qualifiers = "zh-rCN-w390dp-h1000dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RuntimeUi1603PresentationTest {
    @Test
    fun browserStartPageShowsLibraryAndTogglesDarkWebInBothThemes() {
        listOf(false, true).forEach { dark ->
            var opened = ""
            var showLibrary = false
            Presentation(dark) {
                var night by remember { mutableStateOf(false) }
                val context = LocalContext.current
                val engine = BrowserSearchEngine.BAIDU
                remember {
                    val icon = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
                    icon.eraseColor(0xff356bcd.toInt())
                    val digest = java.security.MessageDigest.getInstance("SHA-256").digest(engine.authority.toByteArray())
                    val key = digest.take(12).joinToString("") { "%02x".format(it) }
                    val dir = File(context.filesDir, "browser/favicons").apply { mkdirs() }
                    File(dir, "$key.png").outputStream().use { icon.compress(Bitmap.CompressFormat.PNG, 92, it) }
                    BrowserFaviconStore.ensureLoaded(context, engine.authority)
                }
                BrowserStartPage(
                    library = BrowserLibraryState(
                        bookmarks = listOf(BrowserBookmark("http://localhost/", "本地书签", 1L)),
                        history = listOf(BrowserHistoryEntry("http://127.0.0.1/", "最近页面", 2L)),
                    ),
                    searchEngine = engine,
                    address = TextFieldValue(),
                    onAddressChange = {},
                    onFocusChange = {},
                    addressFocusRequester = remember { FocusRequester() },
                    suggestions = emptyList(),
                    adBlockEnabled = true,
                    darkWebEnabled = night,
                    onGo = {},
                    onChooseSearchEngine = {},
                    onOpenUrl = { opened = it },
                    onAddBookmark = {},
                    onManageBookmark = {},
                    onOpenBookmarksHistory = { showLibrary = true },
                    onScanQr = {},
                    onToggleAdBlock = {},
                    onToggleDarkWeb = { night = !night },
                )
            }.use { panel ->
                assertTrue(panel.texts().containsAll(listOf("Nexo 浏览器", "快速访问", "最近访问")))
                val name = if (dark) "browser-dark" else "browser-light"
                panel.capture(name)
                panel.clickLabel("本地书签")
                assertEquals("http://localhost/", opened)
                panel.clickLabel("最近页面")
                assertEquals("http://127.0.0.1/", opened)
                panel.clickLabel("书签与历史")
                assertTrue(showLibrary)
                panel.clickLabel("网页深色：关")
                assertTrue("网页深色：开" in panel.texts())
                panel.capture("$name-night")
            }
        }
    }

    @Test
    fun runtimeComponentsRenderOnPhoneInLightAndDarkThemes() {
        listOf(false, true).forEach { dark ->
            Presentation(dark).use { panel ->
                assertTrue(panel.texts().containsAll(listOf("语音输入", "模型 Token 分布", "运行活动")))
                assertTrue(panel.texts().any { it.startsWith("小时视图") })
                assertTrue(panel.descriptions().contains("聊天时间轴，按住或上下拖动按问题定位"))
                assertTrue("descriptions=${panel.descriptions()}", panel.descriptions().any { it.startsWith("模型 Token 分布，已报告") })
                val name = if (dark) "runtime-ui-dark" else "runtime-ui-light"
                panel.capture(name)
                panel.toggleActivityBucket()
                assertTrue("查看轨迹" in panel.texts())
                panel.capture("$name-selected")
                panel.toggleActivityBucket()
                assertTrue("查看轨迹" !in panel.texts())
            }
        }
    }

    @Test
    fun hardwareSummaryAndLatestFourRenderInBothThemes() {
        listOf(false, true).forEach { dark ->
            Presentation(dark) { HardwareCard() }.use { panel ->
                assertTrue("端侧硬件采样 6 次" in panel.texts())
                assertTrue("3.5 tok/s" in panel.texts())
                assertTrue("6.0 tok/s" in panel.texts() && "3.0 tok/s" in panel.texts())
                assertTrue("1.0 tok/s" !in panel.texts() && "2.0 tok/s" !in panel.texts())
                panel.capture(if (dark) "hardware-dark" else "hardware-light")
            }
        }
    }

    @Test
    fun liveMonitoringSurvivesAnEmptyHistoryFilter() {
        Presentation(false) {
            LocalModelHardwareMetricsCard(
                HardwareHistory(),
                LocalModelRuntimeSnapshot("other-run", LocalModelRuntimeState.GENERATING,
                    backend = "CPU", liveTokensPerSecond = 12.0, liveFirstTokenMs = 32),
            )
        }.use { panel ->
            assertTrue("12.0 tok/s" in panel.texts())
            assertTrue("32ms" in panel.texts())
            assertTrue(panel.texts().any { it.contains("实时推理中") })
            assertTrue("最近本地推理明细" !in panel.texts())
        }
    }

    @Test
    fun trendAndSpeedRenderAndSwitchTheTokenView() {
        listOf(false, true).forEach { dark ->
            Presentation(dark) { Charts() }.use { panel ->
                val name = if (dark) "trends-dark" else "trends-light"
                assertTrue("Token 使用趋势" in panel.texts())
                assertTrue("Token 速度趋势" in panel.texts())
                panel.capture(name)
                panel.clickLabel("仅输出")
                assertTrue("输出 Token 趋势" in panel.texts())
                panel.capture("$name-output")
                panel.clickLabel("次数")
                assertTrue("运行频次趋势" in panel.texts())
            }
        }
    }

    @Composable
    private fun Charts() {
        val first = LocalDateTime.of(2026, 11, 16, 6, 0)
        val timeline = MetricTimeline("小时视图", List(10) { index ->
            val start = first.plusHours(index.toLong())
            val value = 10L * (index + 1)
            MetricTimelineBucket(start, start.plusHours(1), 1, value * 4, value, value * 5, false,
                tokensPerSec = value / 10.0, peakTokensPerSec = value / 8.0, durationMs = 10_000L)
        })
        Column(Modifier.fillMaxSize().background(MiuixTheme.colorScheme.background)) {
            AgentAdaptiveTrendCard(NexoMetricCharts, timeline, true)
            AgentTokenSpeedLineChartCard(NexoMetricCharts, timeline)
        }
    }

    @Composable
    private fun HardwareCard() {
        val samples = remember {
            (6 downTo 1).map { index ->
                LocalModelMetricSample("run", "request-$index", "p", LocalRuntimeMetrics(
                    LocalRuntimeBackend.CPU, "gguf", "model-$index", tokensPerSecond = index.toDouble(),
                    firstTokenMs = index * 10L, loadMs = 10, promptTokens = 100, prefillMs = 50,
                    promptCacheHitTokens = 50, startedAt = 1_790_000_000_000L,
                ))
            }
        }
        LocalModelHardwareMetricsCard(HardwareHistory.fromSamples(samples))
    }

    @Composable
    private fun RuntimeComponents() {
        val samples = remember {
            floatArrayOf(0f, .12f, -.24f, .48f, -.65f, .82f, -.4f, .25f, -.54f, .36f, -.13f, 0f)
        }
        val questions = remember {
            listOf("今天的计划", "总结运行结果", "检查模型用量", "继续处理下一项").mapIndexed { index, label ->
                ConversationQuestionNode("question-$index", label)
            }
        }
        val timeline = remember {
            val firstHour = LocalDateTime.of(2026, 11, 16, 6, 0)
            val runs = listOf(0, 1, 2, 4, 7, 3, 0, 2, 5, 8, 4, 1, 2, 6, 3, 1, 0, 2)
            MetricTimeline("小时视图", runs.mapIndexed { index, count ->
                val start = firstHour.plusHours(index.toLong())
                val input = count * 1_200L
                val output = count * 180L
                MetricTimelineBucket(
                    start = start, endExclusive = start.plusHours(1), runs = count,
                    input = input, output = output, tokens = input + output, incomplete = false,
                )
            })
        }
        Column(
            Modifier.fillMaxSize().background(MiuixTheme.colorScheme.background).padding(vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f).padding(end = 8.dp)) {
                    Text("语音输入", style = MiuixTheme.textStyles.body1)
                    Text("正在聆听", style = MiuixTheme.textStyles.footnote1, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                    DictationWaveform(
                        active = true, level = { .68f }, samples = { samples },
                        modifier = Modifier.fillMaxWidth().height(126.dp),
                    )
                }
                ConversationQuestionRail(questions, currentIndex = 2, onSelect = {})
            }
            AgentMetricDistributionCard(
                title = "模型 Token 分布",
                items = listOf(
                    MetricDistribution("云端模型", 36_000L),
                    MetricDistribution("本地模型", 18_000L),
                    MetricDistribution("工具模型", 6_000L),
                ),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
            )
            AgentMetricsHeatmap(NexoMetricCharts, timeline, onSelect = { _, _ -> })
        }
    }

    private inner class Presentation(dark: Boolean, content: @Composable () -> Unit = { RuntimeComponents() }) : AutoCloseable {
        private val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        private val activity = controller.get()
        private val clock = BroadcastFrameClock()
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + clock)
        private val recomposer = Recomposer(scope.coroutineContext)
        private val view = ComposeView(activity)

        init {
            scope.launch { recomposer.runRecomposeAndApplyChanges() }
            view.setParentCompositionContext(recomposer)
            view.setContent {
                AgentAppTheme(
                    AppearanceSettings(
                        themeMode = if (dark) AppearanceThemeMode.DARK else AppearanceThemeMode.LIGHT,
                        blurEnabled = false,
                    ),
                    applyInterfaceScale = false,
                ) {
                    CompositionLocalProvider(LocalSquircleEnabled provides false) { content() }
                }
            }
            activity.setContentView(view)
            repeat(45) {
                Snapshot.sendApplyNotifications()
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
                clock.sendFrame(SystemClock.uptimeMillis() * 1_000_000L)
                root().measureAndLayoutForTest()
            }
        }

        private fun findRoot(view: View): ViewRootForTest? {
            if (view is ViewRootForTest) return view
            if (view is ViewGroup) for (index in 0 until view.childCount) {
                findRoot(view.getChildAt(index))?.let { return it }
            }
            return null
        }

        private fun root(): ViewRootForTest = findRoot(activity.window.decorView) ?: error("Missing Compose root")
        private fun nodes(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::nodes)
        private fun allNodes() = nodes(root().semanticsOwner.unmergedRootSemanticsNode)
        fun texts(): List<String> = allNodes().flatMap { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
        }
        fun descriptions(): List<String> = allNodes().flatMap { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }

        fun toggleActivityBucket() {
            val cell = allNodes().first { node ->
                node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any {
                    it.startsWith("2026-11-16") && it.endsWith("· 1 次运行")
                }
            }
            click(cell)
        }

        fun clickLabel(label: String) {
            val text = allNodes().first { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label }
            }
            click(generateSequence(text) { it.parent }.first { it.config.contains(SemanticsActions.OnClick) })
        }

        private fun click(cell: SemanticsNode) {
            assertTrue(cell.config[SemanticsActions.OnClick].action?.invoke() == true)
            repeat(8) {
                Snapshot.sendApplyNotifications()
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
                clock.sendFrame(SystemClock.uptimeMillis() * 1_000_000L)
                root().measureAndLayoutForTest()
            }
        }

        fun capture(name: String) {
            assertEquals("The evidence must use a 390dp phone width", 390, (view.width / activity.resources.displayMetrics.density).roundToInt())
            assertTrue(view.width > 0 && view.height > 0)
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            try {
                view.draw(Canvas(bitmap))
                val output = File("build/1603-visual/$name.png")
                output.parentFile!!.mkdirs()
                output.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                assertTrue("Native evidence PNG was not written", output.isFile && output.length() > 0L)
            } finally {
                bitmap.recycle()
            }
        }

        override fun close() {
            recomposer.cancel()
            scope.cancel()
            controller.pause().stop().destroy()
        }
    }
}
