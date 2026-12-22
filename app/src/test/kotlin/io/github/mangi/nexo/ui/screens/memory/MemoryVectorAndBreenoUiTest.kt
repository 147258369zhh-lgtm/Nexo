package io.github.mangi.nexo.ui.screens.memory

import android.content.ComponentName
import io.github.mangi.nexo.agent.memory.BreenoSyncState
import io.github.mangi.nexo.agent.memory.MemoryEmbeddingProvider
import io.github.mangi.nexo.agent.memory.MemoryEmbeddingRegistry
import io.github.mangi.nexo.agent.memory.MemoryJob
import io.github.mangi.nexo.agent.memory.MemoryReviewRepository
import io.github.mangi.nexo.agent.memory.MemoryWriteOrigin
import io.github.mangi.nexo.application.memory.MemoryWorkspaceFacade
import io.github.mangi.nexo.data.datastore.SettingsDataStore
import io.github.mangi.nexo.data.repository.ProviderRepository
import io.github.mangi.nexo.data.repository.testProviderApiKeyCipher
import io.github.mangi.nexo.fork.learning.LearningDatabase
import io.github.mangi.nexo.fork.tasks.TaskTestApplication
import io.github.mangi.nexo.storage.DatabaseRegistry
import io.github.mangi.nexo.ui.model.AgentMemoryUiState
import io.github.zhh_lgtm.nexo.kernel.api.BreenoSyncCursor
import io.github.zhh_lgtm.nexo.kernel.api.BreenoSyncPolicy
import io.github.zhh_lgtm.nexo.memory.AgentMemoryScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = TaskTestApplication::class, qualifiers = "zh-rCN-w411dp-h896dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class MemoryVectorAndBreenoUiTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        Shadows.shadowOf(context).declareComponentUnbindable(
            ComponentName(context, "androidx.room.MultiInstanceInvalidationService"),
        )
        DatabaseRegistry.deleteAllForTests(context)
        SettingsDataStore.init(context)
        ProviderRepository.init(context, testProviderApiKeyCipher())
        MemoryEmbeddingRegistry.provider = null
    }

    @After
    fun tearDown() {
        MemoryEmbeddingRegistry.provider = null
        DatabaseRegistry.closeAllForTests(context)
    }

    @Test
    fun facadeReportsVectorIndexCoverageAndBackfillsMissingEmbeddings() = runBlocking {
        val db = LearningDatabase.get(context)
        val repo = MemoryReviewRepository(db)
        repo.writeActive(
            scope = AgentMemoryScope.GLOBAL,
            layer = "core",
            topic = "架构规范",
            content = "所有 UI 界面禁止直接访问底层数据库或 DAO。",
            evidence = "UI 与存储解耦",
            source = "conversation:vec-1",
            sourceRef = "conversation:vec-1",
            origin = MemoryWriteOrigin.USER,
        )
        repo.writeActive(
            scope = AgentMemoryScope.GLOBAL,
            layer = "long_term",
            topic = "构建规范",
            content = "发版前必须执行 checkNexoArchitecture 门禁。",
            evidence = "架构门禁",
            source = "conversation:vec-2",
            sourceRef = "conversation:vec-2",
            origin = MemoryWriteOrigin.USER,
        )
        db.memoryDao().insertJob(
            MemoryJob(
                id = "job-queue-1",
                source = "conversation",
                scopes = "global",
                text = "待整理记忆片段",
                createdAt = System.currentTimeMillis(),
                status = "queued",
            ),
        )

        val facade = MemoryWorkspaceFacade(context)
        assertEquals(1, facade.observeQueueSize().first())

        val fallbackStatus = facade.readVectorIndexStatus()
        assertFalse(fallbackStatus.active)
        assertEquals(0, fallbackStatus.indexedCount)
        assertEquals(2, fallbackStatus.totalActiveCount)

        MemoryEmbeddingRegistry.provider = object : MemoryEmbeddingProvider {
            override val modelId: String = "test-embedding-v1"
            override fun isReady(): Boolean = true
            override suspend fun embed(text: String): FloatArray = floatArrayOf(0.5f, 0.5f, 0.5f, 0.5f)
        }

        val beforeBackfill = facade.readVectorIndexStatus()
        assertTrue(beforeBackfill.active)
        assertEquals("test-embedding-v1", beforeBackfill.modelDisplayName)
        assertEquals(0, beforeBackfill.indexedCount)
        assertEquals(2, beforeBackfill.missingCount)

        val (indexedNow, afterBackfill) = facade.backfillVectorEmbeddings()
        assertEquals(2, indexedNow)
        assertEquals(2, afterBackfill.indexedCount)
        assertEquals(0, afterBackfill.missingCount)
    }

    @Test
    fun memoryHomeDisplaysVectorIndexCardSkillEvolutionLabelAndLocalModelsShortcut() {
        var openedLocalModels = false
        MemoryEmbeddingRegistry.provider = object : MemoryEmbeddingProvider {
            override val modelId: String = "test-embedding-v1"
            override fun isReady(): Boolean = true
            override suspend fun embed(text: String): FloatArray = floatArrayOf(1f, 0f, 0f, 0f)
        }
        MemoryLearningPresentationTest.Panel {
            AgentMemoryScreen(
                state = AgentMemoryUiState(isLoading = false),
                onAction = {},
                onOpenLocalModels = { openedLocalModels = true },
            )
        }.use { panel ->
            panel.await { panel.texts().containsAll(listOf("记忆与知识库", "记忆", "个人长期记忆")) }
            assertTrue(panel.texts().containsAll(listOf("本地知识库", "知识库图谱")))
            panel.scrollUntil("Skill 进化与版本")
            assertTrue("Skill 进化与版本" in panel.texts())
            val label = "本地向量索引已启用 · 点击了解"
            // The compact row is composed with the memory group. Its Room query runs on
            // Dispatchers.IO and can finish after the virtual scroll clock reaches the end.
            panel.await { label in panel.texts() }
            panel.scrollUntil(label, requireVisible = true)
            assertFalse("补全向量索引" in panel.texts())
            panel.click(label)
            panel.await { panel.texts().any { "test-embedding-v1" in it && "已索引" in it } && "补全向量索引" in panel.texts() }
            panel.scrollUntil("本地模型", requireVisible = true)
            panel.click("本地模型")
            assertTrue(openedLocalModels)
        }
    }

    @Test
    fun keywordFallbackIsCompactAndDetailsCanBeClosed() {
        MemoryLearningPresentationTest.Panel {
            AgentMemoryScreen(state = AgentMemoryUiState(isLoading = false), onAction = {})
        }.use { panel ->
            val label = "关键词检索模式 · 点击了解"
            panel.await { "本地知识库" in panel.texts() && label in panel.texts() }
            panel.scrollUntil(label, requireVisible = true)
            assertFalse("本地模型" in panel.texts())
            panel.click(label)
            panel.await { "未配置端侧 Embedding 模型，当前使用关键词检索" in panel.texts() }
            panel.click(label)
            panel.await { "本地模型" !in panel.texts() }
        }
    }

    @Test
    fun breenoSyncCardShowsRetryOnLoadErrorAndSystemEnhanceCtaWhenHookDisabled() {
        var failRead = true
        var openedSystemEnhance = false
        MemoryLearningPresentationTest.Panel {
            ColorOsBreenoSyncCard(
                onOpenSystemEnhance = { openedSystemEnhance = true },
                readStateOverride = {
                    if (failRead) error("simulated breeno state read error")
                    BreenoSyncState(
                        policy = BreenoSyncPolicy(enabled = false, intervalDays = 3),
                        cursor = BreenoSyncCursor(),
                        hookEnabled = false,
                        lastStatus = "Hook 未启用",
                        lastError = "",
                    )
                },
            )
        }.use { panel ->
            panel.await { "读取失败" in panel.texts() && "重试" in panel.texts() }
            failRead = false
            panel.click("重试")
            panel.await { "前往系统增强开启 Hook" in panel.texts() }
            panel.click("前往系统增强开启 Hook")
            assertTrue(openedSystemEnhance)
        }
    }
}
