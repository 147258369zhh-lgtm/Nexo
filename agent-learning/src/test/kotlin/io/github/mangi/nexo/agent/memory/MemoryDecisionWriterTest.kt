package io.github.mangi.nexo.agent.memory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryDecisionWriterTest {
    private val entry = MemoryEntry(
        id = "a", scope = "global", layer = "long_term", topic = "项目决定", content = "项目使用测试引擎",
        evidence = "项目使用测试引擎", source = "fixture", fingerprint = "test", status = "active",
        createdAt = 1, updatedAt = 1,
    )

    @Test fun extractionCannotModifyAnUnseenRow() {
        val body = """{"decisions":[
            {"action":"UPDATE","targetId":"b","content":"项目使用测试引擎","evidence":"项目使用测试引擎"},
            {"action":"INVALIDATE","targetId":"a","content":"项目使用测试引擎","evidence":"项目使用测试引擎"}
        ]}"""
        val result = MemoryExtractionPrompts.parseGrounded(body, entry.content, listOf(entry))
        assertEquals("a", result.single().targetId)
        assertTrue(MemoryExtractionPrompts.parseGrounded(body, entry.content, emptyList()).isEmpty())
    }

    @Test fun forgottenEntryKeepsOnlyItsSearchMarker() {
        val indexed = MemoryLexicalIndex.forEntry(entry)
        assertTrue(indexed.size > 1)
        assertEquals(listOf(MemorySearchToken("", entry.id)),
            MemoryLexicalIndex.forEntry(entry.copy(status = "forgotten")))
    }

    @Test fun archivedGraphViewsDoNotMarkFutureEdgesActive() {
        val graph = MemoryGraphProjection.build(
            listOf(entry),
            listOf(MemoryEntityEdge("edge", "n1", "n2", "uses", 1.0, entry.id, "global", 30L, null, 10L)),
            listOf(
                MemoryEntityNode("n1", "test", "Test", "concept", "global", 1, 1L),
                MemoryEntityNode("n2", "kotlin", "Kotlin", "concept", "global", 1, 1L),
            ),
            emptyMap(), includeArchived = true, maxNodes = 30, now = 20L,
        )
        assertTrue(graph.edges.isNotEmpty())
        assertTrue(graph.edges.none { it.active })
    }
}
