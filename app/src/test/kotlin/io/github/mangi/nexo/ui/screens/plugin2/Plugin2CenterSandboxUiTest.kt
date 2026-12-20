package io.github.mangi.nexo.ui.screens.plugin2

import io.github.mangi.nexo.agent.plugin2.Plugin2ForgePromptBuilder
import android.app.Application
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Analytics
import androidx.compose.material.icons.rounded.Engineering
import androidx.compose.material.icons.rounded.Map
import androidx.compose.material.icons.rounded.PhotoCamera
import io.github.mangi.nexo.agent.plugin2.Plugin2LiveSpaceInfo
import io.github.mangi.nexo.agent.plugin2.Plugin2ManifestParser
import io.github.mangi.nexo.agent.plugin2.Plugin2Record
import io.github.mangi.nexo.agent.plugin2.ResidentDaemonState
import io.github.mangi.nexo.agent.plugin2.ResidentStatus
import io.github.zhh_lgtm.nexo.kernel.api.PluginTrustTier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class Plugin2CenterSandboxUiTest {
    @Test
    fun trustTierLabelDistinguishesPersonalAndThirdParty() {
        assertEquals("个人可信", plugin2TrustTierLabel(PluginTrustTier.PERSONAL_TRUSTED))
        assertEquals("第三方导入", plugin2TrustTierLabel(PluginTrustTier.THIRD_PARTY_IMPORTED))
    }

    @Test
    fun runtimeIsolationBadgeReflectsQuickJsPythonNodeAndMiniApp() {
        val quickJsManifest = Plugin2ManifestParser.parse(
            """{"manifestVersion":1,"id":"dev.qjs_tool","name":"QJS","version":"1.0.0",
               "runtime":{"type":"quickjs","entry":"index.js"},
               "contributes":{"tools":[{"id":"ping","title":"Ping","description":"Ping","handler":"ping","inputSchema":"{}"}]}}""",
        )
        val pyManifest = Plugin2ManifestParser.parse(
            """{"manifestVersion":1,"id":"dev.py_tool","name":"Py","version":"1.0.0",
               "runtime":{"type":"python","entry":"main.py"},
               "contributes":{"tools":[{"id":"run","title":"Run","description":"Run","handler":"run","inputSchema":"{}"}]}}""",
        )
        val nodeManifest = Plugin2ManifestParser.parse(
            """{"manifestVersion":1,"id":"dev.node_tool","name":"Node","version":"1.0.0",
               "runtime":{"type":"javascript","entry":"main.js"},
               "contributes":{"tools":[{"id":"run","title":"Run","description":"Run","handler":"run","inputSchema":"{}"}]}}""",
        )

        fun recordOf(manifest: io.github.mangi.nexo.agent.plugin2.Plugin2Manifest) = Plugin2Record(
            id = manifest.id,
            version = manifest.version,
            enabled = true,
            approved = true,
            sourceKind = "dev",
            sourcePath = "dev",
            installDir = "install",
            installedAt = 0L,
            updatedAt = 0L,
            manifest = manifest,
        )

        assertEquals("QuickJS 沙箱", plugin2RuntimeIsolationBadge(recordOf(quickJsManifest)))
        assertTrue(plugin2RuntimeIsolationBadge(recordOf(pyManifest)).contains("/nexo-plugin-data"))
        assertTrue(plugin2RuntimeIsolationBadge(recordOf(pyManifest)).contains("Python"))
        assertTrue(plugin2RuntimeIsolationBadge(recordOf(nodeManifest)).contains("/nexo-plugin-data"))
        assertTrue(plugin2RuntimeIsolationBadge(recordOf(nodeManifest)).contains("Node"))
    }

    @Test
    fun forgePromptBuilderEncodesRequestedModeAndRequirement() {
        val miniAppPrompt = Plugin2ForgePromptBuilder.buildPrompt("账单看板", forgeMode = 1)
        assertTrue(miniAppPrompt.contains("template=\"mini-app\""))
        assertTrue(miniAppPrompt.contains("账单看板"))

        val toolPrompt = Plugin2ForgePromptBuilder.buildPrompt("CSV 清洗工具", forgeMode = 2)
        assertTrue(toolPrompt.contains("template=\"tool-only\""))
        assertTrue(toolPrompt.contains("CSV 清洗工具"))

        val autoPrompt = Plugin2ForgePromptBuilder.buildPrompt("每日简报", forgeMode = 0)
        assertTrue(autoPrompt.contains("先判断需求"))
        assertTrue(autoPrompt.contains("每日简报"))
    }

    @Test
    fun launcherStatusShowsNeutralReadyWhenIdleAndGreenRunningOnlyWhenActive() {
        val manifest = Plugin2ManifestParser.parse(
            """{"manifestVersion":1,"id":"dev.map_studio","name":"Map Studio","version":"1.0.0","icon":"map",
               "appType":"mini_app","miniApp":{"entry":"pages/index.html","category":"地图工具","permissions":["storage"]},
               "contributes":{}}""",
        )
        val record = Plugin2Record(
            id = manifest.id,
            version = manifest.version,
            enabled = true,
            approved = true,
            sourceKind = "dev",
            sourcePath = "dev",
            installDir = "install",
            installedAt = 0L,
            updatedAt = 0L,
            manifest = manifest,
        )
        val idleStatus = resolveMiniAppStatusBadge(record, safeMode = false, liveSpace = null)
        assertEquals("就绪", idleStatus.label)
        assertEquals(MiniAppStatusKind.NEUTRAL, idleStatus.kind)

        val runningLive = Plugin2LiveSpaceInfo(
            isResident = true,
            residentStatus = ResidentStatus(record.id, ResidentDaemonState.RUNNING, pid = 42L),
            watcherCount = 0,
            latestWatcherSummary = "",
            latestWatcherRunAt = 0L,
            requiredLinuxProfiles = emptyList(),
            missingLinuxProfiles = emptyList(),
        )
        val activeStatus = resolveMiniAppStatusBadge(record, safeMode = false, liveSpace = runningLive)
        assertEquals("运行中", activeStatus.label)
        assertEquals(MiniAppStatusKind.RUNNING, activeStatus.kind)

        assertEquals("安全模式挂起", resolveMiniAppStatusBadge(record, safeMode = true).label)
        assertEquals("待授权", resolveMiniAppStatusBadge(record.copy(approved = false), safeMode = false).label)
        assertEquals("已停用", resolveMiniAppStatusBadge(record.copy(enabled = false), safeMode = false).label)
        assertEquals("已熔断", resolveMiniAppStatusBadge(record.copy(trippedReason = "err"), safeMode = false).label)

        assertEquals(Icons.Rounded.Map, resolveMiniAppSemanticIcon(record))
        assertEquals(Icons.Rounded.Engineering, resolveMiniAppSemanticIcon(record.copy(manifest = manifest.copy(icon = "engineering"))))
        assertEquals(Icons.Rounded.Analytics, resolveMiniAppSemanticIcon(record.copy(manifest = manifest.copy(icon = "analytics"))))
        assertEquals(Icons.Rounded.PhotoCamera, resolveMiniAppSemanticIcon(record.copy(manifest = manifest.copy(icon = "camera"))))
    }
}
