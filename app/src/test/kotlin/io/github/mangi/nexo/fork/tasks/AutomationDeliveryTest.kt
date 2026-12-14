package io.github.mangi.nexo.fork.tasks

import android.app.Application
import io.github.mangi.nexo.agent.runtime.AgentExternalArchivePayload
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class AutomationDeliveryTest {
    @Test
    fun legacySpecWithoutDeliveryFieldsDefaultsToAlwaysAndIsolated() {
        val legacy = JSONObject()
            .put("automationVersion", 1)
            .put("steps", org.json.JSONArray())
            .put("condition", JSONObject())
            .put("timeoutSeconds", 540)
            .toString()
        val spec = AutomationSpec.parse(legacy)
        assertEquals(AutomationDeliveryMode.ALWAYS, spec.deliveryMode)
        assertEquals(AutomationSessionMode.ISOLATED, spec.sessionMode)
    }

    @Test
    fun deliverySettingsRoundTripThroughPolicyJson() {
        val spec = AutomationSpec(
            deliveryMode = AutomationDeliveryMode.ON_CHANGE,
            sessionMode = AutomationSessionMode.DEDICATED,
        )
        val parsed = AutomationSpec.parse(spec.json())
        assertEquals(AutomationDeliveryMode.ON_CHANGE, parsed.deliveryMode)
        assertEquals(AutomationSessionMode.DEDICATED, parsed.sessionMode)
    }

    @Test
    fun partialUpdateKeepsTheOtherSetting() {
        val existing = AutomationSpec(deliveryMode = AutomationDeliveryMode.ON_CHANGE, sessionMode = AutomationSessionMode.DEDICATED)
        // 仅修改 sessionMode 时保留 deliveryMode（与 AgentAutomationTools.saveFromArgs 相同的合并规则）
        val merged = existing.copy(sessionMode = AutomationSessionMode.ISOLATED)
        assertEquals(AutomationDeliveryMode.ON_CHANGE, AutomationSpec.parse(merged.json()).deliveryMode)
        assertEquals(AutomationSessionMode.ISOLATED, AutomationSpec.parse(merged.json()).sessionMode)
    }

    @Test
    fun unknownWireValueIsRejected() {
        val raw = JSONObject(AutomationSpec().json()).put("deliveryMode", "sometimes").toString()
        assertThrows(IllegalArgumentException::class.java) { AutomationSpec.parse(raw) }
    }

    @Test
    fun successDeliveryMatrix() {
        val noChange = ScheduledTaskRunReport(ScheduledTaskReportOutcome.NO_CHANGE, "没有新邮件")
        val deliver = ScheduledTaskRunReport(ScheduledTaskReportOutcome.DELIVER, "发现 2 封新邮件")
        assertEquals(
            AutomationSuccessDelivery.DELIVERED,
            AutomationDeliveryPolicy.decideSuccess(AutomationDeliveryMode.ALWAYS, noChange, notificationsEnabled = true),
        )
        assertEquals(
            AutomationSuccessDelivery.NO_CHANGE,
            AutomationDeliveryPolicy.decideSuccess(AutomationDeliveryMode.ON_CHANGE, noChange, notificationsEnabled = true),
        )
        assertEquals(
            AutomationSuccessDelivery.DELIVERED,
            AutomationDeliveryPolicy.decideSuccess(AutomationDeliveryMode.ON_CHANGE, deliver, notificationsEnabled = true),
        )
        assertEquals(
            AutomationSuccessDelivery.DELIVERED,
            AutomationDeliveryPolicy.decideSuccess(AutomationDeliveryMode.ON_CHANGE, null, notificationsEnabled = true),
        )
        assertEquals(
            AutomationSuccessDelivery.SILENT,
            AutomationDeliveryPolicy.decideSuccess(AutomationDeliveryMode.SILENT, deliver, notificationsEnabled = true),
        )
        assertEquals(
            AutomationSuccessDelivery.NOTIFIED_OFF,
            AutomationDeliveryPolicy.decideSuccess(AutomationDeliveryMode.ALWAYS, deliver, notificationsEnabled = false),
        )
    }

    @Test
    fun outputSummaryIsSingleLineAndBounded() {
        val raw = "## 今日结果\n```kotlin\nval x = 1\n```\n发现 **3** 条变化。"
        val summary = AutomationDeliveryPolicy.summarizeOutput(raw)
        assertFalse(summary.contains("```"))
        assertEquals(summary.trim(), summary)
        assertTrue(summary.length <= 220)
        assertEquals("已完成执行", AutomationDeliveryPolicy.summarizeOutput("   "))
        assertEquals("上报摘要", AutomationDeliveryPolicy.notificationSummary("输出", " 上报摘要 "))
        assertEquals("输出", AutomationDeliveryPolicy.notificationSummary("输出", " "))
    }

    @Test
    fun runContextRoundTripsInsideArchivePayload() {
        val context = ScheduledTaskRunContext(
            taskId = "task-1",
            taskName = "晨间简报",
            runId = "run-1",
            triggerSource = ScheduledTaskTriggerSource.SCHEDULE,
            deliveryMode = AutomationDeliveryMode.ON_CHANGE,
            sessionMode = AutomationSessionMode.ISOLATED,
            memo = "上次结论：无新邮件",
            scheduledForAt = 1000L,
            startedAt = 2000L,
        )
        val archive = AgentExternalArchivePayload(
            userText = "整理今天的待办",
            conversationKey = ScheduledTaskRunContext.archiveKey("task-1", "run-1", context.sessionMode),
            title = "晨间简报",
            adapterPayload = context.toAdapterPayload(),
        )
        val restored = ScheduledTaskRunContext.fromAdapterPayload(AgentExternalArchivePayload.from(archive.toJson())?.adapterPayload)
        assertEquals(context, restored)
        assertEquals("task-1", scheduledTaskIdFromHandoffPayload(archive.toJson()))
        // 旧运行 handoff.payload 仍是 definitionId，保持兼容
        assertEquals("task-1", scheduledTaskIdFromHandoffPayload("task-1"))
        assertEquals("", scheduledTaskIdFromHandoffPayload("{\"type\":\"unknown\"}"))
    }

    @Test
    fun archiveKeyIsStableForDedicatedAndDistinctForIsolatedRuns() {
        assertEquals(
            "task-d1",
            ScheduledTaskRunContext.archiveKey("d1", "run-a", AutomationSessionMode.DEDICATED),
        )
        assertEquals(
            ScheduledTaskRunContext.archiveKey("d1", "run-b", AutomationSessionMode.DEDICATED),
            ScheduledTaskRunContext.archiveKey("d1", "run-a", AutomationSessionMode.DEDICATED),
        )
        assertNotEquals(
            ScheduledTaskRunContext.archiveKey("d1", "run-a", AutomationSessionMode.ISOLATED),
            ScheduledTaskRunContext.archiveKey("d1", "run-b", AutomationSessionMode.ISOLATED),
        )
    }

    @Test
    fun guidanceExplainsDeliveryModeAndInjectsMemo() {
        val context = ScheduledTaskRunContext(
            taskId = "t1",
            taskName = "监控告警",
            runId = "r1",
            triggerSource = ScheduledTaskTriggerSource.EVENT,
            deliveryMode = AutomationDeliveryMode.ON_CHANGE,
            sessionMode = AutomationSessionMode.ISOLATED,
            memo = "基线：昨天 3 条",
        )
        val guidance = context.buildSystemGuidance(0L)
        assertTrue(guidance.contains("无人值守自动任务模式"))
        assertTrue(guidance.contains("监控告警"))
        assertTrue(guidance.contains("scheduled_task_report"))
        assertTrue(guidance.contains("no_change"))
        assertTrue(guidance.contains("scheduled_task_update_memo"))
        assertTrue(guidance.contains("<scheduled_task_memo>\n基线：昨天 3 条\n</scheduled_task_memo>"))
        val silent = context.copy(deliveryMode = AutomationDeliveryMode.SILENT, memo = "").buildSystemGuidance(0L)
        assertFalse(silent.contains("no_change"))
        assertFalse(silent.contains("<scheduled_task_memo>"))
    }

    @Test
    fun triggerSourceDerivesFromIdempotencyKey() {
        assertEquals(ScheduledTaskTriggerSource.MANUAL, ScheduledTaskTriggerSource.fromRun("manual:t:r", null))
        assertEquals(ScheduledTaskTriggerSource.SCHEDULE, ScheduledTaskTriggerSource.fromRun("schedule:s:1000", null))
        assertEquals(ScheduledTaskTriggerSource.EVENT, ScheduledTaskTriggerSource.fromRun("event:t:abc", null))
        assertEquals(ScheduledTaskTriggerSource.CONDITION, ScheduledTaskTriggerSource.fromRun("and:s:1000", null))
        assertEquals(ScheduledTaskTriggerSource.SCHEDULE, ScheduledTaskTriggerSource.fromRun("schedule:s:1000:retry:2", null))
        assertEquals(ScheduledTaskTriggerSource.MANUAL, ScheduledTaskTriggerSource.fromRun("manual:t:r:retry:2", null))
    }

    @Test
    fun reportRegistryConsumesOnceAndClears() {
        ScheduledTaskRunReportRegistry.clearAllForTests()
        ScheduledTaskRunReportRegistry.record("r1", ScheduledTaskReportOutcome.NO_CHANGE, " 没有变化 ")
        assertEquals(
            ScheduledTaskRunReport(ScheduledTaskReportOutcome.NO_CHANGE, "没有变化"),
            ScheduledTaskRunReportRegistry.peek("r1"),
        )
        assertNotNull(ScheduledTaskRunReportRegistry.consume("r1"))
        assertNull(ScheduledTaskRunReportRegistry.peek("r1"))
        ScheduledTaskRunReportRegistry.record("r2", ScheduledTaskReportOutcome.DELIVER, "完成")
        ScheduledTaskRunReportRegistry.clear("r2")
        assertNull(ScheduledTaskRunReportRegistry.peek("r2"))
    }

    @Test
    fun notificationIdsAreDeterministicAndDistinct() {
        val resultA = AutomationResultNotificationManager.resultNotificationId("task-a", "run-1")
        val resultB = AutomationResultNotificationManager.resultNotificationId("task-a", "run-2")
        val alert = AutomationResultNotificationManager.alertNotificationId("task-a")
        assertEquals(resultA, AutomationResultNotificationManager.resultNotificationId("task-a", "run-1"))
        assertNotEquals(resultA, resultB)
        assertNotEquals(resultA, alert)
        assertTrue(resultA in 31_000..35_095)
        assertTrue(alert in 35_000..39_095)
    }

    @Test
    fun selfToolsExposeExpectedSchemas() {
        val schemas = ScheduledTaskSelfTools.schemas()
        assertEquals(2, schemas.length())
        val report = (0 until schemas.length()).map { schemas.getJSONObject(it).getJSONObject("function") }
            .first { it.getString("name") == ScheduledTaskSelfTools.REPORT_TOOL }
        assertEquals(
            listOf("deliver", "no_change").toSet(),
            (0 until report.getJSONObject("parameters").getJSONObject("properties").getJSONObject("outcome")
                .getJSONArray("enum").length()).map { report.getJSONObject("parameters").getJSONObject("properties")
                .getJSONObject("outcome").getJSONArray("enum").getString(it) }.toSet(),
        )
        assertTrue(
            (0 until report.getJSONObject("parameters").getJSONArray("required").length())
                .map { report.getJSONObject("parameters").getJSONArray("required").getString(it) }
                .containsAll(listOf("outcome", "summary")),
        )
    }

    @Test
    fun deliveryStateLabelsCoverAllStates() {
        assertTrue(AutomationDeliveryState.label(AutomationDeliveryState.DELIVERED).isNotBlank())
        assertTrue(AutomationDeliveryState.label(AutomationDeliveryState.NO_CHANGE).isNotBlank())
        assertTrue(AutomationDeliveryState.label(AutomationDeliveryState.SILENT).isNotBlank())
        assertTrue(AutomationDeliveryState.label(AutomationDeliveryState.NOT_REQUIRED).isNotBlank())
        assertTrue(AutomationDeliveryState.label(AutomationDeliveryState.NOTIFIED_OFF).isNotBlank())
        assertTrue(AutomationDeliveryState.label(AutomationDeliveryState.RETRIED).isNotBlank())
        assertEquals("", AutomationDeliveryState.label(AutomationDeliveryState.NONE))
    }
}
