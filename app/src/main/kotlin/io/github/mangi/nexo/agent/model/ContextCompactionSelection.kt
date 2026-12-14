package io.github.mangi.nexo.agent.model

import org.json.JSONArray

/**
 * Validates a user-selected compaction range before the model is called. The range is half-open
 * and indexes the provider history (system messages are excluded by the caller).
 */
internal object ContextCompactionSelection {
    data class Range(val start: Int, val endExclusive: Int)

    fun resolve(messages: JSONArray, systemCount: Int, requested: IntRange?): Range {
        require(systemCount in 0..messages.length()) { "COMPACTION_SYSTEM_RANGE_INVALID" }
        val first = systemCount
        val last = messages.length()
        if (requested == null) return Range(first, last)
        require(requested.first >= first && requested.last < last) { "COMPACTION_RANGE_INVALID" }
        val end = requested.last + 1
        require(end - requested.first >= 2) { "COMPACTION_RANGE_TOO_SMALL" }
        val history = (0 until messages.length()).map { messages.getJSONObject(it) }
        require(AgentContextCompactor.canSplit(history, requested.first)) { "COMPACTION_RANGE_START_UNSAFE" }
        require(AgentContextCompactor.canSplit(history, end)) { "COMPACTION_RANGE_END_UNSAFE" }
        val selected = history.subList(requested.first, end)
        require(selected.none { it.optString("role") == "user" && it.optBoolean("_nexo_observation") }) {
            "COMPACTION_RANGE_OBSERVATION"
        }
        return Range(requested.first, end)
    }

    /**
     * 面向 UI 手动框选的容错边界解析：先按严格规则尝试，若起止点落在工具调用组中间、
     * 瞬时观察消息或末尾未回复用户消息上，自动吸附到最近的安全原子边界再验证。
     */
    fun resolveSnapped(messages: JSONArray, systemCount: Int, requested: IntRange?): Range {
        runCatching { return resolve(messages, systemCount, requested) }
        require(systemCount in 0..messages.length()) { "COMPACTION_SYSTEM_RANGE_INVALID" }
        val first = systemCount
        val last = messages.length()
        if (requested == null) return Range(first, last)
        require(first < last) { "COMPACTION_RANGE_INVALID" }
        val history = (0 until last).map { messages.getJSONObject(it) }
        var start = requested.first.coerceIn(first, last - 1)
        var end = (requested.last + 1).coerceIn(start + 1, last)

        // 避开首尾瞬时观察消息
        while (start < end && isObservation(history[start])) start++
        while (end > start && isObservation(history[end - 1])) end--

        // 将起点吸附到最近的安全切分边界（优先向左包含工具组的发起消息，否则向右跳过孤立 tool）
        if (!AgentContextCompactor.canSplit(history, start)) {
            val back = (start - 1 downTo first).firstOrNull {
                AgentContextCompactor.canSplit(history, it) && !isObservation(history[it])
            }
            val forward = (start + 1 until end).firstOrNull {
                AgentContextCompactor.canSplit(history, it) && !isObservation(history[it])
            }
            start = back ?: forward ?: start
        }

        // 将终点吸附到最近的安全切分边界（优先向右闭合工具组，否则向左退出未执行用户轮）
        if (!AgentContextCompactor.canSplit(history, end)) {
            val forward = (end + 1..last).firstOrNull { candidate ->
                AgentContextCompactor.canSplit(history, candidate) &&
                    history.subList(start, candidate).none(::isObservation)
            }
            val back = (end - 1 downTo start + 1).firstOrNull { candidate ->
                AgentContextCompactor.canSplit(history, candidate) &&
                    history.subList(start, candidate).none(::isObservation)
            }
            end = forward ?: back ?: end
        }

        require(end - start >= 2) { "COMPACTION_RANGE_TOO_SMALL" }
        require(AgentContextCompactor.canSplit(history, start)) { "COMPACTION_RANGE_START_UNSAFE" }
        require(AgentContextCompactor.canSplit(history, end)) { "COMPACTION_RANGE_END_UNSAFE" }
        require(history.subList(start, end).none(::isObservation)) { "COMPACTION_RANGE_OBSERVATION" }
        return Range(start, end)
    }

    private fun isObservation(message: org.json.JSONObject): Boolean =
        message.optString("role") == "user" && message.optBoolean("_nexo_observation")
}
