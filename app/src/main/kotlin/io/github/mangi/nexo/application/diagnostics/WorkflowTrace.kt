package io.github.mangi.nexo.application.diagnostics

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import io.github.mangi.nexo.agent.tool.AgentToolRequirements
import java.io.File
import java.security.MessageDigest
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Bounded local telemetry. No payloads, paths, model strings or extension names enter the queue. */
internal object WorkflowTrace {
    private const val DAY = 86_400_000L
    internal const val MAX_EVENTS = 600
    private const val MAX_COUNT = 1_000_000
    private val events = setOf(
        "MODE_CHAT", "MODE_PLAN", "MODE_GOAL", "TOOLSET", "TOOL_ACTIVATED", "TOOL_DISCOVERED",
        "TOOL_FINISHED", "SCAN_INCOMPLETE", "DELIVERY_VERIFIED", "WORKFLOW_WAITING",
        "WORKFLOW_COMPLETED", "POLICY_CHANGED", "WORKFLOW_STARTED", "WORKFLOW_BLOCKED", "PROGRAM_ERROR",
    )
    private val codes = setOf(
        "PLAN_REVIEW", "WAITING_USER", "NO_PROGRESS", "DELIVERY_MISSING", "EVIDENCE_MISSING",
        "VERSION_CHANGED", "EFFECT_UNKNOWN", "VERIFY_FAILED", "READ_ONLY", "MODEL_REPLY", "TOOL_UNAVAILABLE", "OK",
        "STALE_CURSOR", "DIRECTORY_REPLACED", "FILE_CHANGED", "FILE_NOT_FOUND", "NOT_FOUND", "NOT_A_FILE",
        "TOOL_NOT_ALLOWED_BY_RUNTIME_POLICY", "TOOL_NOT_ACTIVE", "TOOL_NOT_ACTIVATED", "TOOL_NOT_FOUND",
        "TOOL_GROUP_DISABLED", "TOOL_NOT_OFFERED", "WORKFLOW_READ_ONLY", "GRANT_EXPIRED", "TOOL_ACTIVATION_LIMIT",
        "TOOL_REPLACEMENT_NOT_ACTIVE", "CAPABILITY_UNAVAILABLE", "TOOL_NOT_AVAILABLE",
        "UNKNOWN_TOOL", "TOOL_DISABLED", "TOOL_EXECUTION_FAILED", "TOOL_FAILED", "TOOL_TIMEOUT",
        "APPROVAL_POLICY_CHANGED", "APPROVAL_DENIED", "APPROVAL_REQUIRED", "PERMISSION_DENIED", "POLICY_DENIED",
        "SKILL_SCOPE_DENIED", "SKILL_TOOL_NOT_ALLOWED", "SKILL_READ", "SKILL_ACTIVATED", "SKILL_DEACTIVATED",
        "SCAN_INCOMPLETE", "DELIVERY_FAILED", "DELIVERY_DENIED", "DELIVERY_UNVERIFIED", "DELIVERY_VERIFIED",
        "INVALID_ARGUMENT", "INVALID_ARGUMENTS", "RUN_CONTEXT_REQUIRED", "NO_PROJECT_WORKSPACE",
        "TERMINAL_TOOLS_DISABLED", "TERMINAL_CLOSED", "ROOT_REQUIRED", "CANCELLED", "TIMEOUT", "ERROR",
        "RUNTIME_FAILED", "APPROVAL_RECORD_FAILED", "CONTEXT_OVERFLOW", "WORKFLOW_NO_PROGRESS",
        "WORKFLOW_GOAL_BUDGET_PAUSED", "MODEL_TIMEOUT", "RATE_LIMITED", "WORKFLOW_RECOVERY_EFFECT_REVIEW_REQUIRED",
        "EMPTY_RESPONSE", "HTTP_429", "HTTP_400", "STREAM_INCOMPLETE", "MODEL_EMPTY_RESPONSE", "MODEL_QUOTA_EXHAUSTED",
    )
    private val builtIns by lazy {
        // Static registry only. Never use the live catalog, which includes user-defined tools.
        AgentToolRequirements.registeredNames() + setOf(
            "tool_search", "tool_describe", "tool_activate", "conversation_history",
            "subagent", "subagent_profile",
        ) - setOf("plugin", "connector_call")
    }
    internal fun safeCode(code: String): String = if (code in codes) code else "OTHER"
    private fun safeTool(tool: String) = when (tool) {
        "" -> ""
        in builtIns -> tool
        else -> "EXTERNAL"
    }

    // The correlation key stays inside noBackupFilesDir. Reports contain per-export ordinals only.
    private fun key(runId: String) = MessageDigest.getInstance("SHA-256").digest(runId.toByteArray())
        .take(16).joinToString("") { it.toUByte().toString(16).padStart(2, '0') }

    private sealed interface Work
    private class Flush(val done: CompletableDeferred<Unit>) : Work
    private class Row(
        val app: Context, val time: Long, val run: String, val round: Int, val event: String,
        val tool: String, val code: String, val count: Int, val names: String?,
    ) : Work

