package io.github.mangi.nexo.storage

import android.app.Application
import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class MemoryPromptUsageDaoTest {
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        DatabaseRegistry.deleteAllForTests(context)
    }

    @After
    fun tearDown() {
        DatabaseRegistry.deleteAllForTests(context)
    }

    @Test
    fun insertsAndReadsRecentAndIncludedPromptUsage() = runBlocking(Dispatchers.IO) {
        val dao = NexoCoreDatabase.get(context).memoryPromptUsageDao()
        dao.insertAll(
            listOf(
                row("entry-a", "old", submittedAt = 100L, included = true),
                row("entry-a", "new", submittedAt = 200L, included = false),
                row("entry-b", "new", submittedAt = 200L, included = true),
            ),
        )

        assertEquals(
            listOf("entry-b", "entry-a", "entry-a"),
            dao.recentAll(10).map { it.entryId },
        )
        assertEquals(
            listOf("new", "old"),
            dao.recentForEntry("entry-a", 10).map { it.version },
        )
        assertEquals(
            listOf("entry-a"),
            dao.betweenIncluded(100L, 200L).map { it.entryId },
        )

        dao.clear()
        assertEquals(emptyList<MemoryPromptUsageEntity>(), dao.recentAll(10))
    }

    private fun row(
        entryId: String,
        version: String,
        submittedAt: Long,
        included: Boolean,
    ) = MemoryPromptUsageEntity(
        entryId = entryId,
        scope = "global",
        version = version,
        sourceKind = "reviewed",
        operationId = "operation-$entryId-$version",
        model = "model",
        submittedAt = submittedAt,
        included = included,
    )
}
