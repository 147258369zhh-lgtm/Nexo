package io.github.mangi.nexo.agent.tool

import io.github.mangi.nexo.agent.media.MAX_AGENT_IMAGE_BYTES
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolImageSourceTest {
    @Test
    fun rejectsInvalidArgumentsBeforeAnyAccess() {
        for (invalid in listOf(
            null, 42, "", "relative", "file://relative", "file://content://provider/id",
            "content:///missing", "content://a\u0000b", "/a\u0000b", "/" + "x".repeat(1_024),
        )) assertNull(ToolImageSource.parse(invalid))
        assertEquals("/a b", ToolImageSource.parse("file:///a b")?.path)
        assertEquals("/a b", ToolImageSource.parse("/a b")?.path)
        assertTrue(requireNotNull(ToolImageSource.parse("content://picker/image")).isContentUri)
    }

    @Test
    fun boundsBothRootSourcesAndRequiresSuccessfulReadAndStat() {
        for (path in listOf("/a'b", "content://picker/a'b")) {
            val command = requireNotNull(ToolImageSource.parse(path)).copyCommand(File("staged.img"))
            assertTrue(command.contains("head -c ${MAX_AGENT_IMAGE_BYTES + 1}"))
            assertTrue(command.contains("a'\\''b"))
            assertTrue(command.contains("stat -c %s"))
            assertTrue(command.contains("exit 22"))
            assertTrue(command.contains("\"\$status\" -eq 0"))
            assertEquals(path.startsWith("content:"), command.contains("set -o pipefail"))
            assertFalse(command.contains("cp "))
        }
    }
}
