package io.github.mangi.nexo.agent.memory

import io.github.zhh_lgtm.nexo.memory.MemoryRetrievalEntry
import java.text.Normalizer
import java.util.Locale

/** NFKC normalization, ASCII words and CJK bigrams. SQL receives bound values, not query syntax. */
object MemoryLexicalIndex {
    private val spans = Regex("[\\p{IsHan}\\p{IsHiragana}\\p{IsKatakana}\\p{IsHangul}]+|[\\p{L}\\p{N}]+")
    private val cjk = Regex("[\\p{IsHan}\\p{IsHiragana}\\p{IsKatakana}\\p{IsHangul}]+")
    private val noise = setOf("the", "is", "of", "to", "for", "a", "and", "我们", "什么", "请问", "如何", "怎么")
    private fun normalized(text: String) = Normalizer.normalize(text, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
    private fun tokens(text: String, index: Boolean): Sequence<String> = spans.findAll(normalized(text)).flatMap { match ->
        val value = match.value
        if (cjk.matches(value)) sequence {
            if (index || value.length == 1) for (ch in value) yield("c:$ch")
            if (value.length > 1) yieldAll(value.windowed(2).map { "c:$it" })
        } else if (value in noise) emptySequence()
        else sequenceOf("w:${value.take(80)}")
    }.filterNot { it.removePrefix("c:") in noise }

    fun indexTokens(entry: MemoryRetrievalEntry): List<String> = sequence {
        yield("") // marks indexed entries even if the content has no searchable words
        if (entry.status != "forgotten") yieldAll(tokens("${entry.topic}\n${entry.content}", index = true))
    }.distinct().toList()

    fun query(text: String): List<String> = tokens(text.take(500), index = false).distinct().take(64).toList()
}
