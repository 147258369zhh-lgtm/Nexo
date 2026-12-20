package io.github.mangi.nexo.agent.workflow

enum class NotebookHomeAiAction(val label: String, val instruction: String) {
    FIND("查找笔记", "根据用户描述找出相关笔记，说明匹配的事实。每个结论标注 [1] 形式的来源编号；不相关或没有依据时明确说明。"),
    SUMMARY("整理与总结", "按主题整理所选笔记，提炼事实、想法和未决问题。不得补充来源没有的事实，每个要点标注 [1] 形式的来源编号。"),
    TODOS("提取待办", "仅提取资料明确提出的行动项，每项以 - [ ] 开头并标注 [1] 形式的来源编号。不编造日期、负责人和承诺；没有明确待办则说明。"),
}
data class NotebookAiSource(val id: String, val title: String)
data class NotebookAiResult(val content: String, val sources: List<NotebookAiSource>)

fun notebookSearchTerms(question: String): List<String> {
    val clean = question.trim().take(300).lowercase()
    val words = Regex("[\\p{IsHan}]+|[\\p{L}\\p{N}]+").findAll(clean).map { it.value }.filter { it.length > 1 }.toList()
    val ignored = setOf("帮我", "给我", "找找", "有没有", "关于", "有关", "内容", "笔记", "记录", "的笔", "的记",
        "请问", "请找", "搜索", "查找", "一下", "find", "notes", "note", "about", "the", "and", "that", "from")
    val fragments = words.flatMap { word -> if (word.any { it.code in 0x4e00..0x9fff }) word.windowed(2) else emptyList() }
    return (listOf(clean) + words + fragments).filter { it.length in 2..80 && it !in ignored }.distinct().take(12)
}

fun notebookAiInput(entries: List<NotepadEntry>, question: String, searchTerms: List<String>): String = buildString {
    val attachmentLink = Regex("!?\\[[^]]*]\\(notepad:[^)]+\\)")
    val noteLink = Regex("\\[([^]]*)]\\(notepad-note:[^)]+\\)")
    fun clean(text: String) = text.replace(attachmentLink, "〔附件〕").replace(noteLink, "$1")
    entries.forEachIndexed { index, entry ->
        appendLine("[${index + 1}] ${clean(entry.displayTitle())}")
        val text = clean(entry.text)
        val excerpts = buildString {
            append(text)
            entry.transcripts.filterKeys { it in entry.attachments && it !in entry.transcriptsInText }
                .values.forEach { appendLine(); append("已有转写："); append(it) }
        }
        if (searchTerms.isEmpty()) {
            appendLine(excerpts)
        } else {
            val offset = searchTerms.firstNotNullOfOrNull { term ->
                excerpts.indexOf(term, ignoreCase = true).takeIf { it >= 0 }
            } ?: 0
            val start = (offset - 300).coerceAtLeast(0)
            val end = (start + 2400).coerceAtMost(excerpts.length)
            appendLine((if (start > 0) "…" else "") + excerpts.substring(start, end) + if (end < excerpts.length) "…" else "")
        }
        appendLine()
        require(length <= 60_000) { "所选内容过长，请减少笔记数量后重试" }
    }
    if (question.isNotBlank()) appendLine("用户描述：${question.take(2000)}")
}
