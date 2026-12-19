package io.github.mangi.nexo.agent.runtime

import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import android.os.Parcel
import android.os.ParcelFileDescriptor
import io.github.mangi.nexo.agent.model.AgentContextSnapshot
import io.github.mangi.nexo.agent.model.AgentConversationCodec
import io.github.mangi.nexo.agent.model.ConversationMessage
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.prompt.PromptRunScope
import io.github.zhh_lgtm.nexo.kernel.api.ApprovalGrantScope
import io.github.zhh_lgtm.nexo.run.TaskRuntimeReceipt
import io.github.zhh_lgtm.nexo.toolpermissions.AgentToolPolicy
import java.io.Closeable
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * AgentRuntime 跨进程通信协议。
 *
 * 入口进程通过 bind + Messenger 与模块自身进程的 `AgentRuntimeService` 通信：
 * 发送一次运行请求，接收事件流和最终结果。
 * 请求与事件 Bundle 编解码已拆分至 [AgentRunRequestBundleCodec] 与 [AgentEventBundleCodec]。
 */
object AgentRuntimeWire {
    const val MSG_READ_CONTEXT_RESULT = 15
    // A distinct code prevents old services from accepting an unknown descriptor as an empty owner.
    const val MSG_READ_CONTEXT_RESULT_FD = 26
    const val OP_CHAT = "chat"
    const val SOFTWARE_BUTLER_SESSION_ID = "nexo-app-control-console"
    const val OP_RESUME_INPUT = "resume_input"
    const val OP_COMPACT = "compact"
    const val OP_REWRITE_REPLY = "rewrite_reply"
    const val OP_MODEL_TASK = "model_task"
    const val OP_DIRECT_MEDIA = "direct_media"

    const val AGENT_UI_HANDOFF_SOURCE = "agent_ui"
    const val NEXO_VOICE_HANDOFF_SOURCE = "nexo_voice"
    const val MEETING_HANDOFF_SOURCE = "meeting"
    const val SCHEDULED_TASK_HANDOFF_SOURCE = "scheduled_task"
    const val A2A_HANDOFF_SOURCE = "a2a"

    class PayloadTooLargeException(sizeBytes: Int) : IllegalArgumentException(
        "Agent Runtime 请求元数据过大（$sizeBytes bytes）；请缩短输入或会话历史后重试",
    )

    const val ACTION_BIND = "io.github.mangi.nexo.agent.runtime.BIND"

    const val MSG_START_RUN = 1
    const val MSG_EVENT = 2
    const val MSG_RESULT = 3
    const val MSG_CANCEL = 4
    const val MSG_ACK_RESULT = 5
    const val MSG_DRAIN_RESULTS = 6
    const val MSG_DRAIN_RESULTS_RESPONSE = 7

    const val RESULT_PAGE_SIZE = 8
    const val KEY_RESULT_AFTER_CREATED_AT = "result_after_created_at"
    const val KEY_RESULT_AFTER_RUN_ID = "result_after_run_id"

    const val MSG_REQUEST_INGESTED = 8
    const val MSG_QUERY_ACTIVE_RUN = 9
    const val MSG_QUERY_ACTIVE_RUN_RESPONSE = 10
    const val MSG_ATTACH_RUN = 11
    const val MSG_ATTACH_RUN_RESPONSE = 12
    const val MSG_QUERY_ACTIVE_RUNS = 16
    const val MSG_QUERY_ACTIVE_RUNS_RESPONSE = 17
    const val MSG_SUPPLEMENT = 18
    const val MSG_SUPPLEMENT_RESPONSE = 19
    const val MSG_SAVE_OWNER_GOAL = 20
    const val MSG_SAVE_OWNER_GOAL_RESPONSE = 21
    const val MSG_APPROVAL_DECISION = 22
    const val MSG_APPROVAL_DECISION_RESPONSE = 23
    const val MSG_RUN_CONTROL = 24
    const val MSG_RUN_CONTROL_RESPONSE = 25

    const val MAX_DIRECT_MEDIA_ARGUMENT_CHARS = 32_768
    private const val SERVICE_CLASS = "io.github.mangi.nexo.agent.runtime.AgentRuntimeService"

