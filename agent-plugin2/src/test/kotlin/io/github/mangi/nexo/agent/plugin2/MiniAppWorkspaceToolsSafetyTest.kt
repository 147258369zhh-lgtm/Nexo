package io.github.mangi.nexo.agent.plugin2

import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNoException
import org.junit.Test

class MiniAppWorkspaceToolsSafetyTest {
    private fun tools(root: java.io.File) = MiniAppWorkspaceTools(
        { root }, { error("artifact registration must be disabled") }, { "application/octet-stream" },
    )

    private fun write(tool: MiniAppWorkspaceTools, content: String, append: Boolean = false) = runBlocking {
        tool.execute("workspace.writeText", JSONObject().put("path", "file.txt").put("content", content)
            .put("append", append).put("registerArtifact", false))
    }

    @Test fun appendAcrossInstancesEnforcesLimit() {
        val root = Files.createTempDirectory("workspace-limit").toFile()
        try {
            val first = tools(root)
            val second = tools(root)
            write(first, "a".repeat(2 * 1024 * 1024 - 1))
            val pool = Executors.newFixedThreadPool(2)
            val start = CountDownLatch(1)
            try {
                val results = listOf(first, second).map { tool ->
                    pool.submit<Boolean> {
                        start.await()
                        try { write(tool, "b", true); true } catch (_: Plugin2InvocationDenied) { false }
                    }
                }
                start.countDown()
                assertEquals(1, results.count { it.get(30, TimeUnit.SECONDS) })
                assertEquals(2L * 1024 * 1024, root.resolve("file.txt").length())
            } finally { pool.shutdownNow() }
        } finally { root.deleteRecursively() }
    }

    @Test fun readsHonorActualLimitAndTextNeverEndsInHalfASurrogatePair() = runBlocking {
        val root = Files.createTempDirectory("workspace-content").toFile()
        try {
            val tool = tools(root)
            val file = root.resolve("file.txt")
            file.writeText("a😀b")
            val result = tool.execute("workspace.readText", JSONObject().put("path", "file.txt").put("maxChars", 2))
            assertEquals("a", result.getString("content"))
            assertTrue(result.getBoolean("truncated"))
            val denied = org.junit.Assert.assertThrows(Plugin2InvocationDenied::class.java) {
                tool.readBounded(file, 5, "/workspace/file.txt")
            }
            assertEquals("PLUGIN2_WORKSPACE_FILE_TOO_LARGE", denied.code)
        } finally { root.deleteRecursively() }
    }

    @Test fun binaryAndTextRejectOversizedFile() = runBlocking {
        val root = Files.createTempDirectory("workspace-read").toFile()
        try {
            root.resolve("file.txt").writeBytes(ByteArray(2 * 1024 * 1024 + 1))
            val tool = tools(root)
            for (method in listOf("workspace.readText", "workspace.readBinary")) {
                var denied = false
                try { tool.execute(method, JSONObject().put("path", "file.txt")) }
                catch (_: Plugin2InvocationDenied) { denied = true }
                assertTrue(denied)
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun previouslyResolvedParentCannotRedirectReadsOrWrites() {
        val root = Files.createTempDirectory("workspace-parent").toFile()
        val outside = Files.createTempDirectory("workspace-other").toFile()
        val parent = root.resolve("notes")
        try {
            val tool = tools(root)
            assertTrue(parent.mkdir())
            val (target, guest) = tool.resolveConfinedPath("notes/item", allowRoot = false)
            outside.resolve("item").writeText("private")
            assertTrue(parent.delete())
            try { Files.createSymbolicLink(parent.toPath(), outside.toPath()) }
            catch (e: java.io.IOException) { assumeNoException(e) }
            org.junit.Assert.assertThrows(Plugin2InvocationDenied::class.java) { tool.readBounded(target, 10, guest) }
            org.junit.Assert.assertThrows(Plugin2InvocationDenied::class.java) { tool.writeConfined(target, byteArrayOf(1), 10) }
            assertEquals("private", outside.resolve("item").readText())
        } finally {
            Files.deleteIfExists(parent.toPath())
            root.deleteRecursively()
            outside.deleteRecursively()
        }
    }

    @Test fun listOmitsEscapingSymlinks() = runBlocking {
        val root = Files.createTempDirectory("workspace-list").toFile()
        val outside = Files.createTempFile("workspace-outside", ".txt")
        try {
            try { Files.createSymbolicLink(root.resolve("escape").toPath(), outside) }
            catch (e: Exception) { assumeNoException(e) }
            root.resolve("inside").writeText("ok")
            val entries = tools(root).execute("workspace.list", JSONObject()).getJSONArray("entries")
            val names = (0 until entries.length()).map { entries.getJSONObject(it).getString("name") }
            assertTrue(names.contains("inside"))
            assertFalse(names.contains("escape"))
        } finally { root.deleteRecursively(); Files.deleteIfExists(outside) }
    }
}
