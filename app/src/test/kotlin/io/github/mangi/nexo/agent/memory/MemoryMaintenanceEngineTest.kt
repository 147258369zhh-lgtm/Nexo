package io.github.mangi.nexo.agent.memory

import android.app.Application
import androidx.room.Room
import io.github.mangi.nexo.agent.model.AgentModelFailure
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.model.SimpleModelCallControl
import io.github.mangi.nexo.fork.learning.LearningDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36, 37], application = Application::class)
class MemoryMaintenanceEngineTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var db: LearningDatabase
    private val dao get() = db.memoryDao()
    private val job = MemoryJob(
        "job", "conversation:chat-1/msg:1", "global\nconversation:chat-1",
        "Nexo 项目发布前必须跑 checkNexoArchitecture", System.currentTimeMillis(),
    )
    private val decision = MemoryExtractionDecision(
        action = MemoryExtractionAction.ADD,
        item = ExtractedMemory(
            target = "memory", scope = "project", layer = "project", kind = "fact",
            topic = "Nexo 构建约定", content = job.text, evidence = "发布前必须跑 checkNexoArchitecture",
        ),
        domain = "project",
    )
    private val controllers = mutableListOf<SimpleModelCallControl>()
    private var beforeCommit: suspend () -> Unit = {}
    private var extractResult: () -> List<MemoryExtractionDecision> = { listOf(decision) }
    private var busy = false
    private var active = false
    private class BackupBusy : IllegalStateException()

    @Before
    fun setup() {
        db = Room.inMemoryDatabaseBuilder(context, LearningDatabase::class.java).allowMainThreadQueries().build()
    }

    @After
    fun close() = db.close()

    private fun engine() = object : MemoryMaintenanceEngine<LearningDatabase, SimpleModelCallControl>(
        context = context,
        activeRun = { active },
        database = { db },
        daoFor = LearningDatabase::memoryDao,
        repository = { MemoryReviewRepository(it) },
        enabled = { true },
        model = { ModelConfig(baseUrl = "", apiKey = "", model = "test", systemPrompt = "") },
        controllerFor = { SimpleModelCallControl().also { controllers += it } },
        scorer = { null },
        provider = { null },
        isBackupBusy = { it is BackupBusy },
        settingsStore = MemoryAutomationSettingsStore,
    ) {
        override suspend fun <T> exclusive(block: suspend () -> T): T = block()

        override suspend fun <T> transaction(db: LearningDatabase, block: suspend (MemoryReviewStore) -> T): T {
            if (busy) throw BackupBusy()
            return MemoryReviewRepository.transaction(db) { writer ->
                val result = block(writer)
                beforeCommit()
                result
            }
        }

        override suspend fun nightly(settings: MemoryAutomationSettings, db: LearningDatabase, manual: Boolean, now: Long) = null
        override fun blocked(settings: MemoryAutomationSettings, config: ModelConfig, manual: Boolean, budgetExhausted: Boolean) = null
        override suspend fun scopeKeys(keys: List<String>) = keys
        override suspend fun knownProjects() = emptyMap<String, String>()
        override fun extract(
            config: ModelConfig, job: MemoryJob, keys: List<String>, existing: List<MemoryEntry>,
            controller: SimpleModelCallControl,
        ) = extractResult()
    }

    @Test
    fun interruptedNonemptyDecisionRollsBackBeforePublishingAndCanRunAgain() = runBlocking {
        val events = mutableListOf<String>()
        val previous = MemoryReviewRepository.onMemoryUpdatedForTests
        MemoryReviewRepository.onMemoryUpdatedForTests = { row, _ -> events += row.id }
        try {
            dao.insertJob(job)
            val pass = engine()
            beforeCommit = {
                assertEquals("done", dao.job(job.id)?.status)
                assertEquals("active", dao.entries().single().status)
                assertTrue(events.isEmpty())
                throw CancellationException("cancel before commit")
            }
            val failure = runCatching { pass.run(manual = true) }.exceptionOrNull()
            assertTrue(failure.toString(), failure is CancellationException)
            assertTrue(controllers.single().isCancelled)
            assertTrue(events.isEmpty())
            assertTrue(dao.entries().isEmpty())
            assertEquals("queued", dao.job(job.id)?.status)
            assertEquals(job.text, dao.job(job.id)?.text)
            beforeCommit = {}
            assertEquals(MemoryMaintenanceEngine.Outcome.COMPLETE, pass.run(manual = true))
            assertEquals("done", dao.job(job.id)?.status)
            assertEquals(dao.entries().single().id, events.single())
            assertTrue(controllers.all { it.isCancelled })
        } finally {
            MemoryReviewRepository.onMemoryUpdatedForTests = previous
        }
    }

    @Test
    fun busyCommitLeavesJobRecoverableAndBudgetDenialSpendsNoExtraAttempt() = runBlocking {
        dao.insertJob(job)
        val pass = engine()
        active = true
        assertEquals(MemoryMaintenanceEngine.Outcome.RETRY, pass.run(manual = true))
        assertEquals(job, dao.job(job.id))
        assertTrue(controllers.isEmpty())
        active = false
        busy = true
        assertEquals(MemoryMaintenanceEngine.Outcome.RETRY, pass.run(manual = true))
        assertEquals("running", dao.job(job.id)?.status)
        assertEquals(1, dao.job(job.id)?.attempts)
        busy = false
        extractResult = { throw AgentModelFailure("MODEL_COST_LIMIT", false, "denied") }
        assertEquals(MemoryMaintenanceEngine.Outcome.COMPLETE, pass.run(manual = true))
        val deferred = requireNotNull(dao.job(job.id))
        assertEquals("queued", deferred.status)
        assertEquals(1, deferred.attempts)
        assertEquals(job.text, deferred.text)
        assertEquals("预算不足，等待下次空闲", deferred.detail)
        assertTrue(controllers.all { it.isCancelled })
    }

    @Test
    fun transientFailureRetriesUntilThirdAttemptThenClearsSource() = runBlocking {
        dao.insertJob(job)
        extractResult = { error("unavailable") }
        val pass = engine()
        repeat(2) {
            assertEquals(MemoryMaintenanceEngine.Outcome.RETRY, pass.run(manual = true))
            assertEquals(job.text, dao.job(job.id)?.text)
        }
        assertEquals(MemoryMaintenanceEngine.Outcome.COMPLETE, pass.run(manual = true))
        val failed = requireNotNull(dao.job(job.id))
        assertEquals(3, failed.attempts)
        assertEquals("failed", failed.status)
        assertEquals("", failed.text)
        assertEquals(3, controllers.size)
        assertTrue(controllers.all { it.isCancelled })
    }
}
