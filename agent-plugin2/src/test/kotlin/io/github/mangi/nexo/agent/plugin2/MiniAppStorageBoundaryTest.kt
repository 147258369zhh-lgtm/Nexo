package io.github.mangi.nexo.agent.plugin2

import android.app.Application
import java.io.File
import java.io.IOException
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assume.assumeNoException
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class MiniAppStorageBoundaryTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun legacyBackupIdsRetainTheirDirectoryAndCannotResolveTheRoot() {
        val root = temp.newFolder()
        val engine = MiniAppStorageEngine(root)
        val id = "com.example.mini"
        assertEquals(File(root, "$id/miniapp.db"), engine.dbFileFor(id))
        for (invalid in listOf("", ".", "..")) {
            assertThrows(IllegalArgumentException::class.java) { engine.appDirFor(invalid) }
        }
        engine.writeBase64(id, "data://nested/file", "YQ==")
        assertEquals("YQ==", engine.readBase64(id, "nested/file").getString("base64"))
        assertEquals(1L, engine.summary(id).privateFileBytes)
    }

    @Test fun privateBinaryLimitProtectsExistingContentOnFailedReplacement() {
        val storage = MiniAppStorageEngine(temp.newFolder())
        val id = "dev.storage"
        val params = org.json.JSONObject().put("path", "notes/item")
        fun execute(method: String) = MiniAppStorageCommands.execute(storage, id, method, params)
        params.put("base64", "YQ==")
        assertEquals(1, execute("files.writeBase64").getInt("size"))
        params.put("base64", "AAAA".repeat(8 * 1024 * 1024 / 3 + 1))
        assertThrows(IllegalArgumentException::class.java) { execute("files.writeBase64") }
        assertEquals("YQ==", execute("files.readBase64").getString("base64"))
        java.io.RandomAccessFile(storage.appDirFor(id).resolve("files/notes/item"), "rw").use {
            it.setLength(8L * 1024 * 1024 + 1)
        }
        assertThrows(IllegalArgumentException::class.java) { execute("files.readBase64") }
    }

    @Test fun commandSetMatchesPolicyAndRejectsUnrelatedMethods() {
        for (method in MiniAppStorageCommands.methods) {
            val expected = if (method.startsWith("files.")) MiniAppPermissions.FILES_PRIVATE else MiniAppPermissions.STORAGE
            assertEquals(expected, MiniAppMethodPolicy.requiredCapabilityFor(method))
        }
        val storage = MiniAppStorageEngine(temp.newFolder())
        assertThrows(IllegalStateException::class.java) {
            MiniAppStorageCommands.execute(storage, "dev.storage", "fs.read", org.json.JSONObject())
        }
    }

    private fun link(path: File, target: File) {
        try {
            Files.createSymbolicLink(path.toPath(), target.toPath())
        } catch (error: IOException) {
            assumeNoException("Symbolic link creation unavailable", error)
        } catch (error: UnsupportedOperationException) {
            assumeNoException(error)
        }
    }

    @Test fun linkedRootsAndAppDirectoriesNeverBecomeStorage() {
        val other = temp.newFolder()
        val parent = temp.newFolder()
        val id = "test.app"
        val root = File(parent, "data")
        val engine = MiniAppStorageEngine(root)
        link(root, other)
        assertThrows(IllegalArgumentException::class.java) { engine.appDirFor(id) }
        assertFalse(File(other, id).exists())
        Files.delete(root.toPath())
        root.mkdir()
        link(File(root, id), other)
        assertThrows(IllegalArgumentException::class.java) { engine.summary(id) }
        assertThrows(IllegalArgumentException::class.java) { engine.deleteAppData(id) }
        assertFalse(File(other, "files").exists())
    }

    @Test fun linkedDatabasesAndPrivateFilesAreNeverFollowed() {
        val id = "test.app"
        val engine = MiniAppStorageEngine(temp.newFolder())
        val dir = engine.appDirFor(id)
        val other = temp.newFolder()
        val target = File(other, "fixture").apply { writeText("unchanged") }
        for (suffix in listOf("", "-wal", "-shm", "-journal")) {
            val alias = File(dir, "miniapp.db$suffix")
            link(alias, target)
            assertThrows(IllegalArgumentException::class.java) { engine.kvGet(id, "key") }
            Files.delete(alias.toPath())
        }
        val files = File(dir, "files")
        link(files, other)
        assertThrows(IllegalArgumentException::class.java) { engine.readBase64(id, "fixture") }
        Files.delete(files.toPath())
        files.mkdir()
        link(File(files, "nested"), other)
        link(File(files, "linked"), target)
        assertThrows(IllegalArgumentException::class.java) { engine.writeBase64(id, "nested/fixture", "YQ==") }
        assertThrows(IllegalArgumentException::class.java) { engine.readBase64(id, "linked") }
        assertEquals(0L, engine.summary(id).privateFileBytes)
        assertEquals("unchanged", target.readText())
    }
}
