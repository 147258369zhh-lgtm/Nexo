package io.github.mangi.nexo.agent.runtime

import io.github.zhh_lgtm.nexo.metrics.AgentMetricStatus
import io.github.zhh_lgtm.nexo.metrics.AgentMetricsTime
import io.github.zhh_lgtm.nexo.metrics.AgentRunMetrics
import org.json.JSONArray

private const val IMPORTED = "legacy_imported"
private const val LEGACY_OWNER = "legacy"

/** Runs in the DAO transaction. Keep the marker even after history is cleared. */
internal fun importLegacyHistory(dao: AgentMetricsDao, raw: String?) {
    if (dao.meta(IMPORTED) == null) {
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
