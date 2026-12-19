package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.model.AgentConversationCodec
import io.github.mangi.nexo.agent.model.AgentConversationCodec.Origin
import io.github.mangi.nexo.agent.model.ConversationMessage
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.zhh_lgtm.nexo.approval.DataSensitivityClassifier
import io.github.zhh_lgtm.nexo.approval.OtpPlaceholderVault
import io.github.zhh_lgtm.nexo.kernel.api.DataSensitivity
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.HostKind
import java.util.concurrent.CopyOnWriteArraySet
import org.json.JSONArray
import org.json.JSONObject

/** Records which data the model has received and applies the same boundary to child runs. */
class RunDataBoundary {
    enum class Reason(val code: String, val explanation: String) {
        UNTRUSTED_INPUT("UNTRUSTED_DATA_ACTION_REQUIRES_APPROVAL", "当前上下文含外部内容，本次高权限操作需要独立授权"),
        SENSITIVE_EGRESS("SENSITIVE_DATA_EGRESS_REQUIRES_APPROVAL", "当前上下文含高敏隐私数据，本次外发操作命中红线 4，需要你明确确认"),
    }

    private val origins = CopyOnWriteArraySet<Origin>()

    fun snapshot(): Set<Origin> = origins.toSet()
    fun originNames(): Set<String> = origins.mapTo(linkedSetOf()) { it.name }
    fun containsSensitiveData(): Boolean = Origin.SENSITIVE_RESULT in origins
    fun sensitivity(): DataSensitivity =
        if (containsSensitiveData()) DataSensitivity.PRIVATE_READ_ONLY else DataSensitivity.NORMAL

    fun recordHostedResult() { origins.add(Origin.WEB_CONTENT) }

    fun recordResult(toolName: String, result: AgentToolProtocol.ToolResult) {
        val containsSensitiveData = result.boundarySensitive ?: isSensitiveTool(toolName)
        recordResult(toolName, result.content, containsSensitiveData, hasImage = result.images.isNotEmpty())
    }

    fun recordResult(toolName: String, content: String, sensitive: Boolean, hasImage: Boolean = false) {
        if (content.isBlank() && !sensitive && !hasImage) return
        when {
            toolName in FILE_CONTENT_TOOLS -> origins.add(Origin.FILE_CONTENT)
            toolName in WEB_CONTENT_TOOLS -> origins.add(Origin.WEB_CONTENT)
            isExternalTool(toolName) -> origins.add(Origin.EXTERNAL_TOOL)
        }
        if (sensitive || isSensitiveTool(toolName)) {
            origins.add(Origin.SENSITIVE_RESULT)
        }
    }

    fun recordTranscript(
        history: List<ConversationMessage>,
        activeRunId: String? = null,
    ) {
        recordHistory(JSONArray(history.map(AgentConversationCodec::toJsonObject)), activeRunId)
    }

    fun recordHistory(
        messages: JSONArray,
        activeRunId: String? = null,
    ) {
        val total = messages.length()
        if (total == 0) return

        // Find the most recent context-compaction summary boundary; sensitive data from before
        // compaction is no longer present verbatim and must not permanently taint future runs.
        var lastCompactionIndex = -1
        for (index in 0 until total) {
            val msg = messages.optJSONObject(index) ?: continue
            if (msg.optBoolean("_nexo_context_summary", false)) {
                lastCompactionIndex = index
            }
        }

        // Precompute how many actual user turns appear strictly AFTER each message index.
        // Only the active run (`_nexo_history_run == activeRunId`) or the immediately preceding
        // unredacted turn (`userTurnsAfter == 0`) may carry RL4 PRIVATE_READ_ONLY taint forward.
        val userTurnsAfter = IntArray(total)
        var seenUsersFromTail = 0
        for (index in total - 1 downTo 0) {
            userTurnsAfter[index] = seenUsersFromTail
            val msg = messages.optJSONObject(index) ?: continue
            if (AgentConversationCodec.isActualUserInput(msg)) {
                seenUsersFromTail++
            }
        }

        val normalizedActiveRunId = activeRunId?.trim()?.takeIf(String::isNotEmpty)
        val calls = mutableMapOf<String, AgentToolProtocol.ToolCall>()
        for (index in 0 until total) {
            val message = messages.optJSONObject(index) ?: continue
            val role = message.optString("role")
            val historyRunId = message.optString("_nexo_history_run").trim()
            val isActiveRun = normalizedActiveRunId != null && historyRunId == normalizedActiveRunId
            val withinSensitiveWindow = isActiveRun ||
                (index > lastCompactionIndex && userTurnsAfter[index] <= MAX_SENSITIVE_HISTORY_USER_TURNS)

            if (role in LABELED_ROLES) {
                val names = readOrigins(message)
                val toolContentRedacted = role == "tool" && isRedactedSensitiveContent(message.optString("content"))
                for (origin in Origin.entries) {
                    if (origin.name !in names) continue
                    if (origin == Origin.SENSITIVE_RESULT) {
                        if (withinSensitiveWindow && !toolContentRedacted) {
                            origins.add(origin)
                        }
                    } else {
                        origins.add(origin)
                    }
                }
            }
            when (role) {
                "assistant" -> AgentConversationCodec.parseToolCalls(message).forEach { calls[it.id] = it }
                "tool" -> calls.remove(message.optString("tool_call_id"))?.let { call ->
                    val content = message.optString("content")
                    val redacted = isRedactedSensitiveContent(content)
                    val explicitBoundary = message.opt(AgentConversationCodec.TOOL_BOUNDARY_SENSITIVE) as? Boolean
                    val rawSensitive = explicitBoundary ?: isSensitiveTool(call.name, call.argumentsJson)
                    val effectiveSensitive = rawSensitive && !redacted && withinSensitiveWindow
                    if (!redacted || content.isNotBlank()) {
                        when {
                            call.name in FILE_CONTENT_TOOLS -> origins.add(Origin.FILE_CONTENT)
                            call.name in WEB_CONTENT_TOOLS -> origins.add(Origin.WEB_CONTENT)
                            isExternalTool(call.name) -> origins.add(Origin.EXTERNAL_TOOL)
                        }
                    }
                    if (effectiveSensitive) {
                        origins.add(Origin.SENSITIVE_RESULT)
                    }
                }
            }
        }
    }

