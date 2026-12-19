package io.github.mangi.nexo.data.repository

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AgentMemoryStoreTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test fun interruptedLegacyAtomicWriteRecoversBackupBeforeReturningTheSnapshot() {
        val root = temporaryFolder.newFolder()
        val directory = java.io.File(root, "memory").apply { mkdirs() }
        java.io.File(directory, "MEMORY.md.bak").writeText("仍需保留的记忆")
        val recovered = AgentMemoryStore(root).snapshot()
        assertEquals("仍需保留的记忆", recovered.content)
        assertTrue(java.io.File(directory, "MEMORY.md").isFile)
    }

    @Test fun oversizedImportedMemoryIsRejectedWhileReadingAndPreservesTheFile() {
        val root = temporaryFolder.newFolder()
        val directory = java.io.File(root, "memory").apply { mkdirs() }
        val file = java.io.File(directory, "MEMORY.md")
        file.writeBytes(ByteArray(AgentMemoryStore.MAX_FILE_BYTES + 1))
        val failure = assertThrows(AgentMemoryException::class.java) { AgentMemoryStore(root).snapshot() }
        assertEquals("MEMORY_TOO_LARGE", failure.code)
        assertEquals(AgentMemoryStore.MAX_FILE_BYTES + 1L, file.length())
    }

    @Test
    fun utf8LimitIsMeasuredInBytesAndFailedWritePreservesOldFile() {
        val store = store()
        val original = store.replaceAll("安全内容")

        assertEquals(12, original.byteSize)
        assertThrows(AgentMemoryException::class.java) {
            store.replaceAll("a".repeat(AgentMemoryStore.MAX_FILE_BYTES + 1))
        }

        assertEquals(original, store.snapshot())
        assertEquals(
            AgentMemoryStore.MAX_FILE_BYTES,
            store.replaceAll("a".repeat(AgentMemoryStore.MAX_FILE_BYTES)).byteSize,
        )
    }

    @Test
    fun supportsPagingCaseInsensitiveSearchAndLineMetadata() {
        val store = store()
        store.replaceAll("# 核心记忆\n喜欢 Kotlin\n## 项目\nNexo Agent\n其他")

        val page = store.read(startLine = 3, maxChars = 20)
        assertEquals(3, page.startLine)
        assertTrue(page.content.startsWith("3: ## 项目"))
        assertTrue(page.hasMore)

        val search = store.read(query = "nexo agent", maxChars = 200)
        assertEquals(1, search.matchedLines)
        assertTrue(search.content.contains("4: Nexo Agent"))
        assertTrue(search.content.contains("3: ## 项目"))
        assertTrue(search.content.contains("5: 其他"))
        assertFalse(search.hasMore)
    }

    @Test
    fun mutationsAreAtomicRevisionCheckedAndCanDeleteOrClear() {
        val store = store()
        val initial = store.replaceAll("# 核心记忆\n旧偏好\n## 项目\n旧项目")

        val replaced = store.mutate(
            AgentMemoryMutation.ReplaceRange(
                revision = initial.revision,
                startLine = 2,
                endLine = 2,
                content = "新偏好",
            ),
        ) as AgentMemoryWriteResult.Success
        assertEquals("# 核心记忆\n新偏好\n## 项目\n旧项目", replaced.snapshot.content)

        val conflict = store.mutate(
            AgentMemoryMutation.Append(initial.revision, "## 冲突追加"),
        ) as AgentMemoryWriteResult.Conflict
        assertEquals(replaced.snapshot.revision, conflict.snapshot.revision)
        assertFalse(store.snapshot().content.contains("冲突追加"))

        val appended = store.mutate(
            AgentMemoryMutation.Append(replaced.snapshot.revision, "## 新章节\n内容"),
        ) as AgentMemoryWriteResult.Success
        val deleted = store.mutate(
            AgentMemoryMutation.ReplaceRange(
                revision = appended.snapshot.revision,
                startLine = 4,
                endLine = 4,
                content = "",
            ),
        ) as AgentMemoryWriteResult.Success
        assertFalse(deleted.snapshot.content.contains("旧项目"))

        val cleared = store.mutate(
            AgentMemoryMutation.Clear(deleted.snapshot.revision),
        ) as AgentMemoryWriteResult.Success
        assertEquals("", cleared.snapshot.content)
        assertEquals(0, cleared.snapshot.byteSize)
        assertEquals(0, cleared.snapshot.lineCount)
    }

    @Test fun concurrentStoresAcceptOnlyOneWriterForTheSameRevision() {
        val root = temporaryFolder.newFolder()
        val first = AgentMemoryStore(root)
        val second = AgentMemoryStore(root)
        val base = first.replaceAll("original")
        val start = java.util.concurrent.CyclicBarrier(2)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            val writes = listOf(first, second).mapIndexed { index, store ->
                pool.submit<AgentMemoryWriteResult> {
                    start.await(10, java.util.concurrent.TimeUnit.SECONDS)
                    store.replaceAllIfRevision("writer-$index", base.revision)
                }
            }.map { it.get(10, java.util.concurrent.TimeUnit.SECONDS) }
            val saved = writes.filterIsInstance<AgentMemoryWriteResult.Success>().single().snapshot
            assertEquals(saved, writes.filterIsInstance<AgentMemoryWriteResult.Conflict>().single().snapshot)
            assertEquals(saved, first.snapshot())
            assertEquals("1: ${saved.content}", second.read(startLine = Int.MIN_VALUE).content)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun malformedUtf8CannotBeOverwrittenByAMutationUsingReplacementCharacters() {
        val root = temporaryFolder.newFolder()
        val store = AgentMemoryStore(root)
        val old = store.replaceAll("original")
        val writeError = assertThrows(AgentMemoryException::class.java) {
            store.replaceAll("invalid" + 0xd800.toChar())
        }
        assertEquals("MEMORY_WRITE_FAILED", writeError.code)
        assertEquals(old, store.snapshot())
        val file = java.io.File(root, "memory/MEMORY.md")
        val broken = byteArrayOf(65, 66, 0xc3.toByte())
        file.writeBytes(broken)
        val error = assertThrows(AgentMemoryException::class.java) {
            store.mutate(AgentMemoryMutation.Append(old.revision, "more"))
        }
        assertEquals("MEMORY_READ_FAILED", error.code)
        org.junit.Assert.assertArrayEquals(broken, file.readBytes())
    }

    private fun store(): AgentMemoryStore = AgentMemoryStore(temporaryFolder.newFolder())

    @Test fun aDirectoryNameMustStayWithinTheStoreRoot() {
        val root = temporaryFolder.newFolder()
        assertThrows(IllegalArgumentException::class.java) { AgentMemoryStore(root, "../outside") }
        assertThrows(IllegalArgumentException::class.java) { AgentMemoryStore(root, "..") }
    }

    @Test fun mergingACharacterBackupHoldsTheRevisionLockUntilCommit() {
        val root = temporaryFolder.newFolder()
        val first = AgentMemoryStore(root)
        val second = AgentMemoryStore(root)
        val revision = first.replaceAll("before").revision
        val merging = java.util.concurrent.CountDownLatch(1)
        val entered = java.util.concurrent.CountDownLatch(1)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            val merge = pool.submit {
                first.mergeBackup("import") { old, incoming ->
                    merging.countDown()
                    check(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
                    "$old+$incoming"
                }
            }
            val write = pool.submit<AgentMemoryWriteResult> {
                check(merging.await(5, java.util.concurrent.TimeUnit.SECONDS))
                entered.countDown()
                second.replaceAllIfRevision("stale", revision)
            }
            merge.get(10, java.util.concurrent.TimeUnit.SECONDS)
            assertTrue(write.get(10, java.util.concurrent.TimeUnit.SECONDS) is AgentMemoryWriteResult.Conflict)
            assertEquals("before+import", first.snapshot().content)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun anAtomicFileSidecarCannotRedirectAWriteOutsideTheStore() {
        val root = temporaryFolder.newFolder()
        val outside = temporaryFolder.newFile().also { it.writeText("keep") }
        val store = AgentMemoryStore(root)
        store.replaceAll("original")
        val link = java.io.File(root, "memory/MEMORY.md.new").toPath()
        try {
            java.nio.file.Files.createSymbolicLink(link, outside.toPath())
        } catch (unavailable: Exception) {
            org.junit.Assume.assumeNoException(unavailable)
        }
        try {
            val error = assertThrows(AgentMemoryException::class.java) { store.replaceAll("unsafe") }
            assertEquals("MEMORY_PATH_INVALID", error.code)
            assertEquals("keep", outside.readText())
        } finally {
            java.nio.file.Files.deleteIfExists(link)
        }
        assertEquals("original", store.snapshot().content)
    }
}
