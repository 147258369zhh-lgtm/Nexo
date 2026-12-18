package io.github.mangi.nexo.ui.markdown

/**
 * 模型常用 LaTeX 的 `\(...\)` 与 `\[...\]` 写公式，GFM 不认识它们，反斜杠会被当作转义吃掉，
 * 公式里的 `_`、`\{` 也会被改写。解析前把成对的定界符等长替换为 GFM 已支持的 `$$`：
 * 源码偏移不变，块缓存、reveal key 和流式快照都不受影响。
 *
 * 只替换能确认的公式：跳过代码块与行内代码，不跨空行；`\[...\]` 必须独占一行，
 * 以免把 Markdown 转义的方括号（如 `arr\[0\]`）误判为公式。未闭合的定界符保持原文。
 */
object TexMathDelimiters {
    fun normalize(source: String): String {
        if ("\\(" !in source && "\\[" !in source) return source
        val output = StringBuilder(source)
        var fence: String? = null
        val links = MarkdownMathLinkState()
        var inlineOpen: Int? = null
        var displayOpen: Int? = null
        var lineStart = 0
        var firstNonWhitespace = -1
        var index = 0
        while (index < source.length) {
            val char = source[index]
            // 先消费换行，保证围栏分支跳到行尾时游标一定前进。
            if (char == '\n') {
                if (source.isBlankLineAfter(index)) {
                    inlineOpen = null
                    displayOpen = null
                    links.reset()
                }
                index += 1
                lineStart = index
                continue
            }

            if (index == lineStart) {
                val lineEnd = source.indexOf('\n', index).let { if (it < 0) source.length else it }
                val line = source.substring(index, lineEnd)
                val marker = fenceMarker(line)
                firstNonWhitespace = line.indexOfFirst { !it.isWhitespace() }.takeIf { it >= 0 }?.plus(index) ?: -1
                val open = fence
                if (open == null && marker != null) {
                    inlineOpen = null
                    displayOpen = null
                    links.reset()
                    fence = marker
                } else if (open != null && marker != null && marker.first() == open.first() &&
                    marker.length >= open.length && line.trim() == marker) {
                    fence = null
                    index = lineEnd
                    continue
                }
                if (fence != null) {
                    index = lineEnd
                    continue
                }
            }
            if (links.inDestination) {
                index += links.advanceDestination(char)
                continue
            }
            if (char == '(' && links.enterDestination(index)) {
                inlineOpen = null
                displayOpen = null
                index++
                continue
            }
            when {
                char == '`' -> {
                    val run = source.runLength(index, '`')
                    val end = codeSpanEnd(source, index + run, run)
                    if (end != null) {
                        inlineOpen = null
                        displayOpen = null
                    }
                    index = end ?: (index + run)
                }
                char == '\\' -> {
                    when (source.getOrNull(index + 1)) {
                        '(' -> if (inlineOpen == null && displayOpen == null) inlineOpen = index
                        '[' -> if (index == firstNonWhitespace) {
                            inlineOpen = null
                            if (displayOpen == null) displayOpen = index
                        }
                        ')' -> {
                            inlineOpen?.let { open ->
                                if (source.substring(open + 2, index).isNotBlank()) output.replaceDelimiters(open, index)
                            }
                            inlineOpen = null
                        }
                        ']' -> {
                            displayOpen?.let { open ->
                                if (source.isLineEnd(index + 2) && source.substring(open + 2, index).isNotBlank()) {
                                    output.replaceDelimiters(open, index)
                                }
                            }
                            displayOpen = null
                        }
                    }
                    index += 2
                }
                else -> {
                    links.observeLabel(char, index)
                    index++
                }
            }
        }
        return output.toString()
    }

    /** 行内代码以等长反引号串闭合；找不到时开头的反引号只是普通字符。 */
    private fun codeSpanEnd(source: String, from: Int, run: Int): Int? {
        var index = from
        while (index < source.length) {
            when {
                source[index] == '\n' && source.isBlankLineAfter(index) -> return null
                source[index] == '`' -> {
                    val length = source.runLength(index, '`')
                    if (length == run) return index + length
                    index += length
                }
                else -> index += 1
            }
        }
        return null
    }

    private fun StringBuilder.replaceDelimiters(open: Int, close: Int) {
        replace(open, open + 2, "$$")
        replace(close, close + 2, "$$")
    }

    private fun fenceMarker(line: String): String? {
        val trimmed = line.trimStart(' ')
        if (line.length - trimmed.length > 3) return null
        val char = trimmed.firstOrNull()?.takeIf { it == '`' || it == '~' } ?: return null
        val run = trimmed.runLength(0, char)
        return if (run >= 3) char.toString().repeat(run) else null
    }

    private fun String.runLength(start: Int, char: Char): Int {
        var end = start
        while (end < length && this[end] == char) end += 1
        return end - start
    }

    private fun String.isLineEnd(index: Int): Boolean {
        val lineEnd = indexOf('\n', index).let { if (it < 0) length else it }
        return substring(index, lineEnd).isBlank()
    }

    private fun String.isBlankLineAfter(newline: Int): Boolean {
        val nextEnd = indexOf('\n', newline + 1).let { if (it < 0) length else it }
        return substring(newline + 1, nextEnd).isBlank()
    }
}
