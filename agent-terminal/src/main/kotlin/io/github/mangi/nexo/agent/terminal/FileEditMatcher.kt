package io.github.mangi.nexo.agent.terminal

import io.github.zhh_lgtm.nexo.workspace.files.FileToolException
import java.security.MessageDigest

internal object FileEditMatcher {
    private data class Hit(val start: Int, val end: Int, val line: Int, val add: String = "", val remove: String = "")
    private class Lines(val text: String) {
        val starts = buildList {
            add(0)
            text.forEachIndexed { i, c -> if (c == '\n') add(i + 1) }
        }
        fun index(offset: Int) = starts.binarySearch(offset).let { if (it < 0) -it - 2 else it }
        fun end(i: Int): Int {
            val end = starts.getOrNull(i + 1)?.minus(1) ?: return text.length
            return if (end > starts[i] && text[end - 1] == '\r') end - 1 else end
        }
        fun raw(i: Int) = text.substring(starts[i], end(i))
    }

    fun apply(text: String, spec: TextEditSpec, strict: Boolean, stale: Boolean, max: Int, check: () -> Unit): Pair<String, Int> {
        val lines = Lines(text)
        if ((spec.lineNumber ?: 1) < 1 || spec.lineHash?.matches(Regex("[a-fA-F0-9]{12}")) == false) {
            throw FileToolException("INVALID_ARGUMENT", "line_number 从 1 开始，line_hash 为原行 SHA-256 前 12 位")
        }
        val hashes = mutableMapOf<Int, Boolean>()
        fun accepts(i: Int): Boolean {
            if (spec.lineNumber != null && spec.lineNumber != i + 1) return false
            val hash = spec.lineHash ?: return true
            return hashes.getOrPut(i) { lineHash(lines.raw(i)).equals(hash, true) }
        }
        val exact = sequence {
            var pos = 0
            while (true) {
                check()
                val start = text.indexOf(spec.oldText, pos)
                if (start < 0) break
                val line = lines.index(start)
                if (accepts(line)) yield(Hit(start, start + spec.oldText.length, line))
                pos = start + if (spec.replaceAll && !strict) spec.oldText.length else 1
            }
        }
        for (level in 0..2) {
            val hits = if (level == 0) exact else aligned(lines, spec.oldText, level == 2, ::accepts, check)
            val out = StringBuilder()
            var from = 0
            var count = 0
            val locations = linkedSetOf<Int>()
            for (hit in hits) {
                count++
                if (locations.size < 30) locations.add(hit.line + 1)
                if (count > 1 && (strict || !spec.replaceAll || level > 0 || spec.lineHash != null || spec.lineNumber != null)) continue
                val replacement = replacement(lines, hit, spec.newText, level)
                if (out.length.toLong() + hit.start - from + replacement.length > max) {
                    throw FileToolException("CONTENT_TOO_LARGE", "替换后的文本超过编辑大小限制")
                }
                out.append(text, from, hit.start).append(replacement)
                from = hit.end
            }
            if (count == 0) continue
            if (count > 1 && (strict || !spec.replaceAll || level > 0 || spec.lineHash != null || spec.lineNumber != null)) {
                throw FileToolException("AMBIGUOUS_MATCH", "old_text 命中 $count 处（行号 ${locations.joinToString()}），请增加上下文或行锚点")
            }
            if (out.length.toLong() + text.length - from > max) {
                throw FileToolException("CONTENT_TOO_LARGE", "替换后的文本超过编辑大小限制")
            }
            return out.append(text, from, text.length).toString() to count
        }
        if (stale || spec.lineHash != null || spec.lineNumber != null) {
            throw FileToolException("FILE_CHANGED", "文件或行锚点已变化，请重新读取后编辑")
        }
        throw FileToolException("MATCH_NOT_FOUND", "未找到 old_text，文件未修改，请重新读取并使用原文")
    }

    fun lineHash(line: String) = MessageDigest.getInstance("SHA-256").digest(line.toByteArray())
        .take(6).joinToString("") { "%02x".format(it) }

    private fun aligned(
        lines: Lines, old: String, shift: Boolean, accepts: (Int) -> Boolean, check: () -> Unit,
    ): Sequence<Hit> = sequence {
        val trailing = old.endsWith('\n')
        val target = old.replace("\r\n", "\n").removeSuffix("\n").split('\n').map { it.trimEnd(' ', '\t') }
        if (target.all { it.isBlank() }) return@sequence
        val actual = lines.starts.indices.map { lines.raw(it).trimEnd(' ', '\t') }
        val limit = actual.size - target.size - if (trailing) 1 else 0
        var comparisons = 0
        outer@ for (i in 0..limit) {
            if (i % 1024 == 0) check()
            if (!accepts(i)) continue
            var add: String? = null
            var remove: String? = null
            for (j in target.indices) {
                if (++comparisons % 1024 == 0) check()
                if (comparisons > 4_000_000) throw FileToolException("AMBIGUOUS_MATCH", "重复行过多，请使用行锚点")
                val a = actual[i + j]
                val b = target[j]
                if (!shift || b.isEmpty()) {
                    if (a != b) continue@outer
                    continue
                }
                if (add == null) {
                    val delta = a.length - b.length
                    add = a.take(delta.coerceAtLeast(0))
                    remove = b.take((-delta).coerceAtLeast(0))
                    if (!(add + remove).all { it == ' ' || it == '\t' }) continue@outer
                }
                if (!b.startsWith(remove.orEmpty()) || a != add + b.removePrefix(remove.orEmpty())) continue@outer
            }
            val last = i + target.lastIndex
            val end = if (trailing) lines.starts[last + 1] else lines.end(last)
            yield(Hit(lines.starts[i], end, i, add.orEmpty(), remove.orEmpty()))
        }
    }

    private fun replacement(lines: Lines, hit: Hit, replacement: String, level: Int): String {
        if (level == 0 || replacement.isEmpty()) return replacement
        val eol = if (lines.text.startsWith("\r\n", lines.end(hit.line)) ||
            (hit.line > 0 && lines.starts[hit.line] == lines.text.length - lines.raw(hit.line).length &&
                lines.text.startsWith("\r\n", lines.end(hit.line - 1)))) "\r\n" else "\n"
        return replacement.replace("\r\n", "\n").split('\n').joinToString(eol) {
            if (it.isBlank()) it else hit.add + it.removePrefix(hit.remove)
        }
    }
}
