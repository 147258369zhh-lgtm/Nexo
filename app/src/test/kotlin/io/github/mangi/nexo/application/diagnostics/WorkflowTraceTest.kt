package io.github.mangi.nexo.application.diagnostics

import android.app.Application
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class WorkflowTraceTest {
    @Test fun exportsOnlyTrustedFieldsAndDiffsPerRunWithoutLeakingIds() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val a = "private-run-a"
        val b = "private-run-b"
        val secret = "/sdcard/Downloads/secret.txt"
        WorkflowTrace.record(context, a, 1, "WORKFLOW_STARTED")
        WorkflowTrace.tools(context, a, 1, setOf("terminal", "nexo_control", "plugin", "mcp_private"))
        WorkflowTrace.tools(context, b, 1, setOf("list_directory"))
        WorkflowTrace.record(context, a, 1, "TOOL_DISCOVERED", secret, "private-code")
        WorkflowTrace.record(context, b, 1, "TOOL_FINISHED", "list_directory", "STALE_CURSOR")
        WorkflowTrace.record(context, a, 2, secret, "read_file", "OK")
        WorkflowTrace.record(context, a, 2, "POLICY_CHANGED", "skills_read", "READ_ONLY")
        WorkflowTrace.tools(context, a, 2, setOf("terminal", "tool_activate", "custom-$secret"))
        WorkflowTrace.record(context, b, 2, "WORKFLOW_BLOCKED", code = "DELIVERY_MISSING")
        val ids = listOf(b, a)
        val rows = WorkflowTrace.recent(context, ids)
        assertEquals(8, rows.size)
        assertTrue(rows.any { "#2 round=1 TOOLSET count=4 initial=nexo_control,terminal external=2" in it })
        assertTrue(rows.any { "#1 round=1 TOOL_FINISHED tool=list_directory code=STALE_CURSOR" in it })
        assertTrue(rows.any { "#2 round=1 TOOL_DISCOVERED tool=EXTERNAL code=OTHER" in it })
        assertTrue(rows.any { "#2 round=2 TOOLSET count=3 previousRound=1 added=tool_activate removed=nexo_control external=1" in it })
        assertTrue(rows.any { "#1 round=2 WORKFLOW_BLOCKED code=DELIVERY_MISSING" in it })
        val report = RecentRunReport.collect(context)
        assertTrue(report.contains("POLICY_CHANGED tool=skills_read code=READ_ONLY"))
        assertTrue(report.contains("added=tool_activate removed=nexo_control"))
        val db = File(context.noBackupFilesDir, "workflow-trace.db")
        val disk = db.readBytes().toString(Charsets.ISO_8859_1)
        for (text in listOf(report, disk)) {
            listOf(a, b, secret, "private-code", "plugin", "mcp_private", "custom-").forEach { assertFalse(it, text.contains(it)) }
        }
    }

    @Test fun concurrentWritersKeepOnlyRecentBoundedRecords() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val ids = listOf("one", "two", "three", "four")
        repeat(8) { batch ->
            ids.map { id ->
                launch(Dispatchers.Default) {
                    repeat(20) { index ->
                        WorkflowTrace.record(context, id, batch * 20 + index, "TOOL_FINISHED", "read_file", "OK")
                    }
                }
            }.joinAll()
            val rows = WorkflowTrace.recent(context, ids)
            assertEquals(minOf((batch + 1) * 80, WorkflowTrace.MAX_EVENTS), rows.size)
            for (i in ids.indices) assertTrue(rows.any { "#${i + 1} round=${batch * 20 + 19} TOOL_FINISHED" in it })
        }
        assertTrue(WorkflowTrace.recent(context, ids, System.currentTimeMillis() + 86_400_001L).isEmpty())
        assertTrue(WorkflowTrace.recent(context, ids).isEmpty())
    }

    @Test fun policyAndDeliveryFailuresStayClassified() {
        listOf("TOOL_NOT_ALLOWED_BY_RUNTIME_POLICY", "STALE_CURSOR", "DELIVERY_FAILED", "PLAN_REVIEW", "WAITING_USER",
            "NO_PROGRESS", "DELIVERY_MISSING", "EVIDENCE_MISSING", "VERSION_CHANGED", "EFFECT_UNKNOWN",
            "TOOL_GROUP_DISABLED", "TOOL_NOT_OFFERED", "WORKFLOW_READ_ONLY", "GRANT_EXPIRED", "TOOL_ACTIVATION_LIMIT",
            "TOOL_REPLACEMENT_NOT_ACTIVE", "CAPABILITY_UNAVAILABLE", "TOOL_NOT_AVAILABLE",
            "VERIFY_FAILED", "READ_ONLY", "MODEL_REPLY", "TOOL_UNAVAILABLE", "OK"
        ).forEach { assertEquals(it, WorkflowTrace.safeCode(it)) }
        assertEquals("OTHER", WorkflowTrace.safeCode("STALE_CURSOR\nreal-payload"))
    }

    @Test fun policyChangesOnlyAffectTheSameRunAndNeverReplayOldLabels() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val ids = listOf("same", "other")
        WorkflowTrace.tools(context, "same", 1, setOf("nexo_control", "terminal", "deliver_file"))
        WorkflowTrace.record(context, "same", 1, "POLICY_CHANGED", "skills_read", "GRANT_EXPIRED")
        WorkflowTrace.tools(context, "other", 1, setOf("nexo_control", "terminal"))
        WorkflowTrace.tools(context, "same", 2, setOf("terminal"))
        WorkflowTrace.record(context, "same", 2, "TOOL_ACTIVATED", "nexo_control", "TOOL_GROUP_DISABLED")
        WorkflowTrace.tools(context, "same", 3, setOf("terminal", "deliver_file"))
        WorkflowTrace.tools(context, "other", 2, setOf("nexo_control", "terminal"))
        val rows = WorkflowTrace.recent(context, ids)
        assertTrue(rows.any { "#1 round=1 POLICY_CHANGED tool=skills_read code=GRANT_EXPIRED" in it })
        assertTrue(rows.any { "#1 round=2 TOOLSET" in it && "removed=deliver_file,nexo_control" in it })
        assertTrue(rows.any { "#1 round=2 TOOL_ACTIVATED tool=nexo_control code=TOOL_GROUP_DISABLED" in it })
        assertTrue(rows.any { "#1 round=3 TOOLSET" in it && "added=deliver_file removed=-" in it })
        assertTrue(rows.any { "#2 round=2 TOOLSET" in it && "added=- removed=-" in it })
    }
}
