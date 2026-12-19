package io.github.mangi.nexo.fork.tasks

import java.time.ZoneOffset
import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProactiveProposalPolicyTest {
    @Test
    fun explicitVerificationCodeOverridesCourierContextEvenOutsidePreview() {
        val text = "快递取件码 123456"
        val courier = "com.cainiao.wireless"
        val normal = ProactiveNotificationClassifier.classify(courier, "菜鸟驿站", text)
        assertEquals(ProactiveProposalCategory.EXPRESS, normal?.category)
        assertNull(ProactiveNotificationClassifier.classify(courier, "登录验证码", text))
        val mixed = text + " ".repeat(810) + "ＯＴＰ 123456"
        assertNull(ProactiveNotificationClassifier.classify(courier, "菜鸟驿站", mixed))
    }

    @Test
    fun routineRequiresDistinctCalendarDaysAndSkipsScheduledLabels() {
        val first = RoutineObservation("task:1", "喝水", 12 * 3_600_000L)
        val repeats = List(4) { first.copy(timestampMs = first.timestampMs + it * 60_000L) }
        val days = List(3) { first.copy(timestampMs = first.timestampMs + it * 86_400_000L) }
        val inference = ProactiveRoutineInference
        assertTrue(inference.detectRoutines(repeats, zoneId = ZoneOffset.UTC).isEmpty())
        val detected = inference.detectRoutines(days + repeats, zoneId = ZoneOffset.UTC).single()
        assertEquals(3, detected.occurrences)
        assertEquals(ProactiveActions.ACTION_CREATE_ROUTINE_TASK, inference.toProposalDraft(detected).actionType)
        val labels = inference.normalizeExistingRoutineLabels("习惯提醒 · 喝水")
        assertTrue(inference.detectRoutines(days, labels, ZoneOffset.UTC).isEmpty())
    }

    @Test
    fun longKeysPreserveDistinctSuffixesWithoutChangingShortKeys() {
        val prefix = "a".repeat(180)
        assertEquals(prefix, proposalDedupKey(prefix))
        val key = proposalDedupKey(prefix + "1")
        assertTrue(key.length <= 180)
        assertEquals(key, proposalDedupKey(prefix + "1"))
        assertNotEquals(key, proposalDedupKey(prefix + "2"))
    }

    @Test
    fun digestAllowsLongJsonButRejectsFragmentsAndOversizedActions() {
        val payload = JSONObject().put("body", "日程".repeat(2_500)).put("sensitiveData", true).toString()
        val digest = ProactiveProposalDraft(
            "digest", ProactiveProposalCategory.DIGEST, ProactiveProposalUrgency.NORMAL,
            "title", "summary", actionType = ProactiveActions.ACTION_OPEN_DIGEST, actionPayloadJson = payload,
        )
        assertTrue(digest.hasValidPayload())
        assertFalse(digest.copy(category = ProactiveProposalCategory.PLUGIN).hasValidPayload())
        assertFalse(digest.copy(actionPayloadJson = payload.take(4_096)).hasValidPayload())
        assertFalse(digest.copy(actionPayloadJson = "{}{}").hasValidPayload())
        assertFalse(digest.copy(actionPayloadJson = "[]").hasValidPayload())
        assertFalse(digest.copy(actionPayloadJson = JSONObject().put("body", "a".repeat(65_536)).toString()).hasValidPayload())
    }

    @Test(expected = CancellationException::class)
    fun cancelledSourceIsNotAnEmptyResult() {
        tryProactiveSource<List<String>> { throw CancellationException("cancel") }.getOrDefault(emptyList())
    }
}
