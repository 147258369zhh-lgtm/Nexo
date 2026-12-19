package io.github.zhh_lgtm.nexo.memory

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryV2CoreTest {
    private data class StubEntry(
        override val id: String,
        override val scope: String,
        override val status: String = "active",
        override val expiresAt: Long? = null,
        override val topic: String,
        override val content: String,
        override val evidence: String = content,
        override val source: String = "$scope/msg:1",
        override val updatedAt: Long = 10_000L,
    ) : MemoryRetrievalEntry

    @Test
    fun dualDimensionTaxonomyMapsLegacyLayersAccurately() {
        assertEquals(MemoryTier.L0_CORE, MemoryTaxonomy.resolveTier("global", "core"))
        assertEquals(MemoryTier.L2_SPECIALIZED, MemoryTaxonomy.resolveTier("project:nexo", "project"))
        assertEquals(MemoryTier.L3_EVENT, MemoryTaxonomy.resolveTier("conversation:c1", "working"))
        assertEquals(MemoryTier.L1_LONG_TERM, MemoryTaxonomy.resolveTier("global", "long_term"))

        assertEquals(MemoryDomain.EXPERIENCE, MemoryTaxonomy.resolveDomain("project:nexo", "experience", "", "构建技巧", "先跑单元测试"))
        assertEquals(MemoryDomain.PROJECT, MemoryTaxonomy.resolveDomain("project:nexo", "project", "", "技术栈", "使用 Kotlin"))
        assertEquals(MemoryDomain.KNOWLEDGE, MemoryTaxonomy.resolveDomain("global", "long_term", "", "SQLite 索引", "配置向量检索"))
        assertEquals(MemoryDomain.USER, MemoryTaxonomy.resolveDomain("global", "core", "", "回复偏好", "回复尽量简洁"))
    }

    @Test
    fun lifecycleScorerPromotesFrequentEventsAndArchivesStaleLowImportance() {
        val now = 100L * 86_400_000L
        val hot = MemoryLifecycleScorer.score(0.85, 0.9, 0.8, accessCount = 12, lastAccessedAt = now - 86_400_000L, updatedAt = now - 86_400_000L, now = now)
        val cold = MemoryLifecycleScorer.score(0.25, 0.6, 0.2, accessCount = 0, lastAccessedAt = 0L, updatedAt = now - 60L * 86_400_000L, now = now)
        assertTrue(hot > cold + 0.35)

        assertEquals(MemoryTier.L1_LONG_TERM, MemoryLifecycleScorer.shouldPromote(MemoryTier.L3_EVENT, accessCount = 4, confidence = 0.85, importance = 0.7))
        assertNull(MemoryLifecycleScorer.shouldPromote(MemoryTier.L3_EVENT, accessCount = 1, confidence = 0.85, importance = 0.7))

        assertTrue(MemoryLifecycleScorer.shouldDemoteToArchive(MemoryTier.L3_EVENT, accessCount = 0, lastAccessedAt = 0L, updatedAt = now - 40L * 86_400_000L, importance = 0.3, now = now, retentionDays = 30))
        assertFalse(MemoryLifecycleScorer.shouldDemoteToArchive(MemoryTier.L0_CORE, accessCount = 0, lastAccessedAt = 0L, updatedAt = 0L, importance = 0.1, now = now, retentionDays = 7))
    }

    @Test
    fun int8VectorCodecPreservesCosineRanking() {
        val a = floatArrayOf(0.8f, 0.5f, 0.1f, -0.3f, 0.2f, 0.7f, -0.1f, 0.4f)
        val near = floatArrayOf(0.75f, 0.55f, 0.08f, -0.25f, 0.18f, 0.68f, -0.05f, 0.38f)
        val far = floatArrayOf(-0.7f, -0.4f, 0.2f, 0.6f, -0.5f, -0.3f, 0.8f, -0.2f)

        val encodedA = MemoryVectorCodec.encode(a)
        val encodedNear = MemoryVectorCodec.encode(near)
        val encodedFar = MemoryVectorCodec.encode(far)
        assertEquals(4 + a.size, encodedA.size)

        val simNear = MemoryVectorCodec.cosineSimilarity(a, encodedNear)
        val simFar = MemoryVectorCodec.cosineSimilarity(a, encodedFar)
        assertTrue("Expected near=$simNear > 0.98", simNear > 0.98)
        assertTrue("Expected far=$simFar < 0.0", simFar < 0.0)
        assertTrue(MemoryVectorCodec.cosineSimilarity(encodedA, encodedNear) > 0.98)
    }

    @Test
    fun entityExtractorAndLayoutProduceDeterministicNormalizedGraph() {
        val triples = MemoryEntityExtractor.extract(
            topic = "本地推理路线",
            content = "Nexus -> 本地模型 -> AMD 推理 -> Strata；采用 `llama.cpp` 优化 Token 速度",
            scope = "project:nexus",
            scopeLabel = "Nexus",
        )
        assertTrue(triples.any { it.source == "Nexus" && it.target == "本地模型" })
        assertTrue(triples.any { it.source == "本地模型" && it.target == "AMD 推理" })
        assertTrue(triples.any { it.source == "AMD 推理" && it.target == "Strata" })
        assertTrue(triples.any { it.target == "llama.cpp" })

        val nodes = listOf(
            MemoryGraphNode("n1", "Nexus", MemoryGraphNodeKind.PROJECT, degree = 2),
            MemoryGraphNode("n2", "本地模型", MemoryGraphNodeKind.ENTITY, degree = 2),
            MemoryGraphNode("n3", "Strata", MemoryGraphNodeKind.ENTITY, degree = 1),
        )
        val edges = listOf(
            MemoryGraphEdge("e1", "n1", "n2", "关联"),
            MemoryGraphEdge("e2", "n2", "n3", "优化"),
        )
        val layout1 = MemoryGraphLayoutEngine.computeLayout(nodes, edges)
        val layout2 = MemoryGraphLayoutEngine.computeLayout(nodes, edges)
        assertEquals(layout1, layout2)
        assertEquals(3, layout1.size)
        layout1.values.forEach { (x, y) ->
            assertTrue(x in -1.0f..1.0f && y in -1.0f..1.0f)
        }
    }

    @Test
    fun deferredBudgetKeepsOversizedEntryForCompositionButFitsSmallerWholeEntryInLegacyPrompt() = runBlocking {
        val large = MemoryRouterCandidate(
            entry = StubEntry("large", "global", topic = "long topic", content = "large".repeat(200)),
            tier = MemoryTier.L0_CORE, domain = MemoryDomain.USER, importance = 1.0, confidence = 1.0,
            stability = 1.0, accessCount = 0, lastAccessedAt = 0L, validFrom = 0L, validTo = null, pinned = true,
        )
        val small = large.copy(entry = StubEntry("small", "global", topic = "short topic", content = "tiny"), pinned = false)
        val result = MemoryRouter.route(listOf(large, small), setOf("global"), "", 16_000, 20_000L, deferPromptBudget = true)
        assertEquals(listOf("large", "small"), result.selected.map { it.candidate.entry.id })
        assertEquals(listOf(result.selected.last()), result.boundedEntries)
        assertTrue(result.headingIndex.isEmpty())
        assertTrue("long topic" in result.boundedHeadingIndex)
        assertFalse("short topic" in result.boundedHeadingIndex)
    }

    @Test
    fun routerEnforcesBudgetScopeIsolationAndCrossProjectAnnotation() = runBlocking {
        val now = 20_000L
        val core = MemoryRouterCandidate(
            entry = StubEntry("core-1", "global", topic = "核心语言", content = "所有回复必须使用中文", updatedAt = now),
            tier = MemoryTier.L0_CORE, domain = MemoryDomain.USER, importance = 0.95, confidence = 1.0, stability = 0.95, accessCount = 10, lastAccessedAt = now, validFrom = 1L, validTo = null,
        )
        val currentProject = MemoryRouterCandidate(
            entry = StubEntry("proj-a", "project:nexus", topic = "推理加速", content = "Nexus 使用 Strata 优化本地模型推理速度", updatedAt = now),
            tier = MemoryTier.L2_SPECIALIZED, domain = MemoryDomain.PROJECT, importance = 0.8, confidence = 0.9, stability = 0.8, accessCount = 3, lastAccessedAt = now, validFrom = 1L, validTo = null,
        )
        val crossProject = MemoryRouterCandidate(
            entry = StubEntry("proj-b", "project:amd", topic = "AMD 推理经验", content = "Strata 在 AMD GPU 上需要开启 fp16 算子", updatedAt = now),
            tier = MemoryTier.L2_SPECIALIZED, domain = MemoryDomain.EXPERIENCE, importance = 0.85, confidence = 0.9, stability = 0.8, accessCount = 4, lastAccessedAt = now, validFrom = 1L, validTo = null,
            crossProject = true, bridgeEntities = listOf("Strata"),
        )
        val leakedUnbridged = MemoryRouterCandidate(
            entry = StubEntry("proj-c", "project:secret", topic = "机密项目", content = "无关项目的 Strata 内部测试", updatedAt = now),
            tier = MemoryTier.L2_SPECIALIZED, domain = MemoryDomain.PROJECT, importance = 0.9, confidence = 1.0, stability = 0.8, accessCount = 1, lastAccessedAt = now, validFrom = 1L, validTo = null,
            crossProject = false,
        )
        val invalidated = MemoryRouterCandidate(
            entry = StubEntry("old-1", "project:nexus", topic = "旧方案", content = "Strata 旧配置已废弃", updatedAt = now - 5000),
            tier = MemoryTier.L2_SPECIALIZED, domain = MemoryDomain.PROJECT, importance = 0.8, confidence = 0.9, stability = 0.7, accessCount = 1, lastAccessedAt = now, validFrom = 1L, validTo = now - 100,
        )

        val result = MemoryRouter.route(
            candidates = listOf(core, currentProject, crossProject, leakedUnbridged, invalidated),
            allowedScopes = setOf("global", "project:nexus"),
            query = "Strata 推理加速",
            contextWindow = 32_000,
            now = now,
        )
        val ids = result.selected.map { it.candidate.entry.id }
        assertTrue("core-1" in ids)
        assertTrue("proj-a" in ids)
        assertTrue("proj-b" in ids)
        assertFalse("proj-c" in ids)
        assertFalse("old-1" in ids)
        assertEquals("scope", result.omitted["proj-c"])
        assertEquals("expired_or_inactive", result.omitted["old-1"])
        assertEquals(1, result.crossProjectIncludedCount)
        assertTrue(result.selected.first { it.candidate.entry.id == "proj-b" }.renderedText.contains("跨项目关联"))
        assertNotNull(result.retrievalMode)
    }
}
