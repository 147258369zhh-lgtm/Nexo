package io.github.mangi.nexo.agent.runtime

import android.content.Context
import io.github.zhh_lgtm.nexo.toolpermissions.AgentToolPolicy
import io.github.mangi.nexo.fork.tasks.AgentTaskDatabase
import io.github.mangi.nexo.fork.tasks.ScheduledTaskContext
import io.github.mangi.nexo.fork.tasks.ScheduledTaskReportOutcome
import io.github.mangi.nexo.fork.tasks.ScheduledTaskRunContext
import io.github.mangi.nexo.fork.tasks.ScheduledTaskRunReportRegistry
import io.github.mangi.nexo.fork.tasks.ScheduledTaskSelfTools
import org.json.JSONArray
import org.json.JSONObject

/** 解析纯 AI 自动任务运行期上下文（仅新式外部归档 handoff 携带）。 */
internal fun scheduledTaskRunContextFromHandoff(handoff: AgentRuntimeWire.EntryHandoff?): ScheduledTaskRunContext? =
    handoff?.takeIf { it.source == AgentRuntimeWire.SCHEDULED_TASK_HANDOFF_SOURCE }
        ?.let { AgentExternalArchivePayload.from(it.payload) }
        ?.adapterPayload
        ?.let(ScheduledTaskRunContext::fromAdapterPayload)

internal fun scheduledTaskToolScope(
    appContext: Context,
    context: ScheduledTaskRunContext?,
    runtimeRunId: String,
): ScheduledTaskToolScope? = context?.let { run ->
    ScheduledTaskToolScope(runtimeRunId) { content ->
        AgentTaskDatabase.get(appContext).agentTaskDao().updateDefinitionMemo(run.taskId, content) > 0
    }
}

internal fun appendScheduledTaskSelfToolSchemas(tools: JSONArray, context: ScheduledTaskRunContext?) {
    if (context == null) return
    val schemas = ScheduledTaskSelfTools.schemas()
    for (i in 0 until schemas.length()) tools.put(schemas.getJSONObject(i))
}

/** 纯 AI 自动任务运行期隐藏任务管理工具，并让自作用域工具不受任务白名单与普通边界过滤影响。 */
internal fun scheduledTaskSelfToolPolicy(policy: AgentToolPolicy, context: ScheduledTaskRunContext?): AgentToolPolicy {
    if (context == null) return policy
    val hidden = listOf("automation_manage", "schedule_*", "task_*", "tasks_*")
    return AgentToolPolicy(
        allowedTools = policy.allowedTools?.let { (it + ScheduledTaskSelfTools.NAMES).distinct() },
        disallowedTools = (policy.disallowedTools + hidden).filterNot(ScheduledTaskSelfTools::isSelfTool).distinct(),
    )
}

/** 纯 AI 自动任务运行期的自作用域工具执行器：只写本次运行结论或任务小记事本。 */
internal class ScheduledTaskToolScope(
    private val runtimeRunId: String,
    private val updateMemo: (suspend (String) -> Boolean)? = null,
) {
    suspend fun execute(name: String, args: JSONObject): String {
        if (runtimeRunId.isBlank()) return error("TOOL_NOT_AVAILABLE", "该工具仅在自动任务运行期间可用")
        return when (name) {
            ScheduledTaskSelfTools.REPORT_TOOL -> {
                val outcome = ScheduledTaskReportOutcome.fromWire(args.optString("outcome"))
                    ?: return error("INVALID_ARGUMENT", "outcome 必须是 deliver 或 no_change")
                val summary = args.optString("summary").trim()
                if (summary.length > ScheduledTaskContext.MAX_REPORT_SUMMARY_CHARS) {
                    return error("INVALID_ARGUMENT", "summary 不能超过 300 字")
                }
                ScheduledTaskRunReportRegistry.record(runtimeRunId, outcome, summary)
                JSONObject().put("ok", true).put("outcome", outcome.wire).toString()
            }
            ScheduledTaskSelfTools.UPDATE_MEMO_TOOL -> {
                val content = args.optString("content")
                if (content.length > ScheduledTaskContext.MAX_MEMO_CHARS) {
                    return error("INVALID_ARGUMENT", "content 不能超过 16000 字")
                }
                val updater = updateMemo ?: return error("TOOL_NOT_AVAILABLE", "当前任务不支持更新记事本")
                if (!updater(content)) return error("TOOL_NOT_AVAILABLE", "任务不存在或已删除，记事本未保存")
                JSONObject().put("ok", true).put("chars", content.length).toString()
            }
            else -> error("UNKNOWN_TOOL", "未知工具：$name")
        }
    }

    private fun error(code: String, message: String): String =
        JSONObject().put("ok", false).put("code", code).put("message", message).toString()
}
