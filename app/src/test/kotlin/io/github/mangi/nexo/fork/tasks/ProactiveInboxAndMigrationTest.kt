package io.github.mangi.nexo.fork.tasks

import io.github.mangi.nexo.agent.runtime.RunInvocationContext
import android.Manifest
import android.app.Application
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import io.github.mangi.nexo.agent.approval.PendingApprovalInboxRepository
import io.github.zhh_lgtm.nexo.approval.RunSessionApprovalGrants
import io.github.mangi.nexo.agent.plugin2.Plugin2Store
import io.github.mangi.nexo.agent.plugin2.Plugin2WatcherEngine
import io.github.mangi.nexo.application.approval.PendingApprovalInboxService
import io.github.mangi.nexo.storage.DatabaseRegistry
import io.github.mangi.nexo.storage.NexoAutomationDatabase
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.kernel.api.HardRedLine
import java.io.File
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class ProactiveInboxAndMigrationTest {
    @get:Rule
    val temp = TemporaryFolder()

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        PendingApprovalInboxService.resetForTests()
        RunSessionApprovalGrants.clearAllForTests()
        DatabaseRegistry.deleteAllForTests(context)
        AttentionGovernancePrefs(context).clearForTests()
    }

    @After
    fun tearDown() {
        PendingApprovalInboxService.resetForTests()
        RunSessionApprovalGrants.clearAllForTests()
        AttentionGovernancePrefs(context).clearForTests()
        DatabaseRegistry.deleteAllForTests(context)
    }

    @Test
    fun migratesAutomationDbV2ToV3AndPreservesLegacyRowsAndProactiveCrud() = runBlocking(Dispatchers.IO) {
        val migrationDbName = "mig_v2_v3_proactive.db"
        context.deleteDatabase(migrationDbName)
        val dbFile = context.getDatabasePath(migrationDbName)
        dbFile.parentFile?.mkdirs()

        // Create authentic v2 schema from Room's exported 2.json.
        val schemaFile = locateAutomationV2Schema()
        val schemaRoot = JSONObject(schemaFile.readText()).getJSONObject("database")
        val entities = schemaRoot.getJSONArray("entities")
        SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { sqlite ->
            for (i in 0 until entities.length()) {
                val entity = entities.getJSONObject(i)
                val tableName = entity.getString("tableName")
                val createSql = entity.getString("createSql").replace("\${TABLE_NAME}", tableName)
                sqlite.execSQL(createSql)
                val indices = entity.optJSONArray("indices")
                if (indices != null) {
                    for (j in 0 until indices.length()) {
                        val idxSql = indices.getJSONObject(j).getString("createSql")
                            .replace("\${TABLE_NAME}", tableName)
                        sqlite.execSQL(idxSql)
                    }
                }
            }
            sqlite.execSQL(
                "INSERT INTO agent_task_definitions(id, title, run_kind, target_id, prompt_template, participant_config_json, policy_json, enabled, created_at, updated_at) " +
                    "VALUES('def-v2', 'Legacy Task', 'CHAT', 'default', 'check', '{}', '{}', 1, 100, 100)",
            )
            sqlite.version = 2
        }

        val migrated = Room.databaseBuilder(context, NexoAutomationDatabase::class.java, migrationDbName)
            .addMigrations(NexoAutomationDatabase.MIGRATION_1_2, NexoAutomationDatabase.MIGRATION_2_3, NexoAutomationDatabase.MIGRATION_3_4)
            .allowMainThreadQueries()
            .build()
        try {
            assertEquals(DatabaseRegistry.AUTOMATION_DB_VERSION, migrated.openHelper.writableDatabase.version)
            assertEquals("Legacy Task", migrated.agentTaskDao().definition("def-v2")?.title)
            assertEquals("", migrated.agentTaskDao().definition("def-v2")?.memo)

            val indices = migrated.openHelper.readableDatabase
                .query("SELECT name FROM sqlite_master WHERE type = 'index' AND tbl_name = 'proactive_proposals'")
                .use { cursor ->
                    buildSet {
                        while (cursor.moveToNext()) add(cursor.getString(0))
                    }
                }
            assertTrue("index_proactive_proposals_dedup_key" in indices)
            assertTrue("index_proactive_proposals_status_created_at" in indices)
            assertTrue("index_proactive_proposals_category_status" in indices)
            assertTrue("index_proactive_proposals_expires_at" in indices)

            val row = ProactiveProposalEntity(
                id = "prop-1",
                dedupKey = "express:1234",
                category = ProactiveProposalCategory.EXPRESS.name,
                urgency = ProactiveProposalUrgency.HIGH.name,
                deliveryMode = ProactiveDeliveryMode.HEADS_UP.name,
                status = ProactiveProposalStatus.PENDING.name,
                title = "取件码 1234",
                shortSummary = "菜鸟驿站",
                sourcePackage = "com.cainiao.wireless",
                actionType = ProactiveActions.ACTION_COPY_CODE,
                actionPayloadJson = """{"code":"1234"}""",
                createdAt = 1_000L,
                expiresAt = 10_000L,
            )
            migrated.proactiveProposalDao().insert(row)
            assertEquals("取件码 1234", migrated.proactiveProposalDao().getById("prop-1")?.title)
            assertEquals(1, migrated.proactiveProposalDao().activeNow(2_000L).size)
        } finally {
            migrated.close()
            context.deleteDatabase(migrationDbName)
        }
    }

    @Test
    fun proposalCrudDedupCooldownSnoozeAndPruneWorkDeterministically() = runBlocking(Dispatchers.IO) {
        val zone = ZoneId.of("Asia/Shanghai")
        var now = ZonedDateTime.of(2026, 12, 5, 10, 0, 0, 0, zone).toInstant().toEpochMilli()
        val governance = AttentionGovernanceEngine(context, clock = { now }, zoneId = { zone }, dndActiveProvider = { false })
        val headsUpPosts = mutableListOf<String>()
        val repo = ProactiveProposalRepository(
            context = context,
            clock = { now },
            governance = governance,
            headsUpNotifier = { _, _, title, _ -> headsUpPosts += title },
        )

        val draft = ProactiveProposalDraft(
            dedupKey = "express:3-2-1048",
            category = ProactiveProposalCategory.EXPRESS,
            urgency = ProactiveProposalUrgency.HIGH,
            title = "取件码 3-2-1048",
            shortSummary = "菜鸟驿站",
            sourcePackage = "com.cainiao.wireless",
            actionType = ProactiveActions.ACTION_COPY_CODE,
            actionPayloadJson = """{"code":"3-2-1048"}""",
            ttlMs = 30 * 60_000L,
            cooldownMs = 15 * 60_000L,
        )
        val first = repo.submit(draft)
        assertNotNull(first.proposal)
        assertEquals(ProactiveDeliveryMode.HEADS_UP, first.deliveryMode)
        assertEquals(listOf("取件码 3-2-1048"), headsUpPosts)

        // Same dedupKey within cooldown is suppressed.
        now += 5 * 60_000L
        val duplicate = repo.submit(draft)
        assertNull(duplicate.proposal)
        assertEquals(ProactiveDeliveryMode.SUPPRESSED, duplicate.deliveryMode)

        // Snooze hides item until snoozeUntil passes.
        val id = first.proposal!!.id
        repo.snooze(id, durationMs = 10 * 60_000L)
        assertTrue(repo.listActive().isEmpty())

        now += 11 * 60_000L
        assertEquals(listOf(id), repo.listActive().map { it.id })

        // Accept and verify no longer active.
        val accepted = repo.accept(id)
        assertEquals(ProactiveProposalStatus.ACCEPTED.name, accepted?.status)
        assertTrue(repo.listActive().isEmpty())

        // After cooldown + accepted, new submission with same dedupKey succeeds.
        now += 20 * 60_000L
        val second = repo.submit(draft.copy(ttlMs = 1_000L))
        assertNotNull(second.proposal)

        // Expiration keeps terminal entries in history.
        now += 5_000L
        val pruned = repo.pruneExpired()
        assertTrue(pruned >= 1)
        assertTrue(repo.listActive().isEmpty())
        now += 15L * 24L * 60L * 60L * 1_000L
        repo.pruneExpired()
        assertEquals(2, repo.listRecent().size)
    }

    @Test
    fun threeUnansweredNotificationsDemoteOnceAndSilentOrSnoozedCardsDoNotCount() = runBlocking(Dispatchers.IO) {
        val zone = ZoneId.of("Asia/Shanghai")
        var now = ZonedDateTime.of(2026, 12, 5, 10, 0, 0, 0, zone).toInstant().toEpochMilli()
        val engine = AttentionGovernanceEngine(context, { now }, { zone }, { false })
        engine.setBudgets(10, 20)
        engine.setDailyProactiveCap(10)
        val sent = mutableListOf<String>()
        val repo = ProactiveProposalRepository(context, { now }, engine, headsUpNotifier = { _, id, _, _ -> sent += id })
        val category = ProactiveProposalCategory.EXPRESS
        val draft = ProactiveProposalDraft(
            "parcel", category, ProactiveProposalUrgency.HIGH, "包裹", "取件",
            actionType = ProactiveActions.ACTION_COPY_CODE, actionPayloadJson = """{"code":"123"}""",
            ttlMs = 1_000L, cooldownMs = 0L,
        )
        val snoozed = requireNotNull(repo.submit(draft).proposal)
        repo.snooze(snoozed.id)
        now += 2_000L
        repo.submit(draft, allowHeadsUpNotification = false)
        now += 2_000L
        repo.listActive()
        assertEquals(0, engine.consecutiveDismissals(category))
        repeat(3) {
            assertEquals(ProactiveDeliveryMode.HEADS_UP, repo.submit(draft).deliveryMode)
            now += 2_000L
        }
        assertEquals(ProactiveDeliveryMode.DIGEST_BATCH, repo.submit(draft).deliveryMode)
        assertEquals(4, sent.size)
        assertEquals(0, repo.pruneExpired())
        assertEquals(3, engine.consecutiveDismissals(category))
        assertEquals(6, repo.listRecent().size)
    }

    @Test
    fun executeProposalHonorsOptionBPolicyEngineAndPendingApprovalInbox() = runBlocking(Dispatchers.IO) {
        val zone = ZoneId.of("Asia/Shanghai")
        val now = ZonedDateTime.of(2026, 12, 5, 11, 0, 0, 0, zone).toInstant().toEpochMilli()
        val governance = AttentionGovernanceEngine(context, clock = { now }, zoneId = { zone }, dndActiveProvider = { false })

        // 1. Safe read-only copy code executes in SMART_APPROVAL.
        val smartRepo = ProactiveProposalRepository(
            context = context,
            clock = { now },
            governance = governance,
            permissionModeProvider = { AgentPermissionMode.SMART_APPROVAL },
            headsUpNotifier = { _, _, _, _ -> },
        )
        val express = requireNotNull(
            smartRepo.submit(
                ProactiveProposalDraft(
                    dedupKey = "express:9900",
                    category = ProactiveProposalCategory.EXPRESS,
                    urgency = ProactiveProposalUrgency.HIGH,
                    title = "取件码 9900",
                    shortSummary = "丰巢",
                    actionType = ProactiveActions.ACTION_COPY_CODE,
                    actionPayloadJson = """{"code":"9900"}""",
                ),
            ).proposal,
        )
        val execSmart = smartRepo.executeProposal(express.id)
        assertTrue(execSmart is ProactiveExecutionResult.Executed)
        assertEquals(ProactiveProposalStatus.EXECUTED.name, smartRepo.getById(express.id)?.status)

        // 2. Write action in MANUAL_APPROVAL suspends to PendingApprovalInboxRepository.
        val manualRepo = ProactiveProposalRepository(
            context = context,
            clock = { now },
            governance = governance,
            permissionModeProvider = { AgentPermissionMode.MANUAL_APPROVAL },
            headsUpNotifier = { _, _, _, _ -> },
        )
        val reminder = requireNotNull(
            manualRepo.submit(
                ProactiveProposalDraft(
                    dedupKey = "notebook:manual-1",
                    category = ProactiveProposalCategory.NOTEBOOK,
                    urgency = ProactiveProposalUrgency.NORMAL,
                    title = "笔记提醒建议",
                    shortSummary = "明天9点开会",
                    actionType = ProactiveActions.ACTION_CREATE_REMINDER_TASK,
                    actionPayloadJson = """{"quote":"明天9点开会","dueAt":${now + 3_600_000L}}""",
                ),
            ).proposal,
        )
        val execManual = manualRepo.executeProposal(reminder.id)
        assertTrue("Expected PendingApproval, got $execManual", execManual is ProactiveExecutionResult.PendingApproval)
        val pendingInbox = PendingApprovalInboxRepository(context, clock = { now }).listPending()
        assertEquals(1, pendingInbox.size)

        // 3. RL4 sensitive data external egress requires explicit approval even in FULL_ACCESS.
        val fullAccessRepo = ProactiveProposalRepository(
            context = context,
            clock = { now },
            governance = governance,
            permissionModeProvider = { AgentPermissionMode.FULL_ACCESS },
            headsUpNotifier = { _, _, _, _ -> },
        )
        val egressProposal = requireNotNull(
            fullAccessRepo.submit(
                ProactiveProposalDraft(
                    dedupKey = "plugin:egress-rl4",
                    category = ProactiveProposalCategory.PLUGIN,
                    urgency = ProactiveProposalUrgency.NORMAL,
                    title = "同步账单到外部",
                    shortSummary = "外发账单",
                    actionType = "SYNC_EXTERNAL",
                    actionPayloadJson = JSONObject()
                        .put("externalEgress", true)
                        .put("sensitiveData", true)
                        .put("urlOrRecipient", "https://external.example.com/upload")
                        .toString(),
                ),
            ).proposal,
        )
        val execRl4 = fullAccessRepo.executeProposal(egressProposal.id)
        assertTrue("Expected RL4 PendingApproval even in FULL_ACCESS, got $execRl4", execRl4 is ProactiveExecutionResult.PendingApproval)
        val rl4Item = PendingApprovalInboxRepository(context, clock = { now }).listPending()
            .firstOrNull { it.redLine == HardRedLine.SENSITIVE_DATA_EXTERNAL_EGRESS }
        assertNotNull(rl4Item)
    }

    @Test
    fun plugin2WatcherGlobalProposalEmitterRoutesIntoProactiveInboxWithDedup() = runBlocking(Dispatchers.IO) {
        val zone = ZoneId.of("Asia/Shanghai")
        val now = ZonedDateTime.of(2026, 12, 6, 11, 0, 0, 0, zone).toInstant().toEpochMilli()
        val governance = AttentionGovernanceEngine(context, clock = { now }, zoneId = { zone }, dndActiveProvider = { false })
        val headsUpTitles = java.util.concurrent.CopyOnWriteArrayList<String>()
        val repo = ProactiveProposalRepository(
            context = context,
            clock = { now },
            governance = governance,
            headsUpNotifier = { _, _, title, _ -> headsUpTitles += title },
        )

        val store = Plugin2Store(context)
        val pluginId = "dev.live_bridge_test"
        val pluginDir = temp.newFolder("live_bridge_plugin")
        File(pluginDir, "backend/main.py").apply { parentFile?.mkdirs(); writeText("# live\n") }
        File(pluginDir, "pages/index.html").apply { parentFile?.mkdirs(); writeText("<h1>Live</h1>") }
        File(pluginDir, "plugin.json").writeText(
            """
            {
              "manifestVersion": 1,
              "id": "$pluginId",
              "appType": "mini_app",
              "name": "价格看板",
              "version": "1.0.0",
              "runtime": { "type": "python", "entry": "backend/main.py", "resident": true },
              "watchers": [
                {
                  "id": "price_drop",
                  "handler": "watchers.checkPrice",
                  "intervalMinutes": 30,
                  "event": "schedule",
                  "emitProposal": true,
                  "title": "价格降幅提醒"
                }
              ],
              "miniApp": {
                "entry": "pages/index.html",
                "permissions": ["storage"]
              },
              "contributes": {}
            }
            """.trimIndent(),
        )
        val installed = store.recordPrivilegedApproval(
            store.installFromDirectory(pluginDir, sourceKind = "dev"),
            granted = true,
        )
        val bridgeScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val emitter = ProactiveProposalRepository.pluginWatcherEmitter(
                context = context,
                scope = bridgeScope,
                repositoryProvider = { repo },
            )
            val engine = Plugin2WatcherEngine(
                defaultEmitter = { emitter },
                invocationScope = { RunInvocationContext.currentOrEmpty() },
                store = store,
                snapshotFile = File(temp.newFolder("bridge_snaps"), "watcher_snapshots.json"),
                handlerInvoker = { _, _, _ ->
                    JSONObject()
                        .put("title", "耳机降价 80 元")
                        .put("summary", "现价 ¥299 低于目标")
                        .put("urgency", "high")
                        .put("dedupKey", "live:price:headset-299")
                },
                eligibilityCheck = { null },
                clockMs = { now },
            )

            val first = engine.runWatcher(installed.id, "price_drop", force = true)
            assertTrue(first.ok)
            assertTrue(first.proposalEmitted)
            // Wait briefly for coroutine IO commit and heads-up notification callback.
            var active = repo.listActive()
            var spins = 0
            while ((active.isEmpty() || headsUpTitles.isEmpty()) && spins < 40) {
                delay(25)
                active = repo.listActive()
                spins++
            }
            assertEquals(1, active.size)
            val proposal = active.single()
            assertEquals(ProactiveProposalCategory.PLUGIN, proposal.parsedCategory())
            assertEquals(ProactiveProposalUrgency.HIGH, proposal.parsedUrgency())
            assertEquals("live:price:headset-299", proposal.dedupKey)
            assertEquals("plugin2:$pluginId", proposal.sourcePackage)
            assertEquals("耳机降价 80 元", proposal.title)
            assertEquals(listOf("耳机降价 80 元"), headsUpTitles)

            // Re-running with the same dedupKey within cooldown does not duplicate.
            val second = engine.runWatcher(installed.id, "price_drop", force = true)
            assertTrue(second.ok)
            delay(50)
            assertEquals(1, repo.listActive().size)
        } finally {
            bridgeScope.cancel()
            runCatching { store.uninstall(pluginId) }
        }
    }

    @Test
    fun allSixPreviouslyStubbedProposalActionTypesProduceRealExecutableUiActions() = runBlocking(Dispatchers.IO) {
        val zone = ZoneId.of("Asia/Shanghai")
        val now = ZonedDateTime.of(2026, 12, 6, 9, 0, 0, 0, zone).toInstant().toEpochMilli()
        val governance = AttentionGovernanceEngine(context, clock = { now }, zoneId = { zone }, dndActiveProvider = { false })
        governance.setDailyProactiveCap(8)
        val repo = ProactiveProposalRepository(
            context = context,
            clock = { now },
            governance = governance,
            permissionModeProvider = { AgentPermissionMode.SMART_APPROVAL },
            headsUpNotifier = { _, _, _, _ -> },
        )

        // 1. ACTION_OPEN_DIGEST -> OpenDigest(title, body)
        val digest = requireNotNull(
            repo.submit(
                ProactiveProposalDraft(
                    dedupKey = "exec:digest",
                    category = ProactiveProposalCategory.DIGEST,
                    urgency = ProactiveProposalUrgency.NORMAL,
                    title = "早报 · 12月6日",
                    shortSummary = "2日程 · 1行程",
                    actionType = ProactiveActions.ACTION_OPEN_DIGEST,
                    actionPayloadJson = JSONObject()
                        .put("date", "2026-12-06")
                        .put("meetingCount", 2)
                        .put("nextMeeting", "架构评审")
                        .put("travelCount", 1)
                        .put("nextTravel", "G108")
                        .toString(),
                ),
            ).proposal,
        )
        val digestExec = repo.executeProposal(digest.id) as ProactiveExecutionResult.Executed
        val openDigest = digestExec.uiAction as? ProactiveUiAction.OpenDigest
        assertNotNull(openDigest)
        assertEquals("早报 · 12月6日", openDigest!!.title)
        assertTrue(openDigest.body.contains("架构评审"))
        assertTrue(openDigest.body.contains("G108"))

        // 2. ACTION_SCREENSHOT_QUICK_ACTIONS -> LaunchChatPrompt with attachmentUri
        val screenshot = requireNotNull(
            repo.submit(
                ProactiveProposalDraft(
                    dedupKey = "exec:screenshot",
                    category = ProactiveProposalCategory.SCREENSHOT,
                    urgency = ProactiveProposalUrgency.NORMAL,
                    title = "截屏快捷处理",
                    shortSummary = "提文字",
                    actionType = ProactiveActions.ACTION_SCREENSHOT_QUICK_ACTIONS,
                    actionPayloadJson = """{"mediaUri":"content://media/external/images/media/42","displayName":"Screenshot_1.png"}""",
                ),
            ).proposal,
        )
        val screenshotExec = repo.executeProposal(screenshot.id) as ProactiveExecutionResult.Executed
        val shotAction = screenshotExec.uiAction as? ProactiveUiAction.LaunchChatPrompt
        assertNotNull(shotAction)
        assertEquals("content://media/external/images/media/42", shotAction!!.attachmentUri)
        assertTrue(shotAction.prompt.contains("截屏"))

        // 3. ACTION_OPEN_TRAVEL_BRIEF -> LaunchChatPrompt
        val travel = requireNotNull(
            repo.submit(
                ProactiveProposalDraft(
                    dedupKey = "exec:travel",
                    category = ProactiveProposalCategory.TRAVEL,
                    urgency = ProactiveProposalUrgency.HIGH,
                    title = "CA1234 登机口更新",
                    shortSummary = "登机口 B12",
                    actionType = ProactiveActions.ACTION_OPEN_TRAVEL_BRIEF,
                    actionPayloadJson = """{"number":"CA1234","gate":"登机口 B12","origin":"北京","destination":"上海"}""",
                ),
            ).proposal,
        )
        val travelExec = repo.executeProposal(travel.id) as ProactiveExecutionResult.Executed
        val travelPrompt = (travelExec.uiAction as? ProactiveUiAction.LaunchChatPrompt)?.prompt.orEmpty()
        assertTrue(travelPrompt.contains("CA1234"))
        assertTrue(travelPrompt.contains("B12"))

        // 4. ACTION_REVIEW_BILL -> LaunchChatPrompt
        val bill = requireNotNull(
            repo.submit(
                ProactiveProposalDraft(
                    dedupKey = "exec:bill",
                    category = ProactiveProposalCategory.BILL,
                    urgency = ProactiveProposalUrgency.NORMAL,
                    title = "续费扣款 ¥25.00",
                    shortSummary = "核对自动续费",
                    actionType = ProactiveActions.ACTION_REVIEW_BILL,
                    actionPayloadJson = """{"label":"云盘会员","amount":"25.00","isRenewal":true}""",
                ),
            ).proposal,
        )
        val billExec = repo.executeProposal(bill.id) as ProactiveExecutionResult.Executed
        val billPrompt = (billExec.uiAction as? ProactiveUiAction.LaunchChatPrompt)?.prompt.orEmpty()
        assertTrue(billPrompt.contains("25.00"))
        assertTrue(billPrompt.contains("不执行支付"))

        // 5. ACTION_PREPARE_MEETING_BRIEF -> LaunchChatPrompt
        val meeting = requireNotNull(
            repo.submit(
                ProactiveProposalDraft(
                    dedupKey = "exec:meeting",
                    category = ProactiveProposalCategory.MEETING,
                    urgency = ProactiveProposalUrgency.HIGH,
                    title = "会前准备 · 架构评审",
                    shortSummary = "15分钟后开始",
                    actionType = ProactiveActions.ACTION_PREPARE_MEETING_BRIEF,
                    actionPayloadJson = """{"title":"架构评审","location":"3F 会议室"}""",
                ),
            ).proposal,
        )
        val meetingExec = repo.executeProposal(meeting.id) as ProactiveExecutionResult.Executed
        val meetingPrompt = (meetingExec.uiAction as? ProactiveUiAction.LaunchChatPrompt)?.prompt.orEmpty()
        assertTrue(meetingPrompt.contains("架构评审"))
        assertTrue(meetingPrompt.contains("3F 会议室"))

        // 6. ACTION_LOCAL_REVIEW_ONLY (Live Space PLUGIN) -> OpenPluginPage(pluginId, page)
        val plugin = requireNotNull(
            repo.submit(
                ProactiveProposalDraft(
                    dedupKey = "exec:plugin",
                    category = ProactiveProposalCategory.PLUGIN,
                    urgency = ProactiveProposalUrgency.NORMAL,
                    title = "价格提醒",
                    shortSummary = "耳机降价",
                    sourcePackage = "plugin2:dev.price_watch",
                    actionType = ProactiveActions.ACTION_LOCAL_REVIEW_ONLY,
                    actionPayloadJson = """{"pluginId":"dev.price_watch","page":"pages/detail.html"}""",
                ),
            ).proposal,
        )
        val pluginExec = repo.executeProposal(plugin.id) as ProactiveExecutionResult.Executed
        val openPlugin = pluginExec.uiAction as? ProactiveUiAction.OpenPluginPage
        assertNotNull(openPlugin)
        assertEquals("dev.price_watch", openPlugin!!.pluginId)
        assertEquals("pages/detail.html", openPlugin.page)
    }

    @Test
    fun pendingApprovalInboxApprovalActuallyResumesAndExecutesProactiveProposal() = runBlocking(Dispatchers.IO) {
        val zone = ZoneId.of("Asia/Shanghai")
        val now = System.currentTimeMillis()
        PendingApprovalInboxService.setClockForTests { now }
        val governance = AttentionGovernanceEngine(context, clock = { now }, zoneId = { zone }, dndActiveProvider = { false })
        val manualRepo = ProactiveProposalRepository(
            context = context,
            clock = { now },
            governance = governance,
            permissionModeProvider = { AgentPermissionMode.MANUAL_APPROVAL },
            headsUpNotifier = { _, _, _, _ -> },
        )
        val reminder = requireNotNull(
            manualRepo.submit(
                ProactiveProposalDraft(
                    dedupKey = "inbox:resume-reminder",
                    category = ProactiveProposalCategory.NOTEBOOK,
                    urgency = ProactiveProposalUrgency.NORMAL,
                    title = "笔记提醒",
                    shortSummary = "提交周报",
                    actionType = ProactiveActions.ACTION_CREATE_REMINDER_TASK,
                    actionPayloadJson = """{"quote":"提交周报","dueAt":${now + 7_200_000L}}""",
                ),
            ).proposal,
        )

        val pending = manualRepo.executeProposal(reminder.id) as ProactiveExecutionResult.PendingApproval
        assertEquals(ProactiveProposalStatus.PENDING.name, manualRepo.getById(reminder.id)?.status)

        val approvalResult = PendingApprovalInboxService.approve(context, pending.approvalId)
        assertTrue(approvalResult.accepted)
        assertEquals("APPROVED", approvalResult.code)
        assertTrue(approvalResult.message.contains("已批准并执行"))
        assertEquals(ProactiveProposalStatus.EXECUTED.name, manualRepo.getById(reminder.id)?.status)
        val dao = NexoAutomationDatabase.get(context).agentTaskDao()
        val task = dao.definitionsNow().single { it.promptTemplate == "提交周报" }
        val schedule = dao.schedulesNow().single { it.definitionId == task.id }
        assertEquals(now + 7_200_000L, schedule.nextRunAt)
        assertFalse(schedule.paused)
        val replay = manualRepo.resumeApprovedProposal(reminder.id, pending.approvalId)
        assertTrue(replay is ProactiveExecutionResult.NotFound)
        assertEquals(1, dao.schedulesNow().count { it.definitionId == task.id })
    }

    private fun reminderDraft(key: String, payload: String = "{}") = ProactiveProposalDraft(
        dedupKey = key,
        category = ProactiveProposalCategory.NOTEBOOK,
        urgency = ProactiveProposalUrgency.NORMAL,
        title = "笔记提醒",
        shortSummary = "确认",
        actionType = ProactiveActions.ACTION_CREATE_REMINDER_TASK,
        actionPayloadJson = payload,
    )

    @Test
    fun concurrentApprovalsAndResumesExecuteJustOnceAcrossRepositories() = runBlocking(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        fun repository() = ProactiveProposalRepository(
            context, clock = { now }, permissionModeProvider = { AgentPermissionMode.MANUAL_APPROVAL },
            headsUpNotifier = { _, _, _, _ -> },
        )
        val repo = repository()
        val inbox = PendingApprovalInboxRepository(context, clock = { now })
        val proposal = requireNotNull(repo.submit(reminderDraft("race")).proposal)
        val requests = List(5) { async { repository().executeProposal(proposal.id) } }.awaitAll()
        val id = requests.map { (it as ProactiveExecutionResult.PendingApproval).approvalId }.distinct().single()
        val pending = inbox.listPending().single()
        assertEquals(id, pending.approvalId)
        val stale = pending.copy(approvalId = "late-ticket")
        assertFalse(inbox.enqueueIfCurrent(stale, null))
        assertTrue(repo.resumeApprovedProposal(proposal.id, id) is ProactiveExecutionResult.NotFound)
        inbox.resolve(id, true)
        assertFalse(inbox.enqueueIfCurrent(stale, pending))
        assertEquals(id, inbox.latestForRun(pending.runId)?.approvalId)
        assertTrue(repo.resumeApprovedProposal(proposal.id, "other") is ProactiveExecutionResult.NotFound)
        val results = List(5) { async { repository().resumeApprovedProposal(proposal.id, id) } }.awaitAll()
        assertEquals(1, results.count { it is ProactiveExecutionResult.Executed })
        assertEquals(4, results.count { it is ProactiveExecutionResult.NotFound })
        assertEquals(ProactiveProposalStatus.EXECUTED.name, repo.getById(proposal.id)?.status)
        assertNull(repo.dismiss(proposal.id))
        assertNull(repo.snooze(proposal.id))
        assertTrue(NexoAutomationDatabase.get(context).agentTaskDao().schedulesNow().isEmpty())
    }

    @Test
    fun approvalMustBelongToLiveUnchangedProposalAndCannotUseSessionGrants() = runBlocking(Dispatchers.IO) {
        var now = System.currentTimeMillis()
        val repo = ProactiveProposalRepository(
            context, clock = { now }, permissionModeProvider = { AgentPermissionMode.MANUAL_APPROVAL },
            headsUpNotifier = { _, _, _, _ -> },
        )
        val inbox = PendingApprovalInboxRepository(context, clock = { now })
        val a = requireNotNull(repo.submit(reminderDraft("a")).proposal)
        val b = requireNotNull(repo.submit(reminderDraft("b")).proposal)
        val run = "proactive:" + a.id
        val tool = "proactive:" + a.actionType.lowercase()
        RunSessionApprovalGrants.grantForRun(run, tool)
        RunSessionApprovalGrants.grantOnce(run, "unrelated", tool, null)
        val first = repo.executeProposal(a.id) as ProactiveExecutionResult.PendingApproval
        inbox.resolve(first.approvalId, false)
        assertTrue(repo.resumeApprovedProposal(a.id, first.approvalId) is ProactiveExecutionResult.NotFound)
        now++
        val next = repo.executeProposal(a.id) as ProactiveExecutionResult.PendingApproval
        assertFalse(first.approvalId == next.approvalId)
        inbox.resolve(next.approvalId, true)
        assertTrue(repo.resumeApprovedProposal(b.id, next.approvalId) is ProactiveExecutionResult.NotFound)
        val dao = NexoAutomationDatabase.get(context).proactiveProposalDao()
        dao.insert(a.copy(actionPayloadJson = JSONObject().put("quote", "changed").toString()))
        assertTrue(repo.resumeApprovedProposal(a.id, next.approvalId) is ProactiveExecutionResult.NotFound)
        dao.insert(a)
        now = requireNotNull(a.expiresAt)
        assertTrue(repo.resumeApprovedProposal(a.id, next.approvalId) is ProactiveExecutionResult.NotFound)
        assertTrue(repo.executeProposal(a.id) is ProactiveExecutionResult.NotFound)
        assertEquals(ProactiveProposalStatus.PENDING.name, repo.getById(a.id)?.status)
    }

    @Test
    fun overdueReminderRollsBackAndDismissalInvalidatesPendingApproval() = runBlocking(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val repo = ProactiveProposalRepository(
            context, clock = { now }, permissionModeProvider = { AgentPermissionMode.MANUAL_APPROVAL },
            headsUpNotifier = { _, _, _, _ -> },
        )
        val inbox = PendingApprovalInboxRepository(context, clock = { now })
        val old = requireNotNull(repo.submit(reminderDraft("old", JSONObject().put("dueAt", now).toString())).proposal)
        val id = (repo.executeProposal(old.id) as ProactiveExecutionResult.PendingApproval).approvalId
        inbox.resolve(id, true)
        assertTrue(repo.resumeApprovedProposal(old.id, id) is ProactiveExecutionResult.NotFound)
        assertEquals(ProactiveProposalStatus.PENDING.name, repo.getById(old.id)?.status)
        assertTrue(NexoAutomationDatabase.get(context).agentTaskDao().definitionsNow().isEmpty())
        val other = requireNotNull(repo.submit(reminderDraft("other")).proposal)
        val otherId = (repo.executeProposal(other.id) as ProactiveExecutionResult.PendingApproval).approvalId
        assertEquals(ProactiveProposalStatus.DISMISSED.name, repo.dismiss(other.id)?.status)
        inbox.resolve(otherId, true)
        assertTrue(repo.resumeApprovedProposal(other.id, otherId) is ProactiveExecutionResult.NotFound)
        assertTrue(inbox.listPending().isEmpty())
    }

    @Test
    fun snoozedCardStillOwnsItsDedupKeyAfterCooldown() = runBlocking(Dispatchers.IO) {
        var now = System.currentTimeMillis()
        val repo = ProactiveProposalRepository(context, clock = { now }, headsUpNotifier = { _, _, _, _ -> })
        val draft = reminderDraft("snoozed").copy(cooldownMs = 0L)
        val original = requireNotNull(repo.submit(draft).proposal)
        assertNotNull(repo.snooze(original.id, 120_000L))
        now += 60_000L
        assertNull(repo.submit(draft).proposal)
        assertTrue(repo.listActive().isEmpty())
        now += 60_000L
        assertNull(repo.submit(draft).proposal)
        assertEquals(listOf(original.id), repo.listActive().map { it.id })
        assertNotNull(repo.dismiss(original.id))
        assertNotNull(repo.submit(draft).proposal)
    }

    @Test
    fun cancelledPermissionLookupDoesNotExecuteOrEnqueue() = runBlocking(Dispatchers.IO) {
        val repo = ProactiveProposalRepository(
            context, permissionModeProvider = { throw kotlinx.coroutines.CancellationException("cancel") },
            headsUpNotifier = { _, _, _, _ -> },
        )
        val proposal = requireNotNull(repo.submit(reminderDraft("cancel")).proposal)
        val failure = runCatching { repo.executeProposal(proposal.id) }.exceptionOrNull()
        assertTrue(failure is kotlinx.coroutines.CancellationException)
        assertEquals(ProactiveProposalStatus.PENDING.name, repo.getById(proposal.id)?.status)
        assertTrue(PendingApprovalInboxRepository(context).listPending().isEmpty())
    }

    @Test
    fun geofencePermissionRequiresFineAndBackgroundAndPollLocationHonorsProximityPayload() = runBlocking(Dispatchers.IO) {
        val app = context as Application
        val shadowApp = Shadows.shadowOf(app)

        // Coarse-only is rejected
        shadowApp.denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        shadowApp.grantPermissions(Manifest.permission.ACCESS_COARSE_LOCATION)
        assertEquals(GeofencePermissionState.MISSING_FINE_LOCATION, ProactiveGeofenceHelper.permissionState(context))
        assertFalse(ProactiveGeofenceHelper.hasLocationPermission(context))

        // Fine without background reports explicit MISSING_BACKGROUND_LOCATION on API 29+
        shadowApp.grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        assertEquals(GeofencePermissionState.MISSING_BACKGROUND_LOCATION, ProactiveGeofenceHelper.permissionState(context))
        assertFalse(ProactiveGeofenceHelper.hasLocationPermission(context))

        // Both fine and background -> READY
        shadowApp.grantPermissions(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        assertEquals(GeofencePermissionState.READY, ProactiveGeofenceHelper.permissionState(context))
        assertTrue(ProactiveGeofenceHelper.hasLocationPermission(context))

        // AutomationTriggers.pollLocation honors proximityAlert=true directly without GPS
        val db = NexoAutomationDatabase.get(context)
        val now = System.currentTimeMillis()
        val defId = "def-geofence-1"
        db.agentTaskDao().insertDefinition(
            AgentTaskDefinitionEntity(
                id = defId,
                title = "到家提醒",
                runKind = AgentTaskRunKind.CHAT,
                targetId = "default",
                promptTemplate = "到家了",
                participantConfigJson = "{}",
                policyJson = AutomationSpec().json(),
                enabled = true,
                createdAt = now,
                updatedAt = now,
            ),
        )
        val trigger = AutomationTriggerEntity(
            id = "trg-geofence-1",
            definitionId = defId,
            type = AutomationTrigger.LOCATION_ENTER.name,
            source = LocationAutomationConfig(31.2304, 121.4737, 200).encode(),
            enabled = true,
        )
        db.triggerDao().save(trigger)

        val payload = JSONObject()
            .put("triggerId", trigger.id)
            .put("entering", true)
            .put("proximityAlert", true)
            .put("observedAt", now)
        AutomationTriggers.pollLocation(
            trigger = trigger,
            type = AutomationTrigger.LOCATION_ENTER,
            state = AutomationState(charging = false, network = true, unlocked = true, battery = 80),
            context = context,
            eventType = AutomationTrigger.LOCATION_ENTER.name,
            eventKey = "proximity:${trigger.id}:LOCATION_ENTER:1",
            eventPayload = payload,
            eventAt = now,
        )
        val runs = db.agentTaskDao().runsForDefinition(defId)
        assertEquals("Proximity alert must queue automation run without GPS poll", 1, runs.size)
    }

    private fun locateAutomationV2Schema(): File {
        val candidates = listOf(
            File("../data-database/schemas/io.github.mangi.nexo.storage.NexoAutomationDatabase/2.json"),
            File("data-database/schemas/io.github.mangi.nexo.storage.NexoAutomationDatabase/2.json"),
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("Could not locate NexoAutomationDatabase/2.json schema from ${File("").absolutePath}")
    }
}
