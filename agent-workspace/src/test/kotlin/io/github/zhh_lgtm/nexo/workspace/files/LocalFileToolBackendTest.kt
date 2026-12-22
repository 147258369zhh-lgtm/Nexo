package io.github.zhh_lgtm.nexo.workspace.files

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files

internal val testTransferLimits = object : FileTransferLimits {
    override val readBytes = 32 * 1024
    override val writeBytes = 512 * 1024
}

class LocalFileToolBackendTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun cancelledCopyCleansStagedFiles() {
        val source = temporary.newFolder("source")
        source.resolve("file").writeText("content")
        val backend = LocalFileToolBackend(testTransferLimits, temporary.root, isCancelled = {
            temporary.root.listFiles()!!.any { it.name.startsWith(".nexo-copy-") && it.resolve("content").exists() }
        })
        assertThrows(InterruptedException::class.java) { backend.copy("source", "destination") }
        assertEquals(listOf("source"), temporary.root.list()!!.sorted())
    }

    @Test fun failedCopyOfNestedSymlinkCleansStagedFiles() {
        val source = temporary.newFolder("source").toPath()
        try {
            Files.createSymbolicLink(source.resolve("link"), source.resolve("missing"))
        } catch (_: UnsupportedOperationException) {
            org.junit.Assume.assumeTrue("Symbolic links unavailable", false)
        } catch (_: java.io.IOException) {
            org.junit.Assume.assumeTrue("Symbolic links unavailable", false)
        }
        val backend = LocalFileToolBackend(testTransferLimits, temporary.root)
        val failure = assertThrows(FileToolException::class.java) { backend.copy("source", "destination") }
        assertEquals("SYMLINK_UNSUPPORTED", failure.code)
        assertEquals(listOf("source"), temporary.root.list()!!.sorted())
    }

    @Test fun copyDoesNotOverwriteDestinationCreatedDuringCopy() {
        temporary.newFile("source").writeText("source")
        val destination = temporary.root.resolve("destination")
        val backend = LocalFileToolBackend(testTransferLimits, temporary.root, isCancelled = {
            if (!destination.exists() && temporary.root.listFiles()!!.any {
                    it.name.startsWith(".nexo-copy-") && it.resolve("content").isFile
                }) destination.writeText("existing")
            false
        })
        val failure = assertThrows(FileToolException::class.java) { backend.copy("source", "destination") }
        assertEquals("DESTINATION_EXISTS", failure.code)
        assertEquals("existing", destination.readText())
        assertEquals(listOf("destination", "source"), temporary.root.list()!!.sorted())
    }

    @Test fun boundedAppendIsAtomicAndKeepsOldContentWhenTheLimitWouldBeExceeded() {
        val limits = object : FileTransferLimits {
            override val readBytes = 2
            override val writeBytes = 4
        }
        val backend = LocalFileToolBackend(limits, temporary.root, confinedRoot = temporary.root.canonicalFile)
        val parent = temporary.newFolder("nested").toPath()
        val target = parent.resolve("file").toFile()
        assertThrows(IllegalArgumentException::class.java) {
            backend.writeChild(parent, "../outside", byteArrayOf(1), false)
        }
        assertThrows(FileToolException::class.java) {
            backend.writeChild(parent.parent.parent, "outside", byteArrayOf(1), false)
        }
        backend.writeChild(parent, "file", byteArrayOf(1, 2, 3), true)
        assertEquals(true, backend.writeChild(parent, "file", byteArrayOf(4), true).atomic)
        val failure = assertThrows(FileToolException::class.java) {
            backend.writeChild(parent, "file", byteArrayOf(5), true)
        }
        assertEquals("CONTENT_TOO_LARGE", failure.code)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), target.readBytes())
    }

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
