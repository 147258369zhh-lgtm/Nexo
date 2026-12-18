package io.github.mangi.nexo.agent.model

import java.nio.ByteBuffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class GgufPromptParcelTest {
    @Test fun largeMultilingualTurnsKeepEveryByteAndRole() {
        val roles = arrayOf("system", "user", "assistant").map { it.toByteArray() }.toTypedArray()
        val content = arrayOf("保持原文", "预算\u0000🌙\n".repeat(120_000), "").map { it.toByteArray() }.toTypedArray()
        val buffer = ByteBuffer.allocate(4 + roles.size * 8 + roles.sumOf { it.size } + content.sumOf { it.size })
        GgufPromptParcel.write(buffer, roles, content)
        buffer.flip()
        val (restoredRoles, restoredContent) = GgufPromptParcel.decode(buffer)
        for (i in roles.indices) {
            assertArrayEquals(roles[i], restoredRoles[i])
            assertArrayEquals(content[i], restoredContent[i])
        }
    }

    @Test fun invalidCountsAndLengthsFailBeforeAllocating() {
        fun buffer(vararg fields: Int) = ByteBuffer.allocate(fields.size * 4).apply {
            fields.forEach(::putInt)
            flip()
        }
        for (invalid in listOf(buffer(Int.MAX_VALUE), buffer(1, Int.MAX_VALUE, 0), buffer(0, 1))) {
            assertThrows(IllegalArgumentException::class.java) { GgufPromptParcel.decode(invalid) }
        }
    }
}
