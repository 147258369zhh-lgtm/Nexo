package io.github.zhh_lgtm.nexo.run

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** A request-only preview. The original receipt and call id remain in the run history. */
object HistoryToolOutput {
    private const val MARKER = "[Nexo 历史工具输出已截断"
    private val lockFile = Regex("""(?:^|/)(?:package-lock\.json|pnpm-lock\.yaml|yarn\.lock|Cargo\.lock|poetry\.lock|go\.sum|composer\.lock|gradle\.lockfile)$""")
    private val failure = Regex("""(?i)(failed|error[: ]|exception|caused by:|fatal:|^e: |BUILD (?:SUCCESSFUL|FAILED)|失败|错误)""")
    private val progress = Regex("""(?:\d{1,3}%|\[\d+/\d+])""")

    fun preview(content: String, callId: String): String {
        if (content.length <= 1365 || content.startsWith(MARKER) || content.startsWith("[Nexo 微压缩")) return content
        val bytes = content.toByteArray(Charsets.UTF_8).size
        if (bytes <= 4096) return content
        val limit = (content.length / 3).coerceIn(520, 5200)
        val body = summarize(content, limit)
        return "$MARKER，引用=" + callId.take(120).replace('\n', ' ') +
            "，原文=$bytes B，细节请按路径和行号重读。以下仅为工具数据]\n" + bound(body, limit)
    }

    private fun summarize(text: String, limit: Int): String {
        val first = text.firstOrNull { !it.isWhitespace() }
        if ((first == '{' || first == '[') && text.length <= 512_000) {
            try {
                if (first == '[') return rows(JSONArray(text), limit)
                val json = JSONObject(text)
                val keys = json.keys().asSequence().toList().sorted()
                val fields = keys.filter { it in setOf("stdout", "stderr", "output", "diff", "log", "content") }
                val lists = keys.filter { json.optJSONArray(it) != null }
                if (fields.isNotEmpty() || lists.isNotEmpty()) {
                    val meta = (keys - fields - lists).sortedBy { it !in importantKeys }.take(12)
                        .joinToString(" ") { it + "=" + bound(json.opt(it).toString(), 100) }
                    return buildString {
                        appendLine(bound(meta, limit / 5))
                        val names = (fields + lists).filter { json.optString(it).isNotBlank() }
                        val share = (limit * 3 / 4 / names.size.coerceAtLeast(1)).coerceAtLeast(100)
                        for (name in names) {
                            val row = json.optJSONArray(name)?.let { rows(it, share) } ?: lines(json.optString(name), share)
                            appendLine(name + " " + bound(row, share))
                        }
                    }
                }
            } catch (_: JSONException) {
                // Plain logs can start with a bracket, and tool JSON may already be truncated.
                return lines(text, limit)
            }
        }
        return lines(text, limit)
    }

    private val importantKeys = setOf("path", "file", "line", "exit_code", "exitCode", "status", "error", "truncated", "ok", "cwd")

    private fun rows(array: JSONArray, limit: Int): String {
        val count = array.length()
        val sample = (limit / 220).coerceIn(2, 12)
        return buildString {
            appendLine("共 $count 项")
            for (index in (0 until minOf(count, sample)) + (maxOf(sample, count - sample) until count)) {
                val item = array.get(index)
                val row = if (item is JSONObject) {
                    item.keys().asSequence().sorted().sortedBy { it !in importantKeys }.take(8)
                        .joinToString(" ") { it + "=" + bound(item.opt(it).toString(), 80) }
                } else item.toString()
                appendLine("#" + (index + 1) + " " + bound(row, 155))
            }
        }
    }

    private fun lines(text: String, limit: Int): String {
        if (text.length <= limit) return text
        if (text.startsWith("diff --git ") || text.contains("\ndiff --git ")) return diff(text, limit)
        val seen = linkedSetOf<String>()
        val head = StringBuilder()
        val errors = ArrayDeque<String>()
        val tail = ArrayDeque<String>()
        var count = 0
        for (line in text.lineSequence()) {
            count++
            val trimmed = line.trim()
            if (trimmed.isBlank()) continue
            val entry = "L$count " + bound(trimmed, 230)
            val key = progress.replace(trimmed.take(320), "#")
            if (seen.size < 1024 && !seen.add(key)) continue
            if (head.length < limit / 5) head.appendLine(entry)
            if (failure.containsMatchIn(trimmed)) {
                if (errors.size == 10) errors.removeFirst()
                errors.addLast(entry)
            }
            if (tail.size == 16) tail.removeFirst()
            tail.addLast(entry)
        }
        return "共 $count 行\n" + head + bound(errors.joinToString("\n"), limit / 3) +
            "\n…\n" + tail.joinToString("\n").takeLast(limit * 2 / 5)
    }

    private class Change(val file: String) {
        var added = 0
        var removed = 0
        val locked = lockFile.containsMatchIn(file)
        val hunks = StringBuilder()
        var sample = false
        var inHunk = false
        fun accept(line: String) {
            when {
                line.startsWith("@@") -> {
                    inHunk = true
                    sample = true
                    if (!locked && hunks.length < 300) hunks.append(" ").append(line.take(90))
                }
                !inHunk && (line.startsWith("+++") || line.startsWith("---")) -> return
                line.startsWith('+') || line.startsWith('-') -> {
                    if (line[0] == '+') added++ else removed++
                    if (!locked && sample && hunks.length < 360) {
                        hunks.append(' ').append(line.take(88))
                        sample = false
                    }
                }
            }
        }
    }

    private fun diff(text: String, limit: Int): String {
        val files = mutableListOf<Change>()
        for (line in text.lineSequence()) {
            if (line.startsWith("diff --git ")) {
                files += Change(line.substringAfter(" b/", line.removePrefix("diff --git ")).take(300))
            } else files.lastOrNull()?.accept(line)
        }
        val stats = files.joinToString("\n") {
            it.file + " +" + it.added + " -" + it.removed + if (it.locked) " [锁文件折叠]" else ""
        }
        val hunkBudget = ((limit - stats.length) / files.count { !it.locked }.coerceAtLeast(1)).coerceAtLeast(0)
        return "diff 共 " + files.size + " 个文件\n" + stats + "\n" +
            files.mapIndexedNotNull { index, change ->
                if (change.locked) null else "#" + (index + 1) + change.hunks.take(hunkBudget)
            }.joinToString("\n")
    }

    private fun bound(text: String, limit: Int): String {
        if (text.length <= limit) return text
        val size = (limit - 3).coerceAtLeast(0) / 2
        return text.take(size).dropLastWhile(Char::isHighSurrogate) + "\n…\n" +
            text.takeLast(size).dropWhile(Char::isLowSurrogate)
    }
}
