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

    @Test fun paraphrasesAreAnchoredToOneTurnAndRouteToPersonalMemory() {
        val body = """{"decisions":[{"action":"ADD","scope":"current","topic":"个人背景",
            "content":"用户叫小明，主要写 Kotlin，偏好简洁回答","evidence":"我叫小明 平时主要写 Android Kotlin 喜欢简洁回答"}]}"""
        val keys = listOf("global", "conversation:self")
        for (separator in listOf("，", "\n")) {
            val turn = "我叫小明" + separator + "平时主要写 Android Kotlin，喜欢简洁回答"
            val job = MemoryJob("job", MemoryJobQueue.TRUSTED_USER_SOURCE_PREFIX + "self", "global", turn, 1)
            val candidate = MemoryExtractionPrompts.parseGrounded(body, turn, emptyList()).single()
            assertTrue(MemoryDecisionWriter.grounded(job, candidate))
            assertEquals("global", MemoryExtractionRouting.resolveDecisionTarget(candidate, keys)?.scope?.key)
            assertTrue(!MemoryDecisionWriter.grounded(job.copy(text = "另一条用户消息"), candidate))
            assertTrue(!MemoryDecisionWriter.grounded(job, candidate.copy(item = candidate.item.copy(content = "用户住在北京"))))
        }
    }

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
