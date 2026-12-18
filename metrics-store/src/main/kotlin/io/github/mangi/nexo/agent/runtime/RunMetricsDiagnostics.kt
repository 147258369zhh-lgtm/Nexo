package io.github.mangi.nexo.agent.runtime

import io.github.zhh_lgtm.nexo.metrics.AgentMetricsExportResult
import io.github.zhh_lgtm.nexo.metrics.RunMetricsDocument
import java.io.IOException
import java.io.OutputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Read one consistent snapshot before attaching the independent local runtime samples. */
suspend fun AgentMetricsDao.writeDiagnostics(
    ids: List<String>,
    output: OutputStream,
    samplesForRuns: suspend (List<String>) -> List<LocalModelMetricSample>,
): AgentMetricsExportResult {
    val details = exportDetails(ids)
    currentCoroutineContext().ensureActive()
    if (details.isEmpty()) throw IOException("METRICS_RECORDS_MISSING")
    val sampledIds = details.filter { it.requests.isNotEmpty() }.map { it.run.recordId }
    val samples = samplesForRuns(sampledIds).associateBy { it.runId to it.requestId }
    val views = details.map { detail ->
        val view = detail.toMetricsView()
        view.copy(requests = view.requests.map { request ->
            val sample = samples[request.recordId to request.requestId]
            request.copy(localRuntime = sample?.takeIf { it.providerId == request.providerId }?.metrics)
        })
    }
    val result = AgentMetricsExportResult(details.size, ids.size - details.size)
    RunMetricsDocument.writeDocument(output, views, result.missingRuns)
    return result
}
