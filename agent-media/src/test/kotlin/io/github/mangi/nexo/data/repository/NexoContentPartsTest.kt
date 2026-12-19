package io.github.mangi.nexo.data.repository

import io.github.zhh_lgtm.nexo.kernel.api.MarkdownPart
import io.github.zhh_lgtm.nexo.kernel.api.UserInputPart
import io.github.zhh_lgtm.nexo.kernel.api.UserInputQuestion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NexoContentPartsTest {
    @Test fun structuredQuestionsSurviveTheOriginalMessageFormat() {
        val question = UserInputQuestion("format", "Report format?", kind = "text")
        val input = UserInputPart("entry", "request", question.title, emptyList(), true, listOf(question), 1234L)
        val parts = listOf(MarkdownPart("body", "context"), input)
        val raw = NexoContentParts.encode(parts, fallback = "context")
        assertEquals(parts, NexoContentParts.decode(raw, "message", "context"))
    }

    @Test fun pendingDeliveryCannotTurnIntoACompletedMessageAndDuplicatePartsFallBack() {
        val pending = NexoContentParts.encode(emptyList(), pending = true)
        assertTrue(NexoContentParts.decode(pending, "m", "partial").isEmpty())
        val body = MarkdownPart("id", "untrusted")
        val duplicate = NexoContentParts.encode(listOf(body, body))
        assertEquals(listOf(MarkdownPart("m:body", "fallback")), NexoContentParts.decode(duplicate, "m", "fallback"))
    }
}
