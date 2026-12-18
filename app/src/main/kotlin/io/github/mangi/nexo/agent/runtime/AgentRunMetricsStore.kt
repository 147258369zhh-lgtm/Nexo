package io.github.mangi.nexo.agent.runtime

import io.github.zhh_lgtm.nexo.metrics.utilityMetricsSnapshot
import io.github.zhh_lgtm.nexo.metrics.AgentMetricStatus
import io.github.zhh_lgtm.nexo.metrics.AgentMetricsTime
import io.github.zhh_lgtm.nexo.metrics.AgentRequestUsage
import io.github.zhh_lgtm.nexo.metrics.AgentRunMetrics
import io.github.zhh_lgtm.nexo.metrics.AgentRunTelemetrySnapshot
import android.content.Context
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray

/** Room transactions serialize writers. The service/UI lifecycle never determines whether a run is counted. */
internal object AgentRunMetricsStore {
    internal const val LEGACY_PREFS = "nexo_run_metrics"
    internal const val LEGACY_KEY = "records_v1"
    private const val IMPORTED = "legacy_imported"
    private const val LEGACY_OWNER = "legacy"
    private val ownerSession = UUID.randomUUID().toString()
    private data class Pending(val context: Context, var snapshot: AgentRunTelemetrySnapshot?)
    private val pending = mutableMapOf<String, Pending>()
    private val writeFailure = AtomicReference<Exception?>()
    private val hostContext = AtomicReference<Context?>()

    fun init(context: Context) {
        val app = context.applicationContext
        hostContext.set(app)
        AgentMetricsWriters.withRunWriter(app) { writer ->
            writer.execute {
                safely {
                    val db = AgentMetricsDatabase.get(app)
                    migrateLegacy(app, db)
                    recoverInterrupted(db)
                }
            }
        }
    }

    fun enqueue(context: Context, snapshot: AgentRunTelemetrySnapshot) {
        val app = context.applicationContext
        hostContext.compareAndSet(null, app)
        AgentMetricsWriters.withRunWriter(app) { writer ->
            synchronized(pending) {
                val prior = pending[snapshot.recordId]
                if (prior != null) {
                    val old = prior.snapshot
                    if (old == null || snapshot.revision > old.revision) prior.snapshot = snapshot
                    return@synchronized
                }
                pending[snapshot.recordId] = Pending(app, snapshot)
                writer.execute {
                    while (true) {
                        val item = synchronized(pending) {
                            val next = pending[snapshot.recordId] ?: return@execute
                            val latest = next.snapshot
                            if (latest == null) { pending.remove(snapshot.recordId); return@execute }
                            next.snapshot = null
                            next.context to latest
                        }
                        safely { save(item.first, item.second) }
                    }
                }
            }
        }
    }

    /**
     * Lightweight ingestion for background/utility single-shot model calls (title generation,
     * semantic archive classification, connection probe, local benchmark) so global metrics
     * accurately reflect all token consumption without blocking callers.
     */
    fun recordUtilityModelUsage(
        operation: String,
        providerId: String,
        modelId: String,
        modelName: String,
        usage: AgentTokenUsage?,
        durationMs: Long,
        succeeded: Boolean = true,
        context: Context? = null,
        conversationId: String = "",
        recordUnknownUsage: Boolean = false,
    ) {
        val app = (context ?: hostContext.get())?.applicationContext ?: return
        if (providerId.isBlank() || modelId.isBlank()) return
        val measuredUsage = usage?.takeUnless(AgentTokenUsage::isEmpty)
            ?: if (recordUnknownUsage) AgentTokenUsage() else return
        val completedAt = System.currentTimeMillis()
        val billing = AgentBillingTokens.from(measuredUsage)
        val inputTokens = measuredUsage.inputTokens?.takeIf { it >= 0 }?.toLong()
        val outputTokens = measuredUsage.outputTokens?.takeIf { it >= 0 }?.toLong()
        val reasoningTokens = measuredUsage.reasoningTokens?.takeIf { it >= 0 }?.toLong()
        val cachedTokens = measuredUsage.cachedTokens?.takeIf { it >= 0 }?.toLong()
        val contextTokens = measuredUsage.contextTokens?.takeIf { it >= 0 }
        val requestUsage = AgentRequestUsage(
            inputTokens = inputTokens,
            outputTokens = outputTokens,
            reasoningTokens = reasoningTokens,
            cachedTokens = cachedTokens,
            contextTokens = contextTokens,
            uncachedInputTokens = billing.uncachedInput,
            cacheReadTokens = billing.cacheRead,
            cacheWriteTokens = billing.cacheWrite,
            billableOutputTokens = billing.output,
        )
        val resolvedPrice = runCatching { AgentTokenPriceStore(app).resolve(providerId, modelId) }.getOrNull()
        val snapshot = utilityMetricsSnapshot(
            operation, providerId, modelId, modelName, conversationId, requestUsage, billing.complete,
            durationMs, completedAt, succeeded, resolvedPrice, measuredUsage.localRuntime,
        )
        enqueue(app, snapshot)
    }

    suspend fun clear(context: Context) = withContext(Dispatchers.IO) {
        val clear = AgentMetricsWriters.withRunWriter(context.applicationContext) { writer -> writer.submit {
            val db = AgentMetricsDatabase.get(context)
            migrateLegacy(context, db)
            db.dao().clearHistory()
            runCatching { AgentCnyExchangeStore(context).retain(db.dao().records().map { it.recordId }) }
        } }
        checkNotNull(clear) { "Metrics application has terminated" }.get(10, TimeUnit.SECONDS)
        Unit
    }

