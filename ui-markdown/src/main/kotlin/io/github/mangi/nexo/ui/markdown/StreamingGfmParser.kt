package io.github.mangi.nexo.ui.markdown

import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.parser.LinkMap
import org.intellij.markdown.parser.MarkdownParser

/**
 * 面向追加式模型输出的 GFM 解析会话。
 *
 * 每次提交都在调用线程完成一次完整 GFM 解析，再转换为 [MarkdownDocument]；调用方应把
 * 会话限制在后台串行 dispatcher。完整解析让块级语法遵循同一套 CommonMark/GFM 规则，
 * 而不是由 UI 猜测节点类型。流尚未结束时，仅在虚拟 EOF 上补齐仍在等待闭合的结构，
 * 虚拟字符不会写回消息，也不会进入最终快照。
 */
class StreamingGfmParserSession {
    private val parser = MarkdownParser(GFMFlavourDescriptor())
    private val documentBuilder = MarkdownDocumentBuilder()
    private var lastInput: ParserInput? = null
    private var lastSnapshot: StreamingGfmSnapshot? = null

    fun parse(
        source: String,
        isComplete: Boolean,
        style: MarkdownInlineStyle = MarkdownInlineStyle.Default,
    ): StreamingGfmSnapshot {
        val input = ParserInput(source, isComplete, style)
        if (input == lastInput) return requireNotNull(lastSnapshot)
        val renderedSource = StreamingGfmProjection.project(
            source = TexMathDelimiters.normalize(source),
            isComplete = isComplete,
        )
        val root = parser.buildMarkdownTreeFromString(renderedSource)
        // Only build LinkMap on completion when reference link definitions actually exist;
        // otherwise keep `null` so MarkdownDocumentBuilder preserves 100% of its block cache with zero completion hitch.
        val links = if (isComplete && root.hasLinkDefinition()) {
            LinkMap.buildLinkMap(root, renderedSource)
        } else {
            null
        }
        val snapshot = StreamingGfmSnapshot(
            originalSource = source,
            renderedSource = renderedSource,
            isComplete = isComplete,
            document = documentBuilder.build(root, renderedSource, links, style, source),
        )
        lastInput = input
        lastSnapshot = snapshot
        return snapshot
    }

    private data class ParserInput(
        val source: String,
        val isComplete: Boolean,
        val style: MarkdownInlineStyle,
    )

    private fun org.intellij.markdown.ast.ASTNode.hasLinkDefinition(): Boolean {
        if (type == org.intellij.markdown.MarkdownElementTypes.LINK_DEFINITION) return true
        for (child in children) {
            if (child.type == org.intellij.markdown.MarkdownElementTypes.LINK_DEFINITION) return true
            if (child.children.isNotEmpty() && child.hasLinkDefinition()) return true
        }
        return false
    }
}

data class StreamingGfmSnapshot(
    val originalSource: String,
    val renderedSource: String,
    val isComplete: Boolean,
    val document: MarkdownDocument,
) {
    fun completedDocumentFor(content: String): MarkdownDocument? =
        document.takeIf { isComplete && originalSource == content }
}

/**
 * 为真实 EOF 和“暂时没有更多字符”的流式 EOF 建立不同语义。
 *
 * - 表格在分隔行确认前不发布候选表头，避免先按普通段落显示竖线。
 * - 未闭合链接保留在解析器缓冲区，避免把半截目标地址暴露给 UI。
 * - 已确认开始的围栏代码、代码 span 和强调结构使用只存在于解析快照中的
 *   虚拟闭合符，使其从第一次可判定时就保持同一种节点类型。
 */
object StreamingGfmProjection {
    fun project(source: String, isComplete: Boolean): String {
        if (isComplete || source.isEmpty()) return source

        val opaque = maskMathForProjection(source)
        val tableSafeEnd = ambiguousTableStart(opaque) ?: source.length
        var projected = source.substring(0, tableSafeEnd)

        val openFence = findOpenFence(projected)
        if (openFence != null) {
            if (!projected.endsWith('\n')) projected += "\n"
            return projected + openFence.marker.toString().repeat(openFence.length)
        }

        val pendingLinkStart = findPendingLinkStart(opaque.substring(0, projected.length))
        if (pendingLinkStart != null) {
            projected = projected.substring(0, pendingLinkStart)
        }

        val inlineClosures = findInlineClosures(opaque.substring(0, projected.length))
        return projected + inlineClosures
    }

