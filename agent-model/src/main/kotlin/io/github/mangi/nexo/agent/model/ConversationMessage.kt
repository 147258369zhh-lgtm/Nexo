package io.github.mangi.nexo.agent.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class ConversationMessage(
    val role: String,
    val content: String = "",
    val contentJson: String = "",
    val toolCallId: String = "",
    val reasoningContent: String = "",
    val toolCallsJson: String = "",
    val contextSummary: Boolean = false,
    val compactedUserTurns: Int = 0,
    val summaryThroughUserTurn: Int = 0,
    val messageId: String = "",
    val historyRunId: String = "",
    val onDeviceOnly: Boolean? = null,
    val dataOrigins: Set<String> = emptySet(),
    val sourcePluginIds: Set<String> = emptySet(),
    val sourcePluginRequestIds: Set<String> = emptySet(),
    @SerialName("_nexo_boundary_sensitive") val boundarySensitive: Boolean? = null,
    @SerialName("_nexo_image_refs") val imageRefs: List<String> = emptyList(),
    @SerialName("_nexo_source_model") val sourceModelKey: String = "",
)
