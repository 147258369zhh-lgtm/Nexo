package io.github.mangi.nexo.fork.tasks

import java.time.ZoneId
import java.time.ZonedDateTime
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskProjectionAndDigestTest {
    private val run = AgentTaskRunEntity(
        "run", "def", null, 0L, 1, "once", AgentTaskState.SUCCEEDED, createdAt = 0L, updatedAt = 1L,
    )

    private fun step(tokens: Long) = AgentTaskEventEntity(
        runId = "run",
        eventType = "STEP_FINISHED",
        payloadJson = JSONObject().put("tokensUsed", tokens).put("deterministic", true).put("elapsedMs", -1).toString(),
        createdAt = 0L,
    )

    @Test fun malformedOrForeignEventsCannotHideTokenUsageByOverflow() {
        val report = TaskTraceProjection.buildFromEntities(
            run, null, listOf(
                step(4).copy(runId = "other"),
                step(4).copy(payloadJson = "{"),
                step(Int.MAX_VALUE.toLong()), step(1), step(-4), step(4_294_967_296L),
            ),
        )
        assertEquals(Int.MAX_VALUE, report.totalTokensUsed)
        assertEquals(listOf(Int.MAX_VALUE, 1, 0, Int.MAX_VALUE), report.steps.map { it.tokensUsed })
        assertFalse(report.zeroTokenRun)
        assertTrue(report.steps.all { it.elapsedMs == 0L })
    }

    @Test fun traceAndChatDraftUseTheSameConditionAndBoundedPreview() {
        val event = step(1).copy(
            eventType = "CONDITION_EVALUATED",
            payloadJson = """{"matched":false,"reason":"no match","elapsedMs":41}""",
        )
        val report = TaskTraceProjection.buildFromEntities(run, null, listOf(event), "x".repeat(2000))
        val draft = TaskTraceProjection.draft(report)
        assertTrue(draft.zeroTokenRun)
        assertTrue(draft.prompt.contains("no match"))
        assertTrue(draft.prompt.contains("41ms"))
        assertEquals(1200, report.outputPreview.length)
        assertEquals(41L, report.toJson().getJSONObject("condition").getLong("elapsedMs"))
    }

    @Test fun digestWindowKeepsTheExistingCalendarDayAndManualRules() {
        val settings = ProactiveGovernanceSettings(morningDigestMinute = 480, eveningDigestMinute = 1410)
        fun due(last: String?, manual: Boolean = false) =
            ProactiveDigestScan.resolveDueDigestPeriod(settings, 20, "2026-12-08", null, last, manual)
        assertEquals(ProactiveDigestPeriod.EVENING, due("2026-12-07"))
        assertNull(due("2026-12-08"))
        assertEquals(ProactiveDigestPeriod.MORNING, due("2026-12-08", true))
        assertTrue(ProactiveDigestScan.isWithinDigestWindow(150, 1410))
        assertFalse(ProactiveDigestScan.isWithinDigestWindow(151, 1410))
    }

    @Test fun alarmChoosesNextEnabledPeriodInTheRequestedZone() {
        val zone = ZoneId.of("Asia/Shanghai")
        val time = ZonedDateTime.of(2026, 12, 8, 8, 0, 0, 0, zone)
        val settings = ProactiveGovernanceSettings(morningDigestMinute = 480, eveningDigestMinute = 1260)
        val now = time.toInstant().toEpochMilli()
        assertEquals(
            time.withHour(21).toInstant().toEpochMilli(),
            ProactiveDigestScan.nextDigestTriggerEpochMs(settings, now, zone),
        )
        assertNull(ProactiveDigestScan.nextDigestTriggerEpochMs(settings.copy(enabled = false), now, zone))
    }

    @Test fun contextRowsPreserveSourceIdsAndExcludePastAndAllDayEvents() {
        val items = JSONArray("""[
            {"id":"1","time":10,"title":"past"},
            {"id":"2","time":30,"title":"all","all_day":1},
            {"id":"3","time":30,"title":"next","number":"R1"}
        ]""")
        assertEquals("dmp-cal:3:30", ProactiveContextItems.meetings(items, 20L).single().id)
        val trips = ProactiveContextItems.travels(20L) { if (it == "trains") items else JSONArray() }
        assertEquals(listOf("dmp-trains:2:30", "dmp-trains:3:30"), trips.map { it.id })
        val bills = ProactiveContextItems.bills(JSONArray("""[{},{"merchant":"shop","amount":"1.50"}]"""))
        assertEquals("shop", bills.single().label)
        assertEquals("¥1.50", bills.single().amountText)
    }
}
