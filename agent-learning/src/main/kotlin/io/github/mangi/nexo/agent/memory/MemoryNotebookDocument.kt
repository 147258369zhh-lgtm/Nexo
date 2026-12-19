package io.github.mangi.nexo.agent.memory

import io.github.zhh_lgtm.nexo.memory.MemoryRetrievalEntry

/** Each section carries its immutable row ID, so an edited document cannot overwrite a concurrent revision. */
object MemoryNotebookDocument {
    private val marker = Regex("(?m)^<!-- nexo:([a-zA-Z0-9-]+) -->[ \\t]*$")
    private val headingSplit = Regex("(?m)(?=^##\\s+)")

    data class Change<E>(val entry: E, val topic: String, val body: String)
    data class Addition<E>(val anchor: E, val topic: String, val body: String)
    data class EditPlan<E>(val changes: List<Change<E>>, val additions: List<Addition<E>>)

    fun render(entries: List<MemoryRetrievalEntry>): String = entries.joinToString("\n\n") {
        "<!-- nexo:${it.id} -->\n## ${it.topic.replace('\n', ' ')}\n\n${it.content}"
    }

    fun importSections(text: String): List<Pair<String, String>>? {
        val content = text.replace("\r\n", "\n").removePrefix("\uFEFF")
        val marks = marker.findAll(content).toList()
        if (marks.isEmpty() || content.substring(0, marks.first().range.first).isNotBlank()) return null
        val result = mutableListOf<Pair<String, String>>()
        for ((index, mark) in marks.withIndex()) {
            val rawBlock = content.substring(mark.range.last + 1, marks.getOrNull(index + 1)?.range?.first ?: content.length).trim()
            val subBlocks = splitHeadingBlocks(rawBlock) ?: return null
            result += subBlocks
        }
        return result
    }

    fun <E : MemoryRetrievalEntry> editPlan(text: String, original: List<E>): EditPlan<E>? {
        val content = text.replace("\r\n", "\n")
        if (original.isEmpty()) return if (content.isBlank()) EditPlan(emptyList(), emptyList()) else null
        val marks = marker.findAll(content).toList()
        val sources = original.associateBy { it.id }
        if (sources.size != original.size || marks.size != sources.size || marks.map { it.groupValues[1] }.toSet() != sources.keys ||
            content.substring(0, marks.first().range.first).isNotBlank()
        ) {
            return null
        }
        val changes = mutableListOf<Change<E>>()
        val additions = mutableListOf<Addition<E>>()
        for ((index, mark) in marks.withIndex()) {
            val entry = sources.getValue(mark.groupValues[1])
            val rawBlock = content.substring(mark.range.last + 1, marks.getOrNull(index + 1)?.range?.first ?: content.length).trim()
            val subBlocks = splitHeadingBlocks(rawBlock) ?: return null
            val (firstTopic, firstBody) = subBlocks.first()
            if (firstTopic != entry.topic.replace('\n', ' ') || firstBody != entry.content.trim()) {
                changes += Change(entry, firstTopic, firstBody)
            }
            for (extra in subBlocks.drop(1)) {
                additions += Addition(entry, extra.first, extra.second)
            }
        }
        return EditPlan(changes, additions)
    }

    private fun splitHeadingBlocks(rawBlock: String): List<Pair<String, String>>? {
        val parts = rawBlock.split(headingSplit).map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.isEmpty()) return null
        val parsed = mutableListOf<Pair<String, String>>()
        for (part in parts) {
            val heading = part.lineSequence().firstOrNull()?.takeIf { it.startsWith("## ") } ?: return null
            val topic = heading.removePrefix("## ").trim()
            val body = part.substringAfter('\n', "").trim()
            if (topic.isEmpty() || body.isEmpty()) return null
            parsed += topic to body
        }
        return parsed
    }
}
