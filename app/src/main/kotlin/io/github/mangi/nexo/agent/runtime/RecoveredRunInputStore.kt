package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.capability.NexoToolDescriptors
import android.content.ContentValues
import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import io.github.mangi.nexo.agent.model.AgentConversationCodec
import io.github.mangi.nexo.agent.model.ConversationMessage
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.model.AgentToolBatchRecovery
import io.github.mangi.nexo.agent.workflow.WorkflowRevisionStore
import io.github.mangi.nexo.storage.NexoRunDatabase
import io.github.mangi.nexo.storage.NexoRunLedgerSchema
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import java.io.Closeable
import java.security.MessageDigest
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/** Answer, consumed marker and continuation outbox share a single durable transaction. */
internal class RecoveredRunInputStore(context: Context) : Closeable {
    private val appContext: Context = context.applicationContext

    internal val writableDatabase: SupportSQLiteDatabase
        get() = NexoRunDatabase.get(appContext).openHelper.writableDatabase

    internal val readableDatabase: SupportSQLiteDatabase
        get() = NexoRunDatabase.get(appContext).openHelper.readableDatabase

    override fun close() = Unit

    data class Prepared(
        val requestId: String,
        val runId: String,
        val originalRunId: String,
        val messages: List<ConversationMessage>,
        val providerId: String,
        val model: String,
        val uncertainTools: Set<String>,
        val exact: Boolean,
        val toolCallId: String = "",
        val toolName: String = "",
        val mcpContinuationId: String? = null,
        val mcpInputRequestId: String? = null,
        val mcpInputPage: Int = 0,
        val answerResult: JSONObject = JSONObject(),
        val mcpOriginRunId: String? = null,
        val workflowMode: String? = null,
        val workflowReviewOnly: Boolean = false,
        val workflowGoalRevision: String? = null,
        val onDeviceOnly: Boolean = false,
        private val settledReplayKeys: Set<SettledInputReplayGuard.Key> = emptySet(),
    ) {
        fun settledReplayDenial(call: AgentToolProtocol.ToolCall, effect: EffectClass): AgentToolProtocol.ToolResult? =
            SettledInputReplayGuard.denial(settledReplayKeys, call, effect)
    }

    fun requireLocalProcessing(runId: String) {
        writableDatabase.execSQL("INSERT OR IGNORE INTO local_processing_runs(run_id) VALUES (?)", arrayOf(runId))
    }

    internal fun restricted(context: Context, originalRunId: String): Boolean {
        // An input request can be owned by a child already running when the parent was steered.
        val ledger = io.github.mangi.nexo.data.repository.NexoExecutionStore.get(context)
        var id: io.github.zhh_lgtm.nexo.kernel.api.RunId? = NexoRunMapper.canonicalRunId(originalRunId)
        val seen = mutableSetOf<String>()
        while (id != null) {
            check(seen.add(id.value)) { "INVALID_RECOVERY_ANCESTRY" }
            if (NexoRunLedgerSchema.rawQuery(readableDatabase, "SELECT 1 FROM local_processing_runs WHERE run_id=?", arrayOf(id.value))
                    .use { it.moveToFirst() }
            ) return true
            id = ledger.find(id)?.request?.parentRunId
        }
        return false
    }

    fun consumed(id: String): Boolean = NexoRunLedgerSchema.rawQuery(
        readableDatabase, "SELECT 1 FROM input_outbox WHERE request_id=?", arrayOf(id),
    ).use { it.moveToFirst() }

    private data class PendingDispatch(val runId: String, val payloadRef: String)

    private fun pendingDispatch(db: SupportSQLiteDatabase, requestId: String): PendingDispatch? =
        NexoRunLedgerSchema.rawQuery(
            db, "SELECT run_id,payload_ref FROM input_outbox WHERE request_id=? AND state='claimed'", arrayOf(requestId),
        ).use { if (it.moveToFirst()) PendingDispatch(it.getString(0), it.getString(1)) else null }

