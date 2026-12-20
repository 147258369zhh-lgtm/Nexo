package io.github.zhh_lgtm.nexo.voice

/** Scan only the current turn. A stopped answer cannot resume narration. */
class ChatAutoReadPolicy<Row, Answer : Any>(
    private val userMessage: (Row) -> Boolean,
    private val interrupted: (Row) -> Boolean,
    private val answer: (Row) -> Answer?,
    private val id: (Answer) -> String,
    private val streaming: (Answer) -> Boolean,
    private val content: (Answer) -> String,
) {
    fun streamingId(messages: List<Row>): String? {
        for (i in messages.indices.reversed()) {
            val row = messages[i]
            if (userMessage(row)) return null
            val reply = answer(row) ?: continue
            if (streaming(reply)) return id(reply)
        }
        return null
    }

    fun completed(messages: List<Row>, watched: String): Answer? {
        var latest: Answer? = null
        for (i in messages.indices.reversed()) {
            val row = messages[i]
            if (userMessage(row) || interrupted(row)) return null
            val reply = answer(row) ?: continue
            if (latest == null) latest = reply
            if (id(reply) == watched) return latest.takeIf { !streaming(it) && content(it).isNotBlank() }
        }
        return null
    }
}
