package io.github.mangi.nexo.agent.memory

import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EpisodicCapsuleSynthesisTest {
    private val synthesis = EpisodicCapsuleSynthesis(ZoneOffset.UTC)
    private val meeting = EpisodicSignal(
        "a", EpisodicSignalCategory.CALENDAR_TRAVEL, 1_700_000_000_000L, "行程规划", "周三乘车前往上海",
    )

    @Test fun longCredentialsAreRemovedFromEvidenceAndGraphMetadata() {
        val password = "A".repeat(75) + ".mustNotPersist"
        val plan = synthesis.plan(listOf(meeting.copy(
            text = "会议安排，登录密码：" + password + "，恢复短语：first second third",
            entities = listOf("账号口令：abc12345mustNotPersist"),
            tags = listOf("会议", "行程Bearer abc12345678mustNotPersist"),
        )))
        assertEquals(1, plan.redactedCount)
        val draft = plan.drafts.single()
        assertFalse(draft.toString().contains("mustNotPersist"))
        assertFalse(draft.toString().contains("second third"))
        assertTrue(draft.capsule.summary.contains("会议安排"))
        assertTrue("会议" in draft.capsule.tags)
    }

    @Test fun reorderedSourcesProduceTheSameKeyAndSkipOptedOutItems() {
        val second = meeting.copy(id = "b", text = "完成上海出差笔记")
        val rejected = meeting.copy(id = "c", text = "不要保存本次行程")
        val first = synthesis.plan(listOf(second, rejected, meeting)).drafts.single()
        val other = synthesis.plan(listOf(meeting, second)).drafts.single()
        assertEquals(2, first.capsule.signalCount)
        assertEquals(first, other)
        assertTrue(first.evidence.contains("[count:2]"))
    }

    @Test fun timelineHonorsTimeOrderAndOptionalSemanticThreshold() {
        val base = synthesis.plan(listOf(meeting)).drafts.single().capsule
        val older = base.copy(entryId = "old")
        val newer = base.copy(entryId = "new", rangeStartMs = base.rangeStartMs + 10_000)
        val timeline = EpisodicTimeline(ZoneOffset.UTC)
        val both = listOf(older, newer)
        assertEquals(listOf(newer), timeline.rank(both, "", 1, emptyMap(), emptyMap()))
        val scores = mapOf("old" to 0.62, "new" to 0.619)
        assertEquals(listOf(older), timeline.rank(both, "unrelated", 2, emptyMap(), scores))
    }
}
