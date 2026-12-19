package io.github.mangi.nexo.agent.memory

import android.app.Application
import io.github.mangi.nexo.data.repository.LocalModelFormat
import io.github.mangi.nexo.data.repository.LocalModelRecord
import io.github.mangi.nexo.fork.learning.LearningDatabase
import io.github.mangi.nexo.storage.DatabaseRegistry
import io.github.zhh_lgtm.nexo.kernel.api.MemoryConflictResolution
import io.github.zhh_lgtm.nexo.memory.AgentMemoryScope
import io.github.zhh_lgtm.nexo.memory.MemoryRetrievalMode
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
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
class MemoryEmbeddingWiringTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private var now = 1_760_000_000_000L

    @Before
    fun setUp() {
        DatabaseRegistry.deleteAllForTests(context)
        MemoryEmbeddingRegistry.provider = null
        MemoryEmbeddingIndexer.scopeOverrideForTesting = null
    }

    @After
    fun tearDown() {
        MemoryEmbeddingIndexer.scopeOverrideForTesting = null
        MemoryEmbeddingRegistry.provider = null
        DatabaseRegistry.closeAllForTests(context)
    }

    @Test
    fun embeddingFinishedAfterForgetCannotRecreateDeletedVector() = runBlocking(Dispatchers.IO) {
        val dao = LearningDatabase.get(context).memoryDao()
        val entry = MemoryEntry(
            id = "late", scope = "global", layer = "long_term", topic = "项目", content = "离线记忆",
            evidence = "离线记忆", source = "fixture", fingerprint = "late", status = "active",
            createdAt = now, updatedAt = now,
        )
        dao.insert(entry)
        val provider = object : MemoryEmbeddingProvider {
            override val modelId = "test"
            override suspend fun embed(text: String): FloatArray {
                dao.update(entry.copy(status = "forgotten", topic = "", content = "", updatedAt = now + 1))
                return floatArrayOf(1f, 2f)
            }
        }
        assertFalse(SqliteEmbeddingSemanticScorer.indexEntryIfAvailable(dao, entry, provider))
        assertTrue(dao.embeddingsForEntries(listOf(entry.id)).isEmpty())
    }

    @Test
    fun installDefaultBridgeDegradesGracefullyWhenNoLocalEmbeddingModelIsConfigured() = runBlocking {
        val bridge = MemoryEmbeddingRegistry.installDefault(context, overwrite = true)
        assertTrue(bridge is LocalEmbeddingMemoryProvider)
        assertFalse(bridge.isReady())
        assertNull(bridge.embed("本地语义检索测试"))
        assertNull(SqliteEmbeddingSemanticScorer.ifAvailable(context))
    }

    @Test
    fun localEmbeddingMemoryProviderDelegatesWhenReadyAndCatchesNonFatalErrors(): Unit = runBlocking {
        val sampleRecord = LocalModelRecord(
            id = "embeddinggemma-2-litert-lm",
            displayName = "EmbeddingGemma 2",
            fileName = "embeddinggemma-2.litertlm",
            sizeBytes = 1024L,
            sha256 = "abcdef1234567890abcdef1234567890",
            format = LocalModelFormat.LITERT_LM,
            inputModalities = listOf("text"),
            outputModalities = listOf("embedding"),
        )
        val okBridge = LocalEmbeddingMemoryProvider(
            appContext = context,
            resolveReadyRecord = { sampleRecord },
            embedder = { _, _, _ -> floatArrayOf(0.8f, 0.2f, 0.0f, 0.4f) },
        )
        assertTrue(okBridge.isReady())
        assertEquals("local:embeddinggemma-2-litert-lm:abcdef123456", okBridge.modelId)
        val vec = checkNotNull(okBridge.embed("架构规范"))
        assertEquals(4, vec.size)
        assertNull(okBridge.embed("   "))

        val failingBridge = LocalEmbeddingMemoryProvider(
            appContext = context,
            resolveReadyRecord = { sampleRecord },
            embedder = { _, _, _ -> error("embedding process crashed") },
        )
        assertNull(failingBridge.embed("故障容错测试"))

        val cancellingBridge = LocalEmbeddingMemoryProvider(
            appContext = context,
            resolveReadyRecord = { sampleRecord },
            embedder = { _, _, _ -> throw CancellationException("cancelled") },
        )
        assertThrows(CancellationException::class.java) {
            runBlocking { cancellingBridge.embed("取消传播测试") }
        }
        Unit
    }

    @Test
    fun memoryWriteCorrectAndConflictResolutionTriggerAsyncVectorIndexing() = runBlocking(Dispatchers.IO) {
        val db = LearningDatabase.get(context)
        val dao = db.memoryDao()
        val repo = MemoryReviewRepository(db) { now }
        val scope = AgentMemoryScope.project("embed-async")
        val embedCalls = AtomicInteger(0)
        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        MemoryEmbeddingIndexer.scopeOverrideForTesting = testScope
        MemoryEmbeddingRegistry.provider = object : MemoryEmbeddingProvider {
            override val modelId: String = "local:test-embed:1234567890ab"
            override suspend fun embed(text: String): FloatArray {
                embedCalls.incrementAndGet()
                return when {
                    text.contains("量子") || text.contains("超导") -> floatArrayOf(0.95f, 0.15f, 0.05f, 0.0f)
                    text.contains("陶瓷") || text.contains("釉面") -> floatArrayOf(0.10f, 0.95f, 0.05f, 0.0f)
                    else -> floatArrayOf(0.10f, 0.10f, 0.95f, 0.10f)
                }
            }
        }

        try {
            suspend fun drainAsyncIndexing() {
                testScope.coroutineContext[kotlinx.coroutines.Job]?.children?.toList()?.joinAll()
            }

            // 1. writeActive triggers async vector indexing
            val written = requireNotNull(
                repo.writeActive(
                    scope = scope,
                    layer = "project",
                    topic = "材料选型",
                    content = "高频电路板优先采用超导合金导轨",
                    evidence = "高频电路板优先采用超导合金导轨",
                    source = "project:embed-async/msg:1",
                    origin = MemoryWriteOrigin.USER,
                ),
            )
            drainAsyncIndexing()
            val writtenRow = dao.embeddingsForEntries(listOf(written.id)).singleOrNull()
            assertNotNull("writeActive must async-index embedding row", writtenRow)
            assertEquals("local:test-embed:1234567890ab", writtenRow?.modelId)

            // 2. correct() triggers async vector indexing on the new corrected record
            now += 1_000L
            assertNull(repo.correct(written.id, written.updatedAt, "高频电路板升级为超导低温复合导轨"))
            drainAsyncIndexing()
            val corrected = repo.active(listOf(scope)).single { it.supersedes == written.id }
            val correctedRow = dao.embeddingsForEntries(listOf(corrected.id)).singleOrNull()
            assertNotNull("correct() must async-index replacement entry", correctedRow)

            // 3. propose(..., autoActivateWhenUnconflicted = true) + resolveConflict(MERGE_EDIT) triggers async indexing
            now += 1_000L
            val conflict = requireNotNull(
                repo.propose(
                    scope = scope,
                    layer = "project",
                    topic = "材料选型",
                    content = "高频电路板改为陶瓷绝缘基板",
                    evidence = "高频电路板改为陶瓷绝缘基板",
                    source = "project:embed-async/msg:2",
                    autoActivateWhenUnconflicted = true,
                ),
            )
            assertEquals("conflict", conflict.status)
            now += 1_000L
            assertNull(
                repo.resolveConflict(
                    candidateId = conflict.id,
                    resolution = MemoryConflictResolution.MERGE_EDIT,
                    mergedTopic = "材料选型",
                    mergedContent = "高频电路板主通道使用超导导轨，外层包裹釉面陶瓷保护层",
                ),
            )
            drainAsyncIndexing()
            val mergedRow = dao.embeddingsForEntries(listOf(conflict.id)).singleOrNull()
            assertNotNull("resolveConflict(MERGE_EDIT) must async-index merged entry", mergedRow)
            assertTrue(embedCalls.get() >= 3)

            // Semantic search using synonym ("量子") with zero lexical overlap hits the auto-indexed entry
            val scorer = requireNotNull(SqliteEmbeddingSemanticScorer.ifAvailable(context))
            val result = repo.searchExplained(listOf(scope), "量子", limit = 5, semanticScorer = scorer)
            assertEquals(MemoryRetrievalMode.HYBRID, result.mode)
            assertEquals(conflict.id, result.entries.single().entry.id)
        } finally {
            testScope.cancel()
        }
    }
}
