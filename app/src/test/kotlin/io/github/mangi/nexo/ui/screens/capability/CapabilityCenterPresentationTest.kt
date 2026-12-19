package io.github.mangi.nexo.ui.screens.capability

import io.github.mangi.nexo.storage.NexoMetricsDatabase
import android.app.Application
import android.content.ComponentName
import io.github.mangi.nexo.agent.runtime.AgentRunMetricsStore
import io.github.mangi.nexo.agent.skill.SkillRuntime
import io.github.mangi.nexo.data.datastore.SettingsDataStore
import io.github.mangi.nexo.data.model.AppearanceSkin
import io.github.mangi.nexo.data.repository.ProviderRepository
import io.github.mangi.nexo.data.repository.McpServerRepository
import io.github.mangi.nexo.fork.a2a.A2ADatabase
import io.github.mangi.nexo.ui.screens.memory.MemoryLearningPresentationTest.Panel
import java.io.File
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class, qualifiers = "zh-rCN-w411dp-h896dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CapabilityCenterPresentationTest {
    @Before fun setup() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).declareComponentUnbindable(ComponentName(app, "androidx.room.MultiInstanceInvalidationService"))
        SkillRuntime.resetForTests()
        SettingsDataStore.init(app)
        McpServerRepository.init(app)
        ProviderRepository.init(app)
    }

    @After fun teardown() {
        AgentRunMetricsStore.flush()
        NexoMetricsDatabase.closeForTests()
        A2ADatabase.closeForTests()
    }

    @Test fun classicHasOneOwnerForEachCapability() = checkNavigation(AppearanceSkin.CLASSIC)

    @Test fun clearLiquidGlassKeepsTheSameNavigation() = checkNavigation(AppearanceSkin.LIQUID_GLASS)

    @Test fun installedSkillSwitchPersistsWithoutOpeningDetail() {
        val app = RuntimeEnvironment.getApplication()
        val id = "ability-toggle-fixture"
        val skillName = "A Toggle Fixture"
        val description = "A fixture for the installed Skill switch."
        val skillDir = File(SkillRuntime.skillsRoot(app), id).apply { mkdirs() }
        File(skillDir, "SKILL.md").writeText("---\nname: $id\nnexo-display-name: $skillName\ndescription: $description\n---\nFixture body.")
        fun isEnabled(): Boolean = SkillRuntime.createIndexService(app).listSkillsForManagement(forceRefresh = true)
            .single { it.id == id }.enabled
        SkillRuntime.createIndexService(app).setSkillEnabled(id, true)

        Panel(skin = AppearanceSkin.CLASSIC) {
            CapabilityCenterScreen(
                onBack = {}, onOpenSkills = {}, onOpenMcp = {}, onOpenMcpCatalog = {},
                onOpenApiConnectors = {}, onOpenA2A = {}, onOpenTools = {},
                onOpenLinux = {}, onOpenPermissions = {}, onOpenLocalModels = {},
            )
        }.use { panel ->
            val toggle = "启用 Skill：$skillName"
            panel.await { toggle in panel.descriptions() && description in panel.texts() }
            assertTrue("来源：本地 · 来源未记录" in panel.descriptions())
            panel.clickDescription(toggle)
            panel.await { !isEnabled() }
            assertTrue("Skill" in panel.texts())
            assertTrue("发现 Skill" in panel.texts())
            assertFalse("启用 Skill" in panel.texts())
        }
    }

    private fun checkNavigation(skin: AppearanceSkin) {
        var openedRest = 0
        var openedTools = 0
        var closed = 0
        Panel(skin = skin) {
            CapabilityCenterScreen(
                onBack = { closed++ }, onOpenSkills = {}, onOpenMcp = {}, onOpenMcpCatalog = {},
                onOpenApiConnectors = { openedRest++ }, onOpenA2A = {}, onOpenTools = { openedTools++ },
                onOpenLinux = {}, onOpenPermissions = {}, onOpenLocalModels = {},
            )
        }.use { panel ->
            fun back() = panel.clickDescription(panel.descriptions().first { it == "返回" || it == "Back" })
            fun tab(name: String) { panel.scrollTabsUntil(name); panel.click(name) }
            panel.await { "Skill" in panel.texts() && "Skill 管理" in panel.descriptions() }
            assertFalse(panel.texts().any { it in listOf("能力仪表盘", "接入管理", "内置工具") })
            panel.capture("capability-${skin.persistedValue}-skills")
            panel.clickDescription("Skill 管理")
            panel.await { "能力诊断" in panel.texts() }
            assertFalse("内置工具" in panel.texts())
            assertFalse("Linux 能力包" in panel.texts())
            panel.click("能力诊断")
            assertEquals(0, openedTools)
            back()
            panel.await { "Skill" in panel.texts() && "Skill 管理" in panel.descriptions() }
            tab("MCP")
            panel.click("添加")
            panel.await { "添加连接" in panel.texts() && panel.texts().any { it.contains("185 项") } && "Supabase" in panel.texts() }
            panel.scrollUntil("Notion", requireVisible = true)
            assertFalse("连接中心" in panel.texts())
            back()
            tab("连接")
            panel.await { "邮箱与网盘" in panel.texts() && "REST API / OpenAPI" in panel.texts() && "A2A Agent" in panel.texts() }
            assertFalse(panel.texts().any { it == "MCP 服务" || it == "接入 MCP" || it == "DSH 主机" })
            panel.click("REST API / OpenAPI")
            assertEquals(1, openedRest)
            panel.clickDescription("连接诊断")
            panel.await { "连接诊断" in panel.texts() }
            back()
            tab("插件")
            panel.await { "导入 .nexusapp / .zip" in panel.descriptions() }
            assertFalse("Embedded plugin tab must not stack nested sub-tab bar", panel.texts().any { it.startsWith("我的应用 (") })
            assertFalse(panel.texts().any { it == "制作流程插件" || it == "创建插件" })
            assertEquals(0, closed)
        }
    }
}
