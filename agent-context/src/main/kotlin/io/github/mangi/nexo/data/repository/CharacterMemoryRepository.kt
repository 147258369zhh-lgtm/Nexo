package io.github.mangi.nexo.data.repository

import io.github.zhh_lgtm.nexo.memory.MemoryLayer

object CharacterMemoryRepository : CharacterMemoryStore() {
    const val DEFAULT_MEMORY_TEMPLATE = "# 核心记忆\n"

    /**
     * 规范化角色记忆文本用于 prompt 注入：
     * 用户在剧情记忆页面手写无 `# 核心记忆` 标题的纯文本笔记时，自动归入 `# 核心记忆`，避免静默零注入。
     */
    fun normalizeForInjection(content: String): String {
        val trimmed = content.trim()
        if (trimmed.isEmpty()) return ""
        val lines = content.lines()
        val hasCoreHeading = lines.any { it.trim() == "# ${MemoryLayer.CORE.heading}" }
        if (hasCoreHeading) return content
        val firstRecognizedLayerIndex = lines.indexOfFirst { line ->
            val heading = line.trim().removePrefix("# ").trim()
            line.trim().startsWith("# ") && MemoryLayer.entries.any { it.heading.equals(heading, ignoreCase = true) }
        }
        if (firstRecognizedLayerIndex < 0) {
            return "# ${MemoryLayer.CORE.heading}\n$trimmed"
        }
        val preamble = lines.subList(0, firstRecognizedLayerIndex).joinToString("\n").trim()
        if (preamble.isEmpty()) return content
        val rest = lines.subList(firstRecognizedLayerIndex, lines.size).joinToString("\n").trimStart()
        return "# ${MemoryLayer.CORE.heading}\n$preamble\n\n$rest"
    }
}
