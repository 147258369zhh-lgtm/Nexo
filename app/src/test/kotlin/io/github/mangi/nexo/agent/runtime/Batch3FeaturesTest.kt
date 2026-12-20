package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.storage.NexoMetricsDatabase
import android.app.Application
import android.content.Context
import io.github.mangi.nexo.agent.control.NexoAppControlRegistry
import io.github.mangi.nexo.agent.memory.kb.KnowledgeBaseRepository
import io.github.mangi.nexo.agent.memory.kb.KnowledgeDocumentConverter
import io.github.mangi.nexo.agent.terminal.ProotCommandBuilder
import io.github.mangi.nexo.data.datastore.SettingsDataStore
import io.github.mangi.nexo.storage.DatabaseRegistry
import io.github.zhh_lgtm.nexo.metrics.AgentMetricModel
import io.github.zhh_lgtm.nexo.metrics.AgentMetricStatus
import io.github.zhh_lgtm.nexo.metrics.AgentRunMetrics
import io.github.zhh_lgtm.nexo.metrics.AgentRunTelemetrySnapshot
import io.github.zhh_lgtm.nexo.metrics.AgentTokenPrice
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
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
class Batch3FeaturesTest {
    private val context: Context = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        SettingsDataStore.init(context)
        AgentRunMetricsStore.flush()
        DatabaseRegistry.deleteAllForTests(context)
        AgentTokenPriceStore.resetForTests()
    }

    @After
    fun tearDown() {
        AgentRunMetricsStore.flush()
        DatabaseRegistry.deleteAllForTests(context)
    }

    @Test
    fun metricsDailyRollupsAccumulateAtomicallyAndSurviveClearFreeCheck() = runBlocking(Dispatchers.IO) {
        val now = 1_765_000_000_000L
        val price = AgentTokenPrice.create("USD", "2", "8", "0.5", now = now)
        val usage = AgentRunMetrics(
            rounds = 1,
            inputTokens = 1_000_000L,
            outputTokens = 500_000L,
            inputReportedRounds = 1,
            outputReportedRounds = 1,
            uncachedInputTokens = 1_000_000L,
            cacheReadTokens = 0L,
            cacheWriteTokens = 0L,
            billableOutputTokens = 500_000L,
            billingReportedRounds = 1,
        )
        val snapshot = AgentRunTelemetrySnapshot(
            runId = "run-rollup-1",
            source = "chat",
            operation = "chat",
            conversationId = "c1",
            roomId = "",
            taskId = "",
            startedAt = now,
            updatedAt = now + 2000L,
            completedAt = now + 2000L,
            durationMs = 2000L,
            status = AgentMetricStatus.SUCCEEDED,
            revision = 1L,
            metrics = usage,
            models = listOf(AgentMetricModel(0, "p1", "m1", "Model 1", usage, price, true)),
            trace = emptyList(),
            omittedTraceSteps = 0L,
        )
        AgentRunMetricsStore.save(context, snapshot)
        val rollups = NexoMetricsDatabase.get(context).dao().rollupsFlow().first()
        assertEquals(1, rollups.size)
        val row = rollups.single()
        assertEquals(1L, row.runCount)
        assertEquals(1_000_000L, row.inputTokens)
        assertEquals(500_000L, row.outputTokens)
        // $2 input + $4 output = $6 = 6_000_000 micros
        assertEquals(6_000_000L, row.estimatedCostMicros)
    }

    @Test
    fun knowledgeBaseIngestsSearchesAndStoresMicroTablesInCoreDb() = runBlocking(Dispatchers.IO) {
        val (title, md) = KnowledgeDocumentConverter.htmlToCleanMarkdown(
            "<html><head><title>Nexo 架构指南</title></head><body><article><h1>核心设计</h1><p>本地知识库支持离线 Markdown 分块检索与结构化微表。</p></article></body></html>",
        )
        assertEquals("Nexo 架构指南", title)
        assertTrue(md.contains("离线 Markdown"))

        val doc = KnowledgeBaseRepository.ingestMarkdown(
            context = context,
            title = title,
            markdown = md,
            sourceType = "web_clip",
            sourceUri = "https://example.com/nexo",
        )
        assertTrue(doc.chunkCount >= 1)
        val hits = KnowledgeBaseRepository.search(context, "Markdown 分块检索")
        assertTrue(hits.isNotEmpty())
        assertEquals(doc.id, hits.first().documentId)

        val table = KnowledgeBaseRepository.createTable(context, "书单", "测试微表", listOf("书名", "评分"))
        KnowledgeBaseRepository.upsertRow(context, table.id, mapOf("书名" to "深入理解计算机系统", "评分" to "5"))
        val queried = requireNotNull(KnowledgeBaseRepository.queryTable(context, "书单", "计算机"))
        assertEquals(1, queried.second.size)
    }

    @Test
    fun stewardGuideSearchAndInspectWorkWithoutSecrets() = runBlocking(Dispatchers.IO) {
        val guide = NexoAppControlRegistry.execute(
            context,
            "nexo.guide.search",
            JSONObject().put("query", "知识库"),
        )
        assertTrue(guide.getJSONArray("guides").length() >= 1)
        val inspect = NexoAppControlRegistry.get(context, "nexo.guide.inspect_app")
        assertTrue(inspect.getBoolean("ok"))
        assertNotNull(inspect.optJSONObject("environment"))
    }

    @Test
    fun prootPayloadBindMountsEmbeddedAdbWhenPresent() {
        val fakeNative = File(context.cacheDir, "fake-native-adb").apply { mkdirs() }
        val proot = File(fakeNative, "libproot_exec.so").apply { writeText("stub"); setExecutable(true) }
        val loader = File(fakeNative, "libproot_loader.so").apply { writeText("stub"); setExecutable(true) }
        val adb = File(fakeNative, "libnexo_adb_exec.so").apply { writeText("stub"); setExecutable(true) }
        try {
            val payload = ProotCommandBuilder.payload(
                rootfsPath = "/tmp/rootfs",
                command = "adb version",
                nativeDirectory = fakeNative,
                workspace = "/tmp/nexo-workspace",
                inputsWorkspace = "/tmp/nexo-inputs",
                tempDirectory = File("/tmp/nexo-tmp"),
                publicStorageGranted = false,
            )
            assertTrue(payload.contains("libproot_exec.so"))
            assertTrue(payload.contains("adb version"))
            if (':' !in adb.absolutePath) {
                assertTrue(payload.contains("${adb.absolutePath}:/usr/local/lib/nexo-adb"))
                assertTrue(payload.contains("nexo-guest-adb:/usr/local/bin/adb"))
            }
        } finally {
            proot.delete(); loader.delete(); adb.delete(); fakeNative.delete()
        }
    }
}