    fun pendingAnswer(context: Context, requestId: String, originalRunId: String): String? {
        val pending = pendingDispatch(readableDatabase, requestId) ?: return null
        val body = WorkflowRevisionStore(context).read(pending.runId, "input", pending.payloadRef)
        if (body.getString("request_id") != requestId || body.getString("original_run_id") != originalRunId) return null
        val result = body.getJSONObject("result")
        return result.optJSONArray("answers")?.let { JSONObject().put("answers", it).toString() }
            ?: result.getString("answer")
    }

    /** Rotate the dispatch identity only while the previous attempt has not started execution. */
    fun retryPending(context: Context, requestId: String, originalRunId: String): Prepared? {
        val db = writableDatabase
        return NexoRunLedgerSchema.inTransaction(db) {
            val previous = pendingDispatch(db, requestId) ?: return@inTransaction null
            val store = WorkflowRevisionStore(context)
            val body = store.read(previous.runId, "input", previous.payloadRef)
            check(body.getString("request_id") == requestId && body.getString("original_run_id") == originalRunId)
            val runId = "input-resume-${UUID.randomUUID()}"
            body.put("run_id", runId)
            if (!body.optBoolean("on_device_only") && restricted(context, originalRunId)) body.put("on_device_only", true)
            val ref = store.save(runId, "input", body)
            val prepared = decode(body)
            check(
                NexoRunLedgerSchema.update(
                    db, "input_outbox",
                    ContentValues().apply { put("run_id", runId); put("payload_ref", ref) },
                    "request_id=? AND run_id=? AND state='claimed'", arrayOf(requestId, previous.runId),
                ) == 1,
            )
            prepared
        }
    }

    fun consumeTerminal(context: Context, request: RunInputRequest, phase: RunInputPhase) {
        require(phase != RunInputPhase.ANSWERED && phase != RunInputPhase.REQUESTED)
        val result = JSONObject().put("request_id", request.part.requestId).put("status", phase.name.lowercase()).put("ok", false)
        val runId = "input-resume-${UUID.nameUUIDFromBytes(request.part.requestId.toByteArray())}"
        val body = JSONObject().put("request_id", request.part.requestId).put("original_run_id", request.runId)
            .put("result", result).put("run_id", runId)
        val ref = WorkflowRevisionStore(context).save(runId, "input", body)
        val db = writableDatabase
        NexoRunLedgerSchema.inTransaction(db) {
            check(!consumed(request.part.requestId)) { "问题已提交或结束" }
            NexoRunLedgerSchema.insertOrThrow(db, "input_outbox", ContentValues().apply {
                put("request_id", request.part.requestId); put("original_run_id", request.runId); put("run_id", runId)
                put("answer_digest", hash(result.toString())); put("payload_ref", ref); put("state", phase.name.lowercase())
                put("created_at", System.currentTimeMillis())
            })
        }
    }

