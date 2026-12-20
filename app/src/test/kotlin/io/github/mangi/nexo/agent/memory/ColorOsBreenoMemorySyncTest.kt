package io.github.mangi.nexo.agent.memory

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import io.github.mangi.nexo.agent.tool.ColorOsMemoryDatabaseQuery
import io.github.mangi.nexo.core.ColorOsMemoryBridgeProtocol
import io.github.mangi.nexo.data.datastore.SettingsDataStore
import io.github.mangi.nexo.data.repository.AgentMemoryRepository
import io.github.mangi.nexo.fork.learning.LearningDatabase
import io.github.mangi.nexo.storage.DatabaseRegistry
import io.github.zhh_lgtm.nexo.kernel.api.BreenoSyncPolicy
import io.github.zhh_lgtm.nexo.memory.AgentMemoryScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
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
class ColorOsBreenoMemorySyncTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var breenoDb: SQLiteDatabase
    private var now = 1_750_000_000_000L

    @Before
    fun setUp() {
        DatabaseRegistry.deleteAllForTests(context)
        ColorOsBreenoMemorySyncService.Store.resetForTests(context)
        SettingsDataStore.init(context)
        runBlocking {
            SettingsDataStore.setMemoryEnabled(true)
            AgentMemoryRepository.resetForTests(context)
        }
        breenoDb = SQLiteDatabase.create(null)
        breenoDb.execSQL(
            "CREATE TABLE memories (" +
                "memory_id TEXT, data_text TEXT, data_text_cleanup TEXT, scene_name TEXT, " +
                "created_time INTEGER, update_time INTEGER, deleted INTEGER, recycle_time INTEGER" +
                ")",
        )
    }

    @After
    fun tearDown() {
        breenoDb.close()
        ColorOsBreenoMemorySyncService.Store.resetForTests(context)
        DatabaseRegistry.closeAllForTests(context)
    }

    private fun insertBreenoRow(
        id: String,
        text: String,
        scene: String,
        createdTime: Long,
        updateTime: Long = createdTime,
        deleted: Int = 0,
    ) {
        breenoDb.execSQL(
            "INSERT INTO memories VALUES (?, ?, ?, ?, ?, ?, ?, 0)",
            arrayOf<Any>(id, text, text, scene, createdTime, updateTime, deleted),
        )
    }

    private fun querySource(): BreenoIncrementalSource = BreenoIncrementalSource { sinceMs, lastMemoryId, limit ->
        ColorOsMemoryDatabaseQuery.execute(
            breenoDb,
            ColorOsMemoryBridgeProtocol.OPERATION_SYNC_INCREMENTAL,
            JSONObject()
                .put("since_ms", sinceMs)
                .put("last_memory_id", lastMemoryId)
                .put("limit", limit),
        )
    }

    @Test
    fun watermarkedIncrementalPaginationDedupSensitiveFilterAndConflictRouting() = runBlocking(Dispatchers.IO) {
        // Same timestamp tie-break on m-01 / m-02, sensitive row m-03, deleted row m-04, normal row m-05
        insertBreenoRow("m-01", "常去深圳南山科技园科兴科学园办公", "常去地点", createdTime = 1_000L, updateTime = 1_000L)
        insertBreenoRow("m-02", "每周三晚上八点参加技术架构例会", "日程习惯", createdTime = 1_000L, updateTime = 1_000L)
        insertBreenoRow("m-03", "登录口令 password=top-secret-999 请勿外泄", "安全笔记", createdTime = 2_000L, updateTime = 2_000L)
        insertBreenoRow("m-04", "已删除的草稿不应该同步过来", "草稿", createdTime = 2_500L, updateTime = 2_500L, deleted = 1)
        insertBreenoRow("m-05", "咖啡固定点半糖去冰拿铁", "饮食偏好", createdTime = 3_000L, updateTime = 3_000L)

        // Direct incremental query pagination check with limit=2
        val page1 = JSONObject(
            ColorOsMemoryDatabaseQuery.execute(
                breenoDb,
                ColorOsMemoryBridgeProtocol.OPERATION_SYNC_INCREMENTAL,
                JSONObject().put("since_ms", 0L).put("last_memory_id", "").put("limit", 2),
            ),
        )
        assertTrue(page1.getBoolean("ok"))
        assertEquals(2, page1.getInt("count"))
        assertTrue(page1.getBoolean("has_more"))
        assertEquals(1_000L, page1.getLong("next_since_ms"))
        assertEquals("m-02", page1.getString("next_last_memory_id"))

        val db = LearningDatabase.get(context)
        val service = ColorOsBreenoMemorySyncService(
            context = context,
            database = db,
            source = querySource(),
            isHookEnabled = { true },
            isMemoryEnabled = { true },
            clock = { now },
        )
        // Use small batchSize=5 (min clamp) so everything paginates cleanly via service
        val firstRun = service.syncIfDue()
        assertTrue(firstRun.executed)
        assertEquals("synced", firstRun.status)
        assertEquals(3, firstRun.importedCount) // m-01, m-02, m-05 imported; m-03 sensitive filtered; m-04 deleted ignored
        assertEquals(0, firstRun.conflictCount)
        assertEquals(3_000L, firstRun.cursor.lastUpdatedTimeMs)
        assertEquals("m-05", firstRun.cursor.lastMemoryId)

        val repo = MemoryReviewRepository(db) { now }
        assertEquals(3, repo.active(listOf(AgentMemoryScope.GLOBAL)).size)
        assertTrue(repo.active(listOf(AgentMemoryScope.GLOBAL)).none { it.content.contains("top-secret") })

        // 3-day default interval: syncIfDue skips when only 1 day has elapsed
        now += 1L * BreenoSyncPolicy.ONE_DAY_MILLIS
        val skippedFresh = service.syncIfDue()
        assertFalse(skippedFresh.executed)
        assertEquals("not_due", skippedFresh.status)

        // Add a conflicting Breeno memory on the same scene ("饮食偏好") and a duplicate replay
        insertBreenoRow("m-06", "咖啡改为全糖热美式不要拿铁", "饮食偏好", createdTime = 4_000L, updateTime = 4_000L)

        // One-tap manual sync runs immediately even before 3 days elapse, dedups old rows, and routes conflict
        val manualRun = service.syncNow()
        assertTrue(manualRun.executed)
        assertEquals("synced", manualRun.status)
        assertEquals(0, manualRun.importedCount)
        assertEquals(1, manualRun.conflictCount)
        assertEquals("m-06", manualRun.cursor.lastMemoryId)
        assertEquals(1, repo.conflictInbox().size)
        assertEquals("conflict", repo.conflictInbox().single().status)

        // After 3 days elapse, syncIfDue runs again and finds 0 new items (no duplicates)
        now += 3L * BreenoSyncPolicy.ONE_DAY_MILLIS
        val dueRun = service.syncIfDue()
        assertTrue(dueRun.executed)
        assertEquals(0, dueRun.importedCount)
        assertEquals(0, dueRun.conflictCount)
        assertEquals(3, repo.active(listOf(AgentMemoryScope.GLOBAL)).size)
    }

    @Test
    fun failedSecondPageAndMalformedRetryKeepLastCompletedCursor() = runBlocking(Dispatchers.IO) {
        val requests = mutableListOf<Pair<Long, String>>()
        val service = ColorOsBreenoMemorySyncService(
            context = context,
            source = BreenoIncrementalSource { since, id, _ ->
                requests += since to id
                when (requests.size) {
                    1 -> """{"ok":true,"items":[{"memory_id":"a","sync_timestamp":42}],"has_more":true}"""
                    2 -> error("source disconnected")
                    else -> "invalid"
                }
            },
            isHookEnabled = { true },
            isMemoryEnabled = { true },
            clock = { 5_000L },
        )
        val failed = service.syncNow()
        assertEquals("fetch_failed", failed.status)
        assertEquals("BREENO_FETCH_FAILED", failed.errorCode)
        assertEquals("source disconnected", service.readState().lastError)
        assertEquals(42L, failed.cursor.lastUpdatedTimeMs)
        assertEquals("a", failed.cursor.lastMemoryId)
        assertEquals(failed.cursor, service.readCursor())

        val retry = service.syncNow()
        assertEquals("source_unavailable", retry.status)
        assertEquals("BREENO_SYNC_ERROR", service.readState().lastError)
        assertEquals(failed.cursor, retry.cursor)
        assertEquals(failed.cursor, service.readCursor())
        assertEquals(listOf(0L to "", 42L to "a", 42L to "a"), requests)
    }

    @Test
    fun hookDisabledIsCleanZeroWriteNoOp() = runBlocking(Dispatchers.IO) {
        insertBreenoRow("m-10", "小布记忆正常内容测试", "日常", createdTime = 1_000L, updateTime = 1_000L)
        var fetchCalled = false
        val db = LearningDatabase.get(context)
        val service = ColorOsBreenoMemorySyncService(
            context = context,
            database = db,
            source = BreenoIncrementalSource { _, _, _ ->
                fetchCalled = true
                error("source must not be queried when hook is disabled")
            },
            isHookEnabled = { false },
            isMemoryEnabled = { true },
            clock = { now },
        )

        val outcome = service.syncNow()
        assertFalse(outcome.executed)
        assertEquals("hook_disabled", outcome.status)
        assertFalse(fetchCalled)
        assertTrue(db.memoryDao().entries().isEmpty())
    }

    @Test
    fun backupBusyReturnsDeferredOutcomeWithoutAdvancingPastUncommittedRow() = runBlocking(Dispatchers.IO) {
        insertBreenoRow("m-busy-1", "备份期间延迟同步的小布记忆内容", "日常", createdTime = 5_000L, updateTime = 0L)
        val db = LearningDatabase.get(context)
        val service = ColorOsBreenoMemorySyncService(
            context = context,
            database = db,
            source = querySource(),
            isHookEnabled = { true },
            isMemoryEnabled = { true },
            clock = { now },
        )
        val busyOutcome = io.github.mangi.nexo.data.repository.NexoBackupOperations.exclusive {
            service.syncNow()
        }
        assertFalse(busyOutcome.executed)
        assertEquals("busy", busyOutcome.status)
        assertEquals("NEXO_BACKUP_BUSY", busyOutcome.errorCode)
        assertEquals(0L, busyOutcome.cursor.lastUpdatedTimeMs)
        assertEquals("", busyOutcome.cursor.lastMemoryId)
        assertTrue(db.memoryDao().entries().isEmpty())

        // Once backup lock is released, the deferred row syncs cleanly on retry!
        val retryOutcome = service.syncNow()
        assertTrue(retryOutcome.executed)
        assertEquals("synced", retryOutcome.status)
        assertEquals(1, retryOutcome.importedCount)
        assertEquals(5_000L, retryOutcome.cursor.lastUpdatedTimeMs)
        assertEquals("m-busy-1", retryOutcome.cursor.lastMemoryId)
    }

    @Test
    fun coldStartWithNullSettingsPreferencesReadsPersistedToggleAndSettingsDataStore() = runBlocking(Dispatchers.IO) {
        insertBreenoRow("m-cold-1", "冷启动工作管理器读取持久化开关的小布记忆", "偏好", createdTime = 6_000L, updateTime = 0L)
        val db = LearningDatabase.get(context)
        assertEquals(null, io.github.mangi.nexo.NexoApp.settingsPreferences.value)

        // 1. Default cold-start with memory enabled in SettingsDataStore does NOT treat null prefs as disabled
        SettingsDataStore.setMemoryEnabled(true)
        val coldService = ColorOsBreenoMemorySyncService(
            context = context,
            database = db,
            source = querySource(),
            clock = { now },
        )
        val enabledRun = coldService.syncNow()
        assertTrue(enabledRun.executed)
        assertEquals("synced", enabledRun.status)
        assertEquals(1, enabledRun.importedCount)

        // 2. Persisted memoryEnabled=false in SettingsDataStore disables cold-start sync
        SettingsDataStore.setMemoryEnabled(false)
        val memoryOffRun = coldService.syncNow()
        assertFalse(memoryOffRun.executed)
        assertEquals("memory_disabled", memoryOffRun.status)

        // 3. Persisted cached hook toggle=false disables cold-start sync even when NexoApp.settingsPreferences is null
        SettingsDataStore.setMemoryEnabled(true)
        ColorOsBreenoMemorySyncService.Store.saveCachedHookEnabled(context, false)
        val hookOffRun = coldService.syncNow()
        assertFalse(hookOffRun.executed)
        assertEquals("hook_disabled", hookOffRun.status)
    }
}
