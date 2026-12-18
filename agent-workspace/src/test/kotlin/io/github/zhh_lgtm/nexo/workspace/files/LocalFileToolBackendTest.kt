package io.github.zhh_lgtm.nexo.workspace.files

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

internal val testTransferLimits = object : FileTransferLimits {
    override val readBytes = 32 * 1024
    override val writeBytes = 512 * 1024
}

class LocalFileToolBackendTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun readsAndWritesRespectChangesToTheActiveLimits() {
        val limits = object : FileTransferLimits {
            override var readBytes = 4
            override var writeBytes = 4
        }
        val backend = LocalFileToolBackend(limits, temporary.root)
        val content = byteArrayOf(1, 2, 3, 4)
        backend.write("a", content, append = false)
        assertArrayEquals(content, backend.readBytes("a", 0, 4))
        limits.readBytes = 2
        limits.writeBytes = 2
        assertThrows(IllegalArgumentException::class.java) { backend.readBytes("a", 0, 4) }
        val failure = assertThrows(FileToolException::class.java) {
            backend.write("a", content, append = true)
        }
        assertEquals("CONTENT_TOO_LARGE", failure.code)
        assertArrayEquals(content, temporary.root.resolve("a").readBytes())
    }
}
