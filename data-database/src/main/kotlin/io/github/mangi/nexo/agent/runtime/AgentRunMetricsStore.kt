package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.storage.NexoMetricsDatabase
import androidx.annotation.VisibleForTesting
import io.github.zhh_lgtm.nexo.metrics.RunMetricsPrices
import io.github.zhh_lgtm.nexo.metrics.utilityMetricsSnapshot
import io.github.zhh_lgtm.nexo.metrics.AgentMetricStatus
import io.github.zhh_lgtm.nexo.metrics.AgentRunTelemetrySnapshot
import android.content.Context
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Room transactions serialize writers. The service/UI lifecycle never determines whether a run is counted. */
object AgentRunMetricsStore {
    @VisibleForTesting
    const val LEGACY_PREFS = "nexo_run_metrics"
    @VisibleForTesting
    const val LEGACY_KEY = "records_v1"
    private val ownerSession = UUID.randomUUID().toString()
    private val writeFailure = AtomicReference<Exception?>()
    private val hostContext = AtomicReference<Context?>()

    fun init(context: Context) {
        val app = context.applicationContext
        hostContext.set(app)
        AgentMetricsWriters.withRunWriter(app) { writer ->
            writer.execute {
                safely {
                    val db = NexoMetricsDatabase.get(app)
                    migrateLegacy(app, db)
                    recoverInterrupted(db)
                }
            }
        }
    }

    fun enqueue(context: Context, snapshot: AgentRunTelemetrySnapshot) {
        val app = context.applicationContext
        hostContext.compareAndSet(null, app)
        AgentMetricsWriters.enqueue(app, snapshot) { latest -> safely { save(app, latest) } }
    }

    /**
     * Lightweight ingestion for background/utility single-shot model calls (title generation,
     * semantic archive classification, connection probe, local benchmark) so global metrics
     * accurately reflect all token consumption without blocking callers.
     */
    fun recordUtilityModelUsage(
        prices: (Context) -> RunMetricsPrices,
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
        val resolvedPrice = runCatching { prices(app).resolve(providerId, modelId) }.getOrNull()
        val snapshot = utilityMetricsSnapshot(
            operation, providerId, modelId, modelName, conversationId, toMetricUsage(measuredUsage), billing.complete,
            durationMs, completedAt, succeeded, resolvedPrice, measuredUsage.localRuntime,
        )
        enqueue(app, snapshot)
    }

    suspend fun clear(context: Context) = withContext(Dispatchers.IO) {
        val clear = AgentMetricsWriters.withRunWriter(context.applicationContext) { writer -> writer.submit {
            val db = NexoMetricsDatabase.get(context)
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

    @VisibleForTesting
    fun save(context: Context, snapshot: AgentRunTelemetrySnapshot, database: NexoMetricsDatabase = NexoMetricsDatabase.get(context)) {
        require(snapshot.runId.isNotBlank() && snapshot.runId.length <= 256)
        require(snapshot.recordId.isNotBlank() && snapshot.recordId.length <= 288)
        migrateLegacy(context, database)
        val id = snapshot.recordId
        val dao = database.dao()
        if (!dao.saveCheckpoint(snapshot, ownerSession, snapshot.projectId.orEmpty())) return
        // Optional display conversion is independent from native-currency execution budgets.
        runCatching { AgentCnyExchangeStore(context).capture(id,
            (snapshot.models.mapNotNull { it.price?.currency } + snapshot.children.mapNotNull { it.price?.currency })) }
        if (snapshot.status != AgentMetricStatus.RUNNING) runCatching {
            AgentCnyExchangeStore(context).retain(dao.records().map { it.recordId })
        }
    }

    fun migrateLegacy(context: Context, db: NexoMetricsDatabase) {
        val prefs = context.applicationContext.getSharedPreferences(LEGACY_PREFS, Context.MODE_PRIVATE)
        val raw = prefs.getString(LEGACY_KEY, null)?.takeIf { it.length <= 1_048_576 }
        db.dao().migrateLegacyHistory(raw)
    }

    private inline fun safely(block: () -> Unit) {
        try { block() } catch (failure: Exception) {
            writeFailure.set(failure)
            AndroidAgentLogger.warn("Metrics persistence failed: type=${failure.safeLogType()}")
        }
    }

    @VisibleForTesting
    fun recoverInterrupted(db: NexoMetricsDatabase) = db.dao().recoverInterrupted(ownerSession)
}
