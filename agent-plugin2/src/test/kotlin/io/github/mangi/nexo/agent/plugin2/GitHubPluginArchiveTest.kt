package io.github.mangi.nexo.agent.plugin2

import java.io.File
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import org.apache.commons.compress.archivers.zip.UnixStat
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GitHubPluginArchiveTest {
    @get:Rule val temp = TemporaryFolder()

    private val sha = "0123456789abcdef0123456789abcdef01234567"
    private val root = "example-$sha"
    private val manifest = "{\"name\":\"示例\"}\r\n".toByteArray()
    private val blob = "39d8a8b9e1dfb57e3e8f786566c198ed6df9fd7b"
    private val limit = 24 * 1024 * 1024

    private fun archive(write: ZipArchiveOutputStream.() -> Unit): File = temp.newFile().also { file ->
        ZipArchiveOutputStream(file).use(write)
    }

    private fun ZipArchiveOutputStream.entry(name: String, data: ByteArray = byteArrayOf(), mode: Int = 0) {
        putArchiveEntry(ZipArchiveEntry(name).apply { if (mode != 0) unixMode = mode })
        write(data)
        closeArchiveEntry()
    }

    private fun ZipArchiveOutputStream.zeros(name: String, size: Int) {
        putArchiveEntry(ZipArchiveEntry(name))
        val buffer = ByteArray(8192)
        repeat(size / buffer.size) { write(buffer) }
        write(buffer, 0, size % buffer.size)
        closeArchiveEntry()
    }

    private fun extract(zip: File, dest: File, directory: String = ".", expected: String = blob) =
        GitHubPluginArchive.extract(zip, "example", sha, directory, dest, expected)

    private fun assertRejected(zip: File, directory: String = ".", expected: String = blob) {
        val dest = temp.newFolder()
        assertThrows(IllegalArgumentException::class.java) { extract(zip, dest, directory, expected) }
        assertEquals(emptyList<String>(), dest.list()!!.toList())
    }

    @Test fun extractsRootAndPreservesBytes() {
        val binary = byteArrayOf(0, -1, 10, 13)
        val zip = archive {
            entry("$root/", mode = UnixStat.DIR_FLAG or 493)
            entry("$root/plugin.json", manifest)
            entry("$root/assets/图标.bin", binary, UnixStat.FILE_FLAG or 420)
            entry("$root/assets/")
        }
        val dest = temp.newFolder()
        extract(zip, dest)
        assertArrayEquals(manifest, dest.resolve("plugin.json").readBytes())
        assertArrayEquals(binary, dest.resolve("assets/图标.bin").readBytes())
        assertEquals(setOf("plugin.json", "assets"), dest.list()!!.toSet())
    }

    @Test fun extractsOnlySelectedSubdirectoryBesideLargeSibling() {
        val zip = archive {
            entry("$root/plugin.json", "{}".toByteArray())
            zeros("$root/plugins/one-extra/media.bin", limit + 1)
            entry("$root/plugins/one/plugin.json", manifest)
            entry("$root/plugins/one/ui/index.html", "hello".toByteArray())
        }
        val dest = temp.newFolder()
        extract(zip, dest, "plugins/one")
        assertEquals(setOf("plugin.json", "ui"), dest.list()!!.toSet())
        assertArrayEquals(manifest, dest.resolve("plugin.json").readBytes())
        assertEquals("hello", dest.resolve("ui/index.html").readText())
    }

    @Test fun wrongBlobRollsBackEarlierFilesAndDirectories() {
        val zip = archive {
            entry("$root/runtime/main.js", "hello".toByteArray())
            entry("$root/plugin.json", manifest)
        }
        assertRejected(zip, expected = "0".repeat(40))
    }

    @Test fun requiresExpectedRepositoryCommitAndDirectManifest() {
        for (other in listOf("other-$sha", "example-${"f".repeat(40)}")) {
            assertRejected(archive { entry("$other/plugin.json", manifest) })
        }
        val zip = archive { entry("$root/plugins/nested/plugin.json", manifest) }
        assertRejected(zip, directory = "plugins")
        assertRejected(zip, directory = "missing")
    }

    @Test fun rejectsLinksSpecialFilesAndNonDirectoryAncestors() {
        for (mode in listOf(UnixStat.LINK_FLAG or 511, 0x1000 or 420)) {
            assertRejected(archive {
                entry("$root/plugin.json", manifest)
                entry("$root/extra", mode = mode)
            })
        }
        assertRejected(archive {
            entry("$root/plugins", mode = UnixStat.LINK_FLAG or 511)
            entry("$root/plugins/one/plugin.json", manifest)
        }, directory = "plugins/one")
    }

    @Test fun rejectsAmbiguousPathsAndSelections() {
        for (name in listOf("ui/../index", "ui/./index", "ui//index", "/index", "C:/index", "ui\\index")) {
            assertRejected(archive {
                entry("$root/plugin.json", manifest)
                entry("$root/$name", mode = UnixStat.FILE_FLAG or 420)
            })
        }
        val zip = archive { entry("$root/plugin.json", manifest) }
        for (directory in listOf("../plugins", "/plugins", "plugins//one", "C:/plugins")) {
            assertRejected(zip, directory = directory)
        }
    }

    @Test fun rejectsDuplicateEntriesAndConflictingDirectoriesInEitherOrder() {
        val pairs = listOf(
            "main.js" to "main.js", "ui/" to "ui/", "ui" to "ui/",
            "ui" to "ui/a", "ui/a" to "ui", "UI/a" to "ui/b",
        )
        for ((first, second) in pairs) {
            assertRejected(archive {
                entry("$root/plugin.json", manifest)
                entry("$root/$first")
                entry("$root/$second")
            })
        }
    }

    @Test fun manifestCountsTowardsFileLimit() {
        fun withFiles(total: Int) = archive {
            entry("$root/plugin.json", manifest)
            repeat(total - 1) { entry("$root/assets/$it") }
        }
        val dest = temp.newFolder()
        extract(withFiles(500), dest)
        assertEquals(499, dest.resolve("assets").list()!!.size)
        assertRejected(withFiles(501))
    }

    @Test fun manifestCountsTowardsByteLimit() {
        fun withBytes(total: Int) = archive {
            entry("$root/plugin.json", manifest)
            zeros("$root/data", total - manifest.size)
        }
        val dest = temp.newFolder()
        extract(withBytes(limit), dest)
        assertEquals((limit - manifest.size).toLong(), dest.resolve("data").length())
        assertRejected(withBytes(limit + 1))
    }

    @Test fun checksActualBytesAgainstDirectoryMetadata() {
        val data = "readme".toByteArray()
        fun withMetadata(size: Long, checksum: Long) = archive {
            entry("$root/plugin.json", manifest)
            val readme = ZipArchiveEntry("$root/README").apply {
                method = ZipEntry.STORED
                this.size = size
                compressedSize = data.size.toLong()
                crc = checksum
            }
            addRawArchiveEntry(readme, data.inputStream())
        }
        val correctCrc = CRC32().apply { update(data) }.value
        assertRejected(withMetadata(data.size - 1L, correctCrc))
        assertRejected(withMetadata(data.size + 1L, correctCrc))
        assertRejected(withMetadata(data.size.toLong(), correctCrc xor 1))
    }

    @Test fun requiresExistingEmptyDestination() {
        val zip = archive { entry("$root/plugin.json", manifest) }
        val dest = temp.newFolder()
        val prior = dest.resolve("original").apply { writeText("keep") }
        assertThrows(IllegalArgumentException::class.java) { extract(zip, dest) }
        assertTrue(prior.isFile)
        assertEquals("keep", prior.readText())
        val missing = dest.resolve("missing")
        assertThrows(IllegalArgumentException::class.java) { extract(zip, missing) }
        assertFalse(missing.exists())
    }
}
