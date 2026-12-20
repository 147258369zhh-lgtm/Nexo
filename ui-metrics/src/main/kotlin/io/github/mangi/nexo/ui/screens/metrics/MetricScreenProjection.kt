package io.github.mangi.nexo.ui.screens.metrics

import io.github.zhh_lgtm.nexo.metrics.AgentMetricStatus
import io.github.zhh_lgtm.nexo.metrics.AgentMetricsActivity
import io.github.zhh_lgtm.nexo.metrics.AgentRunMetrics
import io.github.zhh_lgtm.nexo.metrics.MetricModel
import io.github.zhh_lgtm.nexo.metrics.MetricOverview
import io.github.zhh_lgtm.nexo.metrics.MetricRun
import java.time.LocalDate

data class MetricDistribution(val label: String, val value: Long?, val detail: String = "", val incomplete: Boolean = false)

data class MetricScreenFilters(
    val source: String?, val model: String?, val provider: String?, val status: String?,
    val period: Int, val today: LocalDate, val customStart: LocalDate? = null, val customEnd: LocalDate? = null,
    val invalidCustom: Boolean = false,
)

data class MetricScreenData(
    val sources: List<String>,
    val models: List<MetricModel>,
    val providers: List<String>,
    val filtered: List<MetricRun>,
    val selectedModels: List<MetricModel>,
    val usages: List<AgentRunMetrics>,
    val approvalUsages: List<AgentRunMetrics>?,
    val modelDistribution: List<MetricDistribution>,
    val sourceDistribution: List<MetricDistribution>,
    val timeline: MetricTimeline,
    val modelsByRun: Map<String, List<MetricModel>>,
    val ids: Set<String>,
    val hasCompleted: Boolean,
) {
    companion object {
        val Empty = MetricScreenData(emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(),
            null, emptyList(), emptyList(), MetricTimeline("按天", emptyList()), emptyMap(), emptySet(), false)
    }
}

fun projectMetricScreen(
    snapshots: List<MetricOverview>,
    filters: MetricScreenFilters,
    providerNames: Map<String, String> = emptyMap(),
    sourceLabels: Map<String, String> = emptyMap(),
    requestDurationByRun: Map<String, Long> = emptyMap(),
): MetricScreenData {
    val (source, model, provider, status, period, today, customStart, customEnd, invalidCustom) = filters
    val records = snapshots.map { it.run }
    val modelRecords = snapshots.flatMap(::metricScopedModels)
    val sources = records.map { it.source }.distinct().sorted()
    val models = modelRecords.distinctBy { "${it.providerId}:${it.modelId}" }
    val providers = modelRecords.map { it.providerId }.filter { it.isNotBlank() }.distinct().sorted()
    val matchingModels = modelRecords.filter { (provider == null || provider == it.providerId) && (model == null || model == "${it.providerId}:${it.modelId}") }
    val matchingIds = matchingModels.map { it.recordId }.toSet()
    val matchingRecords = records.filter { (source == null || source == it.source || source == metricDefaultSourceGroup(it)) &&
        (model == null && provider == null || it.recordId in matchingIds) &&
        (status == null || status == it.status) }
    val dates = matchingRecords.associate { it.recordId to AgentMetricsActivity.knownDate(it.startedAt) }
    val dated = dates.values.filterNotNull()
    val actualStart = dated.minOrNull()
    val actualEnd = dated.maxOrNull()
    val anchor = today
    val requestedStart = when(period) { 0 -> anchor; 1 -> anchor.minusDays(6); 2 -> anchor.minusDays(29); 3 -> customStart; else -> null }
    val requestedEnd = if(period == 3) customEnd else if(period == 4) null else today
    val rangeStart = listOfNotNull(requestedStart, actualStart).maxOrNull()
    val rangeEnd = listOfNotNull(requestedEnd, actualEnd).minOrNull()
    val filtered = matchingRecords.filter { run ->
        val date = dates[run.recordId]
        !invalidCustom && if(date == null) period == 4 else
            (rangeStart == null || !date.isBefore(rangeStart)) && (rangeEnd == null || !date.isAfter(rangeEnd))
    }
    val ids = filtered.map { it.recordId }.toSet()
    val selectedModels = matchingModels.filter { it.recordId in ids }
    val modelsByRun = selectedModels.groupBy { it.recordId }
    val metricsByRun = modelsByRun.mapValues { (_, entries) -> entries.map { it.metrics } }
    val usages = filtered.flatMap { metricsByRun[it.recordId] ?: listOf(it.metrics) }
    // Root approval phases are repeated on parent model snapshots: count the root once, then its child scopes.
    val approvalUsages = if (provider != null || model != null) null else filtered.map { it.metrics } +
        snapshots.filter { it.run.recordId in ids }.flatMap { overview -> overview.children.map { it.metrics } }
    val modelDistribution = selectedModels.groupBy { Triple(it.providerId, it.modelId, it.name) }.map { (key, values) ->
        MetricDistribution(key.third.ifBlank { key.second }, metricKnownSum(values.map { it.metrics }) { it.reportedTotalTokens() },
            "${(providerNames[key.first] ?: key.first)} · ${values.sumOf { it.metrics.requestAttempts }} 请求", values.any { !it.metrics.usageComplete })
    }
    val sourceDistribution = filtered.groupBy { run ->
        if (source == null) metricDefaultSourceGroup(run) else run.source
    }.map { (group, runs) ->
        val samples = runs.flatMap { metricsByRun[it.recordId] ?: listOf(it.metrics) }
        val label = when (group) {
            METRIC_CHAT_GROUP -> "真实对话"
            METRIC_BACKGROUND_GROUP -> "后台杂项"
            else -> sourceLabels[group].orEmpty().ifBlank { group }
        }
        MetricDistribution(label, metricKnownSum(samples) { it.reportedTotalTokens() },
            "${runs.size} 次运行 · ${samples.sumOf { it.requestAttempts }} 请求", samples.any { !it.usageComplete })
    }
    val timeline = adaptiveMetricTimeline(
        filtered,
        metricsByRun,
        requestDurationByRun = requestDurationByRun,
        modelsByRun = modelsByRun,
    )
    return MetricScreenData(sources, models, providers, filtered, selectedModels, usages, approvalUsages,
        modelDistribution, sourceDistribution, timeline, modelsByRun, ids, records.any { it.status != AgentMetricStatus.RUNNING })
}

