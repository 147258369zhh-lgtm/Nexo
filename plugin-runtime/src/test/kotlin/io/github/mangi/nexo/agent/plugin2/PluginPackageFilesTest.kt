package io.github.mangi.nexo.agent.plugin2

import java.io.File
import java.io.IOException
import java.util.zip.ZipFile
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PluginPackageFilesTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun stagedFilesAndSnapshotRetainBinaryContentsAndSourceComment() {
        val source = temp.newFolder()
        val staged = temp.newFolder()
        val snapshots = temp.newFolder()
        val restored = temp.newFolder()
        val bytes = ByteArray(24000) { it.toByte() }
        val asset = "assets/图片.bin"
        source.resolve("assets").mkdir()
        source.resolve(asset).writeBytes(bytes)
        PluginPackageFiles.copyDirectory(source, staged)
        PluginPackageFiles.snapshot(staged, snapshots, "1.0", "fixture-source")
        val archive = snapshots.resolve("1.0.zip")
        ZipFile(archive).use { assertEquals("fixture-source", it.comment) }
        archive.inputStream().use { PluginPackageFiles.extract(it, restored) }
        assertArrayEquals(bytes, restored.resolve(asset).readBytes())
    }

    @Test fun onlyFiveNewestArchivesAreRetained() {
        val source = temp.newFolder()
        val snapshots = temp.newFolder()
        source.resolve("plugin.json").writeText("{}")
        val unrelated = snapshots.resolve("readme.txt").apply { writeText("keep") }
        repeat(6) { i ->
            PluginPackageFiles.snapshot(source, snapshots, "v$i", null)
            assertTrue(snapshots.resolve("v$i.zip").setLastModified(1000L * (i + 1)))
        }
        assertEquals(listOf("v5", "v4", "v3", "v2", "v1"), PluginPackageFiles.versions(snapshots))
        assertFalse(snapshots.resolve("v0.zip").exists())
        assertEquals("keep", unrelated.readText())
    }

    @Test fun failedSnapshotPublicationRemovesTemporaryFiles() {
        val snapshots = temp.newFolder()
        val blocked = File(snapshots, "v1.zip").apply { mkdir() }
        blocked.resolve("marker").writeText("keep")
        assertThrows(IOException::class.java) {
            PluginPackageFiles.snapshot(temp.newFolder(), snapshots, "v1", null)
        }
        assertEquals(listOf(blocked), snapshots.listFiles()!!.toList())
        assertEquals("keep", blocked.resolve("marker").readText())
        assertTrue(PluginPackageFiles.versions(snapshots).isEmpty())
    }
}
