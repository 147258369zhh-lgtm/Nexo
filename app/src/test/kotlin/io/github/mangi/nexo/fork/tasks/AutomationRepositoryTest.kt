package io.github.mangi.nexo.fork.tasks

import android.app.Application
import androidx.room.Room
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class AutomationRepositoryTest {
    @Test fun scheduledMemorySubjectRoundTripsWithoutCreatingLegacyBinding() {
        listOf(null, "conversation:drawing-one", "meeting:room-one").forEach { input ->
            val result = AutomationSpec.parse(AutomationSpec(memorySubject = input).json())
            org.junit.Assert.assertEquals(input, result.memorySubject)
            org.junit.Assert.assertNull(result.projectId)
        }
        org.junit.Assert.assertNull(AutomationSpec.subjectTarget("project:old"))
        org.junit.Assert.assertNull(AutomationSpec.subjectTarget("conversation:"))
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            AutomationSpec(memorySubject = "meeting:../outside").validate()
        }
    }

    private lateinit var db: AgentTaskDatabase
    private val context get() = RuntimeEnvironment.getApplication()
    @Before fun setup() { AgentTaskDatabase.closeForTests(); io.github.mangi.nexo.storage.DatabaseRegistry.deleteAllForTests(context); db = AgentTaskDatabase.get(context) }
    @After fun close() { AgentTaskDatabase.closeForTests() }
    private suspend fun create(trigger: AutomationTriggerEntity? = null, spec: AutomationSpec = AutomationSpec()): String =
        AutomationRepository(db).save(null, "整理项目文件", "检查输入并生成报告", spec, trigger, null)
    private fun trigger(type: AutomationTrigger = AutomationTrigger.CHARGING, source: String = "") = AutomationTriggerEntity("", "", type.name, source)

    @Test fun nonLocalWorkflowIsRejectedWithoutCreatingDefinition() = runBlocking {
        val repo = AutomationRepository(db)
        for (kind in listOf(AgentTaskRunKind.A2A, AgentTaskRunKind.MEETING)) {
            assertTrue(runCatching {
                repo.save(null, "远程任务", "任务", AutomationSpec(listOf(
                    WorkflowStep("one", WorkflowStepKind.AGENT, "执行", prompt = "处理"),
                )), null, null, kind)
            }.isFailure)
        }
        assertTrue(db.agentTaskDao().definitionsNow().isEmpty())
    }

    @Test fun manualQueueIsAtomicAndPausedTaskAllowsManualTestRunOnly() = runBlocking {
        val id = create(); val repo = AgentTaskRepository(db.agentTaskDao())
        val results = coroutineScope { List(10) { async(Dispatchers.IO) { repo.runNow(id) } }.awaitAll() }
        assertEquals(1, results.count { it != null })
        AutomationRepository(db).setEnabled(id, false)
        // Manual test runs remain claimable even on paused definitions so users can test paused tasks.
        val claimedManual = db.agentTaskDao().claimNextQueued("worker", System.currentTimeMillis(), Long.MAX_VALUE)
        assertNotNull(claimedManual)
        val finishNow = System.currentTimeMillis()
        assertTrue(db.agentTaskDao().markRunning(claimedManual!!.runId, "worker", "local-manual-1", finishNow, Long.MAX_VALUE))
        assertTrue(db.agentTaskDao().complete(claimedManual.runId, "worker", "manual-ok", finishNow))
        // Subsequent scheduled/automatic queued runs on a paused task must still be skipped.
        val now = System.currentTimeMillis()
        db.agentTaskDao().insertRunIfAbsent(
            AgentTaskRunEntity(
                id = "sched-paused-1",
                definitionId = id,
                scheduleId = null,
                idempotencyKey = "schedule:sched-paused-1",
                state = AgentTaskState.QUEUED,
                attempt = 1,
                scheduledFor = now,
                createdAt = now,
                updatedAt = now,
            ),
        )
        assertNull(db.agentTaskDao().claimNextQueued("worker", now + 1000L, Long.MAX_VALUE))
        AutomationRepository(db).setEnabled(id, true)
        assertNotNull(db.agentTaskDao().claimNextQueued("worker", now + 1000L, Long.MAX_VALUE))
    }

    @Test fun staleNotificationCannotDispatchOrRestoreARuleEditedWithTheSameCursor() = runBlocking {
        val id = create(trigger(AutomationTrigger.NOTIFICATION_RECEIVED, "com.old.sms"))
        val old = db.triggerDao().all().single()
        val repo = AutomationRepository(db)
        repo.save(db.agentTaskDao().definition(id), "新标题", "报告", AutomationSpec(),
            old.copy(source = "com.new.sms"), null)
        val current = db.triggerDao().all().single()
        assertEquals(old.id, current.id)
        assertEquals(old.cursor, current.cursor)
        val state = AutomationState(true, true, true, 80)
        val payload = JSONObject().put("packageName", old.source).put("text", "登录验证码 439821")
        assertFalse(AutomationTriggers.fire(context, old, "old-event", payload, state, "old-event"))
        assertEquals(current, db.triggerDao().all().single())
        assertTrue(db.agentTaskDao().runsForDefinition(id).isEmpty())
        assertTrue(AutomationTriggers.fire(context, current, "new-event",
            payload.put("packageName", current.source), state, "new-event"))
        val run = db.agentTaskDao().runsForDefinition(id).single()
        val receipt = db.agentTaskDao().events(run.id).single().payloadJson
        assertEquals(current.source, JSONObject(receipt).getString("packageName"))
        assertFalse(receipt.contains("439821"))
    }

    @Test fun staleOrMalformedGeofenceCannotDispatchAndSourceDigestStaysLocal() = runBlocking {
        val type = AutomationTrigger.LOCATION_ENTER
        val id = create(trigger(type, LocationAutomationConfig(31.0, 121.0, 200).encode()))
        val row = db.triggerDao().all().single()
        val payload = JSONObject().put("proximityAlert", true).put("triggerId", row.id)
        suspend fun send(key: String) {
            AutomationTriggers.pollLocation(
                row, type, AutomationState(true, true, true, 80), context,
                type.name, key, payload, System.currentTimeMillis(),
            )
        }
        send("missing")
        payload.put("entering", "true")
        send("malformed")
        val old = row.copy(source = LocationAutomationConfig(31.0, 122.0, 200).encode())
        payload.put("entering", true).put("sourceDigest", automationSourceDigest(old))
        send("stale")
        assertTrue(db.agentTaskDao().runsForDefinition(id).isEmpty())
        payload.put("sourceDigest", automationSourceDigest(row))
        send("current")
        val run = db.agentTaskDao().runsForDefinition(id).single()
        val receipt = db.agentTaskDao().events(run.id).single().payloadJson
        assertFalse(JSONObject(receipt).has("sourceDigest"))
    }

    @Test fun eventChecksConditionsAndDeduplicatesDelivery() = runBlocking {
        val id = create(trigger(), AutomationSpec(condition = AutomationCondition(charging = true)))
        val t = db.triggerDao().all().single()
        assertTrue(AutomationTriggers.fire(context, t, "event-1", JSONObject(), AutomationState(false, true, true, 90), "event-1"))
        assertTrue(db.triggerDao().all().single().detail.contains("充电状态"))
        assertTrue(db.agentTaskDao().runsForDefinition(id).isEmpty())
        val pending = db.triggerDao().all().single()
        val ready = AutomationState(true, true, true, 90)
        assertFalse(AutomationTriggers.fire(context, pending, "event-1", JSONObject(), ready, "event-1"))
        AutomationTriggers.reconcileCombinations(context, listOf(pending), ready)
        AutomationTriggers.reconcileCombinations(context, listOf(pending), ready)
        assertEquals(1, db.agentTaskDao().runsForDefinition(id).size)
        assertEquals("TRIGGER", db.agentTaskDao().events(db.agentTaskDao().runsForDefinition(id).single().id).single().eventType)
    }

    @Test fun chargeGatedBatteryEdgeDeduplicatesOneOccurrenceButAllowsAnotherCrossing() = runBlocking {
        val id = create(trigger(AutomationTrigger.BATTERY_ABOVE, "80"),
            AutomationSpec(condition = AutomationCondition(charging = true)))
        val triggers = db.triggerDao()
        val dao = db.agentTaskDao()
        val pending = AutomationState(false, true, true, 90)
        val ready = pending.copy(charging = true)
        suspend fun battery(state: AutomationState) {
            AutomationTriggers.pollBattery(triggers.forDefinition(id).single(), AutomationTrigger.BATTERY_ABOVE, state, context)
        }
        suspend fun reconcile() {
            AutomationTriggers.reconcileCombinations(context, triggers.forDefinition(id), ready)
        }
        battery(pending.copy(battery = 70)) // arm from a legacy-compatible false cursor
        val oldArmed = triggers.forDefinition(id).single()
        repeat(2) { i ->
            battery(pending)
            battery(pending) // polling the same high level is not another edge
            assertEquals(i, dao.runsForDefinition(id).size)
            reconcile()
            reconcile()
            battery(ready)
            val runs = dao.runsForDefinition(id)
            assertEquals(i + 1, runs.size)
            assertEquals(i + 1, runs.map { it.idempotencyKey }.distinct().size)
            for (run in runs) assertEquals("TRIGGER", dao.events(run.id).single().eventType)
            battery(pending.copy(battery = 70)) // rearm for a distinct crossing at the same level
            // Make the next crossing eligible without a sleep or changing the validated cooldown.
            val armed = triggers.forDefinition(id).single()
            triggers.save(armed.copy(lastFiredAt = 0))
            AutomationTriggers.pollBattery(oldArmed, AutomationTrigger.BATTERY_ABOVE, pending, context)
            assertNull(triggers.forDefinition(id).single().matchedAt)
        }
    }

    @Test fun combinedScheduleAndTwoEventsOnlyEnqueueOnceInTheSameWindow() = runBlocking {
        val now = System.currentTimeMillis()
        val id = AutomationRepository(db).save(null, "组合任务", "报告结果", AutomationSpec(),
            trigger(AutomationTrigger.CHARGING), AgentScheduleRule(AgentScheduleKind.ONCE, now + 10_000),
            additionalTriggers = listOf(trigger(AutomationTrigger.SCREEN_ON)))
        val dao = db.agentTaskDao()
        val rows = db.triggerDao().forDefinition(id)
        val first = rows.first { it.type == AutomationTrigger.CHARGING.name }
        val second = rows.first { it.type == AutomationTrigger.SCREEN_ON.name }
        val state = AutomationState(true, true, true, 80)
        assertTrue(AutomationTriggers.fire(context, first, "first", JSONObject(), state, "first"))
        assertTrue(AutomationTriggers.fire(context, second, "second", JSONObject(), state, "second"))
        assertTrue(dao.runsForDefinition(id).isEmpty())
        val persisted = dao.schedulesNow().single()
        dao.updateSchedule(persisted.copy(startAt = now, nextRunAt = now))
        assertTrue(dao.dueSchedules(now, 10).isEmpty())
        val pending = db.triggerDao().forDefinition(id)
        AutomationTriggers.reconcileCombinations(context, pending, state)
        AutomationTriggers.reconcileCombinations(context, pending, state)
        assertEquals(now, dao.runsForDefinition(id).single().scheduledFor)
        assertTrue(db.triggerDao().forDefinition(id).all { it.matchedAt == null })
    }

    @Test fun unknownLocationDoesNotCountAsOutsideAndRequiresMatchingWifi() {
        val condition = AutomationCondition(location = LocationAutomationConfig(0.0, 0.0, 200), outsideLocation = true, wifiSsid = "Office")
        val decoded = AutomationCondition.parse(condition.json())
        val noLocation = AutomationState(true, true, true, 80, wifiSsid = "Office")
        assertFalse(decoded.matches(noLocation))
        assertTrue(decoded.mismatch(noLocation).orEmpty().contains("定位"))
        assertFalse(AutomationCondition(wifiSsid = "Office").matches(noLocation.copy(wifiSsid = "Home")))
    }

    @Test fun editingKeepsCursorButChangedDirectoryStartsNewBaseline() = runBlocking {
        val id = create(trigger(AutomationTrigger.FILE_CREATED, "content://folder/one"))
        val t = db.triggerDao().all().single().copy(cursor = "{\"file\":\"version\"}", lastFiredAt = 400, detail = "监听中")
        db.triggerDao().save(t)
        val repo = AutomationRepository(db)
        repo.save(db.agentTaskDao().definition(id), "新标题", "新的要求", AutomationSpec(), t, null)
        assertEquals(t.cursor, db.triggerDao().all().single().cursor)
        assertEquals(400, db.triggerDao().all().single().lastFiredAt)
        repo.save(db.agentTaskDao().definition(id), "新标题", "新的要求", AutomationSpec(), t.copy(source = "content://folder/two"), null)
        assertEquals("", db.triggerDao().all().single().cursor)
    }

    @Test fun cyclesAreRejectedTransactionallyAndActiveDefinitionsCannotChange() = runBlocking {
        val first = create(); val second = create(trigger(AutomationTrigger.TASK_SUCCEEDED, first))
        assertTrue(runCatching { AutomationRepository(db).save(db.agentTaskDao().definition(first), "不能循环", "目标", AutomationSpec(), trigger(AutomationTrigger.TASK_FAILED, second), null) }.isFailure)
        assertEquals("整理项目文件", db.agentTaskDao().definition(first)!!.title)
        AgentTaskRepository(db.agentTaskDao()).runNow(first)
        assertTrue(runCatching { AutomationRepository(db).save(db.agentTaskDao().definition(first), "不能修改", "目标", AutomationSpec(), null, null) }.isFailure)
    }

    @Test fun conditionsDeferSameRunWithoutReplayOrLease() = runBlocking {
        val id = create(); val dao = db.agentTaskDao(); AgentTaskRepository(dao, clock = { 1000L }).runNow(id)
        val coordinator = AgentTaskCoordinator(dao, AgentTaskRunner {
            AgentTaskExecutionResult.Deferred(reason = "充电状态应为充电中，当前未充电")
        }, clock = { 1100L })
        coordinator.tick()
        val run = dao.runsForDefinition(id).single()
        assertEquals(AgentTaskState.QUEUED, run.state); assertEquals(61100L, run.scheduledFor)
        assertNull(dao.lease(run.id)); assertEquals(1, run.attempt)
        val waiting = dao.events(run.id).single { it.eventType == "WAITING_CONDITIONS" }
        assertTrue(JSONObject(waiting.payloadJson).getString("reason").contains("充电状态"))
    }

    @Test fun claimedWorkWaitsForHandoffAndRejectedHandoffDoesNotExecute() = runBlocking {
        val id = create()
        val dao = db.agentTaskDao()
        AgentTaskRepository(dao, clock = { 1000L }).runNow(id)
        var executions = 0
        val coordinator = AgentTaskCoordinator(dao, AgentTaskRunner {
            executions++
            AgentTaskExecutionResult.Succeeded("done")
        }, clock = { 1100L })
        val failure = runCatching {
            coordinator.tick { claimed ->
                assertEquals(listOf(dao.runsForDefinition(id).single().id), claimed)
                assertEquals(0, executions)
                assertNotNull(dao.lease(dao.runsForDefinition(id).single().id))
                error("handoff rejected")
            }
        }.exceptionOrNull()
        assertEquals("handoff rejected", failure?.message)
        assertEquals(0, executions)
    }

    @Test fun stoppingAtHandoffCancelsTheClaimAcrossRecovery() = runBlocking {
        val id = create()
        val dao = db.agentTaskDao()
        val run = requireNotNull(AgentTaskRepository(dao, clock = { 1000L }).runNow(id))
        var starts = 0
        val coordinator = AgentTaskCoordinator(dao, AgentTaskRunner {
            starts++
            AgentTaskExecutionResult.Succeeded("done")
        }, clock = { 1100L })
        coordinator.tick { claimed ->
            assertEquals(listOf(run), claimed)
            assertTrue(coordinator.cancelRun(run))
        }
        assertEquals(AgentTaskState.CANCELED, dao.run(run)?.state)
        assertNull(dao.lease(run))
        assertEquals(0, coordinator.tick().executedRuns)
        assertEquals(0, starts)
    }

    @Test fun monthlyCadenceClampsToShortMonths() {
        val zone = java.time.ZoneId.of("UTC")
        val start = java.time.LocalDate.of(2026, 2, 1).atStartOfDay(zone).toInstant().toEpochMilli()
        val next = TaskScheduleCalculator.nextOccurrence(AgentScheduleRule(AgentScheduleKind.MONTHLY, start, localHour = 8, localMinute = 0, timeZoneId = "UTC", monthDay = 31), start)!!
        assertEquals("2026-02-28T08:00Z[UTC]", java.time.Instant.ofEpochMilli(next).atZone(zone).toString())
    }

    @Test fun switchingTimeTaskToEventDoesNotLeaveAResumableOldSchedule() = runBlocking {
        val repo = AutomationRepository(db)
        val id = repo.save(null, "时间任务", "整理资料", AutomationSpec(), null,
            AgentScheduleRule(AgentScheduleKind.DAILY, System.currentTimeMillis(), localHour = 8, localMinute = 0))
        assertEquals(1, db.agentTaskDao().schedulesNow().size)
        repo.save(db.agentTaskDao().definition(id), "事件任务", "整理资料", AutomationSpec(), trigger(), null)
        assertTrue(db.agentTaskDao().schedulesNow().isEmpty())
        repo.setEnabled(id, false); repo.setEnabled(id, true)
        assertTrue(db.agentTaskDao().schedulesNow().isEmpty())
    }

    @Test fun newEventsQueueWhileThePriorTaskRunsWithoutConcurrentExecutionOrDuplicates() = runBlocking {
        val id = create(trigger(AutomationTrigger.FILE_CREATED, "content://folder/tree/one").copy(cooldownSeconds = 60))
        val dao = db.agentTaskDao()
        val ready = AutomationState(true, true, true, 90)
        assertTrue(AutomationTriggers.fire(context, db.triggerDao().all().single(), "file-1", JSONObject(), ready, "file-1"))
        val now = System.currentTimeMillis()
        val first = dao.claimNextQueued("worker", now, now + 60_000)!!
        assertTrue(dao.markRunning(first.runId, "worker", "runtime-first", now, now + 60_000))
        val trigger = db.triggerDao().all().single().copy(lastFiredAt = now - 60_001)
        db.triggerDao().save(trigger)
        assertTrue(AutomationTriggers.fire(context, trigger, "file-2", JSONObject(), ready, "file-2"))
        assertEquals(2, dao.runsForDefinition(id).size)
        assertNull(dao.claimNextQueued("other-worker", now + 1, now + 60_000))
        assertTrue(dao.complete(first.runId, "worker", "result:first", now + 2))
        val second = dao.claimNextQueued("other-worker", System.currentTimeMillis() + 1, now + 60_000)!!
        assertNotEquals(first.runId, second.runId)
        assertFalse(AutomationTriggers.fire(context, trigger, "file-2", JSONObject(), ready, "file-2"))
        assertEquals(2, dao.runsForDefinition(id).size)
    }

    @Test fun aConditionLostAfterEnqueueDefersTheSameDurableRunBeforeEnteringAnyModelOrTool() = runBlocking {
        val id = create(trigger(), AutomationSpec(condition = AutomationCondition(charging = true)))
        val dao = db.agentTaskDao()
        assertTrue(AutomationTriggers.fire(context, db.triggerDao().all().single(), "plug-event", JSONObject().put("source", "fixture"),
            AutomationState(true, true, true, 90), "plug-event"))
        val original = dao.runsForDefinition(id).single()
        val runner = DefaultAgentTaskRunner(context, stateProvider = { AutomationState(false, true, true, 90) })
        val tick = AgentTaskCoordinator(dao, runner, clock = { original.createdAt + 1 })
        tick.tick()
        val deferred = dao.run(original.id)!!
        assertEquals(AgentTaskState.QUEUED, deferred.state)
        assertEquals(1, deferred.attempt)
        assertEquals(1, dao.runsForDefinition(id).size)
        assertNull(dao.lease(original.id))
        assertTrue(dao.events(original.id).any { it.eventType == "WAITING_CONDITIONS" })
        var calls = 0
        AgentTaskCoordinator(dao, AgentTaskRunner { calls++; AgentTaskExecutionResult.Succeeded("report-result") },
            clock = { deferred.scheduledFor + 1 }).tick()
        assertEquals(1, calls)
        assertEquals(AgentTaskState.SUCCEEDED, dao.run(original.id)?.state)
        assertEquals(1, dao.runsForDefinition(id).size)
    }

    @Test fun duplicateEventTypesAreRejectedWithoutSavingPartialTask() = runBlocking {
        assertTrue(runCatching { AutomationRepository(db).save(null, "重复触发", "任务内容", AutomationSpec(), trigger(),
            AgentScheduleRule(AgentScheduleKind.DAILY, System.currentTimeMillis(), localHour = 8, localMinute = 0),
            additionalTriggers = listOf(trigger())) }.isFailure)
        assertTrue(db.agentTaskDao().schedulesNow().isEmpty())
        assertTrue(db.triggerDao().all().isEmpty())
    }
}
