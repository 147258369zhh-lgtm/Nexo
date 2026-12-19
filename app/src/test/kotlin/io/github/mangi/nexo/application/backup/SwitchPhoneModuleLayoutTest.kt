package io.github.mangi.nexo.application.backup

import android.app.Application
import android.content.Context
import io.github.mangi.nexo.fork.tasks.AttentionGovernancePrefs
import io.github.mangi.nexo.fork.tasks.ProactiveDeliveryMode
import io.github.mangi.nexo.fork.tasks.ProactiveGovernanceSettings
import io.github.mangi.nexo.fork.tasks.ProactiveProposalCategory
import io.github.mangi.nexo.fork.tasks.ProactiveProposalEntity
import io.github.mangi.nexo.fork.tasks.ProactiveProposalRepository
import io.github.mangi.nexo.fork.tasks.ProactiveProposalStatus
import io.github.mangi.nexo.fork.tasks.ProactiveProposalUrgency
import io.github.mangi.nexo.storage.DatabaseRegistry
import io.github.mangi.nexo.storage.NexoAutomationDatabase
import io.github.zhh_lgtm.nexo.kernel.api.BackupModuleId
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class SwitchPhoneModuleLayoutTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val stagingKey = SecretKeySpec(ByteArray(32) { (it + 7).toByte() }, "AES")

    @Before
    fun setUp() {
        DatabaseRegistry.deleteAllForTests(context)
        File(context.dataDir, NexoRestoreLock.CONTROL_DIR_NAME).deleteRecursively()
        AttentionGovernancePrefs(context).clearForTests()
    }

    @After
    fun tearDown() {
        AttentionGovernancePrefs(context).clearForTests()
        File(context.dataDir, NexoRestoreLock.CONTROL_DIR_NAME).deleteRecursively()
        DatabaseRegistry.deleteAllForTests(context)
    }

    @Test
    fun moduleLayoutIncludesProactiveProposalsTableAndGovernancePrefs() {
        val autoTables = SwitchPhoneModuleLayout.automationTablesInInsertOrder(BackupModuleId.TASKS_AND_AUTOMATION)
        val exportedAutoTables = SwitchPhoneModuleLayout.automationTablesToExport(BackupModuleId.TASKS_AND_AUTOMATION)
        assertTrue("proactive_proposals must be in automationTablesInInsertOrder", "proactive_proposals" in autoTables)
        assertTrue("proactive_proposals must be exported", "proactive_proposals" in exportedAutoTables)
        assertFalse("ephemeral leases must stay excluded", "agent_task_leases" in exportedAutoTables)

        val taskPrefs = SwitchPhoneModuleLayout.sharedPreferencesNames(BackupModuleId.TASKS_AND_AUTOMATION)
        assertTrue(
            "nexo_proactive_governance must be owned by TASKS_AND_AUTOMATION",
            SwitchPhoneModuleLayout.PROACTIVE_GOVERNANCE_PREFS_NAME in taskPrefs,
        )
        assertEquals(AttentionGovernancePrefs.PREFS_NAME, SwitchPhoneModuleLayout.PROACTIVE_GOVERNANCE_PREFS_NAME)

        val memoryPrefs = SwitchPhoneModuleLayout.sharedPreferencesNames(BackupModuleId.MEMORY_AND_PERSONA)
        assertTrue(
            "nexo_episodic_capsule must be owned by MEMORY_AND_PERSONA",
            SwitchPhoneModuleLayout.EPISODIC_CAPSULE_PREFS_NAME in memoryPrefs,
        )
    }

    @Test
    fun switchPhoneBackupRoundTripsProactiveProposalsAndGovernancePrefs() = runBlocking {
        val db = NexoAutomationDatabase.get(context)
        val proposal = ProactiveProposalEntity(
            id = "prop-switch-1",
            dedupKey = "express:7788",
            category = ProactiveProposalCategory.EXPRESS.name,
            urgency = ProactiveProposalUrgency.HIGH.name,
            deliveryMode = ProactiveDeliveryMode.HEADS_UP.name,
            status = ProactiveProposalStatus.PENDING.name,
            title = "取件码 7788",
            shortSummary = "菜鸟驿站",
            sourcePackage = "com.cainiao.wireless",
            actionType = ProactiveProposalRepository.ACTION_COPY_CODE,
            actionPayloadJson = """{"code":"7788"}""",
            createdAt = 1_770_000_000_000L,
            expiresAt = 1_770_086_400_000L,
        )
        db.proactiveProposalDao().insert(proposal)

        val prefs = AttentionGovernancePrefs(context)
        prefs.writeSettings(
            ProactiveGovernanceSettings(
                enabled = true,
                quietHoursEnabled = true,
                quietStartMinute = 22 * 60,
                quietEndMinute = 8 * 60,
                morningDigestEnabled = false,
                eveningDigestEnabled = true,
                screenshotObserverEnabled = true,
            ),
        )

        val archiveBytes = ByteArrayOutputStream().use { out ->
            SwitchPhoneBackupExporter.export(
                context = context,
                output = out,
                selectedModules = setOf(BackupModuleId.TASKS_AND_AUTOMATION),
            )
            out.toByteArray()
        }

        // Wipe local database and prefs to simulate fresh destination phone
        db.proactiveProposalDao().deleteAll()
        prefs.clearForTests()
        assertEquals(null, db.proactiveProposalDao().getById(proposal.id))
        assertTrue(prefs.readSettings().morningDigestEnabled)

        SwitchPhoneBackupRestorer.stage(
            context = context,
            input = ByteArrayInputStream(archiveBytes),
            encrypted = false,
            safetyPassword = null,
            secretsWrapper = RestoreSecretsKeystoreWrapper { stagingKey },
        )
        assertTrue(SwitchPhoneBackupRestorer.applyPendingRestore(context))

        val restoredProposal = NexoAutomationDatabase.get(context).proactiveProposalDao().getById(proposal.id)
        assertEquals("取件码 7788", restoredProposal?.title)
        assertEquals("""{"code":"7788"}""", restoredProposal?.actionPayloadJson)

        val restoredSettings = AttentionGovernancePrefs(context).readSettings()
        assertFalse(restoredSettings.morningDigestEnabled)
        assertTrue(restoredSettings.eveningDigestEnabled)
        assertTrue(restoredSettings.quietHoursEnabled)
        assertFalse(restoredSettings.screenshotObserverEnabled)
        assertEquals(22 * 60, restoredSettings.quietStartMinute)
        assertEquals(8 * 60, restoredSettings.quietEndMinute)
    }
}
