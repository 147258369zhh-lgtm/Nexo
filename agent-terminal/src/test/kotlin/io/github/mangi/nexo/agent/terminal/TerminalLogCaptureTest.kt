package io.github.mangi.nexo.agent.terminal

import java.io.File
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TerminalLogCaptureTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun archivesBothPipesBeforeCollectorTruncationAndSeparatesProbe() {
        val root = temp.newFolder()
        val out = "开始\n" + "x".repeat(300_000) + "\nwarning: missing\nerror: broken\n" +
            "diff --git a/f b/f\n+new\n-old\n" + "b".repeat(7000) + "\n结束\n"
        val err = "Traceback\n" + "错误".repeat(2100) + "fatal: end"
        TerminalLogCapture(root, "a", "test").use { capture ->
            val collector = ByteArrayOutputCollector(capture.stdout::accept)
            collector.readFrom(("test:begin\nuid=0\ntest:end\n" + out).byteInputStream(), 1024)
            capture.stderr.accept(err.toByteArray())
            val json = capture.attach(JSONObject().put("exit_code", 3), collector.text(), "", false, true, false)
            val summary = json.getString("stdout")
            assertTrue(summary.length < 4096)
            listOf("开始", "warning: missing", "error: broken", "+1 -1", "结束", "exit_code=3").forEach {
                assertTrue(it, summary.contains(it))
            }
            assertTrue(json.getString("stderr").contains("Traceback"))
            assertTrue(json.getBoolean("output_truncated"))
            assertEquals(out, File(json.getString("stdout_path")).readText())
            assertEquals(err, File(json.getString("stderr_path")).readText())
        }
    }

    @Test fun persistentSessionPreservesMiddleAndExcludesStatusAndLaterOutput() {
        val expected = "首行\n" + "行".repeat(90000) + "\nException: test\n" + "记录😀".repeat(40000)
        TerminalLogCapture(temp.newFolder(), "b").use { capture ->
            val pipe = TerminalSessionOutput()
            pipe.begin("finish", capture.stdout)
            pipe.readFrom((expected + "\nfinish:5:/tmp\nnoise").byteInputStream())
            pipe.clear()
            assertEquals(expected, requireNotNull(capture.stdout.finish()).readText())
            capture.stderr.accept("小输出".toByteArray())
            assertNull(capture.stderr.finish())
        }
    }

    @Test fun archiveFailureIsExplicitAndDoesNotPretendTheCommandCanBeReplayed() {
        TerminalLogCapture(temp.newFile(), "c").use { capture ->
            capture.stdout.accept(ByteArray(5000))
            val json = capture.attach(JSONObject().put("exit_code", 0), "ok", "", false, false, false)
            assertTrue(json.has("archive_error"))
            assertFalse(json.has("stdout_path"))
            assertEquals(0, json.getInt("exit_code"))
        }
    }
    @Test fun incompleteDrainIsReportedEvenWhenArchiveExists() {
        TerminalLogCapture(temp.newFolder(), "drain").use { capture ->
            capture.stdout.accept(ByteArray(5000))
            val json = capture.attach(
                JSONObject().put("exit_code", 0), "partial", "", false, false, false,
                stdoutDrainIncomplete = true,
            )
            assertTrue(json.getBoolean("archive_incomplete"))
            assertTrue(json.getBoolean("stdout_truncated"))
            assertTrue(json.has("stdout_path"))
        }
    }

}
