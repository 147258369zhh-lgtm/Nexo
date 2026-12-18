package io.github.mangi.nexo.fork.tasks

import android.app.Application
import android.content.Context
import io.github.mangi.nexo.agent.approval.PendingApprovalInboxRepository
import io.github.mangi.nexo.agent.approval.RunSessionApprovalGrants
import io.github.mangi.nexo.application.approval.PendingApprovalInboxService
import io.github.mangi.nexo.storage.DatabaseRegistry
import io.github.mangi.nexo.ui.screens.tasks.ProactiveActionPresentation
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class Batch4BrowserAndProactiveTest {
    private lateinit var context: Context
    private val zone = ZoneId.of("Asia/Shanghai")

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        PendingApprovalInboxService.resetForTests()
        RunSessionApprovalGrants.clearAllForTests()
        DatabaseRegistry.deleteAllForTests(context)
        AttentionGovernancePrefs(context).clearForTests()
    }

    @After
    fun tearDown() {
        PendingApprovalInboxService.resetForTests()
        RunSessionApprovalGrants.clearAllForTests()
        AttentionGovernancePrefs(context).clearForTests()
        DatabaseRegistry.deleteAllForTests(context)
    }

    @Test
    fun eveningDigestIncludesRecapSilentBatchAndManualBypassCooldown() = runBlocking(Dispatchers.IO) {
        val now = ZonedDateTime.of(2026, 12, 7, 21, 35, 0, 0, zone).toInstant().toEpochMilli()
        val governance = AttentionGovernanceEngine(context, clock = { now }, zoneId = { zone }, dndActiveProvider = { false })
        governance.setDigestDeliveryChannel(DigestDeliveryChannel.CARD_ONLY)
        val repo = ProactiveProposalRepository(context, clock = { now }, governance = governance, headsUpNotifier = { _, _, _, _ -> })

        // Low-urgency item routes to DIGEST_BATCH.
        val silent = repo.submit(
            ProactiveProposalDraft(
                dedupKey = "low:water",
                category = ProactiveProposalCategory.BILL,
                urgency = ProactiveProposalUrgency.LOW,
                title = "水费账单已出",
                shortSummary = "本月 ¥42.00",
                actionType = ProactiveProposalRepository.ACTION_REVIEW_BILL,
            ),
        )
        assertEquals(ProactiveDeliveryMode.DIGEST_BATCH, silent.deliveryMode)
        assertNotNull(silent.proposal)

        val fakeSource = object : ProactiveContextDataSource {
            override suspend fun upcomingMeetings(nowMs: Long, horizonMs: Long) = emptyList<UpcomingMeetingItem>()
            override suspend fun upcomingTravels(nowMs: Long, horizonMs: Long) = emptyList<UpcomingTravelItem>()
            override suspend fun upcomingBills(nowMs: Long, lookbackMs: Long) = emptyList<UpcomingBillItem>()
            override suspend fun activeTaskCount() = 1
            override suspend fun todayCompletedRecap(nowMs: Long) = listOf("自动任务「日报汇总」今日完成 1 次", "今日推进对话：架构评审")
        }
        val watcher = ProactiveContextWatcher(repository = repo, dataSource = fakeSource, clock = { now }, zoneId = { zone })
        val firstDigest = watcher.compileAndSubmitDigest(ProactiveDigestPeriod.EVENING, now)
        assertNotNull(firstDigest)
        val body = JSONObject(firstDigest!!.actionPayloadJson).getString("body")
        assertTrue("Evening digest must include day recap", body.contains("今日复盘"))
        assertTrue("Evening digest must include completed task recap", body.contains("日报汇总"))
        assertTrue("Digest must roll up DIGEST_BATCH items", body.contains("静默汇总建议"))
        assertTrue("Digest must list silent item title", body.contains("水费账单已出"))

        // Manual refresh bypasses 12h dedup cooldown.
        val manualRefresh = watcher.compileAndSubmitDigest(ProactiveDigestPeriod.EVENING, now + 60_000L, bypassCooldown = true)
        assertNotNull("Manual digest refresh must not be swallowed by 12h cooldown", manualRefresh)
    }

    @Test
    fun digestWindowWrapsAcrossMidnightAndRoutinePrefixDeduplicates() {
        val settings = ProactiveGovernanceSettings(
            morningDigestEnabled = true,
            morningDigestMinute = 8 * 60,
            eveningDigestEnabled = true,
            eveningDigestMinute = 23 * 60 + 30,
        )
        // 00:20 is 50 minutes after 23:30 (within 180-minute window).
        val resolved = ProactiveDigestWorker.resolveDueDigestPeriod(
            settings = settings,
            minuteOfDay = 20,
            dayIso = "2026-12-08",
            lastMorningDay = null,
            lastEveningDay = "2026-12-07",
        )
        assertEquals(ProactiveDigestPeriod.EVENING, resolved)

        val now = ZonedDateTime.of(2026, 12, 7, 10, 0, 0, 0, zone).toInstant().toEpochMilli()
        val nextAlarm = ProactiveDigestScheduler.nextDigestTriggerEpochMs(settings, now, zone)
        assertNotNull(nextAlarm)
        assertTrue(nextAlarm!! > now)

        // Bug 4: existing task titled "习惯提醒 · 喝水" must deduplicate observation labeled "喝水".
        val existingLabels = ProactiveRoutineInference.normalizeExistingRoutineLabels("习惯提醒 · 喝水")
        assertTrue("喝水" in existingLabels)
        val obs = listOf(
            RoutineObservation("task:1", "喝水", ZonedDateTime.of(2026, 12, 4, 9, 10, 0, 0, zone).toInstant().toEpochMilli()),
            RoutineObservation("task:1", "喝水", ZonedDateTime.of(2026, 12, 5, 9, 20, 0, 0, zone).toInstant().toEpochMilli()),
            RoutineObservation("task:1", "喝水", ZonedDateTime.of(2026, 12, 6, 9, 15, 0, 0, zone).toInstant().toEpochMilli()),
        )
        assertTrue(ProactiveRoutineInference.detectRoutines(obs, existingNormalizedLabels = existingLabels, zoneId = zone).isEmpty())
    }

    @Test
    fun concurrentSubmitIsMutexGuardedDigestPreservesHeadsUpBudgetAndNoDuplicatePendingApproval() = runBlocking(Dispatchers.IO) {
        val now = ZonedDateTime.of(2026, 12, 7, 14, 0, 0, 0, zone).toInstant().toEpochMilli()
        val governance = AttentionGovernanceEngine(context, clock = { now }, zoneId = { zone }, dndActiveProvider = { false })
        governance.setBudgets(maxPerHour = 1, maxPerDay = 8)
        governance.setDailyProactiveCap(8)
        val repo = ProactiveProposalRepository(
            context = context,
            clock = { now },
            governance = governance,
            permissionModeProvider = { AgentPermissionMode.MANUAL_APPROVAL },
            headsUpNotifier = { _, _, _, _ -> },
        )

        // Bug 7: Digest heads-up must NOT consume urgent hourly heads-up budget (maxPerHour = 1).
        val digestRes = repo.submit(
            ProactiveProposalDraft(
                dedupKey = "digest:morning:budget-test",
                category = ProactiveProposalCategory.DIGEST,
                urgency = ProactiveProposalUrgency.NORMAL,
                title = "早报",
                shortSummary = "今日安排",
                actionType = ProactiveProposalRepository.ACTION_OPEN_DIGEST,
            ),
            allowHeadsUpNotification = false,
        )
        assertEquals(ProactiveDeliveryMode.HEADS_UP, digestRes.deliveryMode)

        val urgentAfterDigest = repo.submit(
            ProactiveProposalDraft(
                dedupKey = "express:after-digest",
                category = ProactiveProposalCategory.EXPRESS,
                urgency = ProactiveProposalUrgency.HIGH,
                title = "取件码 8842",
                shortSummary = "菜鸟驿站",
                actionType = ProactiveProposalRepository.ACTION_COPY_CODE,
                actionPayloadJson = """{"code":"8842"}""",
            ),
        )
        assertEquals(
            "Urgent alert must still get HEADS_UP after a digest",
            ProactiveDeliveryMode.HEADS_UP,
            urgentAfterDigest.deliveryMode,
        )
        assertEquals("复制取件码 8842", ProactiveActionPresentation.describe(urgentAfterDigest.proposal!!).primaryButtonLabel)

        // Bug 6: Concurrent burst with identical dedupKey must only persist 1 row.
        val burstDraft = ProactiveProposalDraft(
            dedupKey = "burst:same-key",
            category = ProactiveProposalCategory.BILL,
            urgency = ProactiveProposalUrgency.NORMAL,
            title = "账单核对",
            shortSummary = "燃气费 ¥60",
            actionType = ProactiveProposalRepository.ACTION_REVIEW_BILL,
        )
        val burstResults = (1..6).map { async { repo.submit(burstDraft) } }.awaitAll()
        assertEquals(1, burstResults.count { it.proposal != null })

        // Bug 10: Repeated executeProposal in MANUAL_APPROVAL must reuse existing pending approval.
        val reminder = requireNotNull(
            repo.submit(
                ProactiveProposalDraft(
                    dedupKey = "reminder:dup-check",
                    category = ProactiveProposalCategory.NOTEBOOK,
                    urgency = ProactiveProposalUrgency.NORMAL,
                    title = "提交周报",
                    shortSummary = "今天 18:00",
                    actionType = ProactiveProposalRepository.ACTION_CREATE_REMINDER_TASK,
                    actionPayloadJson = """{"quote":"提交周报","dueAt":${now + 3_600_000L}}""",
                ),
            ).proposal,
        )
        val firstExec = repo.executeProposal(reminder.id) as ProactiveExecutionResult.PendingApproval
        val secondExec = repo.executeProposal(reminder.id) as ProactiveExecutionResult.PendingApproval
        assertEquals(firstExec.approvalId, secondExec.approvalId)
        assertEquals(1, PendingApprovalInboxRepository(context, clock = { now }).listPending().size)
    }
}
