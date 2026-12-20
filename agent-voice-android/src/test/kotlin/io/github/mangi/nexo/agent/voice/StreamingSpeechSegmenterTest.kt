package io.github.mangi.nexo.agent.voice

import org.junit.Assert.assertEquals
import org.junit.Test

class StreamingSpeechSegmenterTest {
    @Test fun finalAnswerOverlapsOnlyTheStreamTail() {
        assertEquals(0, speechReplyOverlap("", "answer"))
        assertEquals(2, speechReplyOverlap("中间。最终", "最终答案。"))
        assertEquals(3, speechReplyOverlap("abaaba", "abac"))
        assertEquals(0, speechReplyOverlap("a".repeat(29_999) + "b", "a".repeat(30_000)))
    }

    @Test fun handlesChunksDecimalAndFencedCode() {
        val segmenter = StreamingSpeechSegmenter()
        assertEquals(emptyList<String>(), segmenter.append("价格是3."))
        assertEquals(listOf("价格是3.14，"), segmenter.append("14，"))
        assertEquals(listOf("继续。"), segmenter.append("继续。\n``"))
        assertEquals(emptyList<String>(), segmenter.append("`kotlin\nprintln(1)\n```"))
        assertEquals(listOf("完成！"), segmenter.append("\n完成！"))
        assertEquals(emptyList<String>(), segmenter.finish())
    }

    @Test fun finishFlushesOnlyRemainingText() {
        val segmenter = StreamingSpeechSegmenter()
        assertEquals(listOf("第一句。"), segmenter.append("第一句。第二句"))
        assertEquals(listOf("第二句"), segmenter.finish())
        assertEquals(emptyList<String>(), segmenter.finish())
    }
    @Test fun waitsForSplitMarkdownBeforeEmitting() {
        val segmenter = StreamingSpeechSegmenter()
        assertEquals(emptyList<String>(), segmenter.append("查看 [版本 3."))
        assertEquals(emptyList<String>(), segmenter.append("14](https://example."))
        assertEquals(listOf("查看 版本 3.14。"), segmenter.append("com)。"))
        assertEquals(emptyList<String>(), segmenter.append("![图"))
        assertEquals(listOf("完成。"), segmenter.append("](https://example.com/a.png)完成。"))
    }

}
