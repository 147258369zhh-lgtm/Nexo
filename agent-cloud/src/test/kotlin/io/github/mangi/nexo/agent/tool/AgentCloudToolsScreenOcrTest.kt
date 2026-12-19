package io.github.mangi.nexo.agent.tool

import io.github.mangi.nexo.agent.model.AgentToolProtocol
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class AgentCloudToolsScreenOcrTest {
    @Test
    fun screenImageBecomesAnInMemoryOcrStream() {
        val bytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        val image = AgentToolProtocol.ModelImage(
            reference = "data:image/png;base64,${java.util.Base64.getEncoder().encodeToString(bytes)}",
            mimeType = "image/png",
            bytes = bytes.size,
            source = "screen",
            preserveOriginal = true,
        )

        val input = CloudToolExecution.screenOcrInput(image)

        assertEquals("image/png", input.mimeType)
        assertEquals(bytes.size.toLong(), input.sizeBytes)
        assertArrayEquals(bytes, input.open().use { it.readBytes() })
    }

    @Test
    fun imageReferencesOutsideTheScreenDataUriBoundaryAreRejected() {
        val pathReference = AgentToolProtocol.ModelImage("file:///private/screen.png", "image/png", 8, source = "screen")
        val mismatchedLength = AgentToolProtocol.ModelImage(
            reference = "data:image/png;base64,iVBORw0KGgo=", mimeType = "image/png", bytes = 9, source = "screen",
        )
        val nonScreenSource = AgentToolProtocol.ModelImage(
            reference = "data:image/png;base64,iVBORw0KGgo=", mimeType = "image/png", bytes = 8, source = "attachment",
        )

        assertThrows(IllegalArgumentException::class.java) { CloudToolExecution.screenOcrInput(pathReference) }
        assertThrows(IllegalArgumentException::class.java) { CloudToolExecution.screenOcrInput(mismatchedLength) }
        assertThrows(IllegalArgumentException::class.java) { CloudToolExecution.screenOcrInput(nonScreenSource) }
    }
}
