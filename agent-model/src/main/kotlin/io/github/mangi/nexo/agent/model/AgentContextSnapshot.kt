package io.github.mangi.nexo.agent.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** 上下文替换与 transcript 增量独立交付，摘要正文不进入事件流。 */
@Serializable
data class AgentContextSnapshot(
    val version: Int = 2,
    val operationId: String,
    val messages: List<ConversationMessage>,
    val coveredUserTurns: Int = 0,
    val consumedUserTurns: Int = 0,
    val consumedSupplementCount: Int = 0,
    val consumedTranscriptMessages: Int? = null,
    val estimatedInputTokens: Int? = null,
    val usableInputBudgetTokens: Int? = null,
    val outputReserveTokens: Int? = null,
    val demotedToolResults: Int = 0,
    /** 四层上下文关联；为空表示旧快照，恢复时沿用既有安全策略。 */
    val link: AgentContextLink? = null,
) {
    fun encode(): String = codec.encodeToString(this)

    companion object {
        private val codec = Json { ignoreUnknownKeys = true; encodeDefaults = false }
        fun decode(raw: String?): AgentContextSnapshot? {
            if (raw.isNullOrBlank()) return null
            return codec.decodeFromString<AgentContextSnapshot>(raw).also {
            require(it.version in 1..2 && it.operationId.isNotBlank())
            }
        }
    }
}
