package io.github.zhh_lgtm.nexo.ui.automation

import org.junit.Assert.*
import org.junit.Test

class DigestHistoryTest {
    @Test fun periodAndDayUseOriginalDigestEvenWhenDeliveredLate() {
        val item = briefingHistoryItem("a", "digest:morning:2026-12-22", "简报", "新闻\n  摘要", 0)
        assertEquals("12月22日 · 早报", item.title)
        assertFalse(item.evening)
        assertEquals("新闻 摘要", item.summary)
        assertTrue(briefingHistoryItem("b", "old", "晚报", "", 0).evening)
    }

    @Test fun initiallyThreeAndCollapseReturnsToFirstPage() {
        val start = BriefingPage()
        assertEquals(3, start.limit)
        val expanded = start.toggle()
        assertEquals(30, expanded.limit)
        val last = expanded.move(1, 31)
        assertEquals(30, last.offset)
        assertEquals(last, last.move(1, 31))
        assertEquals(start, last.toggle())
        assertEquals(0, last.move(0, 2).offset)
    }
}
