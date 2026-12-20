package io.github.mangi.nexo.agent.terminal

import io.github.zhh_lgtm.nexo.run.RunExecutionScope
import java.io.File

/** Bounded even for a single very long line. Never uses a model or a shell. */
internal object TerminalLogSummary {
    private val important = Regex("error|exception|fail|fatal|warning|traceback", RegexOption.IGNORE_CASE)
    private val stat = Regex("""\d+ files? changed""")

    fun render(file: File, exit: Int): String {
        val head = StringBuilder()
        val tail = StringBuilder()
        val key = linkedSetOf<String>()
        val line = StringBuilder()
        var additions = 0L
        var deletions = 0L
        var files = 0L
        var diffStat = ""
        var continuation = false
        fun flush(partial: Boolean) {
            val text = line.toString()
            if (!continuation) {
                when {
                    text.startsWith("diff --git ") -> files++
                    text.startsWith('+') && !text.startsWith("+++ ") -> additions++
                    text.startsWith('-') && !text.startsWith("--- ") -> deletions++
                }
            }
            if (stat.containsMatchIn(text)) diffStat = text.take(180)
            val at = important.find(text)?.range?.first
            if (at != null && key.size < 12) key.add(text.drop((at - 70).coerceAtLeast(0)).take(220).trim())
            line.clear()
            if (partial) line.append(text.takeLast(12))
            continuation = partial
        }

        file.bufferedReader().use { input ->
            val buffer = CharArray(8192)
            while (true) {
                RunExecutionScope.current()?.throwIfCancelled()
                val n = input.read(buffer)
                if (n < 0) break
                head.append(buffer, 0, minOf(n, 720 - head.length))
                tail.append(buffer, 0, n)
                if (tail.length > 840) tail.delete(0, tail.length - 840)
                for (i in 0 until n) {
                    if (buffer[i] == '\n') flush(false)
                    else {
                        line.append(buffer[i])
                        if (line.length >= 1024) flush(true)
                    }
                }
            }
            if (line.isNotEmpty()) flush(false)
        }
        return buildString {
            appendLine(head)
            appendLine("[关键行]")
            appendLine(key.joinToString("\n").take(1950))
            appendLine("[Diff] " + diffStat.ifBlank { "$files files, +$additions -$deletions" })
            appendLine("[末尾]")
            appendLine(tail)
            append("exit_code=$exit")
        }
    }
}
