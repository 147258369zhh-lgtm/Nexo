package io.github.mangi.nexo.agent.model

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Semantic bucket describing whether a conversation can be archived or should stay protected. */
enum class SemanticArchiveCategory(
    val wireValue: String,
    val displayLabel: String,
    val defaultRetentionDays: Int?,
    val defaultProtected: Boolean,
) {
    EPHEMERAL("ephemeral", "临时闲聊/单次问答", 3, false),
    COMPLETED_TASK("completed_task", "已完成任务", 14, false),
    ONGOING_WORK("ongoing_work", "持续推进中", null, true),
    REFERENCE("reference", "长期参考/知识沉淀", null, true);

    companion object {
        fun fromWire(value: String?): SemanticArchiveCategory? {
            val normalized = value?.trim()?.lowercase().orEmpty()
            return entries.firstOrNull { it.wireValue == normalized }
        }
    }
}

/** Result returned by LLM or heuristic semantic classification for one conversation. */
data class ConversationArchiveDecision(
    val category: SemanticArchiveCategory,
    val confidence: Float,
    val reason: String,
)

data class ArchivePromptMessage(
    val role: String,
    val content: String,
)

object ConversationArchiveClassification {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val fenceRegex = Regex("^```(?:json)?\\s*|\\s*```$")
    private val referenceKeywords = listOf(
        "总结", "笔记", "指南", "规范", "手册", "架构", "备忘", "密码", "配置", "教程",
        "docs", "guide", "spec", "architecture", "reference", "cheatsheet",
    )
    private val ongoingKeywords = listOf(
        "待办", "下一步", "继续", "计划", "修复中", "迭代", "批次", "todo", "wip", "roadmap",
    )
    private val completedKeywords = listOf(
        "已完成", "搞定", "已修复", "谢谢", "done", "fixed", "resolved", "thanks",
    )

    /** Builds a compact stateless prompt to classify a conversation into SemanticArchiveCategory. */
    fun buildArchiveClassificationMessages(
        title: String,
        messageCount: Int,
        ageDays: Int,
        excerpts: List<String>,
    ): List<ArchivePromptMessage> {
        val system = """
            你是 Nexo 的对话归档分类器。根据对话标题、消息数、未活跃天数和少量摘要片段，判断该对话属于以下 4 类中的哪一类：
            - ephemeral: 临时闲聊、简单天气/百科/一次性能解决的小问题（通常几天后可归档）
            - completed_task: 已经明确完成或告一段落的一次性任务/报错排查（中期后可归档）
            - ongoing_work: 仍在进行中的多阶段开发/调研/长期项目（默认保护）
            - reference: 值得长期翻阅的知识总结、配置记录、架构文档、教程或常用模板（默认保护）
            仅输出一行合法 JSON，格式：{"category":"ephemeral|completed_task|ongoing_work|reference","confidence":0.0,"reason":"20字以内中文理由"}
        """.trimIndent()
        val body = buildString {
            appendLine("标题: ${title.ifBlank { "(未命名)" }.take(80)}")
            appendLine("消息数: ${messageCount.coerceAtLeast(0)}")
            appendLine("未活跃天数: ${ageDays.coerceAtLeast(0)}")
            if (excerpts.isNotEmpty()) {
                appendLine("关键片段:")
                excerpts.take(4).forEachIndexed { index, snippet ->
                    appendLine("${index + 1}. ${snippet.replace('\n', ' ').trim().take(160)}")
                }
            }
        }
        return listOf(
            ArchivePromptMessage("system", system),
            ArchivePromptMessage("user", body),
        )
    }

    /** Fault-tolerant JSON parser that strips markdown code fences and extracts category/confidence/reason. */
    fun parseArchiveClassification(raw: String): ConversationArchiveDecision? {
        val stripped = raw.trim().replace(fenceRegex, "").trim()
        val start = stripped.indexOf('{')
        val end = stripped.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        val jsonSlice = stripped.substring(start, end + 1)
        val obj = runCatching { json.parseToJsonElement(jsonSlice).jsonObject }.getOrNull() ?: return null
        val category = SemanticArchiveCategory.fromWire(obj["category"]?.jsonPrimitive?.content) ?: return null
        val confidence = obj["confidence"]?.jsonPrimitive?.content?.toFloatOrNull()?.coerceIn(0f, 1f) ?: 0.7f
        val reason = obj["reason"]?.jsonPrimitive?.content?.trim().orEmpty()
            .ifBlank { category.displayLabel }
            .take(64)
        return ConversationArchiveDecision(
            category = category,
            confidence = confidence,
            reason = reason,
        )
    }

    /** Deterministic offline heuristic fallback when model classification is unavailable. */
    fun heuristicClassify(
        title: String,
        messageCount: Int,
        ageDays: Int,
        excerpts: List<String>,
    ): ConversationArchiveDecision {
        val combined = (listOf(title) + excerpts).joinToString(" ").lowercase()
        return when {
            referenceKeywords.any { it in combined } -> ConversationArchiveDecision(
                category = SemanticArchiveCategory.REFERENCE,
                confidence = 0.72f,
                reason = "包含知识/规范/参考关键词",
            )
            ongoingKeywords.any { it in combined } || (messageCount >= 20 && ageDays < 14) -> ConversationArchiveDecision(
                category = SemanticArchiveCategory.ONGOING_WORK,
                confidence = 0.7f,
                reason = "长对话或包含持续推进关键词",
            )
            completedKeywords.any { it in combined } || messageCount in 5..19 -> ConversationArchiveDecision(
                category = SemanticArchiveCategory.COMPLETED_TASK,
                confidence = 0.68f,
                reason = "中等长度或已完结任务",
            )
            else -> ConversationArchiveDecision(
                category = SemanticArchiveCategory.EPHEMERAL,
                confidence = if (messageCount <= 4) 0.78f else 0.62f,
                reason = if (messageCount <= 4) "短会话或单次问答" else "常规普通对话",
            )
        }
    }
}
