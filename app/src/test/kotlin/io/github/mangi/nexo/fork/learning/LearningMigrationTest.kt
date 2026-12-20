package io.github.mangi.nexo.fork.learning

import androidx.room.support.getSupportWrapper
import android.app.Application
import io.github.mangi.nexo.agent.memory.MemoryEntry
import io.github.mangi.nexo.agent.memory.MemoryGraphRepository
import io.github.mangi.nexo.agent.memory.MemoryJob
import io.github.mangi.nexo.agent.memory.MemoryReviewRepository
import io.github.mangi.nexo.storage.DatabaseRegistry
import io.github.zhh_lgtm.nexo.memory.MemoryTier
import io.github.zhh_lgtm.nexo.memory.SubjectMemory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36, 37], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class LearningMigrationTest {
    private val context = RuntimeEnvironment.getApplication()

    @Before
    fun reset() {
        DatabaseRegistry.deleteAllForTests(context)
    }

    @After
    fun close() {
        DatabaseRegistry.deleteAllForTests(context)
    }

    @Test
    fun coreV1SchemaPersistsScopedMemoryRulesGraphAndJobsAcrossReopen() = runBlocking(Dispatchers.IO) {
        val db = LearningDatabase.get(context)
        assertEquals(LEARNING_DATABASE_VERSION, db.getSupportWrapper().version)
        assertEquals(DatabaseRegistry.CORE_DB_VERSION, LEARNING_DATABASE_VERSION)

        val owner = SubjectMemory.access(conversationId = "scope-a")
        val other = SubjectMemory.access(conversationId = "scope-b")
        val repository = MemoryReviewRepository(db) { 1000L }
        val entry = requireNotNull(
            repository.propose(
                owner.owner,
                "long_term",
                "会议纪要格式",
                "标题使用深蓝色字体",
                "标题使用深蓝色字体",
                "v1-source",
                explicitlyRequested = true,
            ),
        )
        db.memoryDao().insertJob(MemoryJob("job-1", "conversation:a", "global", "text", 3))
        db.memoryDao().insert(
            MemoryEntry(
                id = "graph-row",
                scope = "project:nexus",
                layer = "project",
                topic = "推理路线",
                content = "Nexus -> 本地模型 -> Strata",
                evidence = "Nexus -> 本地模型 -> Strata",
                source = "project:nexus/msg:1",
                fingerprint = "fp-v1",
                status = "active",
                confidence = 0.9,
                createdAt = 1000L,
                updatedAt = 1000L,
            ),
        )
        val indexed = MemoryGraphRepository(db, db.memoryDao()).backfillMissingGraphData()
        assertTrue(indexed >= 1)

        DatabaseRegistry.closeAllForTests(context)
        val reopened = LearningDatabase.get(context)
        assertEquals(listOf(entry.id), MemoryReviewRepository(reopened).search(owner.readable, "深蓝色").map { it.id })
        assertTrue(MemoryReviewRepository(reopened).search(other.readable, "深蓝色").isEmpty())
        assertEquals("job-1", reopened.memoryDao().nextJob()?.id)
        val row = requireNotNull(reopened.memoryDao().entry("graph-row"))
        assertEquals(MemoryTier.L2_SPECIALIZED, row.resolvedTier())
        assertTrue(reopened.memoryDao().allActiveEdges().isNotEmpty())
        assertTrue(reopened.skillEvolutionDao().recipes().isEmpty())
    }
}
