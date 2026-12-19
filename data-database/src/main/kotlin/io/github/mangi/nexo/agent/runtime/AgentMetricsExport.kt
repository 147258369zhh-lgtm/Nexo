package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.storage.NexoMetricsDatabase
import io.github.zhh_lgtm.nexo.metrics.AgentMetricsExportResult
import io.github.zhh_lgtm.nexo.metrics.RunMetricsDocument
import android.content.Context
import android.net.Uri
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/** A bounded diagnostic document; no raw event, prompt, tool result or configuration is serialized. */
object AgentMetricsExport {
    internal const val MAX_RUNS = RunMetricsDocument.MAX_RUNS
    internal const val MAX_BYTES = RunMetricsDocument.MAX_BYTES

    suspend fun export(context: Context, destination: Uri, recordIds: List<String>): AgentMetricsExportResult =
        withContext(Dispatchers.IO) {
            withTimeout(60_000L) {
                require(recordIds.isNotEmpty() && recordIds.size <= MAX_RUNS)
                require(recordIds.all { it.isNotBlank() && it.length <= 288 })
                val ids = recordIds.distinct()
                AgentRunMetricsStore.flush()
                val db = NexoMetricsDatabase.get(context)
                AgentRunMetricsStore.migrateLegacy(context, db)
                val temporary = File.createTempFile("nexo-metrics-export-", ".json", context.cacheDir)
                try {
                    val result = temporary.outputStream().buffered().use { output ->
                        db.dao().writeDiagnostics(ids, output) { runs ->
                            LocalModelMetricsStore.samplesForRuns(context, runs).first()
                        }
                    }
                    if (temporary.length() > MAX_BYTES) throw IOException("METRICS_EXPORT_TOO_LARGE")
                    ensureActive()
                    val caller = currentCoroutineContext()
                    runInterruptible {
                        val output = context.contentResolver.openOutputStream(destination, "wt")
                            ?: throw IOException("METRICS_DOCUMENT_UNAVAILABLE")
                        output.buffered(64 * 1024).use { target ->
                            temporary.inputStream().use { source ->
                                val buffer = ByteArray(64 * 1024)
                                while (true) {
                                    caller.ensureActive()
                                    val count = source.read(buffer)
                                    if (count < 0) break
                                    target.write(buffer, 0, count)
                                }
                            }
                        }
                    }
                    ensureActive()
                    result
                } finally { temporary.delete() }
            }
        }

}
