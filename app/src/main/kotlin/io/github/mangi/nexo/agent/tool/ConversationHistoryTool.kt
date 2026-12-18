package io.github.mangi.nexo.agent.tool

import io.github.mangi.nexo.agent.model.AgentConversationCodec
import io.github.mangi.nexo.agent.model.ConversationMessage
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.model.ChatHistoryPrivacy
import io.github.mangi.nexo.agent.model.AgentConversationToolCatalog
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

/** loader 由 Runtime 绑定当前会话；分页只限制返回内容，不修改持久历史。 */
internal class ConversationHistoryTool(
    private val allowPrivateHistory: () -> Boolean = { false },
    private val onPrivateRead: () -> Unit = {},
    private val loader: suspend () -> List<ConversationMessage>,
) : AgentToolProtocol.ToolExecutor {
    private val readMutex = Mutex()
    private var readSnapshot: List<ConversationMessage>? = null
    private var snapshotAllowsPrivate = false

    companion object {
        fun forRun(runId: String, controller: AgentRunController, loader: suspend () -> List<ConversationMessage>) =
            ConversationHistoryTool(allowPrivateHistory = {
                val invocation = RuntimeInvocationScope.toolInvocation
                invocation?.embeddedModel == true && invocation.toolName == AgentConversationToolCatalog.READ_HISTORY &&
                    (invocation.operationId == runId || controller.isOnDeviceOnly)
            }, onPrivateRead = controller::requireOnDeviceProcessing, loader = loader)
    }

    override suspend fun execute(toolCall: AgentToolProtocol.ToolCall): AgentToolProtocol.ToolResult = readMutex.withLock {
        val args = JSONObject(toolCall.argumentsJson)
        val query = args.optString("query")
        require(query.length <= 500)
        var index = args.optInt("message_index", 0)
        var offset = args.optInt("offset", 0)
        var remaining = args.optInt("max_chars", 8000)
        require(index >= 0 && offset >= 0 && remaining in 256..8000)
        // 续读固定同一份历史，不能追着本工具新产生的日志无限读取。
        val allowPrivate = allowPrivateHistory()
        if (readSnapshot == null || snapshotAllowsPrivate != allowPrivate || (index == 0 && offset == 0)) {
            val original = loader()
            val publicHistory = ChatHistoryPrivacy.cloudHistory(original)
            readSnapshot = if (allowPrivate && original.size != publicHistory.size) {
                onPrivateRead()
                original
            } else publicHistory
            snapshotAllowsPrivate = allowPrivate
        }
        val history = checkNotNull(readSnapshot)
        require(index <= history.size)
        val entries = JSONArray()
        while (index < history.size && remaining > 0 && entries.length() < 20) {
            val message = history[index]
            val text = AgentConversationCodec.toJsonObject(message).toString()
            if (query.isNotBlank() && !text.contains(query, ignoreCase = true)) {
                index++
                offset = 0
                continue
            }
            require(offset <= text.length)
            var end = minOf(text.length, offset + remaining)
            if (end < text.length && end > offset && text[end - 1].isHighSurrogate()) end--
            if (end == offset && offset < text.length) break
            entries.put(JSONObject().put("message_index", index).put("offset", offset)
                .put("text", text.substring(offset, end)).put("complete", end == text.length))
            remaining -= end - offset
            if (end < text.length) {
                offset = end
                break
            }
            index++
            offset = 0
        }
        return@withLock AgentToolProtocol.ToolResult(JSONObject()
            .put("ok", true).put("total_messages", history.size).put("entries", entries)
            .put("has_more", index < history.size)
            .put("next_message_index", index).put("next_offset", offset).toString())
    }
}
