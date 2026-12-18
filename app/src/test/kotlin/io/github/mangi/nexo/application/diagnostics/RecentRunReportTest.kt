package io.github.mangi.nexo.application.diagnostics

import io.github.zhh_lgtm.nexo.application.api.ExecutionFact
import io.github.zhh_lgtm.nexo.kernel.api.RunEventType
import org.junit.Assert.*
import org.junit.Test
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

class RecentRunReportTest {
    @Test fun neverCopyFreeformFieldsIntoExports() {
        val fact = ExecutionFact(key = "private-user", type = RunEventType.RUN_FAILED,
            createdAt = 1234L, toolName = "private-tool", payloadRef = "private-path", errorCode = "PRIVATE_PAYLOAD")
        val line = RecentRunReport.eventLine(fact)
        assertEquals("1970-01-01T00:00:01.234Z  RUN_FAILED error=OTHER", line)
        assertTrue(RecentRunReport.eventLine(fact.copy(errorCode = "CONTEXT_OVERFLOW")).endsWith("error=CONTEXT_OVERFLOW"))
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = android.app.Application::class)
class RecentRunExportTest {
    @Test fun documentMatchesPreviewAndCannotSucceedWhenStorageFails() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val report = RecentRunReport.collect(context)
        assertTrue(report.contains("Nexo Doctor") && report.contains("运行轨迹"))
        assertFalse(report.contains("运行记录读取失败"))
        val uri = Uri.parse("content://logs.test/report.txt")
        val stream = ByteArrayOutputStream()
        shadowOf(context.contentResolver).registerOutputStream(uri, stream)
        RecentRunReport.export(context, uri, report)
        assertEquals(report, stream.toString("UTF-8"))
        shadowOf(context.contentResolver).registerOutputStream(uri, object : ByteArrayOutputStream() {
            override fun close() = throw IOException("disk full")
        })
        assertTrue(runCatching { RecentRunReport.export(context, uri, report) }.exceptionOrNull() is IOException)
        assertTrue(runCatching { RecentRunReport.export(context, Uri.parse("file:///unused"), report) }.isFailure)
    }
}
