package io.github.mangi.nexo.application.backup

import android.content.ComponentName
import android.content.Context
import io.github.mangi.nexo.agent.connector.ConnectorConfigStore
import io.github.mangi.nexo.agent.connector.SavedConnectorConfig
import io.github.mangi.nexo.data.datastore.SettingsDataStore
import io.github.mangi.nexo.data.repository.McpSecretStore
import io.github.mangi.nexo.data.repository.NexoBackupSummary
import io.github.mangi.nexo.data.repository.ProviderRepository
import io.github.mangi.nexo.data.repository.testProviderApiKeyCipher
import io.github.mangi.nexo.fork.a2a.A2ADatabase
import io.github.mangi.nexo.fork.tasks.TaskTestApplication
import io.github.mangi.nexo.storage.DatabaseRegistry
import io.github.mangi.nexo.ui.screens.backup.DataBackupScreen
import io.github.mangi.nexo.ui.screens.backup.formatBackupExportResult
import io.github.mangi.nexo.ui.screens.backup.formatBackupImportResult
import io.github.mangi.nexo.ui.screens.backup.formatBackupInspectMetrics
import io.github.mangi.nexo.ui.screens.memory.MemoryLearningPresentationTest
import io.github.zhh_lgtm.nexo.kernel.api.BackupModuleId
import io.github.zhh_lgtm.nexo.kernel.api.BackupModuleScanItem
import io.github.zhh_lgtm.nexo.kernel.api.BackupScanReport
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = TaskTestApplication::class, qualifiers = "zh-rCN-w411dp-h896dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class SwitchPhoneBackupScannerDetailsTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        Shadows.shadowOf(context).declareComponentUnbindable(
            ComponentName(context, "androidx.room.MultiInstanceInvalidationService"),
        )
        DatabaseRegistry.deleteAllForTests(context)
        SettingsDataStore.init(context)
        ProviderRepository.init(context, testProviderApiKeyCipher())
        context.getSharedPreferences(SwitchPhoneModuleLayout.A2A_SECRETS_PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences(McpSecretStore.PREFERENCES_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences(McpSecretStore.PROTECTED_PREFERENCES_NAME, Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After
    fun tearDown() {
        A2ADatabase.closeForTests()
        DatabaseRegistry.closeAllForTests(context)
    }

    @Test
    fun skillsAndMcpModuleCountsConnectorsMailCloudDriveAndMcpOAuth() = runBlocking {
        assertEquals("Skill、MCP 与外部连接", BackupModuleId.SKILLS_AND_MCP.title)
        assertTrue(BackupModuleId.SKILLS_AND_MCP.summary.contains("邮箱"))
        assertTrue(BackupModuleId.SKILLS_AND_MCP.summary.contains("115/123"))
        assertTrue(BackupModuleId.SKILLS_AND_MCP.summary.contains("OAuth"))

        ConnectorConfigStore(context).save(
            SavedConnectorConfig(
                id = "conn-1",
                name = "Internal REST",
                protocol = "rest",
                endpoint = "https://example.invalid/api",
            ),
        )
        context.getSharedPreferences(SwitchPhoneModuleLayout.A2A_SECRETS_PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString("nexo-mail.qq_mail", "enc-qq")
            .putString("eta-mail.qq_mail", "legacy-qq")
            .putString("nexo-mail.outlook_mail", "enc-outlook")
            .putString("nexo-drive.115", "enc-115")
            .putString("nexo-drive.123", "enc-123")
            .commit()
        context.getSharedPreferences(McpSecretStore.PROTECTED_PREFERENCES_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString("oauth_binding_srv-1", "{}")
            .commit()

        assertEquals(2, SwitchPhoneBackupScanner.countMailAccounts(context))
        assertEquals(2, SwitchPhoneBackupScanner.countCloudDriveGrants(context))
        assertEquals(1, SwitchPhoneBackupScanner.countMcpOAuthCredentials(context))

        val report = SwitchPhoneBackupScanner.scan(context)
        val item = requireNotNull(report.module(BackupModuleId.SKILLS_AND_MCP))
        assertTrue(item.hasSecrets)
        assertTrue("Expected connector count in '${item.detail}'", item.detail.contains("1 个连接器"))
        assertTrue("Expected mail count in '${item.detail}'", item.detail.contains("2 个邮箱"))
        assertTrue("Expected cloud drive count in '${item.detail}'", item.detail.contains("2 个 115/123 网盘"))
        assertTrue("Expected MCP OAuth count in '${item.detail}'", item.detail.contains("1 项 MCP OAuth"))
    }

    @Test
    fun backupSummaryFormattersExposePluginAndExternalConnectorCounts() {
        val summary = NexoBackupSummary(
            providerCount = 2,
            modelCount = 5,
            conversationCount = 4,
            messageCount = 28,
            memoryBytes = 512,
            selectedModules = setOf(
                BackupModuleId.CONVERSATIONS_AND_BRANCHES,
                BackupModuleId.NEXO_PLUGINS,
                BackupModuleId.SKILLS_AND_MCP,
            ),
            moduleItemCounts = mapOf(
                BackupModuleId.NEXO_PLUGINS to 3,
                BackupModuleId.SKILLS_AND_MCP to 7,
            ),
        )
        val scan = BackupScanReport(
            modules = listOf(
                BackupModuleScanItem(
                    id = BackupModuleId.SKILLS_AND_MCP,
                    itemCount = 7,
                    estimatedBytes = 2048L,
                    hasSecrets = true,
                    detail = "2 个 Skill · 1 个 MCP · 1 项 MCP OAuth · 1 个连接器 · 1 个邮箱 · 1 个 115/123 网盘",
                ),
            ),
            scannedAt = 1L,
        )

        val exported = formatBackupExportResult(summary, scan)
        assertTrue(exported.contains("3 个插件"))
        assertTrue(exported.contains("1 个邮箱"))
        assertTrue(exported.contains("115/123 网盘"))

        val inspected = formatBackupInspectMetrics(summary)
        assertTrue(inspected.contains("3 个插件"))
        assertTrue(inspected.contains("Skill/MCP/连接器/邮箱/网盘 7 项"))

        val imported = formatBackupImportResult(summary)
        assertTrue(imported.contains("3 个插件"))
        assertTrue(imported.contains("Skill/MCP/连接器/邮箱/网盘 7 项"))
    }

    @Test
    fun backupCenterShowsEtaMigrationGuideAndConsolidatesDirectorySetupIntoAutoTab() {
        MemoryLearningPresentationTest.Panel {
            DataBackupScreen(
                context = context,
                onBack = {},
                onExport = { _, _, _, _ -> error("unused") },
                onImport = { _, _, _ -> error("unused") },
                onImportEta = { _, _, _ -> error("unused") },
            )
        }.use { panel ->
            panel.await { "手动备份" in panel.texts() }
            assertTrue(panel.texts().any { it.contains("Eta") && it.contains("迁移") })
            panel.click("自动计划")
            panel.await { "目录备份设置" in panel.texts() && "备份计划" in panel.texts() }
            assertTrue("备份目录" in panel.texts())
            assertTrue("目录备份加密" in panel.texts())
        }
    }
}
