package io.github.mangi.nexo.ui.markdown

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class UiMarkdownModuleTest {
    @Test
    fun repeatedStreamingInputReusesTheLastSnapshot() {
        val session = StreamingGfmParserSession()
        val first = session.parse("前缀 **内容**", isComplete = false)

        assertSame(first, session.parse("前缀 **内容**", isComplete = false))
    }

    @Test
    fun streamingMarkdownAndTexFormatterWorkCleanly() {
        val snapshot = StreamingGfmParserSession().parse(
            source = "# Nexo\n\n- **Bold** item\n- `code`",
            isComplete = true,
        )
        assertTrue(snapshot.document.blocks.isNotEmpty())
        val formatted = LatexToUnicodeFormatter.format("\\alpha + \\beta")
        assertTrue(formatted.contains("α") && formatted.contains("β"))
        assertEquals(2, snapshot.document.blocks.size)
    }
    @Test
    fun streamingLongDocumentMatchesFreshParserAndReusesClosedBlocks() {
        val text = buildString {
            repeat(60) { index ->
                append("Paragraph $index with **bold** and \\(x+1\\).\n\n")
                append("```kotlin\nval value = $index\n```\n\n")
                append("| name | value |\n| --- | --- |\n| item | $index |\n\n")
            }
            append("A [reference][id].\n\n[id]: https://example.org\n")
        }
        val session = StreamingGfmParserSession()
        var prior: StreamingGfmSnapshot? = null
        for (end in 1..text.length step 37) {
            val source = text.substring(0, end)
            val actual = session.parse(source, false)
            val expected = StreamingGfmParserSession().parse(source, false)
            assertEquals(expected.renderedSource, actual.renderedSource)
            assertEquals(expected.document.blocks, actual.document.blocks)
            prior?.let { previous ->
                if (previous.document.blocks.size > 2 && actual.document.blocks.size > 2) {
                    assertSame(previous.document.blocks.first(), actual.document.blocks.first())
                }
            }
            prior = actual
        }
        val complete = session.parse(text, true)
        assertEquals(StreamingGfmParserSession().parse(text, true).document.blocks, complete.document.blocks)
    }

    @Test
    fun rollbackAndCrossBlockConstructsMatchFreshParser() {
        val session = StreamingGfmParserSession()
        val samples = listOf(
            "Before\n\n- first\n\n  continued\n\nLast",
            "Before\n\n- first\n\n  continued\n\nLast\n\n```\nopen",
            "Before\n\nchanged",
            "Before\n\nchanged\n\n[link][id]\n\n[id]: /target",
        )
        samples.forEach { source ->
            for (complete in listOf(false, true)) {
                val expected = StreamingGfmParserSession().parse(source, complete)
                val actual = session.parse(source, complete)
                assertEquals(expected.renderedSource, actual.renderedSource)
                assertEquals(expected.document.blocks, actual.document.blocks)
            }
        }
    }
    @Test
    fun incrementalOutputMatchesFreshParserAtEveryCharacter() {
        val samples = listOf(
            "# Heading\n\n- first\n\n  continued\n\nEnd\n\nNext",
            "Title\n=====\n\n```kotlin\nval x = 1\n```\n\nTail",
            "Math \\(x+1\\) and \$y\$.\n\n[link](https://example.org)\n\nEnd",
            "| a | b |\n| --- | --- |\n| one | two |\n\nAfter",
            "Unclosed **bold\n\ncontinued**\n\n[unfinished](url\n\nend)",
        )
        for (text in samples) {
            val session = StreamingGfmParserSession()
            for (end in 1..text.length) {
                val source = text.substring(0, end)
                val expected = StreamingGfmParserSession().parse(source, false)
                val actual = session.parse(source, false)
                assertEquals("rendered at $end in $text", expected.renderedSource, actual.renderedSource)
                assertEquals("blocks at $end in $text", expected.document.blocks, actual.document.blocks)
            }
        }
    }

    @Test
    fun longStreamingInputParsesOnlyABoundedTail() {
        val text = buildString {
            append("# Heading\n\n- item\n\nFollowing paragraph.\n\n")
            repeat(200) { append("Paragraph $it with **bold** text.\n\n") }
        }
        val session = StreamingGfmParserSession()
        var fullReparseCharacters = 0L
        for (end in 1..text.length step 31) {
            session.parse(text.substring(0, end), false)
            fullReparseCharacters += end
        }
        assertTrue("parsed ${session.parsedCharacters} of $fullReparseCharacters characters",
            session.parsedCharacters < fullReparseCharacters / 5)
    }

}
