package io.github.mangi.nexo.ui.screens.memory

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class GraphModeTest {
    @Test
    fun modesExposeTheirOwnTitlesAndFilters() {
        assertEquals("记忆关系图谱", GraphMode.MEMORY.title)
        assertEquals("知识库图谱", GraphMode.KNOWLEDGE.title)
        assertEquals(
            listOf("全部", "核心", "项目", "知识", "经验", "跨项目"),
            GraphMode.MEMORY.filters().map { it.label },
        )
        assertEquals(emptyList<GraphFilter>(), GraphMode.KNOWLEDGE.filters())
    }

    @Test
    fun eachModeLoadsOnlyItsOwnGraph() = runBlocking {
        val calls = mutableListOf<String>()
        GraphMode.MEMORY.loadGraph(
            loadMemory = { calls.add("memory") },
            loadKnowledge = { calls.add("knowledge") },
        )
        assertEquals(listOf("memory"), calls)

        calls.clear()
        GraphMode.KNOWLEDGE.loadGraph(
            loadMemory = { calls.add("memory") },
            loadKnowledge = { calls.add("knowledge") },
        )
        assertEquals(listOf("knowledge"), calls)
    }
}
