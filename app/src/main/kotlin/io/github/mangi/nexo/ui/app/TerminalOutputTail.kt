package io.github.mangi.nexo.ui.app

/** Retain the newest output, even for an unbroken line or a split surrogate pair. */
internal fun terminalOutputTail(text: String, limit: Int): String {
    if (text.length <= limit) return text
    val from = text.length - limit
    val newline = text.indexOf('\n', from)
    val start = when {
        newline in from until minOf(text.lastIndex, from + limit / 8) -> newline + 1
        text[from].isLowSurrogate() -> from + 1
        else -> from
    }
    return text.substring(start)
}
