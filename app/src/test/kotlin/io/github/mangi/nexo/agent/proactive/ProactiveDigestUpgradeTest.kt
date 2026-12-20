package io.github.mangi.nexo.agent.proactive

import android.app.Application
import android.content.Context
import io.github.mangi.nexo.data.db.NexoDatabase
import io.github.mangi.nexo.fork.tasks.AttentionGovernanceEngine
import io.github.mangi.nexo.fork.tasks.AttentionGovernancePrefs
import io.github.mangi.nexo.fork.tasks.DefaultProactiveDigestDelivery
import io.github.mangi.nexo.fork.tasks.digestDelivery
import io.github.mangi.nexo.fork.tasks.DigestDeliveryChannel
import io.github.mangi.nexo.fork.tasks.DigestTopicBriefing
import io.github.mangi.nexo.fork.tasks.DigestTopicBriefingProvider
import io.github.mangi.nexo.fork.tasks.DigestTopicHighlight
import io.github.mangi.nexo.fork.tasks.ProactiveContextDataSource
import io.github.mangi.nexo.fork.tasks.ProactiveContextWatcher
import io.github.mangi.nexo.fork.tasks.ProactiveDeliveryMode
import io.github.mangi.nexo.fork.tasks.ProactiveDigestDelivery
import io.github.mangi.nexo.fork.tasks.ProactiveDigestPeriod
import io.github.mangi.nexo.fork.tasks.ProactiveDigestScan
import io.github.mangi.nexo.fork.tasks.ProactiveGovernanceSettings
import io.github.mangi.nexo.fork.tasks.ProactiveProposalCategory
import io.github.mangi.nexo.fork.tasks.ProactiveProposalRepository
import io.github.mangi.nexo.fork.tasks.ProactiveProposalUrgency
import io.github.mangi.nexo.fork.tasks.UpcomingBillItem
import io.github.mangi.nexo.fork.tasks.UpcomingMeetingItem
import io.github.mangi.nexo.fork.tasks.UpcomingTravelItem
import io.github.mangi.nexo.storage.DatabaseRegistry
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlinx.coroutines.Dispatchers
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
class ProactiveDigestUpgradeTest {
    private lateinit var context: Context
    private val zone = ZoneId.of("Asia/Shanghai")

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        DatabaseRegistry.deleteAllForTests(context)
        AttentionGovernancePrefs(context).clearForTests()
    }

    @After
    fun tearDown() {
        AttentionGovernancePrefs(context).clearForTests()
        DatabaseRegistry.deleteAllForTests(context)
    }

    @Test
    fun arbitraryDigestTimesPersistAndDriveDueWindowResolution() {
        val engine = AttentionGovernanceEngine(context, zoneId = { zone }, dndActiveProvider = { false })

        engine.setMorningDigestTime(6 * 60 + 47)
        engine.setEveningDigestTime(22 * 60 + 13)

        val reloaded = AttentionGovernancePrefs(context).readSettings()
        assertEquals(6 * 60 + 47, reloaded.morningDigestMinute)
        assertEquals(22 * 60 + 13, reloaded.eveningDigestMinute)
        assertEquals("06:47", ProactiveGovernanceSettings.formatMinute(reloaded.morningDigestMinute))
        assertEquals("22:13", ProactiveGovernanceSettings.formatMinute(reloaded.eveningDigestMinute))

        assertEquals(
            ProactiveDigestPeriod.MORNING,
            ProactiveDigestScan.resolveDueDigestPeriod(
                settings = reloaded,
                minuteOfDay = 6 * 60 + 50,
                dayIso = "2026-12-06",
                lastMorningDay = null,
                lastEveningDay = null,
            ),
        )
        assertEquals(
            ProactiveDigestPeriod.EVENING,
            ProactiveDigestScan.resolveDueDigestPeriod(
                settings = reloaded,
                minuteOfDay = 22 * 60 + 20,
                dayIso = "2026-12-06",
                lastMorningDay = "2026-12-06",
                lastEveningDay = null,
            ),
        )
    }

    @Test
    fun digestDeliveryChannelGovernanceRoutingHonorsChannelAndDnd() {
        var dnd = false
        val now = epoch(2026, 12, 6, 8, 5)
        val engine = AttentionGovernanceEngine(context, clock = { now }, zoneId = { zone }, dndActiveProvider = { dnd })

        // Default channel is NOTIFICATION_AND_CHAT -> HEADS_UP when DND is off
        assertEquals(DigestDeliveryChannel.NOTIFICATION_AND_CHAT, engine.settings().digestDeliveryChannel)
        val defaultDecision = engine.evaluate(
            ProactiveProposalCategory.DIGEST,
            ProactiveProposalUrgency.NORMAL,
            dedupKey = "digest:morning:1",
            nowMs = now,
        )
        assertEquals(ProactiveDeliveryMode.HEADS_UP, defaultDecision.deliveryMode)

        // DND downgrades notification-enabled digest to CARD_ONLY
        dnd = true
        val dndDecision = engine.evaluate(
            ProactiveProposalCategory.DIGEST,
            ProactiveProposalUrgency.NORMAL,
            dedupKey = "digest:morning:2",
            nowMs = now,
        )
        assertEquals(ProactiveDeliveryMode.CARD_ONLY, dndDecision.deliveryMode)
        dnd = false

        // NOTIFICATION_ONLY -> HEADS_UP
        engine.setDigestDeliveryChannel(DigestDeliveryChannel.NOTIFICATION_ONLY)
        assertEquals(
            ProactiveDeliveryMode.HEADS_UP,
            engine.evaluate(ProactiveProposalCategory.DIGEST, ProactiveProposalUrgency.NORMAL, "digest:morning:3", nowMs = now).deliveryMode,
        )

        // CHAT_ONLY -> CARD_ONLY (no system notification)
        engine.setDigestDeliveryChannel(DigestDeliveryChannel.CHAT_ONLY)
        assertEquals(
            ProactiveDeliveryMode.CARD_ONLY,
            engine.evaluate(ProactiveProposalCategory.DIGEST, ProactiveProposalUrgency.NORMAL, "digest:morning:4", nowMs = now).deliveryMode,
        )

        // CARD_ONLY -> CARD_ONLY and persists across instances
        engine.setDigestDeliveryChannel(DigestDeliveryChannel.CARD_ONLY)
        assertEquals(DigestDeliveryChannel.CARD_ONLY, AttentionGovernancePrefs(context).readSettings().digestDeliveryChannel)
        assertEquals(
            ProactiveDeliveryMode.CARD_ONLY,
            engine.evaluate(ProactiveProposalCategory.DIGEST, ProactiveProposalUrgency.NORMAL, "digest:morning:5", nowMs = now).deliveryMode,
        )
    }

    @Test
    fun customDigestTopicsCrudSanitizesDeduplicatesTruncatesAndCapsAtTen() {
        val prefs = AttentionGovernancePrefs(context)

        prefs.addCustomDigestTopic("  最新 AI\n行业与模型动态  ")
        prefs.addCustomDigestTopic("最新 ai 行业与模型动态") // case-insensitive duplicate ignored
        prefs.addCustomDigestTopic("   ") // blank ignored
        prefs.addCustomDigestTopic("A".repeat(150)) // truncated to 120 chars

        val afterAdd = prefs.readSettings().customDigestTopics
        assertEquals(2, afterAdd.size)
        assertEquals("最新 AI 行业与模型动态", afterAdd[0])
        assertEquals(ProactiveGovernanceSettings.MAX_CUSTOM_DIGEST_TOPIC_CHARS, afterAdd[1].length)

        // Remove works case-insensitively
        prefs.removeCustomDigestTopic("最新 ai 行业与模型动态")
        assertEquals(1, prefs.readSettings().customDigestTopics.size)

        // Cap at 10 topics
        val twelve = (1..12).map { "关注主题 $it" }
        prefs.setCustomDigestTopics(twelve)
        val persisted = AttentionGovernancePrefs(context).readSettings().customDigestTopics
        assertEquals(ProactiveGovernanceSettings.MAX_CUSTOM_DIGEST_TOPICS, persisted.size)
        assertEquals("关注主题 1", persisted.first())
        assertEquals("关注主题 10", persisted.last())
    }

    @Test
    fun digestIncludesBillsAndCustomTopicsWithOfflineFallback() = runBlocking(Dispatchers.IO) {
        val now = epoch(2026, 12, 6, 8, 10)
        val governance = AttentionGovernanceEngine(context, clock = { now }, zoneId = { zone }, dndActiveProvider = { false })
        governance.setCustomDigestTopics(listOf("最新 AI 行业与模型动态", "黄金价格走势"))
        governance.setDigestDeliveryChannel(DigestDeliveryChannel.CARD_ONLY)

        val repo = ProactiveProposalRepository(context, clock = { now }, governance = governance, headsUpNotifier = { _, _, _, _ -> })
        val dataSource = fakeDataSource()

        // 1. Online provider returns structured highlights
        val onlineProvider = object : DigestTopicBriefingProvider {
            override suspend fun fetchBriefings(topics: List<String>, nowMs: Long): List<DigestTopicBriefing> =
                topics.map { topic ->
                    DigestTopicBriefing(
                        topic = topic,
                        highlights = listOf(DigestTopicHighlight(title = "$topic 要闻", snippet = "核心进展摘要")),
                    )
                }
        }
        val watcher = ProactiveContextWatcher(
            repository = repo,
            dataSource = dataSource,
            clock = { now },
            zoneId = { zone },
            topicBriefingProvider = onlineProvider,
        )
        val morning = watcher.compileAndSubmitDigest(ProactiveDigestPeriod.MORNING, now)
        assertNotNull(morning)
        val morningPayload = JSONObject(morning!!.actionPayloadJson)
        assertEquals(2, morningPayload.getInt("billCount"))
        val morningBody = morningPayload.getString("body")
        assertTrue(morningBody.contains("近期账单"))
        assertTrue(morningBody.contains("云盘会员 ¥30"))
        assertTrue(morningBody.contains("电费账单 ¥128.50"))
        assertTrue(morningBody.contains("最新 AI 行业与模型动态 要闻"))
        assertTrue(morningBody.contains("黄金价格走势 要闻"))

        // 2. Offline / throwing provider falls back cleanly without blocking digest generation
        val failingProvider = object : DigestTopicBriefingProvider {
            override suspend fun fetchBriefings(topics: List<String>, nowMs: Long): List<DigestTopicBriefing> {
                throw IllegalStateException("offline")
            }
        }
        val eveningNow = epoch(2026, 12, 6, 21, 30)
        val eveningWatcher = ProactiveContextWatcher(
            repository = repo,
            dataSource = dataSource,
            clock = { eveningNow },
            zoneId = { zone },
            topicBriefingProvider = failingProvider,
        )
        val evening = eveningWatcher.compileAndSubmitDigest(ProactiveDigestPeriod.EVENING, eveningNow)
        assertNotNull(evening)
        val eveningBody = JSONObject(evening!!.actionPayloadJson).getString("body")
        assertTrue(eveningBody.contains("晚安简报"))
        assertTrue(eveningBody.contains("云盘会员 ¥30"))
        assertTrue(eveningBody.contains(DigestTopicBriefing.OFFLINE_FALLBACK_NOTE))
    }

    @Test
    fun dedicatedDigestConversationAppendsMessagesAndRespectsDeliveryChannels() = runBlocking(Dispatchers.IO) {
        val now = epoch(2026, 12, 6, 8, 0)
        val governance = AttentionGovernanceEngine(context, clock = { now }, zoneId = { zone }, dndActiveProvider = { false })
        val repo = ProactiveProposalRepository(context, clock = { now }, governance = governance, headsUpNotifier = { _, _, _, _ -> })
        val realDelivery = digestDelivery(context)

        // Verify real DB append into dedicated "nexo_proactive_digest_feed" conversation
        val chatPosted = mutableListOf<String>()
        val notifPosted = mutableListOf<Pair<String, Boolean>>()
        val spyDelivery = object : ProactiveDigestDelivery {
            override suspend fun deliverToDedicatedChat(
                period: ProactiveDigestPeriod,
                title: String,
                markdownBody: String,
                nowMs: Long,
            ): Boolean {
                chatPosted += title
                return realDelivery.deliverToDedicatedChat(period, title, markdownBody, nowMs)
            }

            override fun postDigestNotification(
                period: ProactiveDigestPeriod,
                title: String,
                summary: String,
                fullBody: String,
                openDigestChat: Boolean,
            ): Boolean {
                notifPosted += title to openDigestChat
                return true
            }
        }

        val watcher = ProactiveContextWatcher(
            repository = repo,
            dataSource = fakeDataSource(),
            clock = { now },
            zoneId = { zone },
            digestDelivery = spyDelivery,
        )

        // Default: NOTIFICATION_AND_CHAT -> both chat append and notification (opening digest chat)
        governance.setDigestDeliveryChannel(DigestDeliveryChannel.NOTIFICATION_AND_CHAT)
        assertNotNull(watcher.compileAndSubmitDigest(ProactiveDigestPeriod.MORNING, now))
        assertEquals(1, chatPosted.size)
        assertEquals(listOf("早安简报" to true), notifPosted)

        // CHAT_ONLY -> appends second message to same conversation, no notification
        governance.setDigestDeliveryChannel(DigestDeliveryChannel.CHAT_ONLY)
        val eveningNow = epoch(2026, 12, 6, 21, 30)
        assertNotNull(watcher.compileAndSubmitDigest(ProactiveDigestPeriod.EVENING, eveningNow))
        assertEquals(2, chatPosted.size)
        assertEquals(1, notifPosted.size)

        // Verify persisted conversation and ordered assistant messages in NexoDatabase
        val dao = NexoDatabase.get(context).conversationDao()
        val conv = dao.conversationMetadataRow(DefaultProactiveDigestDelivery.DIGEST_CONVERSATION_ID)
        assertNotNull(conv)
        assertEquals(DefaultProactiveDigestDelivery.DIGEST_CONVERSATION_TITLE, conv!!.title)
        val messages = dao.messagesPage(DefaultProactiveDigestDelivery.DIGEST_CONVERSATION_ID, limit = 10, offset = 0)
        assertEquals(2, messages.size)
        assertEquals("assistant", messages[0].type)
        assertEquals(0, messages[0].sortIndex)
        assertTrue(messages[0].content.contains("早安简报"))
        assertEquals("assistant", messages[1].type)
        assertEquals(1, messages[1].sortIndex)
        assertTrue(messages[1].content.contains("晚安简报"))

        // NOTIFICATION_ONLY next day -> notification with openDigestChat = false, no chat append
        governance.setDigestDeliveryChannel(DigestDeliveryChannel.NOTIFICATION_ONLY)
        val nextDayNow = epoch(2026, 12, 7, 8, 0)
        assertNotNull(watcher.compileAndSubmitDigest(ProactiveDigestPeriod.MORNING, nextDayNow))
        assertEquals(2, chatPosted.size)
        assertEquals(2, notifPosted.size)
        assertFalse(notifPosted.last().second)
    }

    private fun fakeDataSource(): ProactiveContextDataSource = object : ProactiveContextDataSource {
        override suspend fun upcomingMeetings(nowMs: Long, horizonMs: Long) = listOf(
            UpcomingMeetingItem("m1", "架构周会", nowMs + 25 * 60_000L, "3F 会议室"),
        )
        override suspend fun upcomingTravels(nowMs: Long, horizonMs: Long) = listOf(
            UpcomingTravelItem("t1", "北京-上海", "G108", nowMs + 90 * 60_000L, "北京南", "上海虹桥"),
        )
        override suspend fun upcomingBills(nowMs: Long, lookbackMs: Long) = listOf(
            UpcomingBillItem("b1", "云盘会员", "¥30"),
            UpcomingBillItem("b2", "电费账单", "¥128.50"),
        )
        override suspend fun activeTaskCount(): Int = 2
    }

    private fun epoch(year: Int, month: Int, day: Int, hour: Int, minute: Int): Long =
        ZonedDateTime.of(year, month, day, hour, minute, 0, 0, zone).toInstant().toEpochMilli()
}