    /** Backup waits for accepted metrics checkpoints before taking the database snapshot. */
    fun flush() {
        AgentMetricsWriters.flushRuns()
        writeFailure.getAndSet(null)?.let { throw IllegalStateException("运行统计尚未成功保存，请重试备份", it) }
    }

    internal fun save(context: Context, snapshot: AgentRunTelemetrySnapshot, database: AgentMetricsDatabase = AgentMetricsDatabase.get(context)) {
        require(snapshot.runId.isNotBlank() && snapshot.runId.length <= 256)
        require(snapshot.recordId.isNotBlank() && snapshot.recordId.length <= 288)
        migrateLegacy(context, database)
        val id = snapshot.recordId
        val dao = database.dao()
        // Historical records keep their original metadata; no new binding lookup per checkpoint.
        val prior = dao.record(id)
        val project = prior?.projectId ?: snapshot.projectId.orEmpty()
        val localSamples = snapshot.requests.filter { it.localRuntime != null }
        // Optional display conversion is independent from native-currency execution budgets.
        runCatching { AgentCnyExchangeStore(context).capture(id,
            (snapshot.models.mapNotNull { it.price?.currency } + snapshot.children.mapNotNull { it.price?.currency })) }
        dao.saveCheckpoint(snapshot, ownerSession, project)
        if (snapshot.status != AgentMetricStatus.RUNNING) runCatching {
            AgentCnyExchangeStore(context).retain(dao.records().map { it.recordId })
        }
        // The independent hardware table outlives pruned run records. Repeated checkpoints
        // replace the same (recordId, requestId) sample without changing its identity.
        localSamples.forEach { request ->
            runCatching { LocalModelMetricsStore.recordSnapshot(context, id, request) }
        }
    }

    internal fun migrateLegacy(context: Context, db: AgentMetricsDatabase) {
        val prefs = context.applicationContext.getSharedPreferences(LEGACY_PREFS, Context.MODE_PRIVATE)
        db.runInTransaction {
            val dao = db.dao()
            if (dao.meta(IMPORTED) == null) {
                val raw = prefs.getString(LEGACY_KEY, null)?.takeIf { it.length <= 1_048_576 }
                val records = raw?.let { runCatching { JSONArray(it) }.getOrNull() }
                for (index in 0 until minOf(records?.length() ?: 0, MAX_COMPLETED_METRIC_RUNS)) {
                    val item = records?.optJSONObject(index) ?: continue
                    val id = item.optString("run_id").takeIf { it.isNotBlank() && it.length <= 256 } ?: continue
                    if (dao.record(id) != null) continue
                    // The legacy package only carried one ambiguous completion value. It is kept as
                    // completedAt when it proves to be epoch milliseconds, and it is never copied into
                    // startedAt/updatedAt, which the legacy data never recorded. Duration stays unknown.
                    val completedAt = AgentMetricsTime.fromLegacyJson(item.opt("completed_at"))
                    // Legacy zeros and coverage were ambiguous; do not invent reported-zero usage.
                    val calls = item.optInt("tool_calls").coerceAtLeast(0)
                    val failures = item.optInt("failed_tools").coerceIn(0, calls)
                    val metrics = AgentRunMetrics(
                        rounds = item.optInt("rounds").coerceAtLeast(0),
                        toolCalls = calls,
                        failedTools = failures,
                        unresolvedTools = calls - failures,
                        inputTokens = item.optLong("input_tokens").takeIf { it > 0 },
                        outputTokens = item.optLong("output_tokens").takeIf { it > 0 },
                        contextTokens = item.optInt("context_tokens").takeIf { it > 0 },
                        imageBytes = item.optLong("image_bytes").coerceAtLeast(0L),
                    )
                    dao.putRun(AgentRunMetricsRecord(id, id, LEGACY_OWNER, "legacy", "chat", "", "", "", "",
                        AgentMetricsTime.UNKNOWN, AgentMetricsTime.UNKNOWN, completedAt, 0, AgentMetricStatus.LEGACY, 0, 0, metrics))
                }
                dao.putMeta(AgentMetricMetaEntity(IMPORTED, "1"))
                dao.prune(MAX_COMPLETED_METRIC_RUNS)
            }
            // Earlier builds copied that one value into startedAt/updatedAt/completedAt. Repair already
            // imported rows in place: the pass only runs for rows this importer owns, leaves usage
            // untouched and writes nothing once a row is clean, so repeated runs are no-ops.
            repairImportedTimes(dao)
        }
        // Kept as migration evidence; the durable marker prevents reimport after clearing history.
    }

    private fun repairImportedTimes(dao: AgentMetricsDao) {
        dao.runsOwnedBy(LEGACY_OWNER).forEach { run ->
            val repaired = run.copy(
                startedAt = AgentMetricsTime.UNKNOWN,
                updatedAt = AgentMetricsTime.UNKNOWN,
                completedAt = AgentMetricsTime.known(run.completedAt),
            )
            if (repaired != run) dao.putRun(repaired)
        }
    }

    private inline fun safely(block: () -> Unit) {
        try { block() } catch (failure: Exception) {
            writeFailure.set(failure)
            AndroidAgentLogger.warn("Metrics persistence failed: type=${failure.safeLogType()}")
        }
    }

    internal fun recoverInterrupted(db: AgentMetricsDatabase) = db.dao().recoverInterrupted(ownerSession)
}