const val METRIC_CHAT_GROUP = "\u0000chat"
const val METRIC_BACKGROUND_GROUP = "\u0000background"

internal fun metricDefaultSourceGroup(run: MetricRun): String = when {
    run.source == "utility" && run.operation in setOf("connection_probe", "archive_classification", "title_generation", "local_benchmark") -> METRIC_BACKGROUND_GROUP
    run.source in setOf("memory_extraction", "skill_evolution", "skill_translation", "transcript_refine", "prompt_optimization") &&
        run.operation == "model_task" -> METRIC_BACKGROUND_GROUP
    run.source in setOf("agent_ui", "nexo_voice") && run.operation in setOf("chat", "resume_input", "rewrite_reply") -> METRIC_CHAT_GROUP
    else -> run.source
}

internal fun metricDateInPeriod(
    date: LocalDate?,
    period: Int,
    customStart: LocalDate?,
    customEnd: LocalDate?,
    today: LocalDate,
): Boolean {
    // A run with an unknown start date cannot be proven to fall in a bounded window; it stays
    // visible only under the unfiltered period.
    if (date == null) return period == 4
    val start = when (period) {
        0 -> today
        1 -> today.minusDays(6)
        2 -> today.minusDays(29)
        3 -> customStart
        else -> null
    }
    val end = if (period == 3) customEnd else today
    return (start == null || !date.isBefore(start)) && (end == null || !date.isAfter(end))
}

internal fun metricWindowDays(
    period: Int,
    earliestDay: LocalDate?,
    today: LocalDate,
    customStart: LocalDate?,
    customEnd: LocalDate?,
): Int = when (period) {
    0 -> 1
    1 -> 7
    2 -> 30
    3 -> {
        val start = customStart ?: earliestDay
        val end = customEnd ?: today
        start?.let { (end.toEpochDay() - it.toEpochDay() + 1).toInt().coerceAtLeast(1) } ?: 1
    }
    else -> earliestDay?.let { (today.toEpochDay() - it.toEpochDay() + 1).toInt().coerceAtLeast(1) } ?: 1
}
