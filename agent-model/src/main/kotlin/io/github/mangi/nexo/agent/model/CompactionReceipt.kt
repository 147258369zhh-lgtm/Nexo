package io.github.mangi.nexo.agent.model

import org.json.JSONArray

/** Keep a bounded, per-operation display copy. Never copy raw tool results into the timeline. */
object CompactionReceipt {
    private const val MAX_CHARS = 24_000

    fun describe(before: JSONArray, after: JSONArray, folded: Int, reason: String): String {
        fun summaries(messages: JSONArray) = (0 until messages.length()).mapNotNull { i ->
            val row = messages.optJSONObject(i) ?: return@mapNotNull null
            row.optString("content").takeIf { row.optBoolean("_nexo_context_summary") && it.isNotBlank() }
        }
        val previous = summaries(before).groupingBy { it }.eachCount().toMutableMap()
        val added = summaries(after).filter { text ->
            val count = previous[text] ?: 0
            if (count > 0) previous[text] = count - 1
            count == 0
        }
        val description = buildList {
            when (reason) {
                "MICRO_COMPACTED" -> add("本次微压缩折叠了 $folded 条较早的工具输出，保留开头、结尾和原始引用。没有调用摘要模型。")
                "DETERMINISTIC_FALLBACK" -> add("本次采用快速裁剪，保留近期对话和可恢复的历史线索。")
                else -> if (folded > 0) add("本次压缩同时缩短了 $folded 条较长的工具输出。")
            }
            addAll(added)
        }.joinToString("\n\n")
        return if (description.length <= MAX_CHARS) description else
            description.take(MAX_CHARS) + "\n\n摘要较长，仅展示前 $MAX_CHARS 字。"
    }
}
