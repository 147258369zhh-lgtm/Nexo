package io.github.mangi.nexo.agent.memory.kb

import io.github.mangi.nexo.storage.NexoCoreDatabase
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = android.app.Application::class)
class MicroTablePatchTest {
    @Test fun concurrentFirstRowsShareExactlyOneNewTable() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val results = List(4) { n ->
            async(kotlinx.coroutines.Dispatchers.IO) {
                val args = JSONObject().put("table", "parallel-inbox")
                    .put("values", JSONObject().put("index", n))
                JSONObject(KnowledgeBaseTools.upsertTableRow(context, args))
            }
        }.awaitAll()
        val table = results.map { it.getString("table_id") }.distinct().single()
        assertEquals(1, results.count { it.getBoolean("created_table") })
        val rows = NexoCoreDatabase.get(context).knowledgeBaseDao().rowsForTable(table)
        assertEquals(4, rows.size)
    }

    @Test fun concurrentEditsAndExplicitClearsPreserveOtherColumns() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val repo = KnowledgeBaseRepository
        val table = repo.createTable(context, "通讯录", "", listOf("姓名", "电话", "状态"))
        val row = repo.upsertRow(context, table.id, mapOf("姓名" to "小林", "电话" to "123", "状态" to "待办"))
        val dao = NexoCoreDatabase.get(context).knowledgeBaseDao()
        suspend fun patch(key: String, value: Any, tableId: String = table.id): Boolean {
            val args = JSONObject().put("table", tableId).put("row_id", row.id)
                .put("values", JSONObject().put(key, value))
            return JSONObject(KnowledgeBaseTools.upsertTableRow(context, args)).getBoolean("ok")
        }
        assertTrue(patch("状态", "完成"))
        val saved = requireNotNull(dao.rowById(row.id))
        assertEquals(row.createdAt, saved.createdAt)
        assertEquals(mapOf("姓名" to "小林", "电话" to "123", "状态" to "完成"), repo.parseRowValues(saved))
        assertTrue("123" in saved.searchText && "待办" !in saved.searchText)
        awaitAll(async { patch("电话", "456") }, async { patch("状态", "复核") }).forEach { assertTrue(it) }
        assertEquals(mapOf("姓名" to "小林", "电话" to "456", "状态" to "复核"),
            repo.parseRowValues(requireNotNull(dao.rowById(row.id))))
        val other = repo.createTable(context, "其他", "", listOf("姓名"))
        assertFalse(patch("姓名", "其他人", other.id))
        repeat(2) { assertTrue(patch("电话", "")) }
        assertTrue(patch("状态", JSONObject.NULL))
        assertEquals(mapOf("姓名" to "小林", "电话" to "", "状态" to ""),
            repo.parseRowValues(requireNotNull(dao.rowById(row.id))))
    }
}
