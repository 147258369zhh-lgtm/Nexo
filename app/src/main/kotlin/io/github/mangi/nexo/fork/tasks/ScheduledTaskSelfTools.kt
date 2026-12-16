package io.github.mangi.nexo.fork.tasks

import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

internal enum class ScheduledTaskReportOutcome(val wire: String) {
    DELIVER("deliver"),
    NO_CHANGE("no_change");

    companion object {
        fun fromWire(raw: String?): ScheduledTaskReportOutcome? =
            entries.firstOrNull { it.wire == raw?.trim()?.lowercase() }
    }
}

internal data class ScheduledTaskRunReport(val outcome: ScheduledTaskReportOutcome, val summary: String)

/**
 * 运行期 scheduled_task_report 的结果暂存：同一应用进程内由 AgentLocalTools 写入，
 * 运行结束后由交付层按运行时 runId 消费并清理。
 */
internal object ScheduledTaskRunReportRegistry {
    private const val MAX_PENDING = 64
    private val reports = ConcurrentHashMap<String, ScheduledTaskRunReport>()

    fun record(runId: String, outcome: ScheduledTaskReportOutcome, summary: String) {
        if (runId.isBlank()) return
        if (reports.size >= MAX_PENDING && !reports.containsKey(runId)) {
            reports.keys.firstOrNull()?.let(reports::remove)
        }
        reports[runId] = ScheduledTaskRunReport(outcome, summary.trim().take(ScheduledTaskContext.MAX_REPORT_SUMMARY_CHARS))
    }

    fun peek(runId: String): ScheduledTaskRunReport? = reports[runId]

    fun consume(runId: String): ScheduledTaskRunReport? = if (runId.isBlank()) null else reports.remove(runId)

    fun clear(runId: String) {
        if (runId.isNotBlank()) reports.remove(runId)
    }

    internal fun clearAllForTests() = reports.clear()
}

/** 运行期自作用域工具：只读任务上下文、写本次结论与任务小记事本，不授予其它权限。 */
internal object ScheduledTaskSelfTools {
    const val REPORT_TOOL = "scheduled_task_report"
    const val UPDATE_MEMO_TOOL = "scheduled_task_update_memo"
    val NAMES: Set<String> = setOf(REPORT_TOOL, UPDATE_MEMO_TOOL)

    fun isSelfTool(name: String): Boolean = name in NAMES

    fun schemas(): JSONArray = JSONArray().apply {
        for (schema in listOf(reportSchema(), updateMemoSchema())) {
            put(JSONObject().put("type", "function").put("function", schema))
        }
    }

    fun reportSchema(): JSONObject = JSONObject()
        .put("name", REPORT_TOOL)
        .put(
            "description",
            "上报本次自动任务的结论。outcome=no_change 表示本次检查没有发现需要通知用户的变化（仅在“仅在变化时通知”模式生效）；" +
                "outcome=deliver 表示有结果需要告知用户，summary 为一句面向用户的摘要（不超过 300 字）。",
        )
        .put(
            "parameters",
            JSONObject()
                .put("type", "object")
                .put(
                    "properties",
                    JSONObject()
                        .put(
                            "outcome",
                            JSONObject().put("type", "string").put("enum", JSONArray(listOf("deliver", "no_change")))
                                .put("description", "deliver=有结果需要告知用户；no_change=本次无变化、无需通知。"),
                        )
                        .put(
                            "summary",
                            JSONObject().put("type", "string")
                                .put("maxLength", ScheduledTaskContext.MAX_REPORT_SUMMARY_CHARS)
                                .put("description", "不超过 300 字的结论摘要；无变化时说明检查了什么、为何无变化。"),
                        ),
                )
                .put("required", JSONArray(listOf("outcome", "summary"))),
        )

    fun updateMemoSchema(): JSONObject = JSONObject()
        .put("name", UPDATE_MEMO_TOOL)
        .put(
            "description",
            "更新该自动任务的小记事本（覆盖写入，最长 16000 字）。用于记录长期关注的线索、上次结论、下次要对比的基线；" +
                "传入空字符串可清空。不会触发排期重算。",
        )
        .put(
            "parameters",
            JSONObject()
                .put("type", "object")
                .put(
                    "properties",
                    JSONObject().put(
                        "content",
                        JSONObject().put("type", "string")
                            .put("maxLength", ScheduledTaskContext.MAX_MEMO_CHARS)
                            .put("description", "新的完整记事本内容，会覆盖旧内容；最长 16000 字。"),
                    ),
                )
                .put("required", JSONArray(listOf("content"))),
        )
}