    private fun ambiguousTableStart(source: String): Int? {
        if (source.isEmpty()) return null
        // 只需扫描最后一个空行之后的尾部段落，避免把整篇长文切分成数百个 LineSlice 对象。
        val blockLines = trailingBlockLines(source)
        if (blockLines.isEmpty()) return null

        val confirmedTable = (1 until blockLines.size).any { index ->
            containsUnescapedPipe(blockLines[index - 1].text) &&
                isValidTableDelimiter(blockLines[index].text)
        }
        if (confirmedTable) return null

        val current = blockLines.last()
        val previous = blockLines.getOrNull(blockLines.lastIndex - 1)

        if (previous != null && containsUnescapedPipe(previous.text)) {
            if (current.text.isEmpty()) {
                return if (source.endsWith("\n\n")) null else previous.start
            }
            if (isTableDelimiterCandidate(current.text)) {
                return if (isValidTableDelimiter(current.text)) null else previous.start
            }
        }

        return current.start.takeIf {
            current.text.isNotBlank() && containsUnescapedPipe(current.text)
        }
    }

    private fun trailingBlockLines(source: String): List<LineSlice> {
        val reversed = ArrayList<LineSlice>(8)
        var lineEnd = source.length
        while (true) {
            val nl = if (lineEnd > 0) source.lastIndexOf('\n', lineEnd - 1) else -1
            val lineStart = if (nl < 0) 0 else nl + 1
            val trimmedEnd = if (lineEnd > lineStart && source[lineEnd - 1] == '\r') lineEnd - 1 else lineEnd
            if (isRangeBlank(source, lineStart, trimmedEnd)) break
            reversed += LineSlice(start = lineStart, text = source.substring(lineStart, trimmedEnd))
            if (nl < 0) break
            lineEnd = nl
        }
        reversed.reverse()
        return reversed
    }

    private fun isRangeBlank(source: String, start: Int, end: Int): Boolean {
        for (i in start until end) {
            if (!source[i].isWhitespace()) return false
        }
        return true
    }

    private fun findOpenFence(source: String): Fence? {
        var openFence: Fence? = null
        var start = 0
        val len = source.length
        while (start <= len) {
            val nl = source.indexOf('\n', start)
            val rawEnd = if (nl < 0) len else nl
            val end = if (rawEnd > start && source[rawEnd - 1] == '\r') rawEnd - 1 else rawEnd
            val marker = fenceMarkerInRange(source, start, end)
            if (marker != null) {
                val current = openFence
                if (current == null) {
                    openFence = marker
                } else if (
                    marker.marker == current.marker &&
                    marker.length >= current.length &&
                    marker.isClosing
                ) {
                    openFence = null
                }
            }
            if (nl < 0) break
            start = nl + 1
        }
        return openFence
    }

    private fun fenceMarkerInRange(source: String, start: Int, end: Int): Fence? {
        var index = start
        val maxIndent = (start + 4).coerceAtMost(end)
        while (index < maxIndent && source[index] == ' ') index += 1
        if (index - start > 3 || index >= end) return null
        val marker = source[index]
        if (marker != '`' && marker != '~') return null
        var runEnd = index
        while (runEnd < end && source[runEnd] == marker) runEnd += 1
        val runLength = runEnd - index
        if (runLength < 3) return null
        return Fence(
            marker = marker,
            length = runLength,
            isClosing = isRangeBlank(source, runEnd, end),
        )
    }

