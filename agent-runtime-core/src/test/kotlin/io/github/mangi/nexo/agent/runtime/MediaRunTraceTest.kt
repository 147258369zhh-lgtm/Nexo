package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.model.AgentToolProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MediaRunTraceTest {
    @Test
    fun recordsOnlyKnownMediaOperationsAndSafeMetadata() {
        val result = AgentToolProtocol.ToolResult(
            """{"operation":"image_generate","provider":"local","model":"https://example.invalid","pending":true}""",
        )
        assertEquals("image_generate · provider=local · pending", MediaRunTrace.label("cloud_media", result))
        assertNull(MediaRunTrace.label("other", result))
    }
}
