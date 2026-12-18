package io.github.mangi.nexo.agent.model

import java.util.Locale
import org.json.JSONObject

/** 文件轨迹只保留操作结果与规模，不把路径、正文或搜索条件带入持久摘要。 */
object AgentModelFileResultFormatter {
    /** Check the totals on-device. Only the Boolean reaches the learning record. */
    fun balancedCsvSummary(json: JSONObject): Boolean {
        if (json.opt("ok") != true || json.optString("tool") != "read_file" || json.optString("mode") != "csv_summary") return false
        val rows = json.nonNegativeLong("rows") ?: return false
        val groups = json.optJSONObject("by_group") ?: return false
        if (groups.length() !in 1..512 || groups.length() > rows) return false
        fun amount(raw: Any?): java.math.BigDecimal? {
            val text = raw as? String ?: return null
            if (text.length !in 1..16000 || 'e' in text.lowercase()) return null
            return text.toBigDecimalOrNull()
        }
        val total = amount(json.opt("total")) ?: return false
        var sum = java.math.BigDecimal.ZERO
        for (key in groups.keys()) sum += amount(groups.opt(key)) ?: return false
        return sum.compareTo(total) == 0
    }

    fun summarize(toolName: String, json: JSONObject): String? = when (toolName) {
        "write_file" -> summarizeWrite(json)
        "deliver_file" -> json.nonNegativeLong("bytes")?.let { "已交付 ${formatBytes(it)}" }
        "read_file" -> summarizeRead(json)
        "stat_file" -> summarizeStat(json)
        "edit_file" -> json.nonNegativeLong("replacements")?.let { "已替换 $it 处" }
        "list_directory" -> json.optJSONArray("entries")?.let {
            withScope("已列出 ${it.length()} 个条目", json, "可继续读取")
        }
        "glob_files", "grep_files" -> json.optJSONArray("matches")?.let {
            val label = if (toolName == "glob_files") "找到 ${it.length()} 个文件" else "找到 ${it.length()} 处匹配"
            withScope(label, json, "可继续搜索")
        }
        else -> null
    }

    private fun summarizeWrite(json: JSONObject): String? {
        val bytes = json.nonNegativeLong("bytes_written") ?: return null
        val action = when (json.optString("mode")) {
            "append" -> "已追加"
            "overwrite" -> "已写入"
            else -> return null
        }
        return "$action ${formatBytes(bytes)}"
    }

    private fun summarizeRead(json: JSONObject): String? {
        if (json.optString("mode") == "csv_summary") {
            val rows = json.nonNegativeLong("rows") ?: return null
            val groups = json.optJSONObject("by_group") ?: return null
            return "已完成 CSV 整表求和 · ${rows} 条明细，${groups.length()} 个分类"
        }
        val bytes = json.nonNegativeLong("bytes_read") ?: return null
        if (json.opt("start_line_reached") == false) {
            return when (json.opt("truncated") as? Boolean) {
                true -> "尚未到达目标行 · 可继续读取"
                false -> "未到达目标行 · 已到文件末尾"
                null -> "尚未到达目标行"
            }
        }
        return withScope("已读 ${formatBytes(bytes)}", json, "可继续读取")
    }

    private fun summarizeStat(json: JSONObject): String? {
        val file = json.optJSONObject("file") ?: return null
        return when (file.optString("kind")) {
            "file" -> file.nonNegativeLong("size_bytes")?.let { "文件 · ${formatBytes(it)}" }
            "directory" -> "目录"
            "symlink" -> "符号链接"
            "other" -> "其他文件类型"
            else -> null
        }
    }

    private fun withScope(label: String, json: JSONObject, continuation: String): String =
        buildList {
            add(label)
            val hasMore = json.opt("truncated") == true || json.opt("has_more") == true
            if (hasMore) add(continuation)
            if (json.opt("partial") == true) add("扫描范围有限")
        }.joinToString(" · ")

    private fun JSONObject.nonNegativeLong(key: String): Long? =
        (opt(key) as? Number)?.toString()?.toLongOrNull()?.takeIf { it >= 0 }

    private fun formatBytes(bytes: Long): String {
        if (bytes < 1024) return "$bytes 字节"
        val units = listOf("KiB", "MiB", "GiB", "TiB", "PiB", "EiB")
        var size = bytes / 1024.0
        var unit = 0
        while (size >= 1024 && unit < units.lastIndex) {
            size /= 1024
            unit++
        }
        return "${String.format(Locale.ROOT, "%.1f", size).removeSuffix(".0")} ${units[unit]}"
    }
}