    fun prepare(
        context: Context,
        request: RunInputRequest,
        answer: String,
        fallbackHistory: List<ConversationMessage> = emptyList(),
    ): Prepared {
        require(request.recovered)
        require(request.part.deadlineAtMillis?.let { System.currentTimeMillis() <= it } != false) { "追问已过期，未启动恢复" }
        val answers = if (request.part.questions.isNotEmpty()) RunInputForms.answer(request.part.questions, answer) else null
        require(
            answers != null || (answer.isNotBlank() && answer.length <= 4000 &&
                (request.part.allowFreeText || answer in request.part.options)),
        ) { "回答无效" }
        val original = request.payloadRef?.let { WorkflowRevisionStore(context).readCommitted("input", it) }
        require(original == null || (original.optString("request_id") == request.part.requestId && original.optString("run_id") == request.runId)) { "恢复归属不匹配" }
        val callId = original?.optString("tool_call_id").orEmpty()
        val stored = original?.optString("continuation_messages").orEmpty()
        val base = if (stored.isNotBlank()) AgentConversationCodec.decodeTranscript(stored) else emptyList()
        val toolName = original?.optString("tool_name").orEmpty()
        val mcpId = original?.optString("mcp_continuation_id")?.takeIf(String::isNotBlank)
        val mcpOrigin = original?.optString("mcp_origin_run_id")?.takeIf(String::isNotBlank) ?: request.runId
        val mcpRecoverable = mcpId != null && io.github.mangi.nexo.agent.mcp.McpContinuationRecovery.isRecoverable(context, mcpId, mcpOrigin, callId)
        val exact = callId.isNotBlank() && (toolName == RunUserInput.TOOL || mcpRecoverable) && base.any { message ->
            message.toolCallsJson.takeIf(String::isNotBlank)?.let { raw ->
                val calls = JSONArray(raw)
                (0 until calls.length()).any { index ->
                    calls.getJSONObject(index).optString("id") == callId &&
                        calls.getJSONObject(index).optJSONObject("function")?.optString("name") == toolName
                }
            } == true
        } && base.none { it.role == "tool" && it.toolCallId == callId }
        val result = JSONObject().put("ok", true).put("request_id", request.part.requestId).put("status", "answered")
        if (answers == null) result.put("answer", answer) else result.put("answers", answers)
        val uncertain = linkedSetOf<String>()
        val messages = if (exact) {
            val outstanding = linkedMapOf<String, String>()
            base.forEach { message ->
                if (message.toolCallsJson.isNotBlank()) {
                    val calls = JSONArray(message.toolCallsJson)
                    for (i in 0 until calls.length()) calls.getJSONObject(i).let { call ->
                        outstanding[call.getString("id")] = call.optJSONObject("function")?.optString("name").orEmpty()
                    }
                }
                if (message.role == "tool") outstanding.remove(message.toolCallId)
            }
            outstanding.filterKeys { it != callId }.values.forEach { name ->
                val verdict = io.github.mangi.nexo.agent.capability.NexoToolDescriptors.replayVerdict(name)
                if (verdict.decision != io.github.zhh_lgtm.nexo.application.api.ReplayDecision.RESUME_AUTOMATIC) uncertain.add(name)
            }
            if (mcpRecoverable) base else
                AgentToolBatchRecovery.completeInterrupted(base + ConversationMessage("tool", result.toString(), toolCallId = callId), NexoToolDescriptors::replayVerdict)
        } else {
            uncertain.add("*")
            val taskHistory = if (base.any { it.role == "user" }) base else fallbackHistory
            AgentToolBatchRecovery.completeInterrupted(taskHistory, NexoToolDescriptors::replayVerdict) + ConversationMessage(
                "user",
                "[明确降级恢复：旧记录缺少原始工具调用或协议续答状态，本消息不是原 tool_result。不得重放先前产生副作用的操作，只能依据现有记录整理答复与待核对项。]\n" +
                    "原问题：${request.part.question}\n用户本次补充：${if (answers == null) answer else answers.toString()}",
            )
        }
        if (io.github.mangi.nexo.agent.approval.ApprovalLearningStore(context).rememberedPolicy(request.runId) == null)
            uncertain.add("*")
        val runId = "input-resume-${UUID.nameUUIDFromBytes(request.part.requestId.toByteArray())}"
        val body = JSONObject().put("request_id", request.part.requestId).put("original_run_id", request.runId)
            .put("run_id", runId).put("tool_call_id", callId).put("tool_name", toolName).put("exact", exact)
            .put(
                "on_device_only",
                restricted(context, request.runId) ||
                    RunProcessingConstraint.fromAnswer(answer, request.part.allowFreeText, request.part.options, answers),
            )
            .put("provider_id", if (exact) original?.optString("provider_id") else "")
            .put("model", if (exact) original?.optString("model") else "")
            .put("uncertain_tools", JSONArray(uncertain.toList())).put("result", result)
            .put("workflow_mode", original?.optString("workflow_mode")?.takeIf { it in setOf("CHAT", "PLAN", "GOAL") })
            .put("workflow_review_only", original?.optBoolean("workflow_review_only") == true)
            .put("workflow_goal_revision", original?.opt("workflow_goal_revision") as? String)
            .put("messages", AgentConversationCodec.encodeTranscriptForStorage(messages))
        if (exact && mcpRecoverable) body.put("mcp_continuation_id", mcpId)
            .put("mcp_origin_run_id", mcpOrigin)
            .put("mcp_input_request_id", original.optString("mcp_input_request_id"))
            .put("mcp_input_page", original.optInt("mcp_input_page", 0))
        val ref = WorkflowRevisionStore(context).save(runId, "input", body)
        val db = writableDatabase
        NexoRunLedgerSchema.inTransaction(db) {
            check(!consumed(request.part.requestId)) { "回答已经提交；恢复执行状态需要核对，未重复启动" }
            NexoRunLedgerSchema.insertOrThrow(db, "input_outbox", ContentValues().apply {
                put("request_id", request.part.requestId); put("original_run_id", request.runId); put("run_id", runId)
                put("answer_digest", hash(result.toString())); put("payload_ref", ref); put("state", "claimed")
                put("created_at", System.currentTimeMillis())
            })
        }
        return decode(body)
    }

