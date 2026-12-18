package io.github.mangi.nexo.ui.markdown

/** Ignore TeX punctuation when deciding whether streaming Markdown needs a synthetic closing token.
 * The replacement is only used by projection heuristics; real source and offsets never change. */
fun maskMathForProjection(source: String): String {
    if ('$' !in source && "\\(" !in source && "\\[" !in source) return source
    var masked: StringBuilder? = null
    var fenceChar: Char? = null
    var fenceSize = 0
    var codeTicks = 0
    val links = MarkdownMathLinkState()
    var dollarSearchMissEnd = -1
    var firstNonWhitespace = -1
    var i = 0
    while (i < source.length) {
        if (i == 0 || source[i - 1] == '\n') {
            val end = source.indexOf('\n', i).let { if (it < 0) source.length else it }
            val line = source.substring(i, end)
            firstNonWhitespace = line.indexOfFirst { !it.isWhitespace() }.takeIf { it >= 0 }?.plus(i) ?: -1
            val trimmed = line.trimStart(' ')
            val marker = trimmed.firstOrNull()
            val count = trimmed.takeWhile { it == marker }.length
            if (line.length - trimmed.length <= 3 && (marker == '`' || marker == '~') && count >= 3) {
                if (fenceChar == null) { fenceChar = marker; fenceSize = count; codeTicks = 0; links.reset(); i = end; continue }
                if (fenceChar == marker && count >= fenceSize && trimmed.drop(count).isBlank()) {
                    fenceChar = null; i = end; continue
                }
            }
            if (fenceChar != null && i < end) { i = end; continue }
        }
        val char = source[i]
        if (links.inDestination) { i += links.advanceDestination(char); continue }
        if (char == '`') {
            var end = i + 1
            while (source.getOrNull(end) == '`') end++
            val run = end - i
            if (codeTicks == 0) codeTicks = run else if (codeTicks == run) codeTicks = 0
            i = end
            continue
        }
        if (codeTicks != 0) { i++; continue }
        if (char == '(' && links.enterDestination(i)) { i++; continue }
        links.observeLabel(char, i)
        val (open, close) = when {
            source.startsWith("$$", i) -> "$$" to "$$"
            char == '$' && source.getOrNull(i + 1)?.let { !it.isWhitespace() && it != '$' } == true -> "$" to "$"
            source.startsWith("\\(", i) -> "\\(" to "\\)"
            source.startsWith("\\[", i) && i == firstNonWhitespace -> "\\[" to "\\]"
            else -> { i += if (char == '\\') 2 else 1; continue }
        }
        var end = i + open.length
        var closed = false
        // A failed scan already covered the rest of this line. Successful scans advance past
        // their closer, so neither path revisits a long suffix for each currency amount.
        val startsLikePrice = open == "$" && source.getOrNull(i + 1)?.isDigit() == true
        if (open == "$" && end < dollarSearchMissEnd) end = dollarSearchMissEnd
        while (end < source.length) {
            // A price separated from a Markdown label must not take a dollar in its URL.
            if (startsLikePrice && source[end] == '[' && source[end - 1].isWhitespace()) break
            if (source[end] == '\n') {
                if (open == "$") break
                var next = end + 1
                while (next < source.length && source[next] != '\n' && source[next].isWhitespace()) next++
                if (source.getOrNull(next) == '\n') break
            }
            if (source.startsWith(close, end) && end > i + open.length &&
                (open != "$" || (!source[end - 1].isWhitespace() && source.getOrNull(end + 1)?.isDigit() != true))) {
                end += close.length
                closed = true
                break
            }
            end += if (source[end] == '\\' && end + 1 < source.length &&
                (open != "$" || source[end + 1] != '\n')) 2 else 1
        }
        if (open == "$" && !closed) dollarSearchMissEnd = end
        // Avoid treating ordinary prices as an unfinished formula in a Markdown table or link.
        if (startsLikePrice && !closed) { i++; continue }
        val copy = masked ?: StringBuilder(source).also { masked = it }
        for (offset in i until end) if (!source[offset].isWhitespace()) copy.setCharAt(offset, 'x')
        i = end
    }
    return masked?.toString() ?: source
}
