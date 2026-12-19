package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.model.readPluginRequestIds
import org.json.JSONArray
import org.json.JSONObject

data class AgentUiHandoffPayload(
    val conversationId: String,
    val workflowMode: String = "CHAT",
    val selectedSkillIds: List<String> = emptyList(),
    val promptSupplement: Supplement? = null,
    val supplements: List<Supplement> = emptyList(),
    /** Captured before rewriting or adding attachments. Null identifies a legacy handoff. */
    val onDeviceOnly: Boolean? = null,
    val sourcePluginIds: Set<String> = emptySet(),
    val sourcePluginRequestIds: Set<String> = emptySet(),
    val workflowCommand: WorkflowCommand? = null,
    val reviewRequested: Boolean = false,
) {
    val promptSourcePluginRequestIds: Set<String>
        get() = sourcePluginRequestIds + promptSupplement?.sourcePluginRequestIds.orEmpty()
    val lastSupplementIndex: Int
        get() = (listOfNotNull(promptSupplement?.index) + supplements.map { it.index }).maxOrNull() ?: 0

    fun promptMessageId(runId: String): String =
        promptSupplement?.let { "user-$runId-supplement-${it.index}" } ?: "user-$runId"

    data class Supplement(
        val index: Int,
        val text: String,
        val createdAt: Long,
        val queueId: String? = null,
        val sourcePluginIds: Set<String> = emptySet(),
        val sourcePluginRequestIds: Set<String> = emptySet(),
    ) {
        fun toJson(): JSONObject = JSONObject().put("index", index).put("text", text)
            .put("createdAt", createdAt).put("queueId", queueId).put("sourcePluginIds", JSONArray(sourcePluginIds))
            .put("sourcePluginRequestIds", JSONArray(sourcePluginRequestIds))
    }

    fun toJson(): String =
        JSONObject()
            .put("type", TYPE)
            .put("version", VERSION)
            .put("conversationId", conversationId)
            .put("workflowMode", workflowMode)
            .put("sourcePluginIds", JSONArray(sourcePluginIds))
            .put("sourcePluginRequestIds", JSONArray(sourcePluginRequestIds))
            .put("selectedSkillIds", JSONArray().also { array -> selectedSkillIds.forEach { array.put(it) } })
            .also { json ->
                onDeviceOnly?.let { json.put("onDeviceOnly", it) }
                workflowCommand?.let { json.put("workflowCommand", it.json()) }
                if (reviewRequested) json.put("reviewRequested", true)
                promptSupplement?.let { json.put("promptSupplement", it.toJson()) }
            }
            .put(
                "supplements",
                JSONArray().also { array ->
                    supplements.forEach { supplement ->
                        array.put(
                            supplement.toJson()
                        )
                    }
                }
            )
            .toString()

    companion object {
        private const val TYPE = "agent_ui_handoff"
        private const val VERSION = 2

        fun from(raw: String): AgentUiHandoffPayload {
            val trimmed = raw.trim()
            if (!trimmed.startsWith("{")) {
                return AgentUiHandoffPayload(conversationId = trimmed)
            }
            return runCatching {
                val json = JSONObject(trimmed)
                if (json.optString("type") != TYPE) {
                    return@runCatching AgentUiHandoffPayload(conversationId = trimmed)
                }
                val supplementsJson = json.optJSONArray("supplements") ?: JSONArray()
                AgentUiHandoffPayload(
                    conversationId = json.optString("conversationId"),
                    workflowMode = json.optString("workflowMode", "CHAT"),
                    workflowCommand = if (json.has("workflowCommand"))
                        WorkflowCommand.decode(json.getJSONObject("workflowCommand")).also { command ->
                            check(command.conversation == json.getString("conversationId") &&
                                command.mode.name == json.getString("workflowMode")) { "WORKFLOW_COMMAND_INVALID" }
                        } else null,
                    reviewRequested = json.optBoolean("reviewRequested"),
                    selectedSkillIds = json.optJSONArray("selectedSkillIds")?.let { array ->
                        (0 until array.length()).mapNotNull { index -> array.optString(index).takeIf(String::isNotBlank) }
                    }.orEmpty(),
                    promptSupplement = json.optJSONObject("promptSupplement")
                        ?.toSupplement(defaultIndex = 1),
                    onDeviceOnly = json.opt("onDeviceOnly") as? Boolean,
                    sourcePluginIds = json.readSourcePluginIds(),
                    sourcePluginRequestIds = readPluginRequestIds(json, "sourcePluginRequestIds"),
                    supplements = (0 until supplementsJson.length()).mapNotNull { index ->
                        supplementsJson.optJSONObject(index)?.toSupplement(index + 1)
                    }
                )
            }.getOrElse { failure ->
                if (trimmed.contains("\"workflowCommand\"")) throw IllegalArgumentException("WORKFLOW_COMMAND_INVALID", failure)
                AgentUiHandoffPayload(conversationId = trimmed)
            }
        }

        private fun JSONObject.toSupplement(defaultIndex: Int): Supplement? {
            val text = optString("text").trim()
            if (text.isBlank()) return null
            return Supplement(
                index = optInt("index", defaultIndex),
                text = text,
                createdAt = optLong("createdAt"),
                queueId = (opt("queueId") as? String)?.takeIf { it.isNotBlank() && it.length <= 64 },
                sourcePluginIds = readSourcePluginIds(),
                sourcePluginRequestIds = readPluginRequestIds(this, "sourcePluginRequestIds"),
            )
        }

        private fun JSONObject.readSourcePluginIds(): Set<String> {
            val array = optJSONArray("sourcePluginIds") ?: return emptySet()
            return (0 until array.length()).mapNotNull { array.opt(it) as? String }.toSet()
        }
    }

}
