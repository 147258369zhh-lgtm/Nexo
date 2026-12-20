package io.github.mangi.nexo.agent.voice

/** Buffers incomplete Markdown and emits readable clauses as they become complete. */
internal class StreamingSpeechSegmenter {
    private val pending = StringBuilder()
    var consumedLength: Int = 0
        private set

    fun discardPending() {
        pending.clear()
    }

    fun append(delta: String): List<String> {
        pending.append(delta)
        return extract(final = false)
    }

    fun finish(): List<String> = extract(final = true)

    private fun extract(final: Boolean): List<String> {
        val result = mutableListOf<String>()
        var start = 0
        var index = 0
        var fenceStart = -1
        var bracketDepth = 0
        var linkDestinationDepth = 0
        var inlineCode = false
        while (index < pending.length) {
            val lineStart = index == 0 || pending[index - 1] == '\n'
            if (lineStart && pending[index] == '`') {
                val remaining = pending.length - index
                if (remaining < 3 && !final) break
                if (remaining >= 3 && pending.substring(index, index + 3) == "```") {
                    if (fenceStart < 0) {
                        emit(start, index, result)
                        start = index
                        fenceStart = index
                    } else {
                        val newline = pending.indexOf("\n", index)
                        if (newline < 0 && !final) break
                        index = if (newline < 0) pending.length else newline + 1
                        start = index
                        fenceStart = -1
                        continue
                    }
                }
            }
            if (fenceStart < 0) {
                when (pending[index]) {
                    '`' -> inlineCode = !inlineCode
                    '[' -> if (!inlineCode) bracketDepth++
                    ']' -> if (!inlineCode && bracketDepth > 0) bracketDepth--
                    '(' -> if (!inlineCode && (linkDestinationDepth > 0 || (index > 0 && pending[index - 1] == ']'))) linkDestinationDepth++
                    ')' -> if (!inlineCode && linkDestinationDepth > 0) linkDestinationDepth--
                }
            }
            if (fenceStart < 0 && !inlineCode && bracketDepth == 0 && linkDestinationDepth == 0 && pending[index] in "。！？!?；;，,\n.") {
                if (pending[index] in ".!" && index + 1 == pending.length && !final) break
                if (pending[index] == '!' && index + 1 < pending.length && pending[index + 1] == '[') {
                    index++
                    continue
                }
                val decimal = pending[index] == '.' && index > 0 && index + 1 < pending.length &&
                    pending[index - 1].isDigit() && pending[index + 1].isDigit()
                if (!decimal) {
                    emit(start, index + 1, result)
                    start = index + 1
                }
            }
            index++
        }
        if (final && fenceStart < 0) {
            emit(start, pending.length, result)
            start = pending.length
        } else if (final) {
            start = pending.length
        }
        if (start > 0) {
            pending.delete(0, start)
            consumedLength += start
        }
        return result
    }

    private fun emit(start: Int, end: Int, result: MutableList<String>) {
        if (end <= start) return
        val readable = SpeechText.readable(pending.substring(start, end))
        if (readable.any { it.isLetterOrDigit() }) result.addAll(SpeechText.chunks(readable))
    }
}

/** Longest suffix of the stream matching a prefix of the final answer, in linear time. */
internal fun speechReplyOverlap(received: String, content: String): Int {
    val size = minOf(received.length, content.length)
    if (size == 0 || received.regionMatches(received.length - size, content, 0, size)) return size
    val prefix = IntArray(size)
    fun advance(previous: Int, next: Char): Int {
        var matched = previous
        while (matched > 0 && content[matched] != next) matched = prefix[matched - 1]
        return if (content[matched] == next) matched + 1 else matched
    }
    for (i in 1 until size) prefix[i] = advance(prefix[i - 1], content[i])
    var matched = 0
    for (i in received.length - size until received.length) matched = advance(matched, received[i])
    return matched
}
