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
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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

    private val source = object : ProactiveContextDataSource {
        override suspend fun upcomingMeetings(nowMs: Long, horizonMs: Long) = emptyList<UpcomingMeetingItem>()
        override suspend fun upcomingTravels(nowMs: Long, horizonMs: Long) = emptyList<UpcomingTravelItem>()
        override suspend fun upcomingBills(nowMs: Long, lookbackMs: Long) = emptyList<UpcomingBillItem>()
        override suspend fun activeTaskCount() = 0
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

    @Test fun cancelledOrFailedChatWriteIsRecoveredWithoutDuplicatingCardsOrMessages() = runBlocking(Dispatchers.IO) {
        val governance = AttentionGovernanceEngine(context, clock = { now }, zoneId = { zone })
        governance.setDigestDeliveryChannel(DigestDeliveryChannel.CHAT_ONLY)
        val repository = ProactiveProposalRepository(context, clock = { now }, governance = governance)
        val prefs = AttentionGovernancePrefs(context)
        val delivery = DefaultProactiveDigestDelivery(context)
        val settings = governance.settings().copy(
            morningDigestMinute = 480, eveningDigestEnabled = false,
            upcomingContextEnabled = false, commitmentFollowUpEnabled = false, statusAlertEnabled = false,
        )
        val emitters = ProactiveEngagementEmitters(context, repository, DefaultProactiveEngagementDataSource(context))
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
