package io.github.mangi.nexo.ui.screens.memory

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import io.github.mangi.nexo.storage.withTransaction
import io.github.mangi.nexo.agent.memory.MemoryReviewRepository
import io.github.mangi.nexo.agent.memory.MemoryWriteOrigin
import io.github.mangi.nexo.agent.skill.SkillRecipe
import io.github.mangi.nexo.agent.skill.SkillRecipeVersion
import io.github.mangi.nexo.R
import io.github.mangi.nexo.data.datastore.SettingsDataStore
import io.github.mangi.nexo.data.model.AppearanceGlassStyle
import io.github.mangi.nexo.data.model.AppearanceSettings
import io.github.mangi.nexo.data.model.AppearanceSkin
import io.github.mangi.nexo.data.model.AppearanceThemeMode
import io.github.mangi.nexo.data.repository.ProviderRepository
import io.github.mangi.nexo.data.repository.testProviderApiKeyCipher
import io.github.zhh_lgtm.nexo.memory.AgentMemoryScope
import io.github.mangi.nexo.fork.learning.*
import io.github.mangi.nexo.ui.app.AgentAppTheme
import io.github.mangi.nexo.ui.model.AgentMemoryUiState
import io.github.mangi.nexo.ui.screens.learning.LearningSettingsScreen
import java.io.File
import java.time.Duration
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.time.ZoneId
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.util.ReflectionHelpers
import top.yukonga.miuix.kmp.squircle.LocalSquircleEnabled

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class, qualifiers = "zh-rCN-w411dp-h896dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MemoryLearningPresentationTest {
    @Before fun isolatePresentationFixtures() = runBlocking(Dispatchers.IO) {
        val context = RuntimeEnvironment.getApplication()
        SettingsDataStore.init(context)
        ProviderRepository.init(context, testProviderApiKeyCipher())
        // Keep the singleton connection alive for repository.observe(), but isolate test rows.
        LearningDatabase.get(context).clearAllTables()
    }
    @Test fun memoryHomeOpensAllFourLayersEvenWhenEmpty() = runBlocking {
        panel("memory-layers") { AgentMemoryScreen(AgentMemoryUiState(isLoading = false), {}) }.use { p ->
            val layers = listOf("个人长期记忆", "项目记忆", "情景与事件", "工作与经验")
            p.await { p.texts().containsAll(layers + listOf("记忆", "记忆与知识库", "知识库")) }
            assertTrue(p.texts().none { it in listOf("记忆库", "文档", "策略") })
            p.capture("memory-workspace-home")

            layers.forEach { layer ->
                p.click(layer)
                p.await { "暂无$layer" in p.texts() }
                assertTrue("Wrong layer page: $layer", layer in p.texts())
                assertTrue("Other layer rows still shown: $layer", p.texts().none { it in layers && it != layer })
                p.memoryBack()
                p.await { p.texts().containsAll(layers + listOf("记忆", "记忆与知识库", "知识库")) }
            }
        }
    }

    @Test fun classicMemoryGearOpensActivityDetailAndSettingsPages() = runBlocking {
        verifyMemoryGearRoutes(AppearanceSkin.CLASSIC)
    }

    @Test fun clearMemoryGearOpensActivityDetailAndSettingsPages() = runBlocking {
        verifyMemoryGearRoutes(AppearanceSkin.LIQUID_GLASS)
    }

    private suspend fun verifyMemoryGearRoutes(skin: AppearanceSkin) {
        val context = RuntimeEnvironment.getApplication()
        // Match the calendar's local date, independent of the simulated Android clock.
        val today = LocalDate.now()
        val noon = today.atTime(12, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val repo = MemoryReviewRepository(LearningDatabase.get(context), clock = { noon })
        val topic = "周报交付格式"
        val body = "周报使用 Markdown，先列结论再列核对结果。"
        writeMemory(repo, topic, body)

        Panel(skin = skin) { AgentMemoryScreen(AgentMemoryUiState(isLoading = false), {}) }.use { p ->
            p.await { p.texts().containsAll(listOf("记忆与知识库", "记忆", "个人长期记忆")) }
            assertFalse("Activity rows must not be shown on Home", topic in p.texts())
            p.openMemoryMenu("记忆活动")
            p.assertMainPage("记忆活动", previousTitle = "记忆与知识库")
            p.await { p.texts().containsAll(listOf(topic, "写入")) }
            assertTrue("Missing the calendar's month navigation", "上个月" in p.descriptions())
            p.scrollUntil(topic, requireVisible = true)
            p.click(topic)

            p.assertMainPage("记忆详情", previousTitle = "记忆活动")
            p.await { p.visibleTextsInScrollerContaining(body).containsAll(listOf(topic, body)) }
            assertFalse("The activity calendar must not remain beneath the detail", "上个月" in p.descriptions())
            p.memoryBack()
            p.assertMainPage("记忆活动", previousTitle = "记忆详情")
            p.await { topic in p.texts() && "上个月" in p.descriptions() }
            p.memoryBack()
            p.assertMainPage("记忆与知识库", previousTitle = "记忆活动")
            p.await { p.texts().containsAll(listOf("记忆与知识库", "记忆", "个人长期记忆")) }

            p.openMemoryMenu("自动记忆与学习设置")
            p.assertMainPage("自动记忆与学习设置", previousTitle = "记忆与知识库")
            p.await { p.texts().containsAll(listOf("主动记忆提取", "Skill 自进化")) }
            p.memoryBack()
            p.assertMainPage("记忆与知识库", previousTitle = "自动记忆与学习设置")
            p.await { p.texts().containsAll(listOf("记忆与知识库", "记忆", "个人长期记忆")) }
        }
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h720dp-xhdpi")
    fun selfLearningUsesReadableLabelsOnNarrowDarkScreen() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        LearningRepository.get(context).propose(LearningProposalInput(LearningKind.PROCEDURE,
            "安装后核对无障碍状态", "安装应用后检查服务是否保持启用，再验证工具调用。", "安装后核对服务", "run:example"))
        panel("learning", dark = true) { LearningSettingsScreen(onBack = {}) }.use { p ->
            p.await { p.texts().contains("安装后核对无障碍状态") }
            assertFalse(p.texts().any { it.contains("pending ·") })
            p.capture("learning-narrow-dark")
            p.click(context.getString(R.string.settings_tab_learning_policy))
            p.scrollUntil("启用自学习（经验库）")
            p.await { p.texts().contains("启用自学习（经验库）") }
            p.capture("learning-settings-narrow-dark")
        }
    }

    @Test @Config(qualifiers = "zh-rCN-w411dp-h560dp-xhdpi")
    fun importPageStaysSeparateFromActiveMemory() = runBlocking {
        val repo = MemoryReviewRepository(LearningDatabase.get(RuntimeEnvironment.getApplication()))
        val topic = "常用交付格式"
        val body = "汇报使用 Markdown，先列结论再列核对结果。"
        writeMemory(repo, topic, body)
        panel("memory-import") { AgentMemoryScreen(AgentMemoryUiState(isLoading = false), {}) }.use { p ->
            p.click("个人长期记忆")
            p.await { "编辑笔记" in p.descriptions() }
            p.click("变更时间线")
            p.assertInlineNote(topic, body)
            p.clickDescription("导入笔记")
            p.assertMainPage("导入记忆", previousTitle = "个人长期记忆")
            p.await { "选择 Markdown 文件" in p.texts() }
            assertTrue(p.texts().none { it == topic || it == body })
            p.memoryBack()
            p.assertMainPage("个人长期记忆", previousTitle = "导入记忆")
            p.assertInlineNote(topic, body)
        }
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h720dp-xhdpi")
    fun memoryDetailShowsHistoryWithLargeTextOnNarrowScreen() = runBlocking {
        val repo = MemoryReviewRepository(LearningDatabase.get(RuntimeEnvironment.getApplication()))
        val topic = "回复语言"
        val previous = "以后请使用中文回答"
        val current = "以后请使用英文回答"
        val old = writeMemory(repo, topic, previous)
        writeMemory(repo, topic, current, expectedVersion = old.id)
        panel("memory-large", fontScale = 1.3f) { AgentMemoryScreen(AgentMemoryUiState(isLoading = false), {}) }.use { p ->
            p.click("个人长期记忆")
            p.await { current in p.texts() && "编辑笔记" in p.descriptions() }
            assertFalse("The old body must not appear in the Markdown reader", previous in p.texts())
            p.click("变更时间线")
            p.assertInlineNote(topic, current)
            p.await { p.texts().any { it.startsWith("修订版本 · ") } }
            p.clickDescription("历史与管理")
            p.assertMainPage("记忆详情", previousTitle = "个人长期记忆")
            p.await { "历史版本" in p.texts() }
            assertFalse("Previous revisions must start collapsed", previous in p.texts())
            p.scrollUntil("历史版本", requireVisible = true)
            p.click("历史版本")
            p.scrollUntil(previous, requireVisible = true)
            p.capture("memory-detail-narrow-large-font")
            p.click("收起历史版本")
            p.await { "历史版本" in p.texts() && previous !in p.texts() }
            p.memoryBack()
            p.assertMainPage("个人长期记忆", previousTitle = "记忆详情")
            p.assertInlineNote(topic, current)
            p.scrollUntil(previous, requireVisible = true)
            p.await { p.texts().any { it.startsWith("新增版本 · ") } }
        }
    }

    @Test fun layerOpensOnMarkdownAndSwipesToRecordedChanges() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        var now = System.currentTimeMillis() - 10_000
        val repo = MemoryReviewRepository(LearningDatabase.get(context), clock = { now++ })
        val titles = (1..9).map { "个人偏好第${it}项" }
        val bodies = (1..9).map { "每月第${it}天整理读书笔记。" }.toMutableList()
        val latestBody = listOf(
            "先为当天读过的章节写摘要。",
            "再补上出处和页码。",
            "记录有待核对的引文。",
            "最后保留完整的章节索引。",
        ).joinToString("\n")
        bodies[bodies.lastIndex] = latestBody
        titles.zip(bodies).forEach { (title, body) -> writeMemory(repo, title, body) }
        val projectTitle = "项目内的专属约定"
        val projectBody = "项目验收前核对构建产物。"
        val workingTitle = "会话中的暂存事项"
        val workingBody = "在本次会话记录待核对的附件。"
        val experienceTitle = "全局可复用经验"
        val experienceBody = "复用前先验证输入约束。"
        writeMemory(repo, projectTitle, projectBody, scope = AgentMemoryScope.project("presentation"), layer = "project")
        writeMemory(repo, workingTitle, workingBody, scope = AgentMemoryScope.conversation("presentation"), layer = "working")
        writeMemory(repo, experienceTitle, experienceBody, layer = "experience")
        val otherLayers = listOf(projectTitle, projectBody, workingTitle, workingBody, experienceTitle, experienceBody)

        panel("memory-layer") { AgentMemoryScreen(AgentMemoryUiState(isLoading = false), {}) }.use { p ->
            p.click("个人长期记忆")
            p.assertMarkdownReader(titles.last(), latestBody)
            p.assertMainPage("个人长期记忆", previousTitle = "记忆与知识库")
            assertTrue("Other layers leaked into the Markdown reader", p.texts().none { it in otherLayers })
            p.clickDescription("编辑笔记")
            p.await { p.hasSetTextAction() && "Markdown 正文" in p.texts() }
            p.click("取消")
            p.assertMarkdownReader(titles.last(), latestBody)

            // Swipe the reader itself, not the tabs or the scope-filter row.
            p.swipeReaderLeft(latestBody)
            p.assertInlineNote(titles.last(), latestBody)
            p.assertMainPage("个人长期记忆", previousTitle = "记忆详情")
            assertTrue("Other layers leaked into the timeline", p.texts().none { it in otherLayers })
            p.scrollUntil(bodies.first(), requireVisible = true)
            p.assertInlineNote(titles.first(), bodies.first())

            p.click("Markdown")
            p.assertMarkdownReader(titles.last(), latestBody)
            p.memoryBack()
            p.assertMemoryHome()
        }
    }

    @Test fun allProjectAndExperienceNotesIncludeRowsOlderThanTheRecentFeed() = runBlocking {
        val db = LearningDatabase.get(RuntimeEnvironment.getApplication())
        val now = System.currentTimeMillis()
        val repo = MemoryReviewRepository(db, clock = { now - 2_000 })
        val projectTitle = "旧项目约定"
        val projectBody = "按归档目录核对材料。"
        val experienceTitle = "旧复用经验"
        val experienceBody = "先验证样例，再整理共通步骤。"
        val project = writeMemory(repo, projectTitle, projectBody, scope = AgentMemoryScope.project("old"), layer = "project")
        writeMemory(repo, experienceTitle, experienceBody, scope = AgentMemoryScope.project("old"), layer = "experience")
        val expiredTitle = "已过期的项目便签"
        val archivedTitle = "已归档的事项"
        // Fill the recent feed without adding 1,000 active cards to either layer.
        db.withTransaction {
            val dao = db.memoryDao()
            dao.insert(project.copy(id = "expired-project", topic = expiredTitle, expiresAt = now - 1))
            repeat(1_000) { index ->
                dao.insert(project.copy(id = "archive-$index", topic = archivedTitle, status = "archived", updatedAt = now))
            }
        }

        panel("memory-complete-layers") { AgentMemoryScreen(AgentMemoryUiState(isLoading = false), {}) }.use { p ->
            p.click("项目记忆")
            p.assertMarkdownReader(projectTitle, projectBody)
            assertTrue("The project reader must exclude inactive entries and experience notes",
                p.texts().none { it in listOf(expiredTitle, archivedTitle, experienceTitle) })
            p.memoryBack()
            p.click("工作与经验")
            p.assertMarkdownReader(experienceTitle, experienceBody)
            assertTrue("Project notes must not leak into experience", projectTitle !in p.texts())
            p.click("变更时间线")
            p.assertInlineNote(experienceTitle, experienceBody)
        }
    }

    @Test fun activitySelectsADayImmediatelyAndKeepsASelectionWhenPagingMonths() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val today = LocalDate.now()
        val month = YearMonth.from(today)
        val otherDay = month.atDay(if (today.dayOfMonth == 1) 2 else 1)
        val repo = MemoryReviewRepository(LearningDatabase.get(context), clock = {
            today.atTime(12, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        })
        val topic = "当日偏好样例"
        writeMemory(repo, topic, "阅读时先看摘要。")
        val dayFormat = DateTimeFormatter.ofPattern("uuuu年M月d日")
        panel("memory-activity-date") { AgentMemoryScreen(AgentMemoryUiState(isLoading = false), {}) }.use { p ->
            p.openMemoryMenu("记忆活动")
            p.await { topic in p.texts() }
            p.clickDescription("${otherDay.format(dayFormat)}，0 条活动")
            p.await { "${otherDay.format(dayFormat)} · 0 条活动" in p.texts() && "当天没有记忆活动" in p.texts() }
            assertFalse(topic in p.texts())
            p.clickDescription("上个月")
            val previous = month.minusMonths(1).atDay(otherDay.dayOfMonth)
            p.await { "${previous.format(dayFormat)} · 0 条活动" in p.texts() }
        }
    }

    @Test fun activityDateClampsToTheLastDayOfShorterMonths() {
        assertEquals(LocalDate.of(2024, 2, 29), memoryActivityDateInMonth(LocalDate.of(2024, 1, 31), YearMonth.of(2024, 2)))
        assertEquals(LocalDate.of(2025, 2, 28), memoryActivityDateInMonth(LocalDate.of(2025, 1, 31), YearMonth.of(2025, 2)))
    }

    @Test fun clearThemeShowsNotebookAndSkillVersionHistory() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val db = LearningDatabase.get(context)
        val topic = "周报交付格式"
        val body = "周报使用 Markdown，先列结论再列核对结果。"
        writeMemory(MemoryReviewRepository(db), topic, body)
        val recipe = SkillRecipe("presentation-review", "global", "项目文档验收", "核对变更后的项目文档", "逐条核对标题与输出。",
            "read_file", state = "active", version = 2, updatedAt = System.currentTimeMillis())
        db.skillEvolutionDao().save(recipe)
        db.skillEvolutionDao().version(SkillRecipeVersion(recipe.id, 1, recipe.title, recipe.description,
            "检查输出是否齐全。", recipe.tools, recipe.updatedAt - 1))
        db.skillEvolutionDao().version(SkillRecipeVersion(recipe.id, 2, recipe.title, recipe.description,
            recipe.body, recipe.tools, recipe.updatedAt))
        Panel(skin = AppearanceSkin.LIQUID_GLASS) { AgentMemoryScreen(AgentMemoryUiState(isLoading = false), {}) }.use { p ->
            p.await { p.texts().containsAll(listOf("记忆与知识库", "记忆", "个人长期记忆")) }
            p.capture("memory-workspace-clear")
            p.click("个人长期记忆")
            p.assertMarkdownReader(topic, body)
            p.assertMainPage("个人长期记忆", previousTitle = "记忆与知识库")
            p.capture("memory-notebook-clear")
            p.swipeReaderLeft(body)
            p.assertInlineNote(topic, body)
            p.assertMainPage("个人长期记忆", previousTitle = "记忆详情")
            p.capture("memory-note-cards-clear")
            p.memoryBack()
            p.assertMemoryHome()
            p.scrollUntil("Skill 进化与版本")
            assertTrue("Skill evolution entry should be accessible from Memory Home", "Skill 进化与版本" in p.texts())
        }
        Panel(skin = AppearanceSkin.LIQUID_GLASS) {
            io.github.mangi.nexo.ui.screens.skills.MemorySkillEvolutionScreen(onBack = {})
        }.use { p ->
            p.await { recipe.title in p.texts() }
            p.capture("memory-skill-list-clear")
            p.click(recipe.title)
            p.assertMainPage("Skill 详情", previousTitle = "Skill 进化与版本")
            p.await { "版本记录" in p.texts() && "v1" in p.texts() }
            p.capture("memory-skill-detail-clear")
            p.click("v1")
            p.await { "版本 v1" in p.texts() && "检查输出是否齐全。" in p.texts() }
        }
    }

    @Test fun coalaWorkspaceLayerClassifierSeparatesAllFourCognitiveTiers() {
        fun entry(scope: String, layer: String, domain: String = "", tier: String = "") =
            io.github.mangi.nexo.agent.memory.MemoryEntry(
                id = "e1", scope = scope, layer = layer, topic = "主题", content = "正文内容",
                evidence = "用户原话", source = "fixture", fingerprint = "fp",
                status = "active", createdAt = 1L, updatedAt = 1L, tier = tier, domain = domain,
            )
        assertEquals(MemoryWorkspaceLayer.Personal, entry("global", "core", domain = "user", tier = "l0_core").workspaceLayer())
        assertEquals(MemoryWorkspaceLayer.Personal, entry("global", "long_term", domain = "knowledge").workspaceLayer())
        assertEquals(MemoryWorkspaceLayer.Episodic, entry("global", "episodic", domain = "event", tier = "l3_event").workspaceLayer())
        assertEquals(MemoryWorkspaceLayer.Episodic, entry("global", "other", tier = "l3_event").workspaceLayer())
        assertEquals(MemoryWorkspaceLayer.Project, entry("project:nexo", "project", domain = "project").workspaceLayer())
        assertEquals(MemoryWorkspaceLayer.Project, entry("global", "project", domain = "project").workspaceLayer())
        assertEquals(MemoryWorkspaceLayer.Working, entry("conversation:c1", "working", tier = "l3_event").workspaceLayer())
        assertEquals(MemoryWorkspaceLayer.Working, entry("project:nexo", "experience", domain = "experience").workspaceLayer())
    }

    private suspend fun writeMemory(
        repo: MemoryReviewRepository,
        topic: String,
        body: String,
        expectedVersion: String? = null,
        scope: AgentMemoryScope = AgentMemoryScope.GLOBAL,
        layer: String = "core",
    ) = requireNotNull(repo.writeActive(scope, layer, topic, body, body, "conversation:presentation-fixture",
        MemoryWriteOrigin.USER, expectedVersion = expectedVersion))

    private fun Panel.assertMemoryHome() {
        assertMainPage("记忆与知识库", previousTitle = "变更时间线")
        assertTrue("Back must return to the workspace layer menu", texts().containsAll(listOf("记忆", "个人长期记忆")))
        assertFalse("The Markdown tab must not remain on Home", "Markdown" in texts())
    }

    private fun Panel.assertMarkdownReader(topic: String, body: String) {
        await {
            visibleTextsInScrollerContaining(body).containsAll(listOf(topic, body)) &&
                descriptions().containsAll(listOf("编辑笔记", "导出 Markdown")) &&
                "历史与管理" !in visibleDescriptionsInScrollerContaining(body)
        }
        assertTrue("The reader and timeline must be tabs on the layer page", texts().containsAll(listOf("Markdown", "变更时间线")))
    }

    private fun Panel.assertInlineNote(topic: String, body: String) {
        await {
            visibleTextsInScrollerContaining(body).containsAll(listOf(topic, body)) &&
                visibleDescriptionsInScrollerContaining(body).containsAll(listOf("编辑记忆", "历史与管理")) &&
                "编辑笔记" !in descriptions()
        }
        assertTextNotTruncated(body)
    }

    private fun Panel.openMemoryMenu(item: String) {
        await { "记忆设置与管理" in descriptions() }
        clickDescription("记忆设置与管理")
        await { texts().containsAll(listOf("记忆活动", "自动记忆与学习设置")) }
        assertTrue("Review entries must not appear in the gear menu", texts().none { it in listOf("待确认记忆", "全部记忆") })
        click(item)
    }

    private fun Panel.memoryBack() = clickDescription(RuntimeEnvironment.getApplication().getString(R.string.action_back))

    private fun panel(name: String, dark: Boolean = false, fontScale: Float = 1f, content: @Composable () -> Unit): Panel = Panel(dark, fontScale, content = content)
    internal class Panel(dark: Boolean = false, fontScale: Float = 1f, skin: AppearanceSkin = AppearanceSkin.CLASSIC, content: @Composable () -> Unit) : AutoCloseable {
        private val activityController = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        private val activity = activityController.get()
        private val clock = BroadcastFrameClock()
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + clock)
        private val recomposer = Recomposer(scope.coroutineContext)
        init {
            scope.launch { recomposer.runRecomposeAndApplyChanges() }
            val view = ComposeView(activity)
            view.setParentCompositionContext(recomposer)
            view.setContent {
                AgentAppTheme(AppearanceSettings(skin = skin, themeMode = if (dark) AppearanceThemeMode.DARK else AppearanceThemeMode.LIGHT,
                    glassStyle = AppearanceGlassStyle.CLEAR, blurEnabled = false), applyInterfaceScale = false) {
                    CompositionLocalProvider(LocalSquircleEnabled provides false,
                        LocalDensity provides Density(LocalDensity.current.density, fontScale)) { content() }
                }
            }
            activity.setContentView(view)
            advance()
        }
        private fun advance(frames: Int = 30) { repeat(frames) {
            Snapshot.sendApplyNotifications()
            shadowOf(android.os.Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
            clock.sendFrame(SystemClock.uptimeMillis() * 1_000_000L)
            roots().forEach { it.measureAndLayoutForTest() }
        } }
        fun await(predicate: () -> Boolean) {
            repeat(240) { if (predicate()) return; advance(1); Thread.sleep(2) }
            assertTrue("Missing UI content: ${texts()}", predicate())
        }
        private fun root(): ViewRootForTest = findRoot(activity.window.decorView) ?: error("Missing Compose root")
        private fun roots(): List<ViewRootForTest> {
            val global = ReflectionHelpers.callStaticMethod<Any>(Class.forName("android.view.WindowManagerGlobal"), "getInstance")
            val views = ReflectionHelpers.getField<List<View>>(global, "mViews")
            return (listOf(root()) + views.mapNotNull(::findRoot)).distinct()
        }
        private fun findRoot(view: View): ViewRootForTest? {
            if (view is ViewRootForTest) return view
            if (view is ViewGroup) for (i in 0 until view.childCount) findRoot(view.getChildAt(i))?.let { return it }
            return null
        }
        private fun nodes(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap { nodes(it) }
        private fun allNodes() = roots().flatMap { nodes(it.semanticsOwner.unmergedRootSemanticsNode) }
        fun texts(): List<String> = allNodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } }
        fun descriptions(): List<String> = allNodes().flatMap { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }
        fun assertMainPage(title: String, previousTitle: String) {
            val mainNodes = nodes(root().semanticsOwner.unmergedRootSemanticsNode)
            assertTrue("$title is not in the activity's main Compose root", mainNodes.any { node ->
                node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == title } == true
            })
            assertFalse("Previous page $previousTitle is still present under $title", previousTitle in texts())
            assertEquals("$title must not open a popup or dialog window", 1, roots().size)
        }
        fun click(text: String) {
            await { texts().contains(text) }
            val action = allNodes().asSequence().filter { node ->
                node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true
            }.firstNotNullOfOrNull { node ->
                generateSequence(node) { it.parent }.firstNotNullOfOrNull { it.config.getOrNull(SemanticsActions.OnClick)?.action }
            }
            assertTrue("No clickable control for: $text", action?.invoke() == true)
            advance()
        }
        fun scrollTabsUntil(text: String) {
            repeat(30) {
                if (allNodes().any { node ->
                        node.boundsInRoot.width > 0 && node.boundsInRoot.height > 0 &&
                            node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true
                    }) return
                val action = allNodes().asReversed().firstNotNullOfOrNull {
                    if (it.config.getOrNull(SemanticsProperties.HorizontalScrollAxisRange) == null) null
                    else it.config.getOrNull(SemanticsActions.ScrollBy)?.action
                } ?: error("Missing horizontal tab strip; visible text: ${texts()}")
                action(110f, 0f)
                advance()
            }
            error("Tab not reachable: $text; visible text: ${texts()}")
        }
        fun clickDescription(description: String) {
            var node: SemanticsNode? = allNodes().first {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.any { item -> item == description } == true
            }
            while (node != null && node.config.getOrNull(SemanticsActions.OnClick) == null) node = node.parent
            assertTrue(node?.config?.getOrNull(SemanticsActions.OnClick)?.action?.invoke() == true)
            advance()
        }
        fun back() {
            activity.onBackPressedDispatcher.onBackPressed()
            advance()
        }
        fun editableTexts(): List<String> = allNodes().mapNotNull {
            it.config.getOrNull(SemanticsProperties.EditableText)?.text
        }
        fun editFirstTextField(value: String) {
            val action = allNodes().firstNotNullOfOrNull { it.config.getOrNull(SemanticsActions.SetText)?.action }
                ?: error("Missing text field")
            assertTrue(action(androidx.compose.ui.text.AnnotatedString(value)))
            advance()
        }
        fun scrollUntil(text: String, requireVisible: Boolean = false) {
            fun targetPresent() = allNodes().any { node ->
                (!requireVisible || (node.boundsInRoot.width > 0 && node.boundsInRoot.height > 0)) &&
                    node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true
            }
            repeat(30) {
                if (targetPresent()) return
                val action = verticalScrollNode().config.getOrNull(SemanticsActions.ScrollBy)?.action
                    ?: error("Missing vertical scroll action")
                action(0f, 500f)
                advance()
            }
            assertTrue("Missing scroll target: $text", targetPresent())
        }
        private fun verticalScrollNode(): SemanticsNode = allNodes().firstOrNull {
            it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) != null &&
                it.config.getOrNull(SemanticsActions.ScrollBy)?.action != null
        } ?: error("Missing vertical scroll container; visible text: ${texts()}")
        fun verticalScrollPosition(): Float = verticalScrollNode().config[SemanticsProperties.VerticalScrollAxisRange].value()
        fun hasSetTextAction(): Boolean = allNodes().any { it.config.getOrNull(SemanticsActions.SetText) != null }
        fun visibleTextsInScrollerContaining(text: String): List<String> = visibleScrollerNodesContaining(text)
            .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { item -> item.text } }

        fun visibleDescriptionsInScrollerContaining(text: String): List<String> = visibleScrollerNodesContaining(text)
            .flatMap { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }

        private fun visibleScrollerNodesContaining(text: String): List<SemanticsNode> {
            val scroller = allNodes().asSequence()
                .filter { hasVisibleBounds(it) && hasText(it, text) }
                .mapNotNull { marker -> generateSequence(marker) { it.parent }.firstOrNull {
                    it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) != null
                } }
                .firstOrNull { node ->
                    // A pager can retain both pages in the semantics tree after a transition.
                    // Only inspect the list whose horizontal center is inside the pager viewport.
                    val bounds = horizontalScrollerContaining(node)?.boundsInRoot
                    val centerX = node.positionInRoot.x + node.size.width / 2f
                    bounds == null || (centerX >= bounds.left && centerX < bounds.right)
                } ?: return emptyList()
            return nodes(scroller).filter(::hasVisibleBounds)
        }
        private fun hasVisibleBounds(node: SemanticsNode): Boolean =
            node.boundsInRoot.width > 0 && node.boundsInRoot.height > 0

        private fun hasText(node: SemanticsNode, text: String): Boolean =
            node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true

        private fun horizontalScrollerContaining(node: SemanticsNode): SemanticsNode? =
            generateSequence(node) { it.parent }.firstOrNull {
                it.config.getOrNull(SemanticsProperties.HorizontalScrollAxisRange) != null
            }

        fun assertTextNotTruncated(text: String) {
            val marker = visibleScrollerNodesContaining(text).firstOrNull { hasText(it, text) }
                ?: error("Missing visible note body: $text")
            val layouts = mutableListOf<TextLayoutResult>()
            val getLayout = marker.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action
            assertTrue("Missing layout for note body: $text", getLayout?.invoke(layouts) == true && layouts.isNotEmpty())
            assertTrue("Note body is truncated: $text", layouts.none { it.didOverflowHeight })
        }
        fun swipeReaderLeft(body: String) {
            val marker = visibleScrollerNodesContaining(body).firstOrNull { hasText(it, body) }
                ?: error("Missing visible reader body: $body")
            val pager = horizontalScrollerContaining(marker) ?: error("Reader has no horizontal pager")
            val bounds = pager.boundsInRoot
            val view = root().view
            val downTime = SystemClock.uptimeMillis()
            fun send(action: Int, fraction: Float) {
                val x = bounds.left + bounds.width * fraction
                val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, x, bounds.center.y, 0)
                try {
                    view.dispatchTouchEvent(event)
                } finally {
                    event.recycle()
                }
                shadowOf(android.os.Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
            }
            send(MotionEvent.ACTION_DOWN, 0.84f)
            repeat(10) { index -> send(MotionEvent.ACTION_MOVE, 0.84f - 0.068f * (index + 1)) }
            send(MotionEvent.ACTION_UP, 0.16f)
            advance()
        }
        fun capture(name: String) {
            val view = roots().last().view
            assertTrue(view.width > 0 && view.height > 0)
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap))
            val file = File("build/reports/memory-learning-ui/$name.png")
            file.parentFile!!.mkdirs()
            file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
        override fun close() { recomposer.cancel(); scope.cancel(); activityController.pause().stop().destroy() }
    }
}
