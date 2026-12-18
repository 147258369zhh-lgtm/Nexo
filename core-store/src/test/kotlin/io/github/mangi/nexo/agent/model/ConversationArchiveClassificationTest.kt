package io.github.mangi.nexo.agent.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationArchiveClassificationTest {
    @Test
    fun parseArchiveClassificationHandlesFencesAndClampsConfidence() {
        val raw = """
            ```json
            {"category":"REFERENCE","confidence":1.4,"reason":"包含系统架构设计沉淀"}
            ```
        """.trimIndent()
        val decision = ConversationArchiveClassification.parseArchiveClassification(raw)
        assertNotNull(decision)
        assertEquals(SemanticArchiveCategory.REFERENCE, decision!!.category)
        assertEquals(1.0f, decision.confidence, 0.001f)
        assertEquals("包含系统架构设计沉淀", decision.reason)
    }

    @Test
    fun parseArchiveClassificationRejectsMalformedAndUnknownCategory() {
        assertNull(ConversationArchiveClassification.parseArchiveClassification("not json"))
        assertNull(
            ConversationArchiveClassification.parseArchiveClassification(
                """{"category":"invalid_bucket","confidence":0.9}""",
            ),
        )
    }

    @Test
    fun buildMessagesAndHeuristicRespectCategories() {
        val messages = ConversationArchiveClassification.buildArchiveClassificationMessages(
            title = "插件架构规范总结",
            messageCount = 12,
            ageDays = 10,
            excerpts = listOf("总结一份设计规范手册"),
        )
        assertEquals(2, messages.size)
        assertEquals("system", messages[0].role)
        assertTrue(messages[1].content.contains("插件架构规范总结"))

        val ref = ConversationArchiveClassification.heuristicClassify(
            title = "插件架构规范总结",
            messageCount = 12,
            ageDays = 10,
            excerpts = listOf("这是一份配置指南"),
        )
        assertEquals(SemanticArchiveCategory.REFERENCE, ref.category)
        assertTrue(ref.category.defaultProtected)

        val eph = ConversationArchiveClassification.heuristicClassify(
            title = "今天天气如何",
            messageCount = 2,
            ageDays = 5,
            excerpts = listOf("查询北京天气"),
        )
        assertEquals(SemanticArchiveCategory.EPHEMERAL, eph.category)
        assertFalse(eph.category.defaultProtected)
        assertEquals(3, eph.category.defaultRetentionDays)
    }
}