    private fun findPendingLinkStart(source: String): Int? {
        val bracketStack = ArrayDeque<Int>()
        var inlineCodeTicks = 0
        var openLinkStart: Int? = null
        var linkParenthesisDepth = 0
        var lastClosedBracketStart: Int? = null
        var lastClosedBracketEnd = -1
        var index = 0

        while (index < source.length) {
            if (source[index] == '\\') {
                index += 2
                continue
            }
            if (source[index] == '`') {
                val runLength = source.runLengthAt(index, '`')
                inlineCodeTicks = when {
                    inlineCodeTicks == 0 -> runLength
                    inlineCodeTicks == runLength -> 0
                    else -> inlineCodeTicks
                }
                index += runLength
                continue
            }
            if (inlineCodeTicks != 0) {
                index += 1
                continue
            }

            val char = source[index]
            if (openLinkStart != null) {
                when (char) {
                    '(' -> linkParenthesisDepth += 1
                    ')' -> {
                        linkParenthesisDepth -= 1
                        if (linkParenthesisDepth == 0) {
                            openLinkStart = null
                        }
                    }
                }
                index += 1
                continue
            }

            when (char) {
                '[' -> bracketStack.addLast(index)
                ']' -> if (bracketStack.isNotEmpty()) {
                    lastClosedBracketStart = bracketStack.removeLast()
                    lastClosedBracketEnd = index
                }
                '(' -> if (lastClosedBracketEnd == index - 1) {
                    openLinkStart = lastClosedBracketStart
                    linkParenthesisDepth = 1
                }
            }
            index += 1
        }

        val pendingStart = openLinkStart ?: bracketStack.lastOrNull()
        return pendingStart?.let { start ->
            if (start > 0 && source[start - 1] == '!') start - 1 else start
        }
    }

    private fun findInlineClosures(source: String): String {
        var inlineCodeTicks = 0
        val delimiterStack = ArrayDeque<String>()
        var index = 0

        while (index < source.length) {
            if (source[index] == '\\') {
                index += 2
                continue
            }

            if (source[index] == '`') {
                val runLength = source.runLengthAt(index, '`')
                inlineCodeTicks = when {
                    inlineCodeTicks == 0 -> runLength
                    inlineCodeTicks == runLength -> 0
                    else -> inlineCodeTicks
                }
                index += runLength
                continue
            }
            if (inlineCodeTicks != 0) {
                index += 1
                continue
            }

            val delimiter = source.delimiterAt(index)
            if (delimiter == null) {
                index += 1
                continue
            }

            val previous = source.getOrNull(index - 1)
            val next = source.getOrNull(index + delimiter.length)
            val canOpen = next != null && !next.isWhitespace()
            val canClose = previous != null && !previous.isWhitespace()
            val intrawordUnderscore = delimiter.contains('_') &&
                previous?.isLetterOrDigit() == true &&
                next?.isLetterOrDigit() == true

            when {
                canClose && delimiterStack.lastOrNull() == delimiter -> delimiterStack.removeLast()
                canOpen && !intrawordUnderscore -> delimiterStack.addLast(delimiter)
            }
            index += delimiter.length
        }

        return buildString {
            if (inlineCodeTicks != 0) {
                append("`".repeat(inlineCodeTicks))
            }
            delimiterStack.reversed().forEach(::append)
        }
    }

    private fun String.delimiterAt(index: Int): String? = when {
        startsWith("**", index) -> "**"
        startsWith("__", index) -> "__"
        startsWith("~~", index) -> "~~"
        this[index] == '*' -> "*"
        this[index] == '_' -> "_"
        else -> null
    }

    private fun String.runLengthAt(start: Int, char: Char): Int {
        var end = start
        while (end < length && this[end] == char) end += 1
        return end - start
    }

    private fun containsUnescapedPipe(line: String): Boolean {
        var escaped = false
        line.forEach { char ->
            when {
                escaped -> escaped = false
                char == '\\' -> escaped = true
                char == '|' -> return true
            }
        }
        return false
    }

    private fun isTableDelimiterCandidate(line: String): Boolean {
        val trimmed = line.trim()
        return trimmed.isNotEmpty() &&
            trimmed.all { char -> char == '|' || char == ':' || char == '-' || char.isWhitespace() }
    }

    private fun isValidTableDelimiter(line: String): Boolean {
        val trimmed = line.trim().removePrefix("|").removeSuffix("|")
        val cells = trimmed.split('|').map(String::trim)
        return cells.isNotEmpty() && cells.all { cell ->
            val withoutColons = cell.removePrefix(":").removeSuffix(":")
            withoutColons.length >= 3 && withoutColons.all { it == '-' }
        }
    }

    private data class LineSlice(
        val start: Int,
        val text: String,
    )

    private data class Fence(
        val marker: Char,
        val length: Int,
        val isClosing: Boolean,
    )
}
