package io.github.mangi.nexo.agent.control

import android.content.Context
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.runtime.AgentRuntimeWire
import io.github.mangi.nexo.data.repository.ExecutionLedger
import io.github.zhh_lgtm.nexo.metrics.AgentMetricsActivity
import io.github.zhh_lgtm.nexo.metrics.AgentMetricsTrend
import io.github.zhh_lgtm.nexo.metrics.MetricRun
import io.github.zhh_lgtm.nexo.metrics.RunMetricsQueries
import java.time.ZoneId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runInterruptible
import org.json.JSONArray
import org.json.JSONObject

class RuntimeStateControlProvider(
    private val metrics: (Context) -> RunMetricsQueries,
    private val runtimeConfig: suspend () -> ModelConfig?,
    private val ledger: (Context) -> ExecutionLedger,
    private val activeRuns: (Context) -> List<AgentRuntimeWire.ActiveRunSnapshot>?,
) : NexoControlProvider {
    override val providerId = "runtime_state"

    override fun capabilities(): List<NexoControlRegistration> = buildList {
        registerReadOnly(
            id = "state.runtime",
            title = "软件运行状态",
            category = "状态",
            summary = "读取进程内存、当前模型、正在运行的任务数和软件管家审计摘要",
        ) { context ->
            val records = metrics(context).records().first()
            val process = Runtime.getRuntime()
            val config = runtimeConfig()
            val audit = NexoAppControlAuditStore(context).summary()
            JSONObject()
                .put("processId", android.os.Process.myPid())
                .put("memoryUsedBytes", process.totalMemory() - process.freeMemory())
                .put("memoryMaxBytes", process.maxMemory())
                .put("runningRuns", records.count { it.status == "running" })
                .put("recentRuns", records.size)
                .put("modelConfigured", config != null)
                .put("modelId", config?.model ?: JSONObject.NULL)
                .put("localInference", io.github.mangi.nexo.agent.runtime.LocalInferenceScheduling.snapshot())
                .put("activeHosts", runInterruptible(Dispatchers.IO) {
                    activeRuns(context)?.let { runs -> JSONArray(runs.map { run ->
                        JSONObject().put("runId", run.runId).put("hosts", JSONArray(run.hostStatesJson))
                    }) } ?: JSONObject.NULL
                })
                .put("audit", audit)
                .put("executionEvidence",io.github.mangi.nexo.agent.runtime.NexoExecutionDiagnostics.report(
                    ledger(context),records))
                .put("durableExecutionRuns", JSONArray(
                    ledger(context).recent().map { run ->
                        JSONObject().put("runId",run.request.runId.value)
                            .put("sessionId",run.request.sessionId?.value ?: JSONObject.NULL)
                            .put("source",run.request.source.name).put("mode",run.request.mode.name)
                            .put("state",run.state.name).put("lastSequence",run.lastSequence)
                            .put("checkpointSequence",run.checkpointSequence ?: JSONObject.NULL)
                            .put("recoveryAuthority","run-journal")
                    }))
        }
        registerReadOnly(
            id = "state.statistics.today",
            title = "当天运行统计",
            category = "统计",
            summary = "汇总今天的主 Agent、会议室、子 Agent 和任务运行、Token 与工具执行数据",
        ) { context ->
            val records = metrics(context).records().first()
            val zone = ZoneId.systemDefault()
            val today = AgentMetricsActivity.date(System.currentTimeMillis(), zone)
            val todayRecords = records.filter { AgentMetricsActivity.date(it.startedAt, zone) == today }
            val usages = records.associate { it.recordId to listOf(it.metrics) }
            val activityDays = AgentMetricsActivity.days(records, usages, today, zone)
            val trend = AgentMetricsTrend.lastWeek(records, zone = zone, usages = usages)
            JSONObject()
                .put("date", today.toString())
                .put("runs", todayRecords.size)
                .put("completedRuns", todayRecords.count { it.status == "succeeded" })
                .put("failedRuns", todayRecords.count { it.status == "failed" })
                .put("interruptedRuns", todayRecords.count { it.status == "interrupted" })
                .put("activeRuns", todayRecords.count { it.status == "running" })
                .put("inputTokens", todayRecords.sumOf { it.metrics.inputTokens ?: 0L })
                .put("outputTokens", todayRecords.sumOf { it.metrics.outputTokens ?: 0L })
                .put("reasoningTokens", todayRecords.sumOf { it.metrics.reasoningTokens ?: 0L })
                .put("toolCalls", todayRecords.sumOf { it.metrics.toolCalls.toLong() })
                .put("failedTools", todayRecords.sumOf { it.metrics.failedTools.toLong() })
                .put("durationMs", todayRecords.sumOf(MetricRun::durationMs))
                .put("activeStreakDays", AgentMetricsActivity.streak(activityDays, today))
                .put(
                    "sourceBreakdown",
                    JSONObject().also { breakdown ->
                        todayRecords.groupBy(MetricRun::source).forEach { (source, items) ->
                            breakdown.put(source.ifBlank { "unknown" }, items.size)
                        }
                    },
                )
                .put(
                    "lastSevenDays",
                    JSONArray(trend.map { day ->
                        JSONObject()
                            .put("date", day.date.toString())
                            .put("runs", day.runs)
                            .put("inputTokens", day.inputTokens ?: JSONObject.NULL)
                            .put("outputTokens", day.outputTokens ?: JSONObject.NULL)
                            .put("incompleteUsage", day.incompleteUsage)
                    }),
                )
        }
    }
}
