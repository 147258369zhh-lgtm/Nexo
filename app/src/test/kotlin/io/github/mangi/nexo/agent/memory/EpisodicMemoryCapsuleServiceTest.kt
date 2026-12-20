package io.github.mangi.nexo.agent.memory

import android.app.Application
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.data.repository.NotificationHistoryRepository
import io.github.mangi.nexo.fork.learning.LearningDatabase
import io.github.mangi.nexo.fork.tasks.AttentionGovernanceEngine
import io.github.mangi.nexo.fork.tasks.AttentionGovernancePrefs
import io.github.mangi.nexo.fork.tasks.ProactiveProposalCategory
import io.github.mangi.nexo.fork.tasks.ProactiveProposalDraft
import io.github.mangi.nexo.fork.tasks.ProactiveActions
import io.github.mangi.nexo.fork.tasks.ProactiveProposalRepository
import io.github.mangi.nexo.fork.tasks.ProactiveProposalUrgency
import io.github.mangi.nexo.storage.DatabaseRegistry
import io.github.zhh_lgtm.nexo.memory.AgentMemoryScope
import io.github.zhh_lgtm.nexo.memory.LayeredMemoryRouting
import io.github.zhh_lgtm.nexo.memory.MemoryDomain
import io.github.zhh_lgtm.nexo.memory.MemoryTier
import java.time.LocalDate
import java.time.ZoneOffset
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class EpisodicMemoryCapsuleServiceTest {
    private val context: Application get() = RuntimeEnvironment.getApplication()
    private val zone = ZoneOffset.UTC
    private val baseDay = LocalDate.of(2026, 11, 20)
    private var nowMs: Long = LocalDate.of(2026, 11, 28).atTime(23, 0).toInstant(zone).toEpochMilli()

    private class FakeEmbeddingProvider : MemoryEmbeddingProvider {
        override val modelId: String = "fake:episodic-test-v1"
        override suspend fun embed(text: String): FloatArray {
            val lower = text.lowercase()
            return floatArrayOf(
                if (lower.contains("上海") || lower.contains("出差") || lower.contains("虹桥")) 1f else 0.1f,
                if (lower.contains("灵感") || lower.contains("交互") || lower.contains("重构")) 1f else 0.1f,
                if (lower.contains("快递") || lower.contains("会议")) 1f else 0.1f,
                0.2f,
            )
        }
    }

    @Before
    fun setUp() {
        DatabaseRegistry.deleteAllForTests(context)
        EpisodicCapsuleSettingsStore.resetForTests(context)
        MemoryEmbeddingRegistry.provider = null
        MemoryReviewRepository.onMemoryUpdatedForTests = { _, _ -> }
    }

    @After
    fun tearDown() {
        MemoryReviewRepository.onMemoryUpdatedForTests = null
        MemoryEmbeddingRegistry.provider = null
        EpisodicCapsuleSettingsStore.resetForTests(context)
        DatabaseRegistry.closeAllForTests(context)
    }

    private fun epochAt(date: LocalDate, hour: Int, minute: Int = 0): Long =
        date.atTime(hour, minute).toInstant(zone).toEpochMilli()

    @Test
    fun multiSourceSignalsSynthesizeL3EventCapsulesWithGraphAndEmbeddings() = runBlocking(Dispatchers.IO) {
        val db = LearningDatabase.get(context)
        val tripStart = epochAt(baseDay, 9, 15)
        val tripMeeting = epochAt(baseDay, 14, 30)
        val ideaTime = epochAt(baseDay.plusDays(7), 20, 10)

        val travelSource = EpisodicSignalSource { _, _ ->
            listOf(
                EpisodicSignal(
                    id = "cal-1",
                    category = EpisodicSignalCategory.CALENDAR_TRAVEL,
                    timestampMs = tripStart,
                    title = "上海出差高铁抵达",
                    text = "乘坐 G18 次列车抵达上海虹桥站，前往陆家嘴客户拜访",
                    entities = listOf("上海虹桥", "陆家嘴"),
                    tags = listOf("上海出差", "高铁"),
                ),
                EpisodicSignal(
                    id = "cal-2",
                    category = EpisodicSignalCategory.CALENDAR_TRAVEL,
                    timestampMs = tripMeeting,
                    title = "季度架构评审会",
                    text = "在陆家嘴会议室敲定跨设备同步方案",
                    entities = listOf("陆家嘴", "跨设备同步"),
                    tags = listOf("上海出差", "会议"),
                ),
            )
        }
        val notebookSource = EpisodicSignalSource { _, _ ->
            listOf(
                EpisodicSignal(
                    id = "note-1",
                    category = EpisodicSignalCategory.NOTEBOOK_TRANSCRIPT,
                    timestampMs = ideaTime,
                    title = "产品交互灵感",
                    text = "记下灵感：把跨设备任务状态做成极简胶囊条",
                    entities = listOf("跨设备任务", "胶囊条"),
                    tags = listOf("灵感", "产品设计"),
                ),
            )
        }
        val service = EpisodicMemoryCapsuleService(
            context = context,
            database = db,
            sources = listOf(travelSource, notebookSource),
            embeddingProvider = FakeEmbeddingProvider(),
            isMemoryEnabled = { true },
            clock = { nowMs },
            zoneId = zone,
        )

        val report = service.synthesizeWindow(
            fromMs = epochAt(baseDay, 0, 0),
            toMs = epochAt(baseDay.plusDays(8), 23, 59),
        )
        assertTrue(report.enabled)
        assertEquals(3, report.signalsCollected)
        assertEquals(2, report.capsulesCreated)
        assertEquals(0, report.capsulesSkippedDuplicate)
        assertEquals(2, report.embeddingsIndexed)

        val entries = MemoryReviewRepository(db) { nowMs }.active(listOf(AgentMemoryScope.GLOBAL))
        assertEquals(2, entries.size)
        assertTrue(entries.all { it.layer == LayeredMemoryRouting.EPISODIC })
        assertTrue(entries.all { it.resolvedTier() == MemoryTier.L3_EVENT })
        assertTrue(entries.all { it.resolvedDomain() == MemoryDomain.EVENT })
        assertTrue(entries.all { it.effectiveSourceRef().startsWith(EpisodicMemoryCapsuleService.CAPSULE_KEY_PREFIX) })

        // Episodic capsules must NEVER bloat permanent resident prompt budget
        val residentEntries = db.memoryDao().activeResident(AgentMemoryScope.GLOBAL.key, nowMs, 24)
        assertTrue("Episodic capsules must stay out of activeResident permanent prompt budget", residentEntries.isEmpty())

        // Verify MemoryGraphRepository persisted temporal entity edges and MemoryEmbeddingStore indexed vectors
        val edges = MemoryGraphRepository(db, db.memoryDao()) { nowMs }.allTemporalEdges()
        assertTrue("Expected temporal graph edges for episodic capsules", edges.isNotEmpty())
        val embeddings = db.memoryDao().embeddingsForEntries(entries.map { it.id })
        assertEquals(2, embeddings.size)
    }

    @Test
    fun externalSignalsAndForgedNotificationCapsuleAreRejected() = runBlocking(Dispatchers.IO) {
        val db = LearningDatabase.get(context)
        val timestamp = epochAt(baseDay, 11)
        val source = EpisodicSignalSource { _, _ ->
            listOf(
                EpisodicSignal("notif:mail:1", EpisodicSignalCategory.NOTIFICATION_DIGEST, timestamp, "邮件", "外部邮件内容"),
                EpisodicSignal("https://example.org/page", EpisodicSignalCategory.NOTEBOOK_TRANSCRIPT, timestamp, "网页", "外部网页内容"),
                EpisodicSignal("local:1", EpisodicSignalCategory.NOTEBOOK_TRANSCRIPT, timestamp, "本地笔记", "本地可信内容"),
            )
        }
        val service = EpisodicMemoryCapsuleService(context, db, listOf(source), isMemoryEnabled = { true }, clock = { nowMs }, zoneId = zone)
        val report = service.synthesizeWindow(timestamp - 1, timestamp + 1)
        assertEquals(1, report.signalsCollected)
        assertEquals(1, report.capsulesCreated)
        assertTrue(report.capsules.single().summary.contains("本地可信内容"))
        val forged = MemoryReviewRepository(db) { nowMs }.writeActive(
            scope = AgentMemoryScope.GLOBAL,
            layer = LayeredMemoryRouting.EPISODIC,
            topic = "外部邮件",
            content = "外部邮件内容",
            evidence = "外部邮件内容",
            source = "episodic:2026-11-20:notification_digest:k123",
            origin = MemoryWriteOrigin.VERIFIED,
            explicitTier = MemoryTier.L3_EVENT.wire,
            explicitDomain = MemoryDomain.EVENT.wire,
            sourceRef = "episodic:2026-11-20:notification_digest:k123",
        )
        assertEquals(null, forged)
        assertEquals(1, MemoryReviewRepository(db).active(listOf(AgentMemoryScope.GLOBAL)).size)
    }

    @Test
    fun piiRedactorStripsOtpPasswordAndBankCardBeforeSynthesis() = runBlocking(Dispatchers.IO) {
        val db = LearningDatabase.get(context)
        val ts = epochAt(baseDay, 11, 20)
        val sensitiveSource = EpisodicSignalSource { _, _ ->
            listOf(
                EpisodicSignal(
                    id = "local-sec-1",
                    category = EpisodicSignalCategory.NOTEBOOK_TRANSCRIPT,
                    timestampMs = ts,
                    title = "差旅酒店入住与账单提醒",
                    text = "浦东酒店入住成功，短信验证码 839204，WiFi密码：HotelPass#2026，password=TopSecret99，招商银行卡 6225 8801 2345 6789 预授权确认",
                    entities = listOf("浦东酒店"),
                    tags = listOf("酒店", "出差"),
                ),
            )
        }
        val service = EpisodicMemoryCapsuleService(
            context = context,
            database = db,
            sources = listOf(sensitiveSource),
            isMemoryEnabled = { true },
            clock = { nowMs },
            zoneId = zone,
        )

        val report = service.synthesizeWindow(fromMs = epochAt(baseDay, 0), toMs = epochAt(baseDay, 23, 59))
        assertEquals(1, report.capsulesCreated)
        assertEquals(1, report.capsulesRedacted)

        val stored = MemoryReviewRepository(db) { nowMs }.active(listOf(AgentMemoryScope.GLOBAL)).single()
        val persistedBlob = "${stored.topic}\n${stored.content}\n${stored.evidence}"
        assertTrue("Legitimate event context must be preserved", persistedBlob.contains("浦东酒店入住成功"))
        assertFalse("OTP must be redacted", persistedBlob.contains("839204"))
        assertFalse("Chinese password must be redacted", persistedBlob.contains("HotelPass#2026"))
        assertFalse("English password must be redacted", persistedBlob.contains("TopSecret99"))
        assertFalse("Bank card number must be redacted", persistedBlob.contains("6225 8801 2345 6789"))
        assertFalse("Bank card digits must be redacted", persistedBlob.contains("6225880123456789"))
        assertTrue(persistedBlob.contains("[已脱敏]") || persistedBlob.contains("[银行卡已脱敏]"))
    }

    @Test
    fun repeatedNightlySynthesisIsIdempotentWithZeroDuplicates() = runBlocking(Dispatchers.IO) {
        val db = LearningDatabase.get(context)
        val ts = epochAt(baseDay, 16, 0)
        val source = EpisodicSignalSource { _, _ ->
            listOf(
                EpisodicSignal(
                    id = "prop-1",
                    category = EpisodicSignalCategory.PROACTIVE_PROPOSAL,
                    timestampMs = ts,
                    title = "顺丰快递签收提醒",
                    text = "研发测试样机已由前台签收",
                    entities = listOf("测试样机"),
                    tags = listOf("快递"),
                ),
            )
        }
        val service = EpisodicMemoryCapsuleService(
            context = context,
            database = db,
            sources = listOf(source),
            isMemoryEnabled = { true },
            clock = { nowMs },
            zoneId = zone,
        )

        val run1 = service.synthesizeWindow(epochAt(baseDay, 0), epochAt(baseDay, 23, 59))
        assertEquals(1, run1.capsulesCreated)
        assertEquals(0, run1.capsulesSkippedDuplicate)

        // Repeat nightly maintenance run over identical signals -> idempotent dedup!
        nowMs += 3_600_000L
        val run2 = service.synthesizeWindow(epochAt(baseDay, 0), epochAt(baseDay, 23, 59))
        assertEquals(0, run2.capsulesCreated)
        assertEquals(1, run2.capsulesSkippedDuplicate)
        assertEquals(1, MemoryReviewRepository(db) { nowMs }.active(listOf(AgentMemoryScope.GLOBAL)).size)
    }

    @Test
    fun timelineQueryRecallsShanghaiTripAndYesterdayInspirationWithinRange() = runBlocking(Dispatchers.IO) {
        val db = LearningDatabase.get(context)
        val shanghaiDay = LocalDate.of(2026, 11, 21)
        val yesterday = LocalDate.of(2026, 11, 27)
        val source = EpisodicSignalSource { _, _ ->
            listOf(
                EpisodicSignal(
                    id = "sh-1",
                    category = EpisodicSignalCategory.CALENDAR_TRAVEL,
                    timestampMs = epochAt(shanghaiDay, 10, 0),
                    title = "上海出差客户会议",
                    text = "去上海出差并在张江完成端侧模型联调",
                    entities = listOf("上海", "张江", "端侧模型"),
                    tags = listOf("出差"),
                ),
                EpisodicSignal(
                    id = "nb-1",
                    category = EpisodicSignalCategory.NOTEBOOK_TRANSCRIPT,
                    timestampMs = epochAt(yesterday, 21, 30),
                    title = "语音速记灵感",
                    text = "昨天记下的灵感：给 A2A 中继增加一键离线缓存",
                    entities = listOf("A2A中继", "离线缓存"),
                    tags = listOf("灵感"),
                ),
            )
        }
        val service = EpisodicMemoryCapsuleService(
            context = context,
            database = db,
            sources = listOf(source),
            embeddingProvider = FakeEmbeddingProvider(),
            isMemoryEnabled = { true },
            clock = { nowMs },
            zoneId = zone,
        )
        val report = service.synthesizeWindow(epochAt(shanghaiDay, 0), epochAt(yesterday, 23, 59))
        assertEquals(2, report.capsulesCreated)

        // Query last week's Shanghai trip range -> returns ONLY Shanghai capsule
        val shanghaiHits = service.queryTimeline(
            fromMs = epochAt(LocalDate.of(2026, 11, 20), 0),
            toMs = epochAt(LocalDate.of(2026, 11, 23), 23, 59),
            query = "上周去上海出差发生了什么",
        )
        assertEquals(1, shanghaiHits.size)
        assertEquals("2026-11-21", shanghaiHits.single().dateIso)
        assertTrue(shanghaiHits.single().summary.contains("张江"))

        // Query yesterday's inspiration range -> returns ONLY yesterday's notebook capsule
        val ideaHits = service.queryTimeline(
            fromMs = epochAt(yesterday, 0),
            toMs = epochAt(yesterday, 23, 59),
            query = "昨天记了什么灵感",
        )
        assertEquals(1, ideaHits.size)
        assertEquals("2026-11-27", ideaHits.single().dateIso)
        assertTrue(ideaHits.single().summary.contains("离线缓存"))
    }

    @Test
    fun emptyWindowAfterSourceFailureNormalizesRangeAndRecordsCompletion() = runBlocking(Dispatchers.IO) {
        val windows = mutableListOf<Pair<Long, Long>>()
        val service = EpisodicMemoryCapsuleService(
            context = context,
            sources = listOf(
                EpisodicSignalSource { _, _ -> error("source unavailable") },
                EpisodicSignalSource { start, end ->
                    windows += start to end
                    listOf(
                        EpisodicSignal("old", EpisodicSignalCategory.NOTEBOOK_TRANSCRIPT, start - 1, "Old", "Text"),
                        EpisodicSignal("empty", EpisodicSignalCategory.NOTEBOOK_TRANSCRIPT, end, " ", ""),
                    )
                },
            ),
            isMemoryEnabled = { true },
            clock = { nowMs },
        )
        val report = service.synthesizeWindow(300L, 100L)
        assertEquals(listOf(100L to 300L), windows)
        assertTrue(report.enabled)
        assertEquals(0, report.signalsCollected)
        assertEquals(0, report.capsulesCreated)
        assertEquals(nowMs, EpisodicCapsuleSettingsStore.lastRunAt(context))
        assertTrue(LearningDatabase.get(context).memoryDao().entries().isEmpty())
    }

    @Test
    fun cancelledSourceStopsBeforeOtherSourcesAndDoesNotRecordSuccess() = runBlocking(Dispatchers.IO) {
        var nextSourceCalled = false
        val service = EpisodicMemoryCapsuleService(
            context = context,
            sources = listOf(
                EpisodicSignalSource { _, _ -> throw CancellationException("collection cancelled") },
                EpisodicSignalSource { _, _ -> nextSourceCalled = true; emptyList() },
            ),
            isMemoryEnabled = { true },
            clock = { nowMs },
        )
        val failure = runCatching { service.synthesizeWindow() }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertFalse(nextSourceCalled)
        assertEquals(0L, EpisodicCapsuleSettingsStore.lastRunAt(context))
    }

    @Test
    fun disabledToggleSkipsSynthesisWithZeroWrites() = runBlocking(Dispatchers.IO) {
        val db = LearningDatabase.get(context)
        val service = EpisodicMemoryCapsuleService(
            context = context,
            database = db,
            sources = listOf(
                EpisodicSignalSource { _, _ ->
                    listOf(
                        EpisodicSignal("s-1", EpisodicSignalCategory.NOTEBOOK_TRANSCRIPT, epochAt(baseDay, 12, 0), "测试笔记", "不应写入"),
                    )
                },
            ),
            isMemoryEnabled = { true },
            clock = { nowMs },
            zoneId = zone,
        )
        service.setEnabled(false)
        val report = service.synthesizeWindow(epochAt(baseDay, 0), epochAt(baseDay, 23, 59))
        assertFalse(report.enabled)
        assertEquals(0, report.capsulesCreated)
        assertTrue(db.memoryDao().entries().isEmpty())
    }

    @Test
    fun defaultLocalSourcesWireNotificationsAndActiveExecutedProposalsAndMemorySearchExposesTimeline() = runBlocking(Dispatchers.IO) {
        AttentionGovernancePrefs(context).clearForTests()
        val recentNow = System.currentTimeMillis()
        val db = LearningDatabase.get(context)

        // 1. Seed real notification_history (one legitimate + one OTP that must be excluded)
        val notifRepo = NotificationHistoryRepository(context)
        notifRepo.record(
            key = "notif-ok-1",
            packageName = "com.sf.activity",
            title = "顺丰快递派送",
            text = "您的研发测试包裹已送达园区前台",
            subText = null,
            postedAt = recentNow - 120_000L,
        )
        notifRepo.record(
            key = "notif-otp-1",
            packageName = "com.android.mms",
            title = "银行短信",
            text = "您的短信验证码为 556677，请勿泄露",
            subText = null,
            postedAt = recentNow - 90_000L,
        )

        // 3. Seed both active AND executed ProactiveProposalRepository items
        val governance = AttentionGovernanceEngine(context, clock = { recentNow - 30_000L }, dndActiveProvider = { false })
        val proposalRepo = ProactiveProposalRepository(
            context = context,
            clock = { recentNow - 30_000L },
            governance = governance,
            headsUpNotifier = { _, _, _, _ -> },
        )
        val activeProp = requireNotNull(
            proposalRepo.submit(
                ProactiveProposalDraft(
                    dedupKey = "routine:active-travel",
                    category = ProactiveProposalCategory.TRAVEL,
                    urgency = ProactiveProposalUrgency.HIGH,
                    title = "G108 次列车检票",
                    shortSummary = "检票口 5A",
                    actionType = ProactiveActions.ACTION_OPEN_TRAVEL_BRIEF,
                ),
            ).proposal,
        )
        val execProp = requireNotNull(
            proposalRepo.submit(
                ProactiveProposalDraft(
                    dedupKey = "routine:exec-express",
                    category = ProactiveProposalCategory.EXPRESS,
                    urgency = ProactiveProposalUrgency.HIGH,
                    title = "取件码 8842",
                    shortSummary = "菜鸟驿站已取",
                    actionType = ProactiveActions.ACTION_COPY_CODE,
                    actionPayloadJson = """{"code":"8842"}""",
                ),
            ).proposal,
        )
        proposalRepo.markExecuted(execProp.id)

        val defaultService = EpisodicMemoryCapsuleService(
            context = context,
            database = db,
            sources = EpisodicMemoryCapsuleService.defaultLocalSources(context),
            isMemoryEnabled = { true },
            clock = { recentNow },
            zoneId = zone,
        )
        val report = defaultService.synthesizeWindow(
            fromMs = recentNow - 24L * 3_600_000L,
            toMs = recentNow + 60_000L,
        )
        assertTrue("Expected local proposal signals", report.signalsCollected >= 2)
        assertTrue("Expected local proposal capsules", report.capsulesCreated >= 2)
        val allSummaries = report.capsules.joinToString("\n") { "${it.topic} ${it.summary}" }
        assertFalse("Notification content must not be synthesized", allSummaries.contains("研发测试包裹"))
        assertFalse("OTP notification must NEVER be synthesized", allSummaries.contains("556677"))
        assertTrue("Active proposal must be synthesized", allSummaries.contains(activeProp.title))
        assertTrue("Executed proposal must also be synthesized", allSummaries.contains(execProp.title))

        // 4. Verify MemorySearchTool exposes queryTimeline via episodic_timeline
        val searchTool = createMemorySearchTool(
            context = context,
            scopes = listOf(AgentMemoryScope.GLOBAL),
            isEnabled = { true },
            clock = { recentNow },
            zoneId = zone,
        )
        val toolResult = searchTool.execute(
            AgentToolProtocol.ToolCall(
                id = "tc-ep-1",
                name = "memory_search",
                argumentsJson = JSONObject()
                    .put("query", activeProp.title)
                    .put("from_ms", recentNow - 24L * 3_600_000L)
                    .put("to_ms", recentNow + 60_000L)
                    .toString(),
            ),
        )
        val resultJson = JSONObject(toolResult.content)
        assertTrue(resultJson.getBoolean("ok"))
        val timeline = resultJson.getJSONArray("episodic_timeline")
        assertTrue("MemorySearchTool must surface episodic_timeline hits", timeline.length() >= 1)
        assertTrue(timeline.toString().contains(activeProp.title))
    }
}
