package io.github.mangi.nexo.agent.memory

import io.github.zhh_lgtm.nexo.memory.MemoryRetrievalEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryIndexAndNotebookTest {
    private data class Row(
        override val id: String,
        override val scope: String,
        override val topic: String,
        override val content: String,
        override val status: String = "active",
        override val evidence: String = "",
        override val source: String = "",
        override val updatedAt: Long = 1,
        override val expiresAt: Long? = null,
    ) : MemoryRetrievalEntry

    private val first = Row("a", "global", "编程偏好", "Use Kotlin")
    private val second = Row("b", "project:two", "当前计划", "周三测试")

    @Test fun additionsStayWithTheirOwnMarkerWhenEditingMultipleScopes() {
        val original = listOf(first, second)
        val text = MemoryNotebookDocument.render(original) + "\n\n## 本周计划\n\n周五验收"
        val plan = requireNotNull(MemoryNotebookDocument.editPlan(text, original))
        assertTrue(plan.changes.isEmpty())
        assertSame(second, plan.additions.single().anchor)
        assertEquals("周五验收", plan.additions.single().body)
    }

    @Test fun ambiguousOrMissingRowIdentityRejectsTheWholeEdit() {
        val text = MemoryNotebookDocument.render(listOf(first))
        assertNull(MemoryNotebookDocument.editPlan(text, listOf(first, first.copy(scope = second.scope))))
        assertNull(MemoryNotebookDocument.editPlan(text, listOf(first, second)))
        assertNull(MemoryNotebookDocument.editPlan(text + "\n" + text, listOf(first, second)))
    }

    @Test fun indexPreservesTheSentinelAndMatchesNormalizedQueries() {
        val keys = MemoryLexicalIndex.indexTokens(first)
        assertEquals("", keys.first())
        assertEquals(listOf(""), MemoryLexicalIndex.indexTokens(first.copy(status = "forgotten")))
        val query = MemoryLexicalIndex.query("ＫＯＴＬＩＮ 编程偏好")
        assertEquals(listOf("w:kotlin", "c:编程", "c:程偏", "c:偏好"), query)
        assertTrue(keys.containsAll(query))
    }
}
