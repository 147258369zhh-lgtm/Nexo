package io.github.mangi.nexo.storage

import androidx.room.support.getSupportWrapper
import io.github.mangi.nexo.agent.approval.pluginBridgeAudit
import io.github.mangi.nexo.agent.approval.executionAudit
import android.app.Application
import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import io.github.mangi.nexo.AppProcessPolicy
import org.robolectric.shadows.ShadowApplication
import io.github.mangi.nexo.agent.memory.MemoryPromptUsage
import io.github.mangi.nexo.agent.runtime.RecoveredRunInputStore
import io.github.mangi.nexo.data.db.BranchSetupReceiptEntity
import io.github.mangi.nexo.data.db.ConversationEntity
import io.github.mangi.nexo.data.repository.CredentialVaultKind
import io.github.mangi.nexo.data.db.NexoDatabase
import io.github.mangi.nexo.data.repository.CredentialVaultDraft
import io.github.mangi.nexo.data.repository.CredentialVaultPayload
import io.github.mangi.nexo.data.repository.CredentialVaultRepository
import io.github.mangi.nexo.data.repository.NexoExecutionStore
import io.github.mangi.nexo.data.repository.NotificationHistoryRepository
import io.github.mangi.nexo.fork.a2a.A2ADatabase
import io.github.mangi.nexo.fork.conversations.ConversationArchiveEventEntity
import io.github.mangi.nexo.fork.conversations.ConversationExtensionDatabase
import io.github.mangi.nexo.fork.conversations.ConversationExtensionEntity
import io.github.mangi.nexo.fork.learning.LearningDatabase
import io.github.mangi.nexo.fork.meeting.MeetingDatabase
import io.github.mangi.nexo.fork.projects.ProjectDatabase
import io.github.mangi.nexo.fork.projects.ProjectEntity
import io.github.mangi.nexo.fork.projects.ProjectSubjectBindingEntity
import io.github.mangi.nexo.fork.projects.ProjectSubjectType
import io.github.mangi.nexo.fork.tasks.AgentTaskDatabase
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class DatabaseRegistryAndConsolidationTest {
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        ShadowApplication.setProcessName(context.packageName)
        DatabaseRegistry.deleteAllForTests(context)
    }

    @After
    fun tearDown() {
        ShadowApplication.setProcessName(context.packageName)
        DatabaseRegistry.deleteAllForTests(context)
    }

    @Test
    fun openingAllConsolidatedStoresCreatesOnlyFourPlusOneDatabases() = runBlocking(Dispatchers.IO) {
        // Exercise every active DB + legacy alias + migrated raw store.
        NexoDatabase.get(context).conversationDao().conversationIdentities()
        ConversationExtensionDatabase.get(context).conversationExtensionDao().extensions()
        ProjectDatabase.get(context).projectDao().allBindings()
        LearningDatabase.get(context).memoryDao().entries()
        NexoCoreDatabase.get(context).getSupportWrapper().version
        MemoryPromptUsage.recent(context)

        NexoRunDatabase.get(context).runtimeRunDao().runtimeResults()
        NexoExecutionStore.get(context).recordCount()
        RecoveredRunInputStore(context).use { it.consumed("none") }
        executionAudit(context).append(JSONObject().put("kind", "exec"), null)
        pluginBridgeAudit(context).append(JSONObject().put("kind", "plugin"), null)

        AgentTaskDatabase.get(context).agentTaskDao().definitionsNow()
        MeetingDatabase.get(context).meetingDao().recoverableRooms()
        NotificationHistoryRepository(context).record("k1", "com.example.app", "title", "body", null, 1_000L)

        NexoMetricsDatabase.get(context).dao().records()
        NexoMetricsDatabase.get(context).localModelMetricsDao().clear()

        A2ADatabase.get(context).dao().pendingInboundTasks()

        val dbDir = context.getDatabasePath(DatabaseRegistry.CORE_DB_NAME).parentFile!!
        val createdDbFiles = dbDir.listFiles().orEmpty()
            .filter { it.isFile && it.name.endsWith(".db") }
            .mapTo(linkedSetOf()) { it.name }

        assertEquals(DatabaseRegistry.activeDatabaseNames, createdDbFiles)
        assertFalse(File(context.filesDir, "independent-notepad/notebook.db").exists())

        val versions = DatabaseRegistry.currentVersions()
        assertEquals(DatabaseRegistry.CORE_DB_VERSION, versions[DatabaseRegistry.CORE_DB_NAME])
        assertEquals(8, DatabaseRegistry.CORE_DB_VERSION)
        assertEquals(1, versions[DatabaseRegistry.RUN_DB_NAME])
        assertEquals(DatabaseRegistry.AUTOMATION_DB_VERSION, versions[DatabaseRegistry.AUTOMATION_DB_NAME])
        assertEquals(2, versions[DatabaseRegistry.METRICS_DB_NAME])
        assertEquals(5, versions[DatabaseRegistry.A2A_DB_NAME])
    }

    @Test
    fun deletingConversationCascadesExtensionsArchiveBindingsAndReceiptsAtomically() = runBlocking {
        val db = NexoCoreDatabase.get(context)
        db.conversationDao().insertConversations(
            listOf(ConversationEntity(id = "conv-1", title = "T", thinkingEnabled = false, createdAt = 10L, updatedAt = 10L)),
        )
        db.conversationExtensionDao().upsertExtension(
            ConversationExtensionEntity(conversationId = "conv-1", lastActiveAt = 10L, createdAt = 10L, updatedAt = 10L),
        )
        db.conversationExtensionDao().insertArchiveEvent(
            ConversationArchiveEventEntity(conversationId = "conv-1", type = "archive", reason = "test", isAutomatic = false, createdAt = 10L),
        )
        db.projectDao().insertProject(
            ProjectEntity("proj-1", "P", "local", "/tmp/p", "p", "LOCAL", 10L, 10L),
        )
        db.projectDao().upsertBinding(
            ProjectSubjectBindingEntity("proj-1", ProjectSubjectType.CONVERSATION, "conv-1", 10L, 10L),
        )
        db.projectDao().upsertBinding(
            ProjectSubjectBindingEntity("proj-1", ProjectSubjectType.MEETING, "conv-1", 10L, 10L),
        )
        db.conversationExtensionDao().insertBranchSetupReceipt(
            BranchSetupReceiptEntity("setup-1", BranchSetupReceiptEntity.SCOPE_EXTENSION, "conv-1", 10L),
        )
        db.projectDao().insertBranchSetupReceipt(
            BranchSetupReceiptEntity("setup-1", BranchSetupReceiptEntity.SCOPE_PROJECT, "conv-1", 10L),
        )

        db.conversationDao().deleteConversation("conv-1")

        assertNull(db.conversationExtensionDao().extension("conv-1"))
        assertNull(db.projectDao().binding(ProjectSubjectType.CONVERSATION, "conv-1"))
        assertNotNull(db.projectDao().binding(ProjectSubjectType.MEETING, "conv-1"))
        assertFalse(db.conversationExtensionDao().hasBranchSetupReceipt("setup-1"))
        assertFalse(db.projectDao().hasBranchSetupReceipt("setup-1"))
        val archiveEvents = db.getSupportWrapper()
            .query("SELECT COUNT(*) FROM conversation_archive_events WHERE conversation_id = 'conv-1'")
            .use { it.moveToFirst(); it.getInt(0) }
        assertEquals(0, archiveEvents)
    }

    @Test
    fun cleanupRetiredDatabasesRemovesLegacyFilesAndPreservesActiveAndPluginMiniappDbs() {
        NexoCoreDatabase.get(context).getSupportWrapper().version
        val retiredFiles = listOf("nexo.db", "nexo_fork.db", "nexo_execution.db", "nexo_notification_history.db")
        retiredFiles.forEach { name ->
            val base = context.getDatabasePath(name)
            base.parentFile?.mkdirs()
            base.writeText("legacy")
            File("${base.path}-wal").writeText("wal")
        }
        val legacyNotebook = File(context.filesDir, "independent-notepad/notebook.db").apply {
            parentFile?.mkdirs()
            writeText("legacy-notebook")
        }
        val pluginMiniapp = File(context.filesDir, "plugin2/storage/demo/miniapp.db").apply {
            parentFile?.mkdirs()
            writeText("plugin-db")
        }

        val removed = DatabaseRegistry.cleanupRetiredDatabases(context)
        assertEquals(4, removed)
        retiredFiles.forEach { name ->
            assertFalse(context.getDatabasePath(name).exists())
            assertFalse(File("${context.getDatabasePath(name).path}-wal").exists())
        }
        assertEquals("legacy-notebook", legacyNotebook.readText())
        assertTrue(context.getDatabasePath(DatabaseRegistry.CORE_DB_NAME).exists())
        assertTrue(pluginMiniapp.exists())
    }

    @Test
    fun compositeIndicesExistAndServeHotQueries() {
        val coreSql = NexoCoreDatabase.get(context).getSupportWrapper()
        val coreIndices = readIndexNames(coreSql)
        assertTrue("index_conversations_updated_at_id" in coreIndices)
        assertTrue("index_conversations_is_pinned_updated_at" in coreIndices)
        assertTrue("index_conversation_messages_conversation_id_type_sort_index" in coreIndices)
        assertTrue("index_conversation_branch_setups_completed_at_created_at" in coreIndices)
        assertTrue("index_provider_models_provider_id_is_enabled_sort_order" in coreIndices)
        assertTrue("index_provider_models_provider_id_model_id" in coreIndices)
        assertTrue("index_memory_entries_scope_status_updatedAt" in coreIndices)
        assertTrue("index_memory_entries_status_updatedAt" in coreIndices)
        assertTrue("index_memory_jobs_status_createdAt" in coreIndices)
        assertTrue("index_learning_candidates_scope_status_updated_at" in coreIndices)
        assertTrue("index_learning_rules_scope_status_updated_at" in coreIndices)
        assertTrue("index_credential_vault_entries_host" in coreIndices)
        assertTrue("index_credential_vault_entries_kind" in coreIndices)
        assertTrue("index_credential_vault_entries_host_kind" in coreIndices)

        val corePlan = explainPlan(
            coreSql,
            "SELECT * FROM provider_models WHERE provider_id = 'p1' AND is_enabled = 1 ORDER BY sort_order",
        )
        assertTrue("Expected composite index in plan: $corePlan", corePlan.contains("index_provider_models_provider_id_is_enabled_sort_order"))

        val runSql = NexoRunDatabase.get(context).openHelper.readableDatabase
        val runIndices = readIndexNames(runSql)
        assertTrue("index_runtime_results_handoff_source_created_at_run_id" in runIndices)
        assertTrue("index_runtime_results_created_at_run_id" in runIndices)
        assertTrue("index_runtime_inflight_runs_owner_instance_id_updated_at" in runIndices)
        assertTrue("execution_pending_input_order" in runIndices)

        val autoSql = NexoAutomationDatabase.get(context).openHelper.readableDatabase
        val autoIndices = readIndexNames(autoSql)
        assertTrue("index_meeting_rooms_archived_at_pinned_at_updated_at" in autoIndices)
        assertTrue("index_meeting_tasks_room_id_status_updated_at" in autoIndices)
        assertTrue("index_meeting_events_room_id_created_at" in autoIndices)

        val metricsSql = NexoMetricsDatabase.get(context).openHelper.readableDatabase
        val metricsIndices = readIndexNames(metricsSql)
        assertTrue("index_metric_runs_roomId_updatedAt" in metricsIndices)
        assertTrue("index_metric_runs_conversationId_roomId_updatedAt" in metricsIndices)
        assertTrue("index_metric_runs_status_updatedAt" in metricsIndices)
        assertTrue("index_metric_requests_status_startedAt" in metricsIndices)
        assertTrue("index_metric_requests_providerId_modelId_startedAt" in metricsIndices)
        assertTrue("index_local_model_metric_samples_modelId_completedAt" in metricsIndices)
        assertTrue("index_local_model_metric_samples_runId_completedAt" in metricsIndices)
        assertTrue("index_local_model_metric_samples_completedAt" in metricsIndices)
    }

    @Test
    fun processOwnershipGuardBlocksUnauthorizedProcesses() {
        val pkg = context.packageName
        ShadowApplication.setProcessName("$pkg:voice")
        assertEquals("$pkg:voice", AppProcessPolicy.currentProcessName())
        assertThrows(IllegalStateException::class.java) { NexoCoreDatabase.get(context) }
        assertThrows(IllegalStateException::class.java) { NexoRunDatabase.get(context) }
        assertThrows(IllegalStateException::class.java) { NexoAutomationDatabase.get(context) }
        assertThrows(IllegalStateException::class.java) { NexoMetricsDatabase.get(context) }
        assertThrows(IllegalStateException::class.java) { A2ADatabase.get(context) }

        ShadowApplication.setProcessName("$pkg:a2a")
        assertEquals("$pkg:a2a", AppProcessPolicy.currentProcessName())
        assertThrows(IllegalStateException::class.java) { NexoCoreDatabase.get(context) }
        assertThrows(IllegalStateException::class.java) { NexoRunDatabase.get(context) }
        assertNotNull(A2ADatabase.get(context))

        ShadowApplication.setProcessName("$pkg:plugin2_sandbox:0")
        assertEquals("$pkg:plugin2_sandbox:0", AppProcessPolicy.currentProcessName())
        assertThrows(IllegalStateException::class.java) { A2ADatabase.get(context) }
        assertThrows(IllegalStateException::class.java) { AppProcessPolicy.requireMainProcess(context) }
    }

    @Test
    fun snapshotStatsAndReadSnapshotsReportLiveCounts() = runBlocking {
        DatabaseRegistry.withCoreReadSnapshot(context) { db ->
            db.conversationDao().insertConversations(
                listOf(ConversationEntity(id = "c-stat", title = "Stat", thinkingEnabled = false, createdAt = 1L, updatedAt = 1L)),
            )
            // The same connection must see uncommitted DAO changes during logical export.
            db.getSupportWrapper().query("SELECT count(*) FROM conversations WHERE id='c-stat'").use {
                assertTrue(it.moveToFirst())
                assertEquals(1, it.getInt(0))
            }
        }
        val stats = DatabaseRegistry.snapshotStats(context)
        val coreStats = requireNotNull(stats[DatabaseRegistry.CORE_DB_NAME])
        assertTrue(coreStats.fileBytes > 0L)
        assertEquals(1L, coreStats.rowCount("conversations"))
        assertFalse(coreStats.tableRowCounts.keys.any { it.startsWith("memory_fts") || it.startsWith("kb_knowledge_fts") })
        assertEquals(0L, stats[DatabaseRegistry.METRICS_DB_NAME]?.totalRows)
    }

    @Test
    fun credentialVaultStoresEncryptedPayloadsInCoreDbAndPreventsCrossDomainLeakage() = runBlocking(Dispatchers.IO) {
        val key = javax.crypto.spec.SecretKeySpec(ByteArray(32) { (it + 7).toByte() }, "AES")
        val repo = CredentialVaultRepository(context) { key }
        val saved = repo.upsert(
            CredentialVaultDraft(
                label = "Example Session",
                kind = CredentialVaultKind.WEB_SESSION,
                hostOrUrl = "https://example.com/login",
                originUrl = "https://example.com/login",
                payload = CredentialVaultPayload(
                    cookies = "sid=abc123; theme=dark",
                    bearerToken = "tok-xyz",
                    headers = mapOf("X-Tenant" to "alpha"),
                ),
            ),
        )
        assertEquals("example.com", saved.host)
        assertEquals(2, saved.cookieCount)
        assertEquals(1, repo.listAll().size)
        assertEquals(saved.id, repo.findById(saved.id)?.id)
        assertEquals(1, repo.findByHost("api.example.com").size)

        // Exact host & subdomain match cleanly
        val matchedExact = repo.resolveRequestHeadersForUrl("https://example.com/v1/me", saved.id)
        assertEquals("sid=abc123; theme=dark", matchedExact["Cookie"])
        assertEquals("Bearer tok-xyz", matchedExact["Authorization"])
        assertEquals("alpha", matchedExact["X-Tenant"])

        val matchedSub = repo.resolveRequestHeadersForUrl("https://api.example.com/v1/me", saved.id)
        assertEquals("sid=abc123; theme=dark", matchedSub["Cookie"])

        // Lookalike & unrelated domains must NEVER receive credentials
        assertTrue(repo.resolveRequestHeadersForUrl("https://evil-example.com/v1/me", saved.id).isEmpty())
        assertTrue(repo.resolveRequestHeadersForUrl("https://other.org/v1/me", saved.id).isEmpty())
        assertTrue(repo.resolveRequestHeadersForUrl("https://evil-example.com/v1/me").isEmpty())

        // No extra .db file created
        val dbDir = context.getDatabasePath(DatabaseRegistry.CORE_DB_NAME).parentFile!!
        val createdDbs = dbDir.listFiles().orEmpty().filter { it.isFile && it.name.endsWith(".db") }.map { it.name }.toSet()
        assertEquals(setOf(DatabaseRegistry.CORE_DB_NAME), createdDbs)

        assertTrue(repo.delete(saved.id))
        assertNull(repo.findById(saved.id))
    }

    private fun readIndexNames(db: SupportSQLiteDatabase): Set<String> =
        db.query("SELECT name FROM sqlite_master WHERE type = 'index'").use { cursor ->
            buildSet {
                while (cursor.moveToNext()) add(cursor.getString(0))
            }
        }

    private fun explainPlan(db: SupportSQLiteDatabase, sql: String): String =
        db.query("EXPLAIN QUERY PLAN $sql").use { cursor ->
            buildString {
                while (cursor.moveToNext()) {
                    append(cursor.getString(cursor.columnCount - 1)).append('\n')
                }
            }
        }
}
