package io.github.mangi.nexo.agent.terminal

import io.github.zhh_lgtm.nexo.workspace.files.LocalFileToolBackend
import android.app.Application
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class FileToolDispatcherTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun csvSummaryUsesWholeRecordsAndExactDecimalsAcrossReadBoundaries() {
        val input = temporary.newFile("values.csv")
        val label = "一,类\n二"
        input.bufferedWriter().use { writer ->
            writer.write("\uFEFF类别,金额\r\n")
            repeat(2400) { writer.write("\"一,类\r\n二\",0.01\r\n") }
            writer.write("\"一,类\r\n二\",-0.10\r\n\r\n")
            writer.write("\"引\"\"号\",9007199254740993.10")
        }
        val args = JSONObject().put("path", input.name).put("csv_summary",
            JSONObject().put("group_by", "类别").put("sum_column", "金额"))
        val backend = LocalFileToolBackend(RuntimeFileTransferLimits, temporary.root)
        fun read() = JSONObject(FileToolDispatcher.execute(backend, "read_file", args))
        val result = read()
        assertTrue(result.toString(), result.getBoolean("ok"))
        assertEquals(input.length(), result.getLong("size_bytes"))
        assertEquals(2402L, result.getLong("rows"))
        assertEquals("23.90", result.getJSONObject("by_group").getString(label))
        assertEquals("9007199254740993.10", result.getJSONObject("by_group").getString("引\"号"))
        assertEquals("9007199254741017.00", result.getString("total"))
        assertTrue(!result.has("content"))
        args.put("expected_revision", result.getString("revision"))
        input.appendText("\n另一类,1")
        assertEquals("FILE_CHANGED", read().getString("code"))
    }

    @Test fun csvSummaryRefusesPartialOrAmbiguousTotals() {
        val input = temporary.newFile("values.csv")
        val backend = LocalFileToolBackend(RuntimeFileTransferLimits, temporary.root)
        val args = JSONObject().put("path", input.name).put("csv_summary",
            JSONObject().put("group_by", "group").put("sum_column", "amount"))
        fun read() = JSONObject(FileToolDispatcher.execute(backend, "read_file", args))
        for ((csv, code) in listOf(
            "group,amount,amount\na,1,2" to "CSV_COLUMN_INVALID", "group,other\na,1" to "CSV_COLUMN_INVALID",
            "group,amount\na,1\nb," to "CSV_NUMBER_INVALID", "group,amount\na,1e2000000" to "CSV_NUMBER_INVALID",
            "group,amount\na,1\nb,2,extra" to "CSV_INVALID", "group,amount\n\"open" to "CSV_INVALID",
        )) {
            input.writeText(csv)
            val result = read()
            assertEquals(result.toString(), code, result.getString("code"))
            assertTrue(!result.has("total"))
        }
        input.writeText("group,amount\n")
        assertEquals(0L, read().getLong("rows"))
        args.put("max_lines", 1)
        assertEquals("INVALID_ARGUMENT", read().getString("code"))
    }

    @Test
    fun missingOrNonTextFileArgumentsNeverWrite() {
        val file = temporary.newFile("memo.txt").apply { writeText("original") }
        val backend = LocalFileToolBackend(RuntimeFileTransferLimits, temporary.root)
        val nonTextValues = listOf(JSONObject.NULL, JSONObject().put("text", "changed"), JSONArray().put("changed"))
        listOf("path", "content").forEach { key ->
            listOf<Any?>(null).plus(nonTextValues).forEach { value ->
                val args = JSONObject().put("path", file.name).put("content", "changed")
                if (value == null) args.remove(key) else args.put(key, value)
                rejectsText(key) { FileToolDispatcher.execute(backend, "write_file", args) }
                assertEquals("original", file.readText())
                assertEquals(listOf(file.name), temporary.root.list()!!.toList())
            }
        }
    }

    @Test
    fun missingOrNonTextReplacementNeverEdits() {
        val file = temporary.newFile("memo.txt").apply { writeText("original") }
        val backend = LocalFileToolBackend(RuntimeFileTransferLimits, temporary.root)
        listOf("old_text", "new_text").forEach { key ->
            listOf(null, JSONObject.NULL, JSONObject().put("text", "changed")).forEach { value ->
                val args = JSONObject().put("path", file.name).put("old_text", "original").put("new_text", "changed")
                if (value == null) args.remove(key) else args.put(key, value)
                rejectsText(key) { FileToolDispatcher.execute(backend, "edit_file", args) }
                assertEquals("original", file.readText())
            }
        }
    }

    @Test
    fun explicitEmptyTextStillClearsFilesAndDeletesMatches() {
        val file = temporary.newFile("memo.txt").apply { writeText("original") }
        val backend = LocalFileToolBackend(RuntimeFileTransferLimits, temporary.root)
        val edited = JSONObject(FileToolDispatcher.execute(backend, "edit_file", JSONObject()
            .put("path", file.name).put("old_text", "origin").put("new_text", "")))
        assertTrue(edited.toString(), edited.getBoolean("ok"))
        assertEquals("al", file.readText())
        val written = JSONObject(FileToolDispatcher.execute(backend, "write_file", JSONObject()
            .put("path", file.name).put("content", "")))
        assertTrue(written.toString(), written.getBoolean("ok"))
        assertEquals("", file.readText())
    }

    private fun rejectsText(key: String, operation: () -> Unit) {
        try {
            operation()
            throw AssertionError("accepted non-text $key")
        } catch (failure: JSONException) {
            assertTrue(failure.message.orEmpty(), failure.message.orEmpty().contains(key))
        }
    }
}
