package io.github.mangi.nexo.agent.memory

import android.app.Application
import io.github.mangi.nexo.agent.memory.kb.KnowledgeBaseRepository
import io.github.mangi.nexo.agent.memory.kb.KnowledgeDocumentGraph
import io.github.mangi.nexo.agent.memory.kb.LegacyKnowledgeGraphRepair
import io.github.mangi.nexo.fork.learning.LearningPolicy
import io.github.mangi.nexo.storage.DatabaseRegistry
import io.github.mangi.nexo.storage.NexoCoreDatabase
import kotlinx.coroutines.Dispatchers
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
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class KnowledgeDocumentGraphTest {
    private val context = RuntimeEnvironment.getApplication()

    @Before fun reset() = DatabaseRegistry.deleteAllForTests(context)
    @After fun close() = DatabaseRegistry.deleteAllForTests(context)

    @Test
    fun referencesAndTagsUseExistingDocumentsAndDisappearWithTheirOwner() = runBlocking(Dispatchers.IO) {
        val first = KnowledgeBaseRepository.ingestMarkdown(context, "阅读笔记", "参见《书单》 #读书", "manual")
        val second = KnowledgeBaseRepository.ingestMarkdown(context, "书单", "书名列表", "manual", tags = "读书")
        val solo = KnowledgeBaseRepository.ingestMarkdown(context, "无引用", "单独一页", "manual")
        val graph = KnowledgeDocumentGraph.observe(NexoCoreDatabase.get(context).knowledgeBaseDao())
        val before = graph.first()
        assertEquals(3, before.edges.size)
        assertTrue(before.edges.any { it.sourceId == "doc:" + first.id && it.targetId == "doc:" + second.id && it.relation == "引用" })
        assertEquals(0, before.nodes.single { it.id == "doc:" + solo.id }.degree)
        KnowledgeBaseRepository.deleteDocument(context, second.id)
        val after = graph.first()
        assertEquals(1, after.edges.size)
        assertFalse(after.nodes.any { it.id == "doc:" + second.id })
    }

    @Test
    fun knowledgeSearchFindsDocumentsByTags() = runBlocking(Dispatchers.IO) {
        val doc = KnowledgeBaseRepository.ingestMarkdown(
            context = context,
            title = "检索标签回归",
            markdown = "正文不包含标签值。",
            sourceType = "manual",
            tags = "tag-only-needle",
        )

        val result = KnowledgeBaseRepository.search(context, "tag-only-needle", limit = 1).single()

        assertEquals(doc.id, result.documentId)
    }

    @Test
    fun importsPreserveMemoryEntityAndOldCollisionsCanBeRepaired() = runBlocking(Dispatchers.IO) {
        val db = NexoCoreDatabase.get(context)
        val dao = db.memoryDao()
        val canonical = "compose"
        val stableId = "ent:" + LearningPolicy.evidenceHash(canonical).take(24)
        val entity = MemoryEntityNode(stableId, canonical, "Compose", "tech", "global", updatedAt = 10)
        val other = entity.copy(id = "other", canonicalName = "kotlin", displayName = "Kotlin")
        dao.upsertEntities(listOf(entity, other))
        dao.insert(MemoryEntry("owner", "global", "global", "主题", "正文", "证据", "source", "fp", createdAt = 10, updatedAt = 10))
        dao.insertEdges(listOf(MemoryEntityEdge("edge", stableId, other.id, "依赖", entryId = "owner", scope = "global", validFrom = 10, createdAt = 10)))
        val doc = KnowledgeBaseRepository.ingestMarkdown(context, "Compose", "文档", "manual")
        assertEquals(stableId, dao.entitiesByCanonicalNames(listOf(canonical)).single().id)
        val legacy = entity.copy(id = "kb:" + doc.id, kind = "knowledge_doc")
        dao.upsertEntities(listOf(legacy))
        dao.insertEdges(listOf(MemoryEntityEdge("linkedLater", other.id, legacy.id, "使用", entryId = "owner", scope = "global", validFrom = 10, createdAt = 10)))
        val sqlite = db.openHelper.writableDatabase
        LegacyKnowledgeGraphRepair.run(sqlite)
        LegacyKnowledgeGraphRepair.run(sqlite)
        assertEquals(stableId, dao.entitiesByCanonicalNames(listOf(canonical)).single().id)
        assertTrue(dao.allEdges().all { (it.sourceEntityId == stableId || it.targetEntityId == stableId) })
        assertEquals(2, dao.allEdges().size)
    }
}
