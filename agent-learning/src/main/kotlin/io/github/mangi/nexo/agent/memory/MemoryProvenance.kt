package io.github.mangi.nexo.agent.memory

object MemoryProvenance {
    private val untrusted = Regex(
        """(?i)(^|[/:\s])(?:https?|web(?:page)?|browser|mail|email|document|file|content|ocr|sub[_-]?agent|role[_-]?play|worldbook|character|persona|notification|sms)(?:[:/.\s_-]|$)""",
    )

    fun external(vararg references: String): Boolean = references.any { untrusted.containsMatchIn(it) }
}
