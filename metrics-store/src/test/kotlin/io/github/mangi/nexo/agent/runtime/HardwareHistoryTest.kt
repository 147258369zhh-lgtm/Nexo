package io.github.mangi.nexo.agent.runtime

import android.app.Application
import androidx.room.Room
import io.github.zhh_lgtm.nexo.metrics.LocalRuntimeBackend
import io.github.zhh_lgtm.nexo.metrics.LocalRuntimeMetrics
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class HardwareHistoryTest {
    private val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), MetricsTestDatabase::class.java).build()
    private val dao = db.local()
    private val store = LocalModelMetricsPersistence(dao)
    private val day = 1_790_000_000_000L

    @After fun close() = db.close()

    private fun sample(run: String, id: String, provider: String, model: String, time: Long) =
        LocalModelMetricSample(run, id, provider, LocalRuntimeMetrics(
            LocalRuntimeBackend.CPU, "gguf", model, tokensPerSecond = 5.0, firstTokenMs = 40,
            loadMs = 50, promptTokens = 100, prefillMs = 200, promptCacheHitTokens = 20,
            startedAt = time, completedAt = time,
        )).toEntity()

    private suspend fun selected(ids: List<String>, provider: String? = null, model: String? = null) =
        store.hardwareHistory(ids, provider, model).first().recent

    @Test fun oldDayIsIndependentOfLaterGlobalTraffic() = runBlocking(Dispatchers.IO) {
        dao.put(sample("old", "first", "p", "m", day))
        val newer = sample("other", "next", "p", "m", day + 86_400_000)
        db.runInTransaction { repeat(998) { dao.put(newer.copy(sampleId = "sample-$it", requestId = "$it")) } }
        val counts = (999..1001).map { n ->
            dao.put(newer.copy(sampleId = "sample-$n", requestId = "$n"))
            selected(listOf("old")).size
        }
        assertEquals(listOf(1, 1, 1), counts)
    }

    @Test fun runSetIsNotTruncatedAndDuplicatesDoNotChangeCount() = runBlocking(Dispatchers.IO) {
        val ids = (0..1100).map { "run-$it" }
        dao.put(sample(ids.last(), "last", "p", "m", day))
        assertEquals("last", store.samplesForRuns(ids + ids).first().single().requestId)
        assertEquals("last", selected(ids + ids).single().requestId)
    }

    @Test fun sameRunDifferentModelsAndProvidersRespectFiltersAndReset() = runBlocking(Dispatchers.IO) {
        val ids = listOf("run")
        dao.put(sample("run", "a", "p", "m", day))
        dao.put(sample("run", "b", "p", "other", day + 1))
        dao.put(sample("run", "c", "q", "m", day + 2))
        dao.put(sample("run", "legacy", "", "", day + 3))
        assertEquals(listOf("a"), selected(ids, "p", "p:m").map { it.requestId })
        assertEquals(listOf("c"), selected(ids, model = "q:m").map { it.requestId })
        assertEquals(listOf("b", "a"), selected(ids, "p").map { it.requestId })
        assertEquals(4, selected(ids).size)
        assertTrue(selected(ids, "missing").isEmpty())
        assertTrue(selected(emptyList()).isEmpty())
    }

    @Test fun weightedMeansUseValidValuesOnlyAcrossBatchesAndReturnTheLatestFour() = runBlocking(Dispatchers.IO) {
        val ids = (0..501).map { "run-$it" }
        val rows = (0..5).map { n ->
            val id = if (n == 5) ids.last() else ids.first()
            sample(id, "r$n", "p", "m", day + n).copy(
                tokensPerSecond = listOf(null, -1.0, 0.0, 2.0, 4.0, 9.0)[n],
                firstTokenMs = listOf(null, -1L, 0L, 10L, 20L, 30L)[n],
                loadMs = listOf(null, -1L, 0L, 3L, 9L, 12L)[n],
                promptTokens = listOf(null, 0, 20, 100, 100, 200)[n],
                prefillMs = listOf(1L, 2L, 0L, 100L, -1L, 100L)[n],
                promptCacheHitTokens = listOf(1, 1, -1, 0, 50, 250)[n],
            )
        }
        rows.forEach(dao::put)
        val history = store.hardwareHistory(ids, "p", "p:m").first()
        assertEquals(6L, history.count)
        assertEquals(listOf("r5", "r4", "r3", "r2"), history.recent.map { it.requestId })
        assertEquals(5.0, history.decode!!, 0.0)
        assertEquals(15L, history.firstTokenMs)
        assertEquals(8L, history.loadMs)
        assertEquals(1500.0, history.prefill!!, 0.0)
        assertEquals(50.0, history.cacheHitPercent!!, 0.0)
        assertEquals(HardwareHistory.fromSamples(rows.reversed().map { it.toSample() }), history)
        assertEquals(HardwareHistory(), store.hardwareHistory(ids, null, "p:unknown").first())
    }

    @Test fun retentionKeepsFiftyThousandAndDropsOnlyExpiredSamples() = runBlocking(Dispatchers.IO) {
        val item = sample("run", "base", "p", "m", day)
        dao.put(item)
        // Bulk insert a real 50,000-row fixture without pruning after each insert.
        val sql = db.openHelper.writableDatabase
        val columns = sql.query("PRAGMA table_info(local_model_metric_samples)").use { cursor ->
            buildList { while (cursor.moveToNext()) add(cursor.getString(1)) }
        }
        val values = columns.joinToString { column ->
            when (column) {
                "sampleId", "requestId" -> "'id-' || n"
                "completedAt" -> "completedAt + n"
                else -> column
            }
        }
        sql.execSQL("""
            WITH RECURSIVE numbers(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM numbers WHERE n < 49999)
            INSERT INTO local_model_metric_samples
            SELECT $values FROM local_model_metric_samples CROSS JOIN numbers WHERE requestId = 'base'
        """)
        val ids = listOf("run")
        assertEquals(50_000L, store.hardwareHistory(ids, null, null).first().count)
        store.record(sample("new", "next", "p", "m", day + 50_000).toSample())
        val retained = store.hardwareHistory(ids, null, null).first()
        assertEquals(49_999L, retained.count)
        assertEquals("id-49999", retained.recent.first().requestId)
        assertEquals(50_000L, store.hardwareHistory(ids + "new", null, null).first().count)
    }
}