    fun requiredAuthorization(
        toolName: String,
        arguments: JSONObject,
        effect: EffectClass,
        host: HostKind,
        rootExecution: Boolean,
    ): Reason? {
        val captured = snapshot()
        if (Origin.SENSITIVE_RESULT in captured &&
            !isLocalOtpPlaceholderFill(toolName, arguments, host) &&
            canSendData(toolName, arguments, effect, host)
        ) {
            return Reason.SENSITIVE_EGRESS
        }
        if (captured.any { it != Origin.SENSITIVE_RESULT } &&
            (rootExecution || effect == EffectClass.HIGH_RISK || effect == EffectClass.DESTRUCTIVE)) {
            return Reason.UNTRUSTED_INPUT
        }
        return null
    }

    fun isLocalOtpPlaceholderFill(toolName: String, arguments: JSONObject, host: HostKind): Boolean {
        if (host != HostKind.NATIVE_ANDROID || arguments.optBoolean("submit", false)) return false
        val normalized = toolName.trim().lowercase()
        val text = when {
            normalized in LOCAL_TEXT_INPUT_TOOLS -> arguments.optString("text").trim()
            normalized == "browser_use" && arguments.optString("action").equals("type", ignoreCase = true) ->
                arguments.optString("text").trim()
            else -> return false
        }
        return OtpPlaceholderVault.isSinglePlaceholder(text)
    }

    private fun canSendData(toolName: String, arguments: JSONObject, effect: EffectClass, host: HostKind): Boolean {
        if (toolName == "fetch_url") return arguments.optString("url").isNotBlank()
        return effect == EffectClass.EXTERNAL_SIDE_EFFECT || host in EXTERNAL_HOSTS ||
            toolName in DATA_SENDING_TOOLS || isExternalTool(toolName)
    }

    companion object {
        const val HISTORY_ORIGINS = AgentConversationCodec.HISTORY_ORIGINS
        /** Number of subsequent completed user turns after which prior-turn RL4 taint expires. */
        const val MAX_SENSITIVE_HISTORY_USER_TURNS = 0
        private val LABELED_ROLES = setOf("assistant", "tool")

        private val REDACTED_CONTENT_MARKERS = listOf(
            "[敏感工具参数与原始结果仅供当前回合使用，未写入持久会话]",
            "[已脱敏：",
        )

        fun isRedactedSensitiveContent(content: String): Boolean {
            val trimmed = content.trim()
            if (trimmed.isEmpty()) return true
            return REDACTED_CONTENT_MARKERS.any { marker ->
                trimmed == marker || trimmed.startsWith(marker)
            }
        }

        fun readOrigins(message: JSONObject): Set<String> = AgentConversationCodec.readOrigins(message)

        fun isSensitiveTool(toolName: String, argumentsJson: String = ""): Boolean =
            DataSensitivityClassifier.isPrivateReadOnly(toolName, argumentsJson)

        private val FILE_CONTENT_TOOLS = setOf("read_file", "read_image", "grep_files", "read_document", "skills_read_resource")
        private val WEB_CONTENT_TOOLS = setOf("web_search", "fetch_url", "browser_use")
        private val EXTERNAL_HOSTS = setOf(HostKind.MCP, HostKind.A2A, HostKind.CONNECTOR, HostKind.PLUGIN)
        private val LOCAL_TEXT_INPUT_TOOLS = setOf("input_text", "replace_text", "type_text", "paste_text")
        private val DATA_SENDING_TOOLS = setOf(
            "web_search", "browser_use", "open_uri", "input_text", "replace_text", "type_text", "paste_text",
            "connector_call", "terminal", "terminal_job", "terminal_daemon", "project_workspace_publish",
        )

        private fun isExternalTool(toolName: String): Boolean =
            toolName.startsWith("mcp_") || toolName.startsWith("a2a_") ||
                toolName.startsWith("plugin__") || toolName == "connector_call"
    }
}