    private val dropped = AtomicInteger()
    private val queue by lazy {
        Channel<Work>(256).also { channel ->
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                for (first in channel) {
                    val batch = ArrayList<Row>(32)
                    var work: Work? = first
                    while (work is Row && batch.size < 32) {
                        batch.add(work)
                        work = if (batch.size == 32) null else channel.tryReceive().getOrNull()
                    }
                    if (batch.isNotEmpty()) {
                        runCatching { transact(batch.first().app, batch) }
                            .onFailure { dropped.addAndGet(batch.size) }
                    }
                    if (work is Flush) work.done.complete(Unit)
                }
            }
        }
    }

    fun record(
        context: Context, runId: String, round: Int, event: String,
        tool: String = "", code: String = "", count: Int = 0,
    ) {
        if (event !in events || runId.isBlank()) return
        enqueue(context, runId, round, event, tool, code, count, null)
    }

    fun tools(context: Context, runId: String, round: Int, names: Set<String>) {
        if (runId.isBlank()) return
        enqueue(context, runId, round, "TOOLSET", "", "", names.size, names)
    }

    private fun enqueue(
        context: Context, runId: String, round: Int, event: String, tool: String, code: String,
        count: Int, names: Set<String>?,
    ) {
        runCatching {
            val row = Row(
                context.applicationContext, System.currentTimeMillis(), key(runId), round.coerceIn(0, MAX_COUNT),
                event, safeTool(tool), if (code.isEmpty()) "" else safeCode(code), count.coerceIn(0, MAX_COUNT),
                names?.let { sent -> builtIns.filter { it in sent }.sorted().joinToString(",") },
            )
            if (!queue.trySend(row).isSuccess) dropped.incrementAndGet()
        }.onFailure { dropped.incrementAndGet() }
    }

    /** SQLite serializes writes from main and service processes, including the retention cut. */
    private fun transact(app: Context, batch: List<Row>, now: Long = System.currentTimeMillis(), read: Boolean = false): List<Row> {
        val file = File(app.noBackupFilesDir, "workflow-trace.db")
        if (read && !file.exists()) return emptyList()
        return SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            db.beginTransaction()
            try {
                db.execSQL("""CREATE TABLE IF NOT EXISTS trace(
                    id INTEGER PRIMARY KEY, ts INTEGER NOT NULL, run TEXT NOT NULL, round INTEGER NOT NULL,
                    event TEXT NOT NULL, tool TEXT NOT NULL, code TEXT NOT NULL, amount INTEGER NOT NULL, names TEXT)""")
                for (row in batch) db.execSQL(
                    "INSERT INTO trace(ts,run,round,event,tool,code,amount,names) VALUES(?,?,?,?,?,?,?,?)",
                    arrayOf<Any?>(row.time, row.run, row.round, row.event, row.tool, row.code, row.count, row.names),
                )
                db.delete("trace", "ts < ?", arrayOf((now - DAY).toString()))
                db.execSQL("DELETE FROM trace WHERE id <= (SELECT id FROM trace ORDER BY id DESC LIMIT 1 OFFSET $MAX_EVENTS)")
                val rows = if (!read) emptyList() else db.rawQuery(
                    "SELECT ts,run,round,event,tool,code,amount,names FROM trace WHERE ts <= ? ORDER BY ts,id",
                    arrayOf(now.toString()),
                ).use { cursor ->
                    buildList {
                        while (cursor.moveToNext()) {
                            val event = cursor.getString(3).takeIf { it in events } ?: continue
                            add(Row(app, cursor.getLong(0), cursor.getString(1), cursor.getInt(2).coerceIn(0, MAX_COUNT),
                                event, safeTool(cursor.getString(4)), cursor.getString(5).let { if (it.isEmpty()) "" else safeCode(it) },
                                cursor.getInt(6).coerceIn(0, MAX_COUNT), cursor.getString(7)))
                        }
                    }
                }
                db.setTransactionSuccessful()
                rows
            } finally {
                db.endTransaction()
            }
        }
    }

    suspend fun recent(
        context: Context, runIds: List<String>, now: Long = System.currentTimeMillis(),
    ): List<String> = withContext(Dispatchers.IO) {
        val flushed = withTimeoutOrNull(2500L) {
            val done = CompletableDeferred<Unit>()
            queue.send(Flush(done))
            done.await()
        }
        val rows = transact(context.applicationContext, emptyList(), now, read = true)
        val numbers = runIds.take(20).mapIndexed { i, id -> key(id) to (i + 1) }.toMap().toMutableMap()
        for (row in rows.asReversed()) {
            if (numbers.size >= 20) break
            numbers.putIfAbsent(row.run, numbers.size + 1)
        }
        val prior = mutableMapOf<String, Pair<Int, Set<String>>>()
        buildList {
            if (flushed == null || dropped.get() > 0) add("记录不完整，部分事件未写入")
            for (row in rows) {
                val number = numbers[row.run] ?: continue
                add(buildString {
                    append(Instant.ofEpochMilli(row.time)).append("  #").append(number)
                    append(" round=").append(row.round).append(' ').append(row.event)
                    if (row.tool.isNotEmpty()) append(" tool=").append(row.tool)
                    if (row.code.isNotEmpty()) append(" code=").append(row.code)
                    append(" count=").append(row.count)
                    if (row.event == "TOOLSET" && row.names != null) {
                        val current = row.names.split(',').filterTo(sortedSetOf()) { it in builtIns }
                        val previous = prior[row.run]
                        if (previous == null) {
                            append(" initial=").append(current.joinToString(",").ifEmpty { "-" })
                        } else {
                            append(" previousRound=").append(previous.first)
                            append(" added=").append((current - previous.second).joinToString(",").ifEmpty { "-" })
                            append(" removed=").append((previous.second - current).joinToString(",").ifEmpty { "-" })
                        }
                        append(" external=").append((row.count - current.size).coerceAtLeast(0))
                        prior[row.run] = row.round to current
                    }
                })
            }
        }
    }
}
