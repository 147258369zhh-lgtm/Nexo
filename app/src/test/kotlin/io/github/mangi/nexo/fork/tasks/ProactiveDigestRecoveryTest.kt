package io.github.mangi.nexo.fork.tasks

import android.app.Application
import android.content.Context
import io.github.mangi.nexo.data.db.NexoDatabase
import io.github.mangi.nexo.storage.DatabaseRegistry
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class ProactiveDigestRecoveryTest {
    private lateinit var context: Context
    private val zone = ZoneId.systemDefault()
    private val now = java.time.LocalDate.of(2026, 12, 8).atTime(8, 0).atZone(zone).toInstant().toEpochMilli()

    @Before fun setup() {
        context = RuntimeEnvironment.getApplication()
        clear()
    }

    @After fun clear() {
        AttentionGovernancePrefs(context).clearForTests()
        DatabaseRegistry.deleteAllForTests(context)
    }

    @Test fun contextFallbackKeepsCalendarAndBillQueriesBounded() = runBlocking {
        val requests = mutableListOf<List<Any>>()
        val sources = object : DefaultProactiveContextDataSource(
            context, AutomationTriggers, { error("not reading conversations") }, "digest",
        ) {
            override fun queryDmpSource(sourceId: String, startMs: Long, endMs: Long, limit: Int): org.json.JSONArray {
                requests.add(listOf(sourceId, startMs, endMs, limit))
                return org.json.JSONArray().put(
                    org.json.JSONObject().put("title", "meeting").put("time", now + 1).put("merchant", "market"),
                )
            }
        }
        assertEquals("meeting", sources.upcomingMeetings(now, 500).single().title)
        assertEquals("market", sources.upcomingBills(now, 200).single().label)
        assertEquals(listOf("calendar", now, now + 500, 10), requests[0])
        assertEquals(listOf("bills", now - 200, now, 8), requests[1])
    }

    @Test fun routineCooldownSkipsRepositoryAndPreservesPreviousScanTime() = runBlocking {
        val governance = AttentionGovernanceEngine(context)
        governance.setEnabled(true)
        governance.setRoutineInferenceEnabled(true)
        val prefs = AttentionGovernancePrefs(context)
        prefs.markRoutineScanAt(now - 1)
        val proposals = ProactiveRoutineInference.analyzeAndSubmitIfDue(
            context, AutomationTriggers, { error("cooldown must precede repository access") }, now,
        )
        assertTrue(proposals.isEmpty())
        assertEquals(now - 1, prefs.lastRoutineScanAt())
    }

    @Test fun automaticReplaysAreIdempotentAndManualCopiesRemainDistinct() = runBlocking(Dispatchers.IO) {
        val automatic = digestDelivery(context, automatic = true)
        val manual = digestDelivery(context, automatic = false)
        repeat(2) {
            assertTrue(automatic.deliverToDedicatedChat(ProactiveDigestPeriod.MORNING, "title", "auto", now))
            assertTrue(manual.deliverToDedicatedChat(ProactiveDigestPeriod.MORNING, "title", "manual", now))
        }
        val dao = NexoDatabase.get(context).conversationDao()
        val id = DefaultProactiveDigestDelivery.DIGEST_CONVERSATION_ID
        assertEquals(3, dao.messageCount(id))
        assertTrue(dao.hasMessage(id, "digest-morning-$now"))
    }

    @Test fun productionDeliveryKeepsDigestInHistoryWithoutCreatingChat() = runBlocking(Dispatchers.IO) {
        val governance = AttentionGovernanceEngine(context, clock = { now }, zoneId = { zone })
        governance.setDigestDeliveryChannel(DigestDeliveryChannel.CHAT_ONLY)
        val repository = ProactiveProposalRepository(context, clock = { now }, governance = governance)
        val delivery = productionDigestDelivery(context, true)
        assertFalse(delivery.supportsDedicatedChat)
        val watcher = ProactiveContextWatcher(
            repository, source, { now }, { zone }, digestDelivery = delivery,
        )
        val proposal = requireNotNull(watcher.compileAndSubmitDigest(ProactiveDigestPeriod.MORNING, now))
        assertTrue(repository.observeDigestHistory().first().any { it.id == proposal.id })
        assertEquals(0, NexoDatabase.get(context).conversationDao().messageCount(
            DefaultProactiveDigestDelivery.DIGEST_CONVERSATION_ID,
        ))
    }

    @Test fun digestHistoryIncludesMoreThanFiftyEntries() = runBlocking(Dispatchers.IO) {
        val dao = io.github.mangi.nexo.storage.NexoAutomationDatabase.get(context).proactiveProposalDao()
        repeat(60) { index ->
            dao.insert(ProactiveProposalEntity(
                id = "history-$index", dedupKey = "history-$index", category = "DIGEST", urgency = "NORMAL",
                deliveryMode = "CARD_ONLY", status = "EXECUTED", title = "简报", shortSummary = "摘要",
                actionType = ProactiveActions.ACTION_OPEN_DIGEST, createdAt = index.toLong(),
            ))
        }
        val history = ProactiveProposalRepository(context)
        assertEquals(60, history.observeDigestHistory().first().size)
        assertEquals("history-56", history.observeDigestHistory(1, 3).first().single().id)
        assertEquals(59, history.digestHistoryCount(listOf("history-59")).first())
        assertEquals(60, history.digestHistoryCount(emptyList()).first())
        assertEquals(listOf("history-58", "history-57", "history-56"),
            history.digestHistoryRows(listOf("history-59"), 3, 0).first().map { it.id })
        assertEquals(30, history.digestHistoryRows(emptyList(), 500, 30).first().size)
    }

    @Test fun inboxReschedulesAfterWritesAndCyclesFromTheDisplayedSnapshot() {
        val governance = AttentionGovernanceEngine(context)
        val snapshots = mutableListOf<ProactiveGovernanceSettings>()
        val commands = ProactiveInboxSettings(governance) { snapshots.add(governance.settings()) }
        commands.setEnabled(false)
        commands.setDigestEnabled(ProactiveDigestPeriod.MORNING, false)
        commands.setDigestTime(ProactiveDigestPeriod.EVENING, 1200)
        assertEquals(3, snapshots.size)
        assertEquals(false, snapshots[0].enabled)
        assertEquals(true, snapshots[0].morningDigestEnabled)
        assertEquals(false, snapshots[1].morningDigestEnabled)
        assertEquals(1200, snapshots[2].eveningDigestMinute)
        assertEquals(2, commands.cycleDailyCap(8))
        assertEquals(2, commands.cycleDailyCap(7))
        assertEquals(5, commands.cycleDailyCap(3))
        assertEquals(5, governance.settings().dailyProactiveCap)
        commands.cycleQuietHours(governance.settings().copy(quietHoursEnabled = false))
        assertEquals(1380, governance.settings().quietStartMinute)
        assertEquals(450, governance.settings().quietEndMinute)
        commands.cycleQuietHours(governance.settings())
        assertEquals(1320, governance.settings().quietStartMinute)
        assertEquals(480, governance.settings().quietEndMinute)
        commands.cycleQuietHours(governance.settings())
        assertEquals(false, governance.settings().quietHoursEnabled)
        assertEquals(3, snapshots.size)
        assertEquals(
            listOf(ProactiveProposalCategory.BILL, ProactiveProposalCategory.DIGEST),
            governance.demotedCategoryList(linkedSetOf("BILL|one", "unknown", "DIGEST", "BILL|two")),
        )
    }

    private val source = object : ProactiveContextDataSource {
        override suspend fun upcomingMeetings(nowMs: Long, horizonMs: Long) = emptyList<UpcomingMeetingItem>()
        override suspend fun upcomingTravels(nowMs: Long, horizonMs: Long) = emptyList<UpcomingTravelItem>()
        override suspend fun upcomingBills(nowMs: Long, lookbackMs: Long) = emptyList<UpcomingBillItem>()
        override suspend fun activeTaskCount() = 0
    }

    @Test fun unchangedDigestIsNotRepeatedAcrossDaysAndMediaIsRetained() = runBlocking(Dispatchers.IO) {
        var clock = now
        val governance = AttentionGovernanceEngine(context, clock = { clock }, zoneId = { zone })
        governance.setDigestDeliveryChannel(DigestDeliveryChannel.CARD_ONLY)
        governance.setCustomDigestTopics(listOf("topic"))
        val repository = ProactiveProposalRepository(context, clock = { clock }, governance = governance)
        var title = "first"
        val provider = object : DigestTopicBriefingProvider {
            override suspend fun fetchBriefings(topics: List<String>, nowMs: Long) = listOf(
                DigestTopicBriefing("topic", listOf(DigestTopicHighlight(
                    title, media = listOf(DigestMediaReference(DigestMediaType.CHART, "content://chart/1")),
                ))),
            )
        }
        val watcher = ProactiveContextWatcher(repository, source, { clock }, { zone }, provider)
        val first = watcher.compileAndSubmitDigest(ProactiveDigestPeriod.MORNING, clock)
        assertTrue(first != null)
        val media = org.json.JSONObject(first!!.actionPayloadJson).getJSONArray("topicBriefings")
            .getJSONObject(0).getJSONArray("items").getJSONObject(0).getJSONArray("media").getJSONObject(0)
        assertEquals("CHART", media.getString("type"))
        assertEquals("content://chart/1", media.getString("uri"))
        clock += 24 * 60 * 60 * 1000L
        assertNull(watcher.compileAndSubmitDigest(ProactiveDigestPeriod.MORNING, clock))
        title = "updated"
        assertTrue(watcher.compileAndSubmitDigest(ProactiveDigestPeriod.MORNING, clock) != null)
    }

    @Test fun openedDigestRemainsAvailableInHistory() = runBlocking(Dispatchers.IO) {
        val repository = ProactiveProposalRepository(context, clock = { now })
        val proposal = requireNotNull(repository.submit(ProactiveProposalDraft(
            dedupKey = "digest-history",
            category = ProactiveProposalCategory.DIGEST,
            urgency = ProactiveProposalUrgency.NORMAL,
            title = "简报",
            shortSummary = "摘要",
            actionType = ProactiveActions.ACTION_OPEN_DIGEST,
            actionPayloadJson = """{"body":"正文","topicBriefings":[]}""",
        )).proposal)
        val result = repository.executeProposal(proposal.id) as ProactiveExecutionResult.Executed
        val action = result.uiAction as ProactiveUiAction.OpenDigest
        assertEquals(proposal.actionPayloadJson, action.payloadJson)
        assertTrue(repository.observeActive().first().none { it.id == proposal.id })
        val history = repository.observeDigestHistory().first()
        assertEquals(proposal.id, history.single().id)
        assertEquals(proposal.actionPayloadJson, history.single().actionPayloadJson)
    }

    @Test fun aSourceThatCancelsWithoutThrowingStopsTheNextRead() = runBlocking(Dispatchers.IO) {
        var laterReads = 0
        val cancelled = object : ProactiveContextDataSource by source {
            override suspend fun upcomingMeetings(nowMs: Long, horizonMs: Long): List<UpcomingMeetingItem> {
                currentCoroutineContext().cancel()
                return emptyList()
            }

            override suspend fun upcomingTravels(nowMs: Long, horizonMs: Long): List<UpcomingTravelItem> {
                laterReads++
                return emptyList()
            }
        }
        val repository = ProactiveProposalRepository(context, clock = { now })
        val watcher = ProactiveContextWatcher(repository, cancelled)
        val job = launch { watcher.compileAndSubmitDigest(ProactiveDigestPeriod.MORNING, now) }
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(0, laterReads)
        assertTrue(repository.listRecent().isEmpty())
    }

    @Test fun digestRetryPostsOnceAndDemotionDisablesBothChannels() = runBlocking(Dispatchers.IO) {
        val governance = AttentionGovernanceEngine(context, { now }, { zone }, { false })
        governance.setDigestDeliveryChannel(DigestDeliveryChannel.NOTIFICATION_AND_CHAT)
        val repository = ProactiveProposalRepository(context, clock = { now }, governance = governance)
        var chats = 0
        var posts = 0
        val delivery = object : ProactiveDigestDelivery {
            override suspend fun deliverToDedicatedChat(
                period: ProactiveDigestPeriod, title: String, markdownBody: String, nowMs: Long,
            ) = ++chats > 1
            override fun postDigestNotification(
                period: ProactiveDigestPeriod, title: String, summary: String, fullBody: String, openDigestChat: Boolean,
            ): Boolean {
                posts++
                return true
            }
        }
        val watcher = ProactiveContextWatcher(repository, source, { now }, { zone }, digestDelivery = delivery)
        val settings = governance.settings().copy(
            morningDigestMinute = 480, eveningDigestEnabled = false,
            upcomingContextEnabled = false, commitmentFollowUpEnabled = false, statusAlertEnabled = false,
        )
        val emitters = ProactiveEngagementEmitters(context, repository, proactiveEngagementSource(context))
        suspend fun scan() = ProactiveDigestScan.run(
            watcher, emitters, governance, settings, AttentionGovernancePrefs(context), now, manual = false,
        ) { 0 }
        assertTrue(runCatching { scan() }.exceptionOrNull() is java.io.IOException)
        assertEquals(0, scan())
        assertEquals(2, chats)
        assertEquals(1, posts)
        repeat(3) { governance.recordDismissed(ProactiveProposalCategory.DIGEST) }
        val saved = watcher.compileAndSubmitDigest(ProactiveDigestPeriod.EVENING, now, bypassCooldown = true)
        assertEquals(ProactiveDeliveryMode.DIGEST_BATCH.name, saved?.deliveryMode)
        assertEquals(2, chats)
        assertEquals(1, posts)
    }

    @Test fun cancelledOrFailedChatWriteIsRecoveredWithoutDuplicatingCardsOrMessages() = runBlocking(Dispatchers.IO) {
        val governance = AttentionGovernanceEngine(context, clock = { now }, zoneId = { zone })
        governance.setDigestDeliveryChannel(DigestDeliveryChannel.CHAT_ONLY)
        val repository = ProactiveProposalRepository(context, clock = { now }, governance = governance)
        val prefs = AttentionGovernancePrefs(context)
        val delivery = digestDelivery(context)
        val settings = governance.settings().copy(
            morningDigestMinute = 480, eveningDigestEnabled = false,
            upcomingContextEnabled = false, commitmentFollowUpEnabled = false, statusAlertEnabled = false,
        )
        val emitters = ProactiveEngagementEmitters(context, repository, proactiveEngagementSource(context))
        val writes = mutableListOf<Pair<Long, String>>()
        val interrupted = object : ProactiveDigestDelivery by delivery {
            override suspend fun deliverToDedicatedChat(
                period: ProactiveDigestPeriod, title: String, markdownBody: String, nowMs: Long,
            ): Boolean {
                writes += nowMs to markdownBody
                if (writes.size == 1) return false
                val confirmed = delivery.deliverToDedicatedChat(period, title, markdownBody, nowMs)
                if (writes.size == 2) throw CancellationException("after commit")
                return confirmed
            }
        }
        suspend fun scan(at: Long) = ProactiveDigestScan.run(
            ProactiveContextWatcher(repository, source, { at }, { zone }, digestDelivery = interrupted),
            emitters, governance, settings, prefs, at, manual = false,
        ) { 0 }
        val key = ProactiveDigestPeriod.MORNING.name
        assertTrue(runCatching { scan(now) }.exceptionOrNull() is java.io.IOException)
        assertNull(prefs.lastDigestDay(key))
        assertTrue(runCatching { scan(now + 60_000) }.exceptionOrNull() is CancellationException)
        assertNull(prefs.lastDigestDay(key))
        assertEquals(0, scan(now + 120_000))
        assertEquals(0, scan(now + 180_000))
        assertEquals(Instant.ofEpochMilli(now).atZone(zone).toLocalDate().toString(), prefs.lastDigestDay(key))
        assertEquals(3, writes.size)
        assertEquals(1, writes.distinct().size)
        assertEquals(1, repository.listRecent().size)
        val dao = NexoDatabase.get(context).conversationDao()
        assertEquals(1, dao.messageCount(DefaultProactiveDigestDelivery.DIGEST_CONVERSATION_ID))
    }
}