    private const val KEY_RUN_ID = "run_id"
    private const val KEY_OK = "ok"
    private const val KEY_CONTENT = "content"
    private const val KEY_REASONING_CONTENT = "reasoning_content"
    private const val KEY_ERROR = "error"
    private const val KEY_RESULT = "result"
    private const val KEY_TRANSCRIPT_JSON = "transcript_json"
    private const val KEY_HANDOFF = "handoff"
    private const val KEY_HANDOFF_ID = "handoff_id"
    private const val KEY_HANDOFF_SOURCE = "handoff_source"
    private const val KEY_HANDOFF_PAYLOAD = "handoff_payload"
    private const val KEY_HANDOFF_DISMISS_ENTRY_SURFACE_ON_FOREGROUND_OPERATION =
        "handoff_dismiss_entry_surface_on_foreground_operation"
    private const val LEGACY_BREENO_HANDOFF_SOURCE = "breeno"
    private const val KEY_CREATED_AT = "created_at"
    private const val KEY_RESULTS = "results"
    private const val MAX_RESULT_CONTENT_CHARS = 64_000
    private const val MAX_RESULT_REASONING_CHARS = 32_000
    private const val MAX_DRAIN_CONTENT_CHARS = 16_000
    private const val MAX_DRAIN_REASONING_CHARS = 4_000
    private const val MAX_DRAIN_PAUSE_CHARS = 16_384
    internal const val MAX_COMPLETED_RUNS_PARCEL_BYTES = 240 * 1024
    private const val MAX_ACTIVE_RUNS_PARCEL_BYTES = 240 * 1024
    private const val MAX_ACTIVE_HOST_STATES_CHARS = 8_192
    private const val MAX_PAUSE_QUESTION_CHARS = 2_000
    private const val MAX_PAUSE_OPTION_CHARS = 200
    private const val MAX_PAUSE_OPTIONS = 8
    private const val MAX_PAUSE_REASON_CHARS = 600
    private const val MAX_PAUSE_SETTLED_CALLS = 32
    private const val MAX_PAUSE_IDENTITY_CHARS = 128
    private const val TRUNCATED_SUFFIX = "\n\n[跨进程预览过长，已省略中段并保留结尾]\n\n"

    data class RunRequest(
        val runId: String,
        val prompt: String,
        val config: ModelConfig,
        val images: List<AgentToolProtocol.ModelImage>,
        val history: List<ConversationMessage> = emptyList(),
        val handoff: EntryHandoff? = null,
        val modelSessionId: String = "",
        val operation: String = OP_CHAT,
        val rewriteTargetMessageId: String? = null,
        val assistantScreenContext: String = "",
        val toolPolicy: AgentToolPolicy = AgentToolPolicy.UNRESTRICTED,
        val compactionSelection: IntRange? = null,
        val compactionSelections: List<IntRange> = emptyList(),
        val promptScope: PromptRunScope = PromptRunScope(),
        val a2aLocalApproval: A2ALocalApprovalGrant? = null,
        val a2aContinuationCount: Int? = null,
        val a2aSettledCalls: List<String> = emptyList(),
        val quietProgress: Boolean = false,
        val directMediaArguments: String? = null,
        val preloadedWorkflowSkill: PreloadedWorkflowSkill? = null,
        val onDeviceOnly: Boolean = false,
        val resumeFromApproval: Boolean = false,
        val resumedFromRunId: String? = null,
    ) {
        val effectiveModelSessionId: String
            get() = modelSessionId.ifBlank {
                handoff?.takeIf { it.source == AGENT_UI_HANDOFF_SOURCE }
                    ?.let { AgentUiHandoffPayload.from(it.payload).conversationId }
                    ?.takeIf { it.isNotBlank() } ?: runId
            }
    }

    data class PreloadedWorkflowSkill(val id: String, val tools: List<String>)

    data class A2ALocalApprovalGrant(
        val taskId: String,
        val messageId: String,
        val continuationCount: Int,
        val allowedTools: Set<String>,
        val allowedToolEffects: Set<String>,
        val originalGrantFingerprint: String,
        val currentGrantFingerprint: String,
        val pendingTool: String = "",
        val pendingEffect: String = "",
        val pendingArgumentsDigest: String = "",
    )

