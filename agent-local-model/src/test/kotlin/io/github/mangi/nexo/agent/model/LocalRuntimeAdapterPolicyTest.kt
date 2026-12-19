package io.github.mangi.nexo.agent.model

import com.google.ai.edge.litertlm.Contents
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalRuntimeAdapterPolicyTest {
    @Test
    fun representedSuffixAllowsNativeConversationReuseAfterTrimming() {
        val represented = listOf("user:2", "assistant:2", "user:3")
        val requested = listOf("user:1", "assistant:1") + represented

        assertTrue(continuesRuntimeHistory(requested, represented))
        assertFalse(continuesRuntimeHistory(requested, listOf("assistant:1", "user:2")))
    }

    @Test
    fun recurringIncrementalChunksRemainVisible() {
        val chunks = listOf("你", "好", "，", "世界", "世界", "", "！")
        val rendered = buildString {
            chunks.forEach { chunk -> append(liteRtStreamDelta(Contents.of(chunk))) }
        }

        assertEquals(chunks.joinToString(""), rendered)
    }
}
