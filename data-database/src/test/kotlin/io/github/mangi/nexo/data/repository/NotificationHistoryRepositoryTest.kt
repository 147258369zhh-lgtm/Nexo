package io.github.mangi.nexo.data.repository

import android.app.Application
import android.content.Context
import io.github.mangi.nexo.storage.DatabaseRegistry
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class NotificationHistoryRepositoryTest {
    private lateinit var context: Context
    private lateinit var repository: NotificationHistoryRepository

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        DatabaseRegistry.deleteAllForTests(context)
        repository = NotificationHistoryRepository(context)
    }

    @After
    fun tearDown() {
        DatabaseRegistry.deleteAllForTests(context)
    }

    @Test
    fun `query and package filters only return matching notification`() {
        val now = System.currentTimeMillis()
        repository.record("one", "com.example.food", "订单配送中", "骑手即将送达", null, now)
        repository.record("two", "com.example.chat", "新消息", "今晚见", null, now - 1)

        val result = JSONObject(repository.search("骑手", "com.example.food", 24, 20))

        assertEquals(1, result.getInt("count"))
        assertEquals("com.example.food", result.getJSONArray("items").getJSONObject(0).getString("package_name"))
    }

    @Test
    fun replacesSameKeyAndExcludesExpiredRecords() {
        val now = System.currentTimeMillis()
        repository.record("same", "com.example.food", "旧状态", null, null, now - 1)
        repository.record("same", "com.example.food", "已送达", null, null, now)
        repository.record("expired", "com.example.food", "很久以前", null, null, now - 8L * 24 * 60 * 60 * 1_000)

        val serialized = repository.search("", "", 168, 20)
        val result = JSONObject(serialized)

        assertEquals(1, result.getInt("count"))
        assertFalse(serialized.contains("旧状态"))
        assertFalse(serialized.contains("很久以前"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun negativeLimitCannotBecomeAnUnboundedSqliteQuery() {
        repository.search("", "", 24, -1)
    }

    @Test
    fun queryCannotExposeExpiredRowsBetweenPrunes() {
        val dao = io.github.mangi.nexo.storage.NexoAutomationDatabase.get(context).notificationHistoryDao()
        java.util.concurrent.CompletableFuture.runAsync {
            dao.upsert(io.github.mangi.nexo.storage.NotificationHistoryEntity(
                "stale", "com.example", "expired", null, null, System.currentTimeMillis() - 8L * 24 * 3_600_000))
        }.get(15, java.util.concurrent.TimeUnit.SECONDS)
        assertEquals(0, JSONObject(repository.search("", "", Int.MAX_VALUE, 1)).getInt("count"))
    }
}