    enum class RunPhase(val wireValue: String) {
        Preparing("preparing"),
        Running("running"),
        WaitingForGui("waiting_for_gui"),
        WaitingForAuthorization("waiting_for_authorization"),
        WaitingForApproval("waiting_for_approval"),
        WaitingForInput("waiting_for_input"),
        Paused("paused"),
        Committing("committing");

        companion object {
            fun fromWireValue(value: String): RunPhase = entries.firstOrNull { it.wireValue == value } ?: Running
        }
    }

    data class ActiveRunSnapshot(
        val runId: String,
        val conversationId: String,
        val phase: RunPhase = RunPhase.Running,
        val operation: String = OP_CHAT,
        val handoffSource: String = "",
        val hostStatesJson: String = "[]",
    )

    data class WireImage(
        val remoteUrl: String? = null,
        val fileDescriptor: ParcelFileDescriptor? = null,
        val mimeType: String,
        val bytes: Int,
        val width: Int? = null,
        val height: Int? = null,
        val source: String = "unknown",
        val preserveOriginal: Boolean = false,
    )

    class IncomingRunRequest internal constructor(
        val request: RunRequest,
        val images: List<WireImage>,
        private val textBundle: Bundle? = null,
    ) : Closeable {
        private val closed = AtomicBoolean(false)

        val hasDeferredPrompt: Boolean
            get() = textBundle?.let { AgentWireText.hasDescriptor(it, AgentRunRequestBundleCodec.KEY_PROMPT) } == true

        fun materializeText(): RunRequest {
            check(!closed.get()) { "Request already closed" }
            return textBundle?.let { AgentRunRequestBundleCodec.requestFromBundle(it, emptyList(), readText = true) } ?: request
        }

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            textBundle?.let(AgentWireText::close)
            images.forEach { image -> runCatching { image.fileDescriptor?.close() } }
        }
    }

    @Serializable
    data class RunResult(
        override val runId: String,
        override val ok: Boolean,
        override val content: String,
        override val error: String? = null,
        val reasoningContent: String = "",
        val transcript: List<ConversationMessage> = emptyList(),
        val contextSnapshot: AgentContextSnapshot? = null,
        val contextSnapshotRef: String = "",
        val operation: String = OP_CHAT,
        val rewriteTargetMessageId: String? = null,
        override val failureCode: String? = null,
        val pause: RunPause? = null,
        val onDeviceOnly: Boolean? = null,
    ) : TaskRuntimeReceipt {
        override fun isTerminalTaskReceipt(runtimeRunId: String): Boolean =
            runId == runtimeRunId && operation == OP_CHAT && contextSnapshotRef.isBlank() && pause == null
    }

    @Serializable
    data class RunPause(
        val kind: String,
        val question: String = "",
        val options: List<String> = emptyList(),
        val allowFreeText: Boolean = true,
        val reason: String = "",
        val pendingCallId: String = "",
        val pendingTool: String = "",
        val pendingEffect: String = "",
        val pendingArgumentsDigest: String = "",
        val pendingExecuted: Boolean = false,
        val settledCalls: List<String> = emptyList(),
        val settledEffectful: Boolean = false,
    ) {
        companion object {
            const val KIND_INPUT_REQUIRED = "INPUT_REQUIRED"
            const val KIND_AUTH_REQUIRED = "AUTH_REQUIRED"
            const val KIND_APPROVAL_SUSPENDED = "APPROVAL_SUSPENDED"
        }
    }

    @Serializable
    data class EntryHandoff(
        val id: String,
        val source: String,
        val payload: String,
        val dismissEntrySurfaceOnForegroundOperation: Boolean = false,
    )

    @Serializable
    data class CompletedRun(
        val handoff: EntryHandoff,
        val result: RunResult,
        val createdAt: Long,
    )

    data class ApprovalDecisionPayload(
        val runId: String,
        val approvalId: String,
        val approved: Boolean,
        val scope: ApprovalGrantScope = ApprovalGrantScope.ONCE,
        val reason: String? = null,
    )

    fun serviceIntent(applicationId: String): Intent =
        Intent(ACTION_BIND).setComponent(ComponentName(applicationId, SERVICE_CLASS))

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
    }

    fun toBundle(request: RunRequest, images: List<WireImage>, payloadDirectory: File? = null): Bundle =
        AgentRunRequestBundleCodec.toBundle(request, images, payloadDirectory)

    fun toLegacyBundle(request: RunRequest): Bundle = AgentRunRequestBundleCodec.toLegacyBundle(request)

    fun incomingRunRequestFromBundle(bundle: Bundle): IncomingRunRequest =
        AgentRunRequestBundleCodec.incomingRunRequestFromBundle(bundle)

    fun closeImageDescriptors(bundle: Bundle?) = AgentRunRequestBundleCodec.closeImageDescriptors(bundle)

    fun runRequestFromBundle(bundle: Bundle): RunRequest = AgentRunRequestBundleCodec.runRequestFromBundle(bundle)

    fun eventToBundle(event: AgentEvent, payloadDirectory: File? = null): Bundle =
        AgentEventBundleCodec.eventToBundle(event, payloadDirectory)

    fun eventFromBundle(bundle: Bundle): AgentEvent? = AgentEventBundleCodec.eventFromBundle(bundle)

    fun toBundle(handoff: EntryHandoff): Bundle = Bundle().apply {
        putString(KEY_HANDOFF_ID, handoff.id)
        putString(KEY_HANDOFF_SOURCE, handoff.source)
        putString(KEY_HANDOFF_PAYLOAD, handoff.payload)
        putBoolean(
            KEY_HANDOFF_DISMISS_ENTRY_SURFACE_ON_FOREGROUND_OPERATION,
            handoff.dismissEntrySurfaceOnForegroundOperation,
        )
    }

    fun entryHandoffFromBundle(bundle: Bundle): EntryHandoff {
        val source = bundle.getString(KEY_HANDOFF_SOURCE).orEmpty()
        return EntryHandoff(
            id = bundle.getString(KEY_HANDOFF_ID).orEmpty(),
            source = source,
            payload = bundle.getString(KEY_HANDOFF_PAYLOAD).orEmpty(),
            dismissEntrySurfaceOnForegroundOperation = if (
                bundle.containsKey(KEY_HANDOFF_DISMISS_ENTRY_SURFACE_ON_FOREGROUND_OPERATION)
            ) {
                bundle.getBoolean(KEY_HANDOFF_DISMISS_ENTRY_SURFACE_ON_FOREGROUND_OPERATION)
            } else {
                source == LEGACY_BREENO_HANDOFF_SOURCE
            },
        )
    }

    fun toBundle(result: RunResult, payloadDirectory: File? = null): Bundle =
        result.toBundle(compactForDrain = false, payloadDirectory)

    private fun RunResult.toBundle(compactForDrain: Boolean, payloadDirectory: File? = null): Bundle = Bundle().apply {
        if (!compactForDrain) {
            AgentWireText.put(this, "complete_result_json", json.encodeToString(this@toBundle), payloadDirectory)
        }
        val offloadedToFd = !compactForDrain && AgentWireText.hasDescriptor(this, "complete_result_json")
        putString("operation", operation)
        rewriteTargetMessageId?.let { putString("rewrite_target_message_id", it) }
        if (compactForDrain && runId.isNotBlank()) {
            putString("context_snapshot_ref", runId)
        } else if (!offloadedToFd) {
            contextSnapshot?.encode()?.takeIf { it.length <= 16_384 }?.let { putString("context_snapshot", it) }
        }
        putString(KEY_RUN_ID, runId)
        putBoolean(KEY_OK, ok)
        onDeviceOnly?.let { putBoolean("on_device_only", it) }
        failureCode?.let { putString("failure_code", it) }
        if (offloadedToFd) {
            // Full result is transferred via complete_result_json FD; never duplicate large fields inline.
            error?.let { putString(KEY_ERROR, boundedText(it, 2_000)) }
            return@apply
        }
        putString(KEY_CONTENT, boundedText(content, if (compactForDrain) MAX_DRAIN_CONTENT_CHARS else MAX_RESULT_CONTENT_CHARS))
        putString(KEY_REASONING_CONTENT, boundedText(reasoningContent, if (compactForDrain) MAX_DRAIN_REASONING_CHARS else MAX_RESULT_REASONING_CHARS))
        putString(KEY_ERROR, error?.let { boundedText(it, MAX_DRAIN_CONTENT_CHARS) })
        pause?.let { pause ->
            val encoded = json.encodeToString(if (compactForDrain) pause.boundedForDrain() else pause)
            if (!compactForDrain || encoded.length <= MAX_DRAIN_PAUSE_CHARS) putString("pause_json", encoded)
        }
        putString(
            KEY_TRANSCRIPT_JSON,
            if (compactForDrain) AgentLegacyConversationProjection.encode(transcript, AgentLegacyConversationProjection.DRAIN_CHARS)
            else AgentLegacyConversationProjection.encode(transcript, AgentLegacyConversationProjection.DIRECT_CHARS),
        )
    }

    // Legacy bundles have no authoritative JSON. Never convert an unknown processing constraint to false.
    @Suppress("DEPRECATION")
    fun runResultFromBundle(bundle: Bundle): RunResult =
        AgentWireText.read(bundle, "complete_result_json")?.let { json.decodeFromString<RunResult>(it) } ?: RunResult(
            contextSnapshot = AgentContextSnapshot.decode(bundle.getString("context_snapshot")),
            contextSnapshotRef = bundle.getString("context_snapshot_ref").orEmpty(),
            operation = bundle.getString("operation") ?: OP_CHAT,
            rewriteTargetMessageId = bundle.getString("rewrite_target_message_id"),
            runId = bundle.getString(KEY_RUN_ID).orEmpty(),
            ok = bundle.getBoolean(KEY_OK),
            onDeviceOnly = bundle.get("on_device_only") as? Boolean,
            content = bundle.getString(KEY_CONTENT).orEmpty(),
            error = bundle.getString(KEY_ERROR),
            failureCode = bundle.getString("failure_code"),
            pause = pauseFromJson(bundle.getString("pause_json")),
            reasoningContent = bundle.getString(KEY_REASONING_CONTENT).orEmpty(),
            transcript = AgentConversationCodec.decodeTranscript(bundle.getString(KEY_TRANSCRIPT_JSON)),
        )

    fun pauseToJson(pause: RunPause): String = json.encodeToString(pause)

    fun pauseFromJson(encoded: String?): RunPause? =
        encoded?.takeIf(String::isNotBlank)?.let { value -> runCatching { json.decodeFromString<RunPause>(value) }.getOrNull() }

    fun toBundle(completedRun: CompletedRun): Bundle = completedRun.toBundle(compactForDrain = false)

    private fun CompletedRun.toBundle(compactForDrain: Boolean): Bundle = Bundle().apply {
        putBundle(KEY_HANDOFF, toBundle(handoff))
        putBundle(KEY_RESULT, result.toBundle(compactForDrain))
        putLong(KEY_CREATED_AT, createdAt)
    }

    fun completedRunFromBundle(bundle: Bundle): CompletedRun = CompletedRun(
        handoff = entryHandoffFromBundle(bundle.getBundle(KEY_HANDOFF) ?: Bundle()),
        result = runResultFromBundle(bundle.getBundle(KEY_RESULT) ?: Bundle()),
        createdAt = bundle.getLong(KEY_CREATED_AT),
    )

    fun completedResultsQueryBundle(source: String?, after: CompletedRun? = null): Bundle = Bundle().apply {
        putBoolean("complete_result_refs", true)
        putString("handoff_source", source)
        putLong(KEY_RESULT_AFTER_CREATED_AT, after?.createdAt ?: Long.MIN_VALUE)
        putString(KEY_RESULT_AFTER_RUN_ID, after?.result?.runId.orEmpty())
    }

    fun completedRunsToBundle(results: List<CompletedRun>, headerDirectory: File? = null): Bundle {
        val compact = Bundle().apply {
            putParcelableArrayList(KEY_RESULTS, ArrayList(results.map { it.toBundle(compactForDrain = true) }))
        }
        if (measureBundleBytes(compact) <= MAX_COMPLETED_RUNS_PARCEL_BYTES) return compact
        // Only a same-UID peer requesting complete references can opt into a descriptor response.
        if (headerDirectory != null) return RuntimeResultPaging.encodeHeaders(results, headerDirectory)
        // Older peers can request the remainder with the original (createdAt, runId) cursor.
        val refOnly = ArrayList<Bundle>(results.size)
        for (item in results) {
            val minimal = item.copy(
                result = item.result.copy(
                    content = "",
                    reasoningContent = "",
                    transcript = emptyList(),
                    contextSnapshot = null,
                    contextSnapshotRef = item.result.runId.ifBlank { item.handoff.id },
                ),
            ).toBundle(compactForDrain = true)
            refOnly += minimal
            val candidate = Bundle().apply { putParcelableArrayList(KEY_RESULTS, ArrayList(refOnly)) }
            val size = measureBundleBytes(candidate)
            if (size > MAX_COMPLETED_RUNS_PARCEL_BYTES) {
                if (refOnly.size == 1) throw PayloadTooLargeException(size)
                refOnly.removeAt(refOnly.lastIndex)
                break
            }
        }
        return Bundle().apply { putParcelableArrayList(KEY_RESULTS, refOnly) }
    }

    @Suppress("DEPRECATION")
    fun completedRunsFromBundle(bundle: Bundle): List<CompletedRun> {
        if (RuntimeResultPaging.hasHeaders(bundle)) {
            require(!bundle.containsKey(KEY_RESULTS))
            return RuntimeResultPaging.decodeHeaders(bundle)
        }
        val entries = requireNotNull(bundle.getParcelableArrayList(KEY_RESULTS, Bundle::class.java))
        return entries.map { item ->
            require(item.get(KEY_CREATED_AT) is Long)
            val handoff = requireNotNull(item.getBundle(KEY_HANDOFF))
            require(handoff.getString(KEY_HANDOFF_PAYLOAD) != null)
            val result = requireNotNull(item.getBundle(KEY_RESULT))
            require(result.get(KEY_OK) is Boolean)
            require(!result.containsKey("context_snapshot_ref") || !result.getString("context_snapshot_ref").isNullOrBlank())
            completedRunFromBundle(item)
        }
    }

    fun ackBundle(runId: String): Bundle = Bundle().apply { putString(KEY_RUN_ID, runId) }

    fun approvalDecisionToBundle(payload: ApprovalDecisionPayload): Bundle = Bundle().apply {
        putString(KEY_RUN_ID, payload.runId)
        putString("approval_id", payload.approvalId)
        putBoolean("approved", payload.approved)
        putString("grant_scope", payload.scope.wireValue)
        payload.reason?.let { putString("reason", it.take(240)) }
    }

    fun approvalDecisionFromBundle(bundle: Bundle): ApprovalDecisionPayload? {
        val runId = bundle.getString(KEY_RUN_ID).orEmpty().trim()
        val approvalId = bundle.getString("approval_id").orEmpty().trim()
        if (runId.isBlank() || approvalId.isBlank()) return null
        return ApprovalDecisionPayload(
            runId = runId,
            approvalId = approvalId,
            approved = bundle.getBoolean("approved", false),
            scope = ApprovalGrantScope.fromWireValue(bundle.getString("grant_scope")),
            reason = bundle.getString("reason"),
        )
    }

    private const val ACTIVE_RUNS_TRUNCATED = "active_runs_truncated"

    fun activeRunsToBundle(runs: List<ActiveRunSnapshot>): Bundle {
        fun encode(hostStatesLimit: Int): Bundle = Bundle().apply {
            putParcelableArrayList("active_runs", ArrayList(runs.map { run ->
                Bundle().apply {
                    putString(KEY_RUN_ID, run.runId)
                    putString("conversation_id", run.conversationId)
                    putString("phase", run.phase.wireValue)
                    putString("operation", run.operation)
                    putString("handoff_source", run.handoffSource)
                    putString(
                        "host_states",
                        if (hostStatesLimit <= 0 || run.hostStatesJson.length > hostStatesLimit) "[]" else run.hostStatesJson,
                    )
                }
            }))
        }
        val standard = encode(MAX_ACTIVE_HOST_STATES_CHARS)
        if (measureBundleBytes(standard) <= MAX_ACTIVE_RUNS_PARCEL_BYTES) return standard
        val stripped = encode(0)
        if (measureBundleBytes(stripped) <= MAX_ACTIVE_RUNS_PARCEL_BYTES) return stripped
        val bounded = ArrayList<Bundle>()
        for (run in runs) {
            val item = Bundle().apply {
                putString(KEY_RUN_ID, run.runId)
                putString("conversation_id", run.conversationId)
                putString("phase", run.phase.wireValue)
                putString("operation", run.operation)
                putString("handoff_source", run.handoffSource)
                putString("host_states", "[]")
            }
            bounded += item
            val candidate = Bundle().apply {
                putParcelableArrayList("active_runs", ArrayList(bounded))
                putBoolean(ACTIVE_RUNS_TRUNCATED, true)
            }
            if (measureBundleBytes(candidate) > MAX_ACTIVE_RUNS_PARCEL_BYTES) {
                bounded.removeAt(bounded.lastIndex)
                if (bounded.isEmpty()) {
                    val minimal = ackBundle(run.runId)
                    val envelope = Bundle().apply {
                        putParcelableArrayList("active_runs", arrayListOf(minimal))
                        putBoolean(ACTIVE_RUNS_TRUNCATED, true)
                    }
                    if (measureBundleBytes(envelope) <= MAX_ACTIVE_RUNS_PARCEL_BYTES) return envelope
                }
                break
            }
        }
        return Bundle().apply {
            putParcelableArrayList("active_runs", bounded)
            putBoolean(ACTIVE_RUNS_TRUNCATED, true)
            check(measureBundleBytes(this) <= MAX_ACTIVE_RUNS_PARCEL_BYTES)
        }
    }

    /** Absence of a well-formed snapshot is never evidence that no runs are active. */
    internal fun completeActiveRuns(bundle: Bundle): List<ActiveRunSnapshot>? {
        if (bundle.containsKey(ACTIVE_RUNS_TRUNCATED)) return null
        val rows = bundle.getParcelableArrayList("active_runs", Bundle::class.java) ?: return null
        val results = activeRunsFromBundle(bundle)
        if (results.size != rows.size || results.map { it.runId }.toSet().size != results.size) return null
        return results
    }

    internal fun measureBundleBytes(bundle: Bundle): Int {
        val parcel = Parcel.obtain()
        return try {
            parcel.writeBundle(bundle)
            parcel.dataSize()
        } finally {
            parcel.recycle()
        }
    }

    fun activeRunsFromBundle(bundle: Bundle): List<ActiveRunSnapshot> =
        bundle.getParcelableArrayList("active_runs", Bundle::class.java).orEmpty().mapNotNull { item ->
            val runId = runIdFromBundle(item).takeIf(String::isNotBlank) ?: return@mapNotNull null
            ActiveRunSnapshot(
                runId = runId,
                conversationId = item.getString("conversation_id").orEmpty(),
                phase = RunPhase.fromWireValue(item.getString("phase").orEmpty()),
                operation = item.getString("operation") ?: OP_CHAT,
                handoffSource = item.getString("handoff_source").orEmpty(),
                hostStatesJson = item.getString("host_states") ?: "[]",
            )
        }

    fun attachRunResponseBundle(runId: String, attached: Boolean): Bundle = Bundle().apply {
        putString(KEY_RUN_ID, runId)
        putBoolean(KEY_OK, attached)
    }

    fun attachRunSucceeded(bundle: Bundle): Boolean = bundle.getBoolean(KEY_OK)

    /** Only an explicit empty String is a valid idle reply. Missing or malformed data is unknown. */
    internal fun activeRunId(bundle: Bundle): String? =
        bundle.getString(KEY_RUN_ID)?.takeIf { it.isEmpty() || it.isNotBlank() }

    fun runIdFromBundle(bundle: Bundle): String = bundle.getString(KEY_RUN_ID).orEmpty()

    internal fun boundedText(value: String, maxChars: Int): String =
        AgentWireText.boundedText(value, maxChars)

    private fun RunPause.boundedForDrain(): RunPause = copy(
        question = question.take(MAX_PAUSE_QUESTION_CHARS),
        options = options.take(MAX_PAUSE_OPTIONS).map { it.take(MAX_PAUSE_OPTION_CHARS) },
        reason = reason.take(MAX_PAUSE_REASON_CHARS),
        pendingCallId = pendingCallId.take(MAX_PAUSE_IDENTITY_CHARS),
        pendingTool = pendingTool.take(MAX_PAUSE_IDENTITY_CHARS),
        pendingEffect = pendingEffect.take(MAX_PAUSE_IDENTITY_CHARS),
        pendingArgumentsDigest = pendingArgumentsDigest.take(MAX_PAUSE_IDENTITY_CHARS),
        settledCalls = settledCalls.take(MAX_PAUSE_SETTLED_CALLS).map { it.take(MAX_PAUSE_IDENTITY_CHARS * 2) },
    )
}
