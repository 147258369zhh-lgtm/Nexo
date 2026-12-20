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
}
