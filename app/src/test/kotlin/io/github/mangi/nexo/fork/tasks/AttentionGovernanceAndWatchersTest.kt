package io.github.mangi.nexo.fork.tasks

import android.app.Application
import android.content.Context
import android.content.Intent
import android.location.LocationManager
import io.github.mangi.nexo.agent.memory.MemoryReviewRepository
import io.github.mangi.nexo.agent.memory.MemoryWriteOrigin
import io.github.mangi.nexo.fork.learning.LearningDatabase
import io.github.mangi.nexo.storage.DatabaseRegistry
import io.github.zhh_lgtm.nexo.kernel.api.MemoryConflictResolution
import io.github.zhh_lgtm.nexo.memory.AgentMemoryScope
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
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
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class AttentionGovernanceAndWatchersTest {
    private lateinit var context: Context
    private val zone = ZoneId.of("Asia/Shanghai")

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        DatabaseRegistry.deleteAllForTests(context)
        AttentionGovernancePrefs(context).clearForTests()
        ProactiveScreenshotWatcher.resetForTests()
        ProactiveDigestWorker.plugin2WatcherRunnerForTests = null
        ProactiveDigestWorker.deviceEligibilityReasonForTests = null
        MemoryReviewRepository.onMemoryUpdatedForTests = null
    }

    @After
    fun tearDown() {
        MemoryReviewRepository.onMemoryUpdatedForTests = null
        ProactiveDigestWorker.plugin2WatcherRunnerForTests = null
        ProactiveDigestWorker.deviceEligibilityReasonForTests = null
        ProactiveScreenshotWatcher.resetForTests()
        AttentionGovernancePrefs(context).clearForTests()
        DatabaseRegistry.deleteAllForTests(context)
    }

    @Test
    fun pendingLongKeyDeduplicatesWithoutCooldownAndDigestPersistsIntact() = runBlocking {
        val now = epoch(2026, 12, 6, 10, 0)
        val engine = AttentionGovernanceEngine(context, clock = { now }, zoneId = { zone }, dndActiveProvider = { false })
        val repo = ProactiveProposalRepository(
            context, clock = { now }, governance = engine, headsUpNotifier = { _, _, _, _ -> },
        )
        val payload = JSONObject().put("body", "简报".repeat(2_500)).put("sensitiveData", true).toString()
        val draft = ProactiveProposalDraft(
            dedupKey = "k".repeat(181),
            category = ProactiveProposalCategory.DIGEST,
            urgency = ProactiveProposalUrgency.NORMAL,
            title = "digest",
            shortSummary = "test",
            actionType = ProactiveActions.ACTION_OPEN_DIGEST,
            actionPayloadJson = payload,
            cooldownMs = 0,
        )
        val first = requireNotNull(repo.submit(draft).proposal)
        assertEquals(payload, repo.getById(first.id)?.actionPayloadJson)
        assertEquals("db_dedup_cooldown", repo.submit(draft).reason)
        assertEquals("invalid_action_payload", repo.submit(draft.copy(actionPayloadJson = payload.take(4_096))).reason)
        assertEquals(1, repo.listActive().size)
    }

    @Test
    fun disabledDigestDoesNotReadSourcesAndCancellationStopsLaterSources() = runBlocking {
        val reads = mutableListOf<String>()
        val source = object : ProactiveContextDataSource {
            override suspend fun upcomingMeetings(nowMs: Long, horizonMs: Long): List<UpcomingMeetingItem> {
                reads += "meetings"
                throw kotlinx.coroutines.CancellationException("cancel")
            }

            override suspend fun upcomingTravels(nowMs: Long, horizonMs: Long): List<UpcomingTravelItem> {
                reads += "travel"
                return emptyList()
            }

            override suspend fun upcomingBills(nowMs: Long, lookbackMs: Long): List<UpcomingBillItem> {
                reads += "bills"
                return emptyList()
            }

            override suspend fun activeTaskCount(): Int = 0
        }
        val repo = ProactiveProposalRepository(context)
        repo.governanceEngine().setEnabled(false)
        val watcher = ProactiveContextWatcher(repo, source)
        assertNull(watcher.compileAndSubmitDigest(ProactiveDigestPeriod.MORNING, bypassCooldown = true))
        assertTrue(reads.isEmpty())
        repo.governanceEngine().setEnabled(true)
        val failure = runCatching { watcher.compileAndSubmitDigest(ProactiveDigestPeriod.MORNING) }.exceptionOrNull()
        assertTrue(failure is kotlinx.coroutines.CancellationException)
        assertEquals(listOf("meetings"), reads)
        assertTrue(repo.listRecent().isEmpty())
    }

    @Test
    fun governanceHonorsQuietHoursDndHourlyAndDailyCaps() {
        var now = epoch(2026, 12, 5, 23, 30)
        var dnd = false
        val engine = AttentionGovernanceEngine(context, clock = { now }, zoneId = { zone }, dndActiveProvider = { dnd })

        // Overnight quiet hours (default 23:00-07:30)
        assertTrue(engine.isQuietHours(epoch(2026, 12, 5, 23, 30)))
        assertTrue(engine.isQuietHours(epoch(2026, 12, 6, 2, 15)))
        assertTrue(engine.isQuietHours(epoch(2026, 12, 6, 7, 29)))
        assertFalse(engine.isQuietHours(epoch(2026, 12, 6, 7, 30)))

        val quietDecision = engine.evaluate(
            ProactiveProposalCategory.EXPRESS,
            ProactiveProposalUrgency.HIGH,
            dedupKey = "quiet-1",
            nowMs = now,
        )
        assertEquals(ProactiveDeliveryMode.DIGEST_BATCH, quietDecision.deliveryMode)

        // Daytime + Android DND -> CARD_ONLY (silent)
        now = epoch(2026, 12, 6, 10, 0)
        dnd = true
        val dndDecision = engine.evaluate(
            ProactiveProposalCategory.EXPRESS,
            ProactiveProposalUrgency.HIGH,
            dedupKey = "dnd-1",
            nowMs = now,
        )
        assertEquals(ProactiveDeliveryMode.CARD_ONLY, dndDecision.deliveryMode)
        dnd = false

        // Hourly cap (default 2/hour): 1st and 2nd HEADS_UP, 3rd downgraded to CARD_ONLY
        for (i in 1..2) {
            val d = engine.evaluate(
                ProactiveProposalCategory.EXPRESS,
                ProactiveProposalUrgency.HIGH,
                dedupKey = "hr-$i",
                nowMs = now + i * 1_000L,
            )
            assertEquals("Attempt $i should be HEADS_UP", ProactiveDeliveryMode.HEADS_UP, d.deliveryMode)
            engine.recordEmitted("hr-$i", d.deliveryMode, now + i * 1_000L)
        }
        val thirdInHour = engine.evaluate(
            ProactiveProposalCategory.EXPRESS,
            ProactiveProposalUrgency.HIGH,
            dedupKey = "hr-3",
            nowMs = now + 10_000L,
        )
        assertEquals(ProactiveDeliveryMode.CARD_ONLY, thirdInHour.deliveryMode)
        assertEquals("hourly_cap_reached", thirdInHour.reason)

        // Daily cap (default 8/day): fill remaining 6 across distinct hours, 9th downgrades
        var hourOffset = 2L
        for (i in 3..8) {
            val ts = now + hourOffset * AttentionGovernanceEngine.HOUR_MS
            val d = engine.evaluate(
                ProactiveProposalCategory.TRAVEL,
                ProactiveProposalUrgency.HIGH,
                dedupKey = "day-$i",
                nowMs = ts,
            )
            assertEquals("Daily #$i should be HEADS_UP", ProactiveDeliveryMode.HEADS_UP, d.deliveryMode)
            engine.recordEmitted("day-$i", d.deliveryMode, ts)
            hourOffset += 1L
        }
        val ninthInDay = engine.evaluate(
            ProactiveProposalCategory.TRAVEL,
            ProactiveProposalUrgency.HIGH,
            dedupKey = "day-9",
            nowMs = now + hourOffset * AttentionGovernanceEngine.HOUR_MS,
        )
        assertEquals(ProactiveDeliveryMode.CARD_ONLY, ninthInDay.deliveryMode)
        assertEquals("daily_cap_reached", ninthInDay.reason)
    }

    @Test
    fun digestIsRecordedSilentlyDuringQuietHours() {
        val now = epoch(2026, 12, 6, 23, 30)
        val engine = AttentionGovernanceEngine(context, clock = { now }, zoneId = { zone }, dndActiveProvider = { false })
        engine.setQuietHours(true, 23 * 60, 7 * 60)
        val decision = engine.evaluate(
            ProactiveProposalCategory.DIGEST,
            ProactiveProposalUrgency.NORMAL,
            dedupKey = "quiet-digest",
            nowMs = now,
        )
        assertEquals(ProactiveDeliveryMode.CARD_ONLY, decision.deliveryMode)
        assertEquals("quiet_hours", decision.reason)
    }

    @Test
    fun governanceAutoDemotesAfterThreeConsecutiveDismissalsAndResetsOnAcceptance() {
        val now = epoch(2026, 12, 6, 12, 0)
        val engine = AttentionGovernanceEngine(context, clock = { now }, zoneId = { zone }, dndActiveProvider = { false })

        // 1st dismissal -> not demoted yet
        assertFalse(engine.recordDismissed(ProactiveProposalCategory.BILL, "com.eg.android.AlipayGphone"))
        assertFalse(engine.isDemoted(ProactiveProposalCategory.BILL, "com.eg.android.AlipayGphone"))

        // 2nd consecutive dismissal stays active.
        assertFalse(engine.recordDismissed(ProactiveProposalCategory.BILL, "com.eg.android.AlipayGphone"))
        // The third consecutive dismissal demotes the category.
        assertTrue(engine.recordDismissed(ProactiveProposalCategory.BILL, "com.eg.android.AlipayGphone"))
        assertTrue(engine.isDemoted(ProactiveProposalCategory.BILL, "com.eg.android.AlipayGphone"))

        val demotedDecision = engine.evaluate(
            ProactiveProposalCategory.BILL,
            ProactiveProposalUrgency.HIGH,
            dedupKey = "bill-after-3-dismiss",
            sourcePackage = "com.eg.android.AlipayGphone",
            nowMs = now,
        )
        assertEquals(ProactiveDeliveryMode.DIGEST_BATCH, demotedDecision.deliveryMode)

        // User acceptance resets streak & restores eligibility
        engine.recordAccepted(ProactiveProposalCategory.BILL, "com.eg.android.AlipayGphone")
        assertFalse(engine.isDemoted(ProactiveProposalCategory.BILL, "com.eg.android.AlipayGphone"))
        val restored = engine.evaluate(
            ProactiveProposalCategory.BILL,
            ProactiveProposalUrgency.HIGH,
            dedupKey = "bill-restored",
            sourcePackage = "com.eg.android.AlipayGphone",
            nowMs = now,
        )
        assertEquals(ProactiveDeliveryMode.HEADS_UP, restored.deliveryMode)
    }

    @Test
    fun notificationClassifierExtractsExpressTravelBillMeetingAndRejectsOtpAndNoise() {
        val now = epoch(2026, 12, 6, 14, 0)

        // Express pickup code
        val express = ProactiveNotificationClassifier.classify(
            packageName = "com.cainiao.wireless",
            title = "菜鸟驿站",
            text = "您的包裹已到菜鸟驿站，请凭取件码 3-2-1048 取件",
            postedAt = now,
        )
        assertNotNull(express)
        assertEquals(ProactiveProposalCategory.EXPRESS, express!!.category)
        assertEquals(ProactiveProposalUrgency.HIGH, express.urgency)
        assertEquals("取件码 3-2-1048", express.title)
        assertEquals("3-2-1048", JSONObject(express.actionPayloadJson).getString("code"))

        // Flight gate change
        val flight = ProactiveNotificationClassifier.classify(
            packageName = "com.umetrip.android.msky.app",
            title = "航旅纵横",
            text = "您搭乘的航班 CA1234 登机口变更为 B12，预计晚点 20 分钟",
            postedAt = now,
        )
        assertNotNull(flight)
        assertEquals(ProactiveProposalCategory.TRAVEL, flight!!.category)
        assertEquals(ProactiveProposalUrgency.HIGH, flight.urgency)
        assertTrue(flight.title.contains("CA1234"))

        // High-speed train update
        val train = ProactiveNotificationClassifier.classify(
            packageName = "com.MobileTicket",
            title = "铁路12306",
            text = "G102 次高铁开始检票，检票口 5A",
            postedAt = now,
        )
        assertNotNull(train)
        assertEquals(ProactiveProposalCategory.TRAVEL, train!!.category)
        assertTrue(train.title.contains("G102"))

        // Subscription / bank charge
        val bill = ProactiveNotificationClassifier.classify(
            packageName = "com.eg.android.AlipayGphone",
            title = "支付宝",
            text = "自动续费扣款成功，本次扣款 25.00元",
            postedAt = now,
        )
        assertNotNull(bill)
        assertEquals(ProactiveProposalCategory.BILL, bill!!.category)
        assertTrue(bill.title.contains("25.00"))

        // Urgent meeting notice
        val meeting = ProactiveNotificationClassifier.classify(
            packageName = "com.tencent.wemeet.app",
            title = "产品周会",
            text = "腾讯会议：产品周会 会议即将开始，还有 10 分钟",
            postedAt = now,
        )
        assertNotNull(meeting)
        assertEquals(ProactiveProposalCategory.MEETING, meeting!!.category)
        assertEquals(ProactiveProposalUrgency.HIGH, meeting.urgency)

        // RL4 Hard Red Line: SMS OTP verification code MUST be rejected!
        assertNull(
            ProactiveNotificationClassifier.classify(
                packageName = "com.android.mms",
                title = "银行短信",
                text = "您的验证码为 482910，5分钟内有效，请勿泄露给他人",
                postedAt = now,
            ),
        )

        // Promo spam & Nexo own package MUST be rejected!
        assertNull(
            ProactiveNotificationClassifier.classify(
                packageName = "com.taobao.taobao",
                title = "双十二大促",
                text = "限时特惠领券满300减50，秒杀抢购",
                postedAt = now,
            ),
        )
        assertNull(
            ProactiveNotificationClassifier.classify(
                packageName = "io.github.zhh_lgtm.nexo",
                title = "取件码 9999",
                text = "菜鸟驿站 取件码 9999",
                postedAt = now,
            ),
        )
    }

    @Test
    fun contextWatcherEmitsTMinusProposalsAndCompilesDigest() = runBlocking(Dispatchers.IO) {
        val now = epoch(2026, 12, 6, 8, 30)
        val governance = AttentionGovernanceEngine(context, clock = { now }, zoneId = { zone }, dndActiveProvider = { false })
        val repo = ProactiveProposalRepository(
            context = context,
            clock = { now },
            governance = governance,
            headsUpNotifier = { _, _, _, _ -> },
        )
        val fakeSource = object : ProactiveContextDataSource {
            override suspend fun upcomingMeetings(nowMs: Long, horizonMs: Long) = listOf(
                UpcomingMeetingItem("m1", "季度架构评审", nowMs + 20 * 60_000L, "3F 会议室"),
            )
            override suspend fun upcomingTravels(nowMs: Long, horizonMs: Long) = listOf(
                UpcomingTravelItem("t1", "北京-上海", "G108", nowMs + 90 * 60_000L, "北京南", "上海虹桥"),
            )
            override suspend fun upcomingBills(nowMs: Long, lookbackMs: Long) = listOf(
                UpcomingBillItem("b1", "云盘会员", "¥30"),
            )
            override suspend fun activeTaskCount(): Int = 3
        }
        val watcher = ProactiveContextWatcher(repo, fakeSource, clock = { now }, zoneId = { zone })
        val emitted = watcher.scanUpcoming(now)
        assertEquals(3, emitted.size)
        assertEquals(
            setOf(ProactiveProposalCategory.MEETING, ProactiveProposalCategory.TRAVEL, ProactiveProposalCategory.BILL),
            emitted.mapTo(hashSetOf()) { it.parsedCategory() },
        )

        val digest = watcher.compileAndSubmitDigest(ProactiveDigestPeriod.MORNING, now)
        assertNotNull(digest)
        assertEquals(ProactiveProposalCategory.DIGEST, digest!!.parsedCategory())
        assertTrue(digest.title.startsWith("早报"))
    }

    @Test
    fun screenshotCandidateRoutineInferenceAndGeofenceHandleEdgeCases() {
        val now = epoch(2026, 12, 6, 15, 0)
        assertTrue(ProactiveScreenshotWatcher.isScreenshotCandidate("Screenshot_2026.png", "Pictures/Screenshots/", now / 1000L - 5, now))
        assertFalse(ProactiveScreenshotWatcher.isScreenshotCandidate("IMG_2026.jpg", "DCIM/Camera/", now / 1000L - 5, now))
        assertFalse(ProactiveScreenshotWatcher.isScreenshotCandidate("Screenshot_old.png", "Pictures/Screenshots/", now / 1000L - 120, now))
        assertFalse(ProactiveScreenshotWatcher.isScreenshotCandidate(".pending-Screenshot.png", "Pictures/Screenshots/", now / 1000L - 2, now))

        // Routine inference: 3 distinct days in same 2h bucket -> detected; 3 times same day -> ignored
        val observations = listOf(
            RoutineObservation("app:com.mail", "查邮件", epoch(2026, 12, 1, 8, 30)),
            RoutineObservation("app:com.mail", "查邮件", epoch(2026, 12, 2, 8, 45)),
            RoutineObservation("app:com.mail", "查邮件", epoch(2026, 12, 3, 9, 10)),
            // Same day burst (should NOT trigger routine)
            RoutineObservation("app:com.burst", "短时高频", epoch(2026, 12, 5, 14, 5)),
            RoutineObservation("app:com.burst", "短时高频", epoch(2026, 12, 5, 14, 15)),
            RoutineObservation("app:com.burst", "短时高频", epoch(2026, 12, 5, 14, 25)),
        )
        val detected = ProactiveRoutineInference.detectRoutines(observations, zoneId = zone)
        assertEquals(1, detected.size)
        assertEquals("app:com.mail", detected.single().patternKey)
        assertEquals(3, detected.single().occurrences)
        val routineDraft = ProactiveRoutineInference.toProposalDraft(detected.single())
        assertEquals(ProactiveProposalCategory.ROUTINE, routineDraft.category)
        assertTrue(routineDraft.shortSummary.length <= 12)

        // Geofence proximity intent dispatch
        val dispatched = mutableListOf<Pair<AutomationTrigger, JSONObject>>()
        val enterIntent = Intent(AutomationGeofences.ACTION_PROXIMITY_ALERT)
            .putExtra(AutomationGeofences.EXTRA_TRIGGER_ID, "trg-loc-1")
            .putExtra(AutomationGeofences.EXTRA_TRIGGER_TYPE, AutomationTrigger.LOCATION_ENTER.name)
            .putExtra(LocationManager.KEY_PROXIMITY_ENTERING, true)
        assertTrue(
            ProactiveGeofenceHelper.handleProximityIntent(context, enterIntent) { _, type, _, payload ->
                dispatched += type to payload
            },
        )
        assertEquals(1, dispatched.size)
        assertEquals(AutomationTrigger.LOCATION_ENTER, dispatched.single().first)
        assertTrue(dispatched.single().second.getBoolean("proximityAlert"))
    }

    @Test
    fun memoryReviewRepositoryEmitsMemoryUpdatedOnWriteConfirmAndResolve() = runBlocking {
        val db = LearningDatabase.inMemoryForTests(context)
        val events = mutableListOf<Pair<String, String>>()
        MemoryReviewRepository.onMemoryUpdatedForTests = { entry, reason ->
            events += entry.topic to reason
        }
        try {
            var now = 10_000L
            val repo = MemoryReviewRepository(db, clock = { now++ })
            val scope = AgentMemoryScope.project("proactive-test")

            // 1. writeActive emits write_active
            val saved = requireNotNull(
                repo.writeActive(
                    scope = scope,
                    layer = "long_term",
                    topic = "办公地点",
                    content = "常驻上海张江园区",
                    evidence = "用户说明常驻上海张江园区",
                    source = "test",
                    origin = MemoryWriteOrigin.USER,
                ),
            )
            assertEquals("active", saved.status)
            assertTrue(events.any { it.first == "办公地点" && it.second == "write_active" })

            // 2. propose pending candidate + decide("confirm") emits confirm
            val candidate = requireNotNull(
                repo.propose(
                    scope = scope,
                    layer = "long_term",
                    topic = "饮品偏好",
                    content = "平时喜欢喝无糖美式咖啡",
                    evidence = "用户反复提到只喝无糖美式咖啡",
                    source = "chat/turn-2",
                ),
            )
            assertEquals("butler_approved", candidate.status)
            val confirmErr = repo.decide(candidate.id, candidate.updatedAt, "confirm")
            assertNull(confirmErr)
            assertTrue(events.any { it.first == "饮品偏好" && it.second == "confirm" })

            // 3. conflict candidate + resolveConflict emits resolve_conflict
            val conflict = requireNotNull(
                repo.propose(
                    scope = scope,
                    layer = "long_term",
                    topic = "办公地点",
                    content = "已搬迁到杭州西湖区 A3 栋办公",
                    evidence = "用户说这周起搬迁到杭州西湖区 A3 栋办公",
                    source = "chat/turn-3",
                    autoActivateWhenUnconflicted = true,
                ),
            )
            assertEquals("conflict", conflict.status)
            val resolveErr = repo.resolveConflict(conflict.id, MemoryConflictResolution.REPLACE_WITH_NEW)
            assertNull(resolveErr)
            assertTrue(events.any { it.first == "办公地点" && it.second == "resolve_conflict" })
        } finally {
            MemoryReviewRepository.onMemoryUpdatedForTests = null
            db.close()
        }
    }

    @Test
    fun resetDemotionClearsPackageEntriesAndDigestWorkerDecouplesPlugin2AndRetriesWhenBusy() = runBlocking {
        val engine = AttentionGovernanceEngine(context, zoneId = { zone }, dndActiveProvider = { false })
        engine.recordDismissed(ProactiveProposalCategory.BILL, "com.eg.android.AlipayGphone")
        engine.recordDismissed(ProactiveProposalCategory.BILL, "com.eg.android.AlipayGphone")
        engine.recordDismissed(ProactiveProposalCategory.BILL, "com.eg.android.AlipayGphone")
        assertTrue(engine.isDemoted(ProactiveProposalCategory.BILL, "com.eg.android.AlipayGphone"))
        assertTrue(ProactiveProposalCategory.BILL in engine.demotedCategoryList())

        // Resetting by category alone must also clear package-specific demotions under that category.
        engine.resetDemotion(ProactiveProposalCategory.BILL)
        assertFalse(engine.isDemoted(ProactiveProposalCategory.BILL, "com.eg.android.AlipayGphone"))
        assertTrue(engine.demotedCategoryList().isEmpty())

        // Turning Muse off must NEVER skip Plugin 2.0 Live Space watchers.
        var plugin2Calls = 0
        ProactiveDigestWorker.plugin2WatcherRunnerForTests = { _, _ -> plugin2Calls++ }
        engine.setEnabled(false)
        val disabledWorker = ProactiveDigestWorker(context, testWorkerParams())
        assertEquals(androidx.work.ListenableWorker.Result.success(), disabledWorker.doWork())
        assertEquals(1, plugin2Calls)
        assertEquals(ProactiveDigestWork.STATUS_DISABLED, engine.lastRunHealth()?.status)

        // Transient audio/inference busy state records DEFERRED health and returns Result.retry().
        engine.setEnabled(true)
        ProactiveDigestWorker.deviceEligibilityReasonForTests = { "语音/录音进行中，已延后重试" }
        val busyWorker = ProactiveDigestWorker(context, testWorkerParams())
        assertEquals(androidx.work.ListenableWorker.Result.retry(), busyWorker.doWork())
        assertEquals(2, plugin2Calls)
        assertEquals(ProactiveDigestWork.STATUS_DEFERRED, engine.lastRunHealth()?.status)
    }

    @Test
    fun manualScanForcesWatchersAndPropagatesCancellationBeforeHealthUpdates() = runBlocking {
        val engine = AttentionGovernanceEngine(context)
        engine.setEnabled(false)
        var forced = false
        val cancellation = kotlinx.coroutines.CancellationException("watcher cancelled")
        ProactiveDigestWorker.plugin2WatcherRunnerForTests = { _, force ->
            forced = force
            throw cancellation
        }
        val worker = ProactiveDigestWorker(context, testWorkerParams(manual = true))
        val outcome = runCatching { worker.doWork() }
        assertTrue(forced)
        assertTrue(outcome.exceptionOrNull() is kotlinx.coroutines.CancellationException)
        assertNull(engine.lastRunHealth())
    }

    @Test
    fun watcherFailureStillChecksEligibilityAndStopsRetryingAtThree() = runBlocking {
        val engine = AttentionGovernanceEngine(context)
        engine.setEnabled(true)
        var calls = 0
        ProactiveDigestWorker.plugin2WatcherRunnerForTests = { _, _ ->
            calls++
            error("watcher unavailable")
        }
        ProactiveDigestWorker.deviceEligibilityReasonForTests = { "busy" }
        val retry = ProactiveDigestWorker(context, testWorkerParams(attempt = 2))
        val last = ProactiveDigestWorker(context, testWorkerParams(attempt = 3))
        assertEquals(2, retry.runAttemptCount)
        assertEquals(3, last.runAttemptCount)
        assertEquals(androidx.work.ListenableWorker.Result.retry(), retry.doWork())
        assertEquals(androidx.work.ListenableWorker.Result.success(), last.doWork())
        assertEquals(2, calls)
        assertEquals("DEFERRED", engine.lastRunHealth()?.status)
    }

    @Test
    fun digestEligibilityChecksMemoryThenAudioThenInference() {
        var memory = true
        var recording = true
        var audio = true
        val device = DigestDeviceEligibility(
            memoryBusy = { memory },
            recording = { recording },
            audioActive = { audio },
            inferenceBusy = { true },
        )
        assertEquals("记忆整理中，已延后重试", device.ineligibilityReason(context))
        memory = false
        assertEquals("语音/录音进行中，已延后重试", device.ineligibilityReason(context))
        recording = false
        assertEquals("语音/录音进行中，已延后重试", device.ineligibilityReason(context))
        audio = false
        assertEquals("本地推理繁忙，已延后重试", device.ineligibilityReason(context))
    }

    private fun testWorkerParams(manual: Boolean = false, attempt: Int = 0): androidx.work.WorkerParameters {
        val executor = java.util.concurrent.Executor { it.run() }
        val taskExecutor = androidx.work.impl.utils.taskexecutor.WorkManagerTaskExecutor(executor)
        val okFuture = object : com.google.common.util.concurrent.ListenableFuture<Void> {
            override fun cancel(mayInterruptIfRunning: Boolean) = false
            override fun isCancelled() = false
            override fun isDone() = true
            override fun get(): Void? = null
            override fun get(timeout: Long, unit: java.util.concurrent.TimeUnit): Void? = null
            override fun addListener(listener: Runnable, exec: java.util.concurrent.Executor) = exec.execute(listener)
        }
        val ctor = androidx.work.WorkerParameters::class.java.declaredConstructors.first().apply { isAccessible = true }
        val args = ctor.parameterTypes.mapIndexed { index, type ->
            when (type) {
                java.util.UUID::class.java -> java.util.UUID.randomUUID()
                androidx.work.Data::class.java -> if (manual) androidx.work.workDataOf("manual" to true) else androidx.work.Data.EMPTY
                Collection::class.java -> emptyList<String>()
                androidx.work.WorkerParameters.RuntimeExtras::class.java -> androidx.work.WorkerParameters.RuntimeExtras()
                Int::class.javaPrimitiveType, Int::class.java -> if (index == 4) attempt else 0
                java.util.concurrent.Executor::class.java -> executor
                kotlin.coroutines.CoroutineContext::class.java -> Dispatchers.Default
                androidx.work.impl.utils.taskexecutor.TaskExecutor::class.java -> taskExecutor
                androidx.work.WorkerFactory::class.java -> androidx.work.DefaultWorkerFactory
                androidx.work.ProgressUpdater::class.java -> androidx.work.ProgressUpdater { _, _, _ -> okFuture }
                androidx.work.ForegroundUpdater::class.java -> androidx.work.ForegroundUpdater { _, _, _ -> okFuture }
                else -> error("Unexpected WorkerParameters param: $type")
            }
        }.toTypedArray()
        return ctor.newInstance(*args) as androidx.work.WorkerParameters
    }

    private fun epoch(year: Int, month: Int, day: Int, hour: Int, minute: Int): Long =
        ZonedDateTime.of(year, month, day, hour, minute, 0, 0, zone).toInstant().toEpochMilli()
}
