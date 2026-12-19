package io.github.mangi.nexo.application.backup

import android.app.Application
import io.github.mangi.nexo.data.repository.AutoBackupStore
import io.github.mangi.nexo.data.repository.NexoBackupException
import io.github.zhh_lgtm.nexo.kernel.api.BackupModuleId
import io.github.zhh_lgtm.nexo.kernel.api.NexoProduct
import io.github.zhh_lgtm.nexo.kernel.api.ProcessOwnership
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class SwitchPhoneStageTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val module = BackupModuleId.WORKSPACE_FILES
    private val archive = SwitchPhoneArchive("approvals")
    private val layout = SwitchPhoneLayout(archive, "media", "drafts") {
        File(it, "terminal/workspace").takeIf(File::exists) ?: File(it, "terminal-user/workspace")
    }
    private val manifest = SwitchPhoneBackupManifest(
        exportedAt = 1, appVersion = "1.0", sourceApplicationId = NexoProduct.APPLICATION_ID,
        migrationSchemaVersion = NexoProduct.DATA_SCHEMA_VERSION, encrypted = false,
        selectedModules = listOf(module.wireId),
    )

    @Test fun cancellationPreservesPreviousDeferredFilesWithoutPublishingNewState() = runBlocking {
        val previous = NexoRestoreLock.stagedSecretsFile(context).apply { parentFile!!.mkdirs(); writeText("old") }
        val previousSettings = NexoRestoreLock.pendingSettingsFile(context)
        NexoRestoreLock.writeControl(previousSettings, "old settings")
        val failure = runCatching {
            NexoRestoreLock.withExclusiveLockSuspend(context) {
                SwitchPhoneRestoreStage.publish(context, { throw CancellationException("cancel") }) { _, incoming, temp ->
                    incoming.writeText("new")
                    temp.writeText("unfinished")
                    manifest
                }
            }
        }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertNull(NexoRestoreLock.readState(context))
        assertEquals("old", previous.readText())
        assertEquals("old settings", NexoRestoreLock.readControl(previousSettings))
        assertFalse(NexoRestoreLock.stagedDir(context).exists())
        assertFalse(File(NexoRestoreLock.controlDir(context), "pre-restore.tmp").exists())
    }

    @Test fun synchronousAndCoroutineStartupShareOneProcessGate() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val holder = async(Dispatchers.IO) {
            NexoRestoreLock.withExclusiveLockSuspend(context) {
                entered.complete(Unit)
                release.await()
            }
        }
        withTimeout(5_000) { entered.await() }
        val started = CountDownLatch(1)
        val inside = CountDownLatch(1)
        val waiter = async(Dispatchers.IO) {
            started.countDown()
            NexoRestoreLock.withExclusiveLock(context) { inside.countDown() }
        }
        try {
            assertTrue(started.await(5, TimeUnit.SECONDS))
            assertFalse(inside.await(100, TimeUnit.MILLISECONDS))
        } finally {
            release.complete(Unit)
        }
        withTimeout(5_000) { holder.await(); waiter.await() }
        assertEquals(0L, inside.count)
    }

    @Test fun legacyWorkspaceRemainsTheDestinationAfterClearingItsLiveRoot() {
        val file = File(context.filesDir, "terminal/workspace/private.txt").apply { parentFile!!.mkdirs(); writeText("before") }
        val staged = NexoRestoreLock.stagedDir(context)
        val entry = archive.resourceEntryPrefix(module) + "workspace/private.txt"
        File(staged, entry).apply { parentFile!!.mkdirs(); writeText("restored") }
        val units = layout.resourceSwapUnits(context.filesDir, staged, setOf(module), emptyMap(), false, true)
        val journal = SwitchPhoneRollbackFiles.capture(context, NexoRestoreLock.rollbackDir(context), emptyList(), emptyList(), units)
        SwitchPhoneRollbackFiles.clearLiveResourceUnits(context, journal)
        assertFalse(file.exists())
        val data = manifest.copy(entries = listOf(SwitchPhoneEntryManifest(entry, module.wireId, 8, "a".repeat(64), "WORKSPACE_FILES")))
        SwitchPhoneRestoreStage.applySelectedResources(context, staged, data, journal, archive)
        assertEquals("restored", file.readText())
        assertFalse(File(context.filesDir, "terminal-user/workspace/private.txt").exists())
    }

    @Test fun oldMissingTablesRemainUntouchedAndMalformedSnapshotsAreRejected() {
        val tasks = BackupModuleId.TASKS_AND_AUTOMATION
        val order = layout.automationTablesInInsertOrder(tasks)
        val empty = LogicalTableSnapshot(ProcessOwnership.AUTOMATION_DB_NAME, "job_records", listOf("id"), emptyList())
        val plan = SwitchPhoneTableRestore.orderedSnapshots(order, listOf(empty))
        assertEquals(listOf(empty), plan)
        assertThrows(NexoBackupException::class.java) {
            layout.validateLogicalTables(tasks, false, listOf(empty, empty), emptyList(), emptyList())
        }
        assertThrows(NexoBackupException::class.java) {
            val row = empty.copy(rows = listOf(listOf(LogicalCell(android.database.Cursor.FIELD_TYPE_INTEGER))))
            layout.validateLogicalTables(tasks, false, listOf(row), emptyList(), emptyList())
        }
    }

    @Test fun unknownExplicitSelectionNeverExpandsToAllModules() {
        val prefs = context.getSharedPreferences("nexo_auto_backup", 0)
        prefs.edit().clear().commit()
        assertEquals(BackupModuleId.ALL, AutoBackupStore.read(context).options.selectedModules)
        prefs.edit().putStringSet("selected_modules", setOf("retired")).commit()
        assertTrue(AutoBackupStore.read(context).options.selectedModules.isEmpty())
        assertThrows(IllegalArgumentException::class.java) { AutoBackupStore.read(context).options.validated() }
    }

    @Test fun resourceShortenedAfterScanIsRejectedDuringExport() = runBlocking {
        val root = File(context.filesDir, "terminal/workspace").apply { mkdirs() }
        File(root, "a").writeText("first")
        val second = File(root, "b").apply { writeText("second") }
        val failure = runCatching {
            ZipOutputStream(ByteArrayOutputStream()).use { zip ->
                SwitchPhoneArchiveWriter(layout).writeModuleResources(
                    zip, context.filesDir, module, true, false, mutableListOf(), { 0L }, {}, { second.writeText("") },
                )
            }
        }.exceptionOrNull()
        assertTrue(failure is NexoBackupException)
    }
}
