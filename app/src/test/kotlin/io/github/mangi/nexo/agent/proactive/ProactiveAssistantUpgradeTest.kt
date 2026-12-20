package io.github.mangi.nexo.agent.proactive

import android.app.Application
import android.content.Context
import org.robolectric.RuntimeEnvironment
import io.github.mangi.nexo.fork.tasks.AttentionGovernanceEngine
import io.github.mangi.nexo.fork.tasks.AttentionGovernancePrefs
import io.github.mangi.nexo.fork.tasks.AutomationEventIngress
import io.github.mangi.nexo.fork.tasks.AutomationTriggers
import io.github.mangi.nexo.fork.tasks.CommitmentItem
import io.github.mangi.nexo.fork.tasks.ProactiveContextDataSource
import io.github.mangi.nexo.fork.tasks.ProactiveContextWatcher
import io.github.mangi.nexo.fork.tasks.ProactiveDeliveryMode
import io.github.mangi.nexo.fork.tasks.ProactiveDigestPeriod
import io.github.mangi.nexo.fork.tasks.ProactiveEngagementDataSource
import io.github.mangi.nexo.fork.tasks.ProactiveEngagementEmitters
import io.github.mangi.nexo.fork.tasks.ProactiveExecutionResult
import io.github.mangi.nexo.fork.tasks.ProactiveNotificationClassifier
import io.github.mangi.nexo.fork.tasks.ProactiveProposalCategory
import io.github.mangi.nexo.fork.tasks.ProactiveProposalDraft
import io.github.mangi.nexo.fork.tasks.ProactiveActions
import io.github.mangi.nexo.fork.tasks.ProactiveProposalRepository
import io.github.mangi.nexo.fork.tasks.ProactiveProposalUrgency
import io.github.mangi.nexo.fork.tasks.ProactiveRoutineInference
import io.github.mangi.nexo.fork.tasks.ProactiveScreenshotWatcher
import io.github.mangi.nexo.fork.tasks.ProactiveUiAction
import io.github.mangi.nexo.fork.tasks.StatusAlertItem
import io.github.mangi.nexo.fork.tasks.UpcomingBillItem
import io.github.mangi.nexo.fork.tasks.UpcomingMeetingItem
import io.github.mangi.nexo.fork.tasks.UpcomingTravelItem
import io.github.mangi.nexo.fork.tasks.analyzeAndSubmitIfDue
import io.github.mangi.nexo.fork.tasks.dispatchAsync
import io.github.mangi.nexo.storage.DatabaseRegistry
import io.github.mangi.nexo.storage.NexoAutomationDatabase
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import java.time.LocalDateTime
import java.time.ZoneId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class ProactiveAssistantUpgradeTest {
    private lateinit var context: Context
    private val zone = ZoneId.of("Asia/Shanghai")

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        AttentionGovernancePrefs(context).clearForTests()
        AutomationEventIngress.syncActiveTriggerHints(emptyList())
        DatabaseRegistry.deleteAllForTests(context)
    }

    @After
    fun tearDown() {
        AttentionGovernancePrefs(context).clearForTests()
        AutomationEventIngress.syncActiveTriggerHints(emptyList())
        DatabaseRegistry.deleteAllForTests(context)
    }

    @Test
    fun defaultsAndScreenshotObserverForceDisabled() {
        val prefs = AttentionGovernancePrefs(context)
        val engine = AttentionGovernanceEngine(context)
        val defaults = prefs.readSettings()
        assertFalse(defaults.screenshotObserverEnabled)
        assertTrue(defaults.upcomingContextEnabled)
        assertTrue(defaults.notificationClassifierEnabled)
        assertTrue(defaults.commitmentFollowUpEnabled)
        assertTrue(defaults.statusAlertEnabled)
        assertFalse(defaults.routineInferenceEnabled)
        assertFalse(defaults.proactiveCheckInEnabled)
        assertEquals(3, defaults.dailyProactiveCap)

        // Attempting to enable screenshot observer keeps it disabled and sync returns false
        engine.setScreenshotObserverEnabled(true)
        assertFalse(prefs.readSettings().screenshotObserverEnabled)
        assertFalse(ProactiveScreenshotWatcher.sync(context))
    }

    @Test
    fun eachFeatureSwitchCompletelyStopsItsPipelineAndDailyCapExcludesDigest() = runBlocking(Dispatchers.IO) {
        val now = epoch(2026, 12, 6, 10, 0)
        val engine = AttentionGovernanceEngine(context, clock = { now }, zoneId = { zone }, dndActiveProvider = { false })
        val repo = ProactiveProposalRepository(
            context = context,
            clock = { now },
            governance = engine,
            permissionModeProvider = { AgentPermissionMode.SMART_APPROVAL },
            headsUpNotifier = { _, _, _, _ -> },
        )

        // 1. upcomingContextEnabled OFF -> scanUpcoming emits nothing
        val fakeContextSource = object : ProactiveContextDataSource {
            override suspend fun upcomingMeetings(nowMs: Long, horizonMs: Long) = listOf(
                UpcomingMeetingItem("m-1", "架构评审", nowMs + 15 * 60_000L),
            )
            override suspend fun upcomingTravels(nowMs: Long, horizonMs: Long) = emptyList<UpcomingTravelItem>()
            override suspend fun upcomingBills(nowMs: Long, lookbackMs: Long) = emptyList<UpcomingBillItem>()
            override suspend fun activeTaskCount() = 1
        }
        val watcher = ProactiveContextWatcher(repo, fakeContextSource, clock = { now }, zoneId = { zone })
        engine.setUpcomingContextEnabled(false)
        assertTrue(watcher.scanUpcoming(now).isEmpty())
        engine.setUpcomingContextEnabled(true)
        assertEquals(1, watcher.scanUpcoming(now).size)

        // 2. notificationClassifierEnabled OFF -> dispatchAsync returns null
        engine.setNotificationClassifierEnabled(false)
        assertNull(
            ProactiveNotificationClassifier.dispatchAsync(
                context, "com.cainiao.wireless", "菜鸟驿站", "您的包裹已到达，取件码 88-2-104", null, now,
            ),
        )
        engine.setNotificationClassifierEnabled(true)
        val notifDraft = ProactiveNotificationClassifier.dispatchAsync(
            context, "com.cainiao.wireless", "菜鸟驿站", "您的包裹已到达，取件码 88-2-104", null, now,
        )
        assertNotNull(notifDraft)
        val proposalDao = NexoAutomationDatabase.get(context).proactiveProposalDao()
        repeat(40) {
            if (proposalDao.latestByDedupKey(notifDraft!!.dedupKey) != null) return@repeat
            kotlinx.coroutines.delay(25L)
        }

        // 3. routineInferenceEnabled default OFF -> suppressed
        val routineDraft = ProactiveProposalDraft(
            dedupKey = "routine:test",
            category = ProactiveProposalCategory.ROUTINE,
            urgency = ProactiveProposalUrgency.LOW,
            title = "高频习惯",
            shortSummary = "09:00 · 可建任务",
            actionType = ProactiveActions.ACTION_CREATE_ROUTINE_TASK,
        )
        assertEquals(ProactiveDeliveryMode.SUPPRESSED, repo.submit(routineDraft).deliveryMode)
        assertTrue(
            ProactiveRoutineInference.analyzeAndSubmitIfDue(
                context, AutomationTriggers, ProactiveProposalRepository.Companion::forContext, nowMs = now,
            ).isEmpty(),
        )

        // 4. dailyProactiveCap (set to 2) caps non-digest nudges, while DIGEST still emits
        NexoAutomationDatabase.get(context).proactiveProposalDao().deleteAll()
        engine.setDailyProactiveCap(2)
        for (i in 1..2) {
            val res = repo.submit(
                ProactiveProposalDraft(
                    dedupKey = "cap:$i",
                    category = ProactiveProposalCategory.BILL,
                    urgency = ProactiveProposalUrgency.NORMAL,
                    title = "账单 $i",
                    shortSummary = "核对",
                    actionType = ProactiveActions.ACTION_REVIEW_BILL,
                ),
            )
            assertNotNull("Nudge #$i should succeed under cap=2", res.proposal)
        }
        val capped = repo.submit(
            ProactiveProposalDraft(
                dedupKey = "cap:3",
                category = ProactiveProposalCategory.BILL,
                urgency = ProactiveProposalUrgency.NORMAL,
                title = "账单 3",
                shortSummary = "核对",
                actionType = ProactiveActions.ACTION_REVIEW_BILL,
            ),
        )
        assertNull(capped.proposal)
        assertEquals("daily_proactive_cap_reached", capped.reason)

        // Digest is exempt from dailyProactiveCap
        val digest = watcher.compileAndSubmitDigest(ProactiveDigestPeriod.MORNING, now)
        assertNotNull("Digest must still emit even after non-digest daily cap is reached", digest)
    }

    @Test
    fun commitmentStatusAlertAndCheckInEmittersHonorSwitchesQuietHoursAnd18hCooldown() = runBlocking(Dispatchers.IO) {
        var now = epoch(2026, 12, 6, 10, 0)
        val engine = AttentionGovernanceEngine(context, clock = { now }, zoneId = { zone }, dndActiveProvider = { false })
        engine.setDailyProactiveCap(8)
        val repo = ProactiveProposalRepository(
            context = context,
            clock = { now },
            governance = engine,
            permissionModeProvider = { AgentPermissionMode.SMART_APPROVAL },
            headsUpNotifier = { _, _, _, _ -> },
        )
        var lastChatMs = now - 20L * 3_600_000L
        val fakeEngagementSource = object : ProactiveEngagementDataSource {
            override suspend fun dueOrOverdueCommitments(nowMs: Long) = listOf(
                CommitmentItem("rem-1", "提交周报", nowMs - 30 * 60_000L, overdue = true),
            )
            override suspend fun recentFailedOrWaitingRuns(nowMs: Long, lookbackMs: Long) = listOf(
                StatusAlertItem("run-99", "每日新闻汇总", "FAILED", "网络超时", nowMs - 3_600_000L),
            )
            override fun lastUserActivityMs(): Long = lastChatMs
        }
        val emitters = ProactiveEngagementEmitters(
            context = context,
            repository = repo,
            dataSource = fakeEngagementSource,
            clock = { now },
            zoneId = { zone },
        )

        // Commitment follow-up switch
        engine.setCommitmentFollowUpEnabled(false)
        assertTrue(emitters.scanCommitmentFollowUps(now).isEmpty())
        engine.setCommitmentFollowUpEnabled(true)
        val commitments = emitters.scanCommitmentFollowUps(now)
        assertEquals(1, commitments.size)
        assertEquals(ProactiveProposalCategory.COMMITMENT, commitments.single().parsedCategory())
        val commitExec = repo.executeProposal(commitments.single().id) as ProactiveExecutionResult.Executed
        assertTrue((commitExec.uiAction as? ProactiveUiAction.LaunchChatPrompt)?.prompt?.contains("提交周报") == true)

        // Status alert switch
        engine.setStatusAlertEnabled(false)
        assertTrue(emitters.scanStatusAlerts(now).isEmpty())
        engine.setStatusAlertEnabled(true)
        val alerts = emitters.scanStatusAlerts(now)
        assertEquals(1, alerts.size)
        assertEquals(ProactiveProposalCategory.STATUS_ALERT, alerts.single().parsedCategory())
        val alertExec = repo.executeProposal(alerts.single().id) as ProactiveExecutionResult.Executed
        assertTrue((alertExec.uiAction as? ProactiveUiAction.LaunchChatPrompt)?.prompt?.contains("每日新闻汇总") == true)

        // Check-in default OFF -> null
        assertNull(emitters.emitCheckInIfEligible(now))

        // Enable check-in, but during quiet hours (23:30) -> null
        engine.setProactiveCheckInEnabled(true)
        val quietNow = epoch(2026, 12, 6, 23, 30)
        assertNull(emitters.emitCheckInIfEligible(quietNow))

        // Outside quiet hours, but recent chat (< 18h ago) -> null
        lastChatMs = now - 2L * 3_600_000L
        assertNull(emitters.emitCheckInIfEligible(now))

        // Outside quiet hours AND >= 18h since last chat -> emits ONE CHECK_IN card
        lastChatMs = now - 20L * 3_600_000L
        val checkIn = emitters.emitCheckInIfEligible(now)
        assertNotNull(checkIn)
        assertEquals(ProactiveProposalCategory.CHECK_IN, checkIn!!.parsedCategory())
        // Second call within 18h -> null
        assertNull(emitters.emitCheckInIfEligible(now + 2L * 3_600_000L))
    }

    private fun epoch(year: Int, month: Int, day: Int, hour: Int, minute: Int): Long =
        LocalDateTime.of(year, month, day, hour, minute).atZone(zone).toInstant().toEpochMilli()
}
