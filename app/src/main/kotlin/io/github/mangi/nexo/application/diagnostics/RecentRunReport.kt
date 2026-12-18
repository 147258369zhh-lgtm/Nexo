package io.github.mangi.nexo.application.diagnostics

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.net.Uri
import android.os.Build
import io.github.mangi.nexo.BuildConfig
import io.github.mangi.nexo.data.repository.NexoExecutionStore
import io.github.zhh_lgtm.nexo.application.api.ExecutionFact
import java.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Project diagnostic fields only. Raw messages, references, parameters and identifiers stay private. */
internal object RecentRunReport {
    private const val DAY = 86_400_000L
    private const val TAIL = 100

    fun eventLine(fact: ExecutionFact): String = buildString {
        append(Instant.ofEpochMilli(fact.createdAt)).append("  ").append(fact.type.name)
        fact.state?.let { append(" state=").append(it.name) }
        fact.success?.let { append(" success=").append(it) }
        fact.errorCode?.let { append(" error=").append(WorkflowTrace.safeCode(it)) }
    }

    suspend fun collect(context: Context): String = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val cutoff = now - DAY
        val app = context.applicationContext
        buildString {
            appendLine("Nexo Doctor · ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
            appendLine("Android API ${Build.VERSION.SDK_INT} · ${Instant.ofEpochMilli(now)}")
            appendLine("最近 24 小时 · 最多 20 次运行 · 每次末尾 100 条事件")
            appendLine()
            appendLine("进程退出记录")
            runCatching {
                app.getSystemService(ActivityManager::class.java)
                    .getHistoricalProcessExitReasons(app.packageName, 0, 20)
                    .filter { it.timestamp in cutoff..now }
            }.onSuccess { exits ->
                if (exits.isEmpty()) appendLine("暂无记录")
                exits.forEach { exit ->
                    val reason = when (exit.reason) {
                        ApplicationExitInfo.REASON_CRASH -> "应用崩溃"
                        ApplicationExitInfo.REASON_CRASH_NATIVE -> "原生崩溃"
                        ApplicationExitInfo.REASON_ANR -> "应用无响应"
                        ApplicationExitInfo.REASON_LOW_MEMORY -> "系统内存不足"
                        ApplicationExitInfo.REASON_USER_REQUESTED -> "用户停止"
                        else -> "系统原因 ${exit.reason}"
                    }
                    val process = if (exit.processName == app.packageName) "主进程" else "子进程"
                    appendLine("${Instant.ofEpochMilli(exit.timestamp)}  $process  $reason  PSS=${exit.pss} KB")
                }
            }.onFailure { appendLine("无法读取系统退出记录") }
            appendLine()
            appendLine("模型请求 · 最近 200 次")
            appendLine("渠道、模型与账号已匿名化。reported 为上游回报费用，? 表示未提供。")
            runCatching { RequestAttemptLog.recent(app, cutoff, now) }
                .onSuccess { rows -> if (rows.isEmpty()) appendLine("暂无记录") else rows.forEach { appendLine(it) } }
                .onFailure { appendLine("请求记录读取失败") }
            appendLine()
            appendLine("运行轨迹")
            val runIds = mutableListOf<String>()
            runCatching {
                val store = NexoExecutionStore.get(app)
                val recent = store.recent(20).filter { it.updatedAt in cutoff..now }
                if (recent.isEmpty()) appendLine("暂无记录")
                recent.forEachIndexed { index, run ->
                    runIds += run.request.runId.value
                    appendLine("#${index + 1}  ${run.request.source}  ${run.request.mode}  ${run.state}")
                    runCatching {
                        store.timeline(run.request.runId, maxOf(-1L, run.lastSequence - TAIL), TAIL)
                            .filter { it.fact.createdAt in cutoff..now }.forEach { appendLine(eventLine(it.fact)) }
                    }.onFailure { appendLine("此项运行记录读取失败") }
                    appendLine()
                }
            }.onFailure { appendLine("运行记录读取失败") }
            appendLine()
            appendLine("工作流与工具变化 · 最多 ${WorkflowTrace.MAX_EVENTS} 条 · 同一编号对应同一次运行")
            runCatching { WorkflowTrace.recent(app, runIds, now) }
                .onSuccess { rows -> if (rows.isEmpty()) appendLine("暂无记录") else rows.forEach { appendLine(it) } }
                .onFailure { appendLine("工具变化记录读取失败") }
        }
    }

    suspend fun export(context: Context, uri: Uri, report: String) = withContext(Dispatchers.IO) {
        require(uri.scheme == "content")
        requireNotNull(context.contentResolver.openOutputStream(uri, "wt")).bufferedWriter(Charsets.UTF_8)
            .use { it.write(report) }
    }
}