    /** A process restart cannot reclaim a dispatched continuation whose effects are unknown. */
    fun claimExecution(context: Context, requestId: String, runId: String): Prepared {
        val db = writableDatabase
        val claimed = NexoRunLedgerSchema.inTransaction(db) {
            val ref = NexoRunLedgerSchema.rawQuery(
                db, "SELECT payload_ref,state,run_id FROM input_outbox WHERE request_id=?", arrayOf(requestId),
            ).use { rows ->
                check(rows.moveToFirst() && rows.getString(1) == "claimed" && rows.getString(2) == runId) { "恢复已领取或身份不匹配，未重复执行" }
                rows.getString(0)
            }
            val body = WorkflowRevisionStore(context).readCommitted("input", ref)
            check(body.getString("run_id") == runId && body.getString("request_id") == requestId)
            val prepared = decode(body)
            check(
                NexoRunLedgerSchema.update(
                    db, "input_outbox", ContentValues().apply { put("state", "running") },
                    "request_id=? AND run_id=? AND state='claimed'", arrayOf(requestId, runId),
                ) == 1,
            )
            prepared
        }
        val uncertain = if (claimed.exact && claimed.toolName == RunUserInput.TOOL) {
            val original = io.github.zhh_lgtm.nexo.kernel.api.RunId(claimed.originalRunId)
            val settled = runCatching {
                io.github.mangi.nexo.data.repository.NexoExecutionStore(context).use { ledger ->
                    ledger.find(original) != null && ledger.pendingEffectReviewCount(original) == 0
                }
            }.getOrDefault(false)
            if (!settled) claimed.uncertainTools + "*" else claimed.uncertainTools
        } else claimed.uncertainTools
        return claimed.copy(
            uncertainTools = uncertain,
            settledReplayKeys = SettledInputReplayGuard.load(context, claimed),
            onDeviceOnly = claimed.onDeviceOnly || restricted(context, claimed.originalRunId),
        )
    }

    fun finish(runId: String, succeeded: Boolean) {
        NexoRunLedgerSchema.update(
            writableDatabase, "input_outbox",
            ContentValues().apply { put("state", if (succeeded) "completed" else "interrupted") },
            "run_id=? AND state='running'", arrayOf(runId),
        )
    }

    private fun decode(body: JSONObject): Prepared {
        val names = body.getJSONArray("uncertain_tools")
        return Prepared(
            body.getString("request_id"), body.getString("run_id"), body.getString("original_run_id"),
            AgentConversationCodec.decodeTranscript(body.getString("messages")), body.optString("provider_id"), body.optString("model"),
            (0 until names.length()).map(names::getString).toSet(), body.getBoolean("exact"),
            body.optString("tool_call_id"), body.optString("tool_name"), body.optString("mcp_continuation_id").takeIf(String::isNotBlank),
            body.optString("mcp_input_request_id").takeIf(String::isNotBlank), body.optInt("mcp_input_page", 0), body.getJSONObject("result"),
            body.optString("mcp_origin_run_id").takeIf(String::isNotBlank),
            body.optString("workflow_mode").takeIf { it in setOf("CHAT", "PLAN", "GOAL") }, body.optBoolean("workflow_review_only"),
            workflowGoalRevision = body.opt("workflow_goal_revision") as? String,
            onDeviceOnly = body.optBoolean("on_device_only"),
        )
    }

    private fun hash(value: String): String = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
        .joinToString("") { "%02x".format(it.toInt() and 255) }
}
