package io.github.mangi.nexo.agent.runtime

import io.github.zhh_lgtm.nexo.kernel.api.RunArtifactReference

import android.content.Context
import io.github.mangi.nexo.agent.cloud.CloudMediaTaskStore
import io.github.mangi.nexo.agent.cloud.CloudRequestLedger
import io.github.mangi.nexo.agent.model.AgentCloudToolCatalog
import io.github.mangi.nexo.agent.model.ConversationMessage
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.model.AgentVoiceToolCatalog
import io.github.mangi.nexo.data.model.ConversationSubject
import io.github.mangi.nexo.data.model.ImageModelBinding
import io.github.mangi.nexo.data.model.TtsProvider
import io.github.mangi.nexo.data.model.VideoModelBinding
import io.github.zhh_lgtm.nexo.application.api.CapabilityAuthorization
import io.github.zhh_lgtm.nexo.toolpermissions.AgentToolPolicy
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/** Authenticated, explicitly initiated user command. Never reachable as a model tool. */
internal object RuntimeDirectMediaActions {
    const val SOURCE = "direct_media"
    const val GENERATE = "image_generate"
    const val EDIT = "image_edit"
    const val VIDEO = "video_generate"
    const val MUSIC = "music_generate"
    const val SPEECH = "speech_synthesize"
    const val IMAGE_STATUS = "image_status"
    const val VIDEO_STATUS = "video_status"
    const val CALL_ROUND = 1
    const val CALL_ID = "media-direct"
    const val MAX_ARGUMENT_CHARS = 32_768
    private fun tool(operation: String) = if (operation == SPEECH) AgentVoiceToolCatalog.SYNTHESIZE else AgentCloudToolCatalog.MEDIA
    private val requestIdPattern = Regex("[A-Za-z0-9][A-Za-z0-9_.-]{7,127}")
    private val editKeys = setOf("image_path", "image_paths", "path", "paths")
    private val optionKeys = setOf("prompt", "n", "size", "aspect_ratio", "quality", "negative_prompt", "seed",
        "prompt_extend", "watermark", "async", "wait_seconds")
    private val routingKeys = setOf("provider_id", "model", "request_id", "operation")
    private val videoModelPattern = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")
    private val videoKeys = setOf("prompt", "image_path", "model", "provider_id", "model_id", "operation", "request_id")
    private val queryOperations = setOf(IMAGE_STATUS, VIDEO_STATUS)
    private val codePattern = Regex("[A-Za-z0-9_-]{1,80}")

    sealed interface Action {
        val label: String

        data class Image(val selection: ImageModelBinding, val artifactId: String? = null) : Action {
            override val label get() = if (artifactId == null) "本次生图" else "本次改图"
        }
        data class Video(val model: String, val artifactId: String? = null, val selection: VideoModelBinding? = null) : Action {
            override val label get() = if (artifactId == null) "本次文生视频" else "本次图生视频"
        }
        data class Music(val selection: ImageModelBinding, val instrumental: Boolean = false) : Action {
            override val label get() = if (instrumental) "本次生成配乐" else "本次生成音乐"
        }
        data class Speech(val provider: TtsProvider) : Action {
            override val label = "本次配音"
        }
        data class Status(val video: Boolean, val taskId: String) : Action {
            override val label get() = if (video) "查询视频任务" else "查询图片任务"
        }
    }

    fun validTaskId(value: String): Boolean = CloudMediaTaskStore.validTaskId(value)

    fun supportsVideoModel(model: String, fromImage: Boolean): Boolean = videoModelPattern.matches(model) &&
        model.startsWith(if (fromImage) "wan2.6-i2v" else "wan2.7-t2v")

    fun request(action: Action, prompt: String, subject: ConversationSubject, requestId: String = UUID.randomUUID().toString()):
        AgentRuntimeWire.RunRequest = when (action) {
        is Action.Image -> request(action.selection, if (action.artifactId == null) GENERATE else EDIT,
            JSONObject().put("prompt", prompt).put("wait_seconds", 120).apply {
                action.artifactId?.let { put("image_path", it) }
            }, subject, requestId)
        is Action.Video -> buildRequest(VIDEO, JSONObject().put("prompt", prompt).put("model", action.model).apply {
            action.artifactId?.let { put("image_path", it) }
            action.selection?.let { put("provider_id", it.providerId); put("model_id", it.modelId) }
        }, subject, requestId)
        is Action.Music -> buildRequest(MUSIC, JSONObject().put("prompt", prompt)
            .put("provider_id", action.selection.providerId).put("model", action.selection.modelId)
            .put("instrumental", action.instrumental).put("music_duration_seconds", 30), subject, requestId)
        is Action.Speech -> buildRequest(SPEECH, JSONObject().put("text", prompt).put("tts_provider", action.provider.name),
            subject, requestId)
        is Action.Status -> buildRequest(if (action.video) VIDEO_STATUS else IMAGE_STATUS,
            JSONObject().put("task_id", action.taskId), subject, requestId)
    }

    /** [selection] uses the saved provider ID and local model row ID, not the upstream model name. */
    fun request(
        selection: ImageModelBinding,
        operation: String,
        arguments: JSONObject,
        subject: ConversationSubject,
        requestId: String = UUID.randomUUID().toString(),
    ): AgentRuntimeWire.RunRequest {
        require(operation == GENERATE || operation == EDIT) { "DIRECT_MEDIA_OPERATION_INVALID" }
        require(arguments.keys().asSequence().none { it in routingKeys }) { "DIRECT_MEDIA_ROUTING_OVERRIDE" }
        return buildRequest(operation, JSONObject(arguments.toString()).put("provider_id", selection.providerId)
            .put("model", selection.modelId), subject, requestId)
    }

    private fun buildRequest(operation: String, args: JSONObject, subject: ConversationSubject, requestId: String):
        AgentRuntimeWire.RunRequest {
        val payload = args.put("operation", operation).put("request_id", requestId)
        validateArguments(payload)
        validateSubject(subject)
        val runId = runId(requestId)
        return AgentRuntimeWire.RunRequest(
            runId = runId,
            prompt = runPrompt(payload),
            // RunRequest requires this transport placeholder. No model configuration is resolved or used.
            config = ModelConfig(
                baseUrl = "", apiKey = "", model = "", systemPrompt = "", supportsTools = false,
                supportsImageInput = false, browserTools = false, deviceDirectTools = false,
                autoCompactionEnabled = false, subagentTools = false,
            ),
            images = emptyList(),
            handoff = AgentRuntimeWire.EntryHandoff(runId, SOURCE,
                JSONObject().put("subject_kind", subject.kind.value).put("subject_id", subject.id).toString()),
            modelSessionId = subject.key,
            operation = AgentRuntimeWire.OP_DIRECT_MEDIA,
            quietProgress = true,
            toolPolicy = AgentToolPolicy(allowedTools = listOf(tool(operation))),
            directMediaArguments = payload.toString().also { require(it.length <= MAX_ARGUMENT_CHARS) },
        )
    }

    private fun runPrompt(args: JSONObject): String = when (args.getString("operation")) {
        IMAGE_STATUS -> "查询图片任务"
        VIDEO_STATUS -> "查询视频任务"
        SPEECH -> args.getString("text")
        else -> args.getString("prompt")
    }

    fun subject(handoff: AgentRuntimeWire.EntryHandoff?): ConversationSubject? {
        if (handoff?.source != SOURCE) return null
        val json = JSONObject(handoff.payload)
        require(json.length() == 2) { "DIRECT_MEDIA_SUBJECT_INVALID" }
        val id = json.opt("subject_id") as? String ?: error("DIRECT_MEDIA_SUBJECT_INVALID")
        return when (json.opt("subject_kind")) {
            "chat" -> ConversationSubject.chat(id)
            "meeting" -> ConversationSubject.meeting(id)
            else -> error("DIRECT_MEDIA_SUBJECT_INVALID")
        }.also(::validateSubject)
    }

    fun subjectOrNull(handoff: AgentRuntimeWire.EntryHandoff?): ConversationSubject? =
        runCatching { subject(handoff) }.getOrNull()

    fun chatSubjectId(handoff: AgentRuntimeWire.EntryHandoff?): String? =
        subjectOrNull(handoff)?.takeIf { it.kind == ConversationSubject.Kind.CHAT }?.id

    data class Command(val subject: ConversationSubject, val selection: ImageModelBinding?, val call: AgentToolProtocol.ToolCall,
        val operation: String, val requestId: String, val speechProvider: TtsProvider? = null)

    fun command(request: AgentRuntimeWire.RunRequest): Command {
        require(request.operation == AgentRuntimeWire.OP_DIRECT_MEDIA && request.handoff?.id == request.runId)
        val subject = requireNotNull(subject(request.handoff)) { "DIRECT_MEDIA_SUBJECT_REQUIRED" }
        require(request.history.isEmpty() && request.images.isEmpty() && request.a2aLocalApproval == null &&
            request.a2aContinuationCount == null && request.a2aSettledCalls.isEmpty()) { "DIRECT_MEDIA_INPUT_INVALID" }
        val payload = requireNotNull(request.directMediaArguments).also { require(it.length <= MAX_ARGUMENT_CHARS) }
        val args = JSONObject(payload)
        val selection = validateArguments(args)
        require(request.runId == runId(args.getString("request_id")) && request.prompt == runPrompt(args) &&
            request.modelSessionId == subject.key) {
            "DIRECT_MEDIA_REQUEST_MISMATCH"
        }
        val operation = args.getString("operation")
        val tool = tool(operation)
        require(request.toolPolicy.allowedTools == listOf(tool)) { "DIRECT_MEDIA_TOOL_POLICY_INVALID" }
        val speechProvider = if (operation == SPEECH) TtsProvider.valueOf(args.getString("tts_provider")) else null
        val toolArgs = if (operation == SPEECH) JSONObject().put("text", args.getString("text")) else args
        return Command(subject, selection, AgentToolProtocol.ToolCall(CALL_ID, tool, toolArgs.toString(), CALL_ROUND),
            operation, args.getString("request_id"), speechProvider)
    }

    private fun runId(requestId: String): String {
        require(requestIdPattern.matches(requestId)) { "DIRECT_MEDIA_REQUEST_ID_INVALID" }
        return "direct-media-$requestId"
    }

    private fun validateSubject(subject: ConversationSubject) {
        require(subject.kind != ConversationSubject.Kind.NEW_CHAT && subject.id.length in 1..512 &&
            subject.id.none(Char::isISOControl)) { "DIRECT_MEDIA_SUBJECT_INVALID" }
    }

    private fun validateArguments(args: JSONObject): ImageModelBinding? {
        fun text(name: String, limit: Int) = (args.opt(name) as? String)?.takeIf {
            it.isNotBlank() && it.length <= limit && '\u0000' !in it
        } ?: throw IllegalArgumentException("DIRECT_MEDIA_ARGUMENT_INVALID: $name")
        val operation = text("operation", 32)
        runId(text("request_id", 128))
        if (operation in queryOperations) {
            require(args.keys().asSequence().all { it in setOf("operation", "request_id", "task_id") } &&
                validTaskId(text("task_id", 128))) { "DIRECT_MEDIA_TASK_INVALID" }
            return null
        }
        if (operation == VIDEO) {
            require(args.keys().asSequence().all { it in videoKeys }) {
                "DIRECT_MEDIA_OPTION_INVALID"
            }
            val fromImage = args.has("image_path")
            if (fromImage) text("image_path", 4096)
            val model = text("model", 128)
            require(supportsVideoModel(model, fromImage)) { "DIRECT_MEDIA_VIDEO_MODEL_INVALID" }
            if (args.has("provider_id") || args.has("model_id")) {
                for (key in listOf("provider_id", "model_id")) {
                    val id = text(key, 256)
                    require(id == id.trim() && id.none(Char::isISOControl)) { "DIRECT_MEDIA_SELECTION_INVALID" }
                }
            }
            text("prompt", if (fromImage) 1500 else 5000)
            return null
        }
        if (operation == SPEECH) {
            require(args.keys().asSequence().all { it in setOf("operation", "request_id", "text", "tts_provider") })
            require(TtsProvider.valueOf(text("tts_provider", 32)) != TtsProvider.NONE)
            text("text", 10_000)
            return null
        }
        if (operation == MUSIC) {
            require(args.keys().asSequence().all { it in routingKeys || it in setOf("prompt", "instrumental", "music_duration_seconds") })
            require(args.opt("instrumental") is Boolean && args.opt("music_duration_seconds") == 30)
            text("prompt", 2000)
            text("provider_id", 256)
            text("model", 256)
            return null // AgentCloudTools will compare both fields to the actual music default.
        }
        require(operation == GENERATE || operation == EDIT) { "DIRECT_MEDIA_OPERATION_INVALID" }
        val inputKeys = editKeys.filter(args::has)
        require(args.keys().asSequence().all { it in optionKeys || it in routingKeys || it in inputKeys }) {
            "DIRECT_MEDIA_OPTION_INVALID"
        }
        require(inputKeys.size == if (operation == EDIT) 1 else 0) { "DIRECT_MEDIA_IMAGE_INPUT_INVALID" }
        inputKeys.singleOrNull()?.let { name ->
            if (name == "paths" || name == "image_paths") {
                val refs = args.optJSONArray(name) ?: throw IllegalArgumentException("DIRECT_MEDIA_IMAGE_INPUT_INVALID")
                require(refs.length() in 1..4 && (0 until refs.length()).all {
                    (refs.opt(it) as? String)?.let { ref -> ref.isNotBlank() && ref.length <= 4096 && '\u0000' !in ref } == true
                }) { "DIRECT_MEDIA_IMAGE_INPUT_INVALID" }
            } else text(name, 4096)
        }
        text("prompt", 8000)
        fun identifier(name: String) = text(name, 256).also {
            require(it == it.trim() && it.none(Char::isISOControl)) { "DIRECT_MEDIA_SELECTION_INVALID" }
        }
        return ImageModelBinding(identifier("provider_id"), identifier("model"))
    }

    /** A direct command uses a single durable fence even if the selected image adapter changes later. */
    suspend fun dispatchOnce(context: Context, command: Command, dispatch: suspend () -> AgentToolProtocol.ToolResult):
        AgentToolProtocol.ToolResult {
        if (command.operation in queryOperations) return dispatch()
        val fingerprint = CloudRequestLedger.fingerprint(JSONObject().put("subject", command.subject.key)
            .put("arguments", JSONObject(command.call.argumentsJson))
            .apply { command.speechProvider?.let { put("tts_provider", it.name) } })
        val stored = CloudRequestLedger(context, "runtime-direct-media-v1").execute(command.requestId, command.operation, fingerprint) {
            val result = dispatch()
            val receipt = safeReceipt(command, result)
            receipt.put("artifacts", AgentArtifactReferenceCodec.encode(result.artifacts))
        }
        val artifacts = AgentArtifactReferenceCodec.decode(stored.optJSONArray("artifacts"))
        stored.remove("artifacts")
        return AgentToolProtocol.ToolResult(stored.toString(), artifacts = artifacts)
    }

    private fun safeReceipt(command: Command, result: AgentToolProtocol.ToolResult): JSONObject {
        val raw = runCatching { JSONObject(result.content) }.getOrNull()
        val taskId = raw?.opt("task_id")?.let { it as? String }?.takeIf(::validTaskId)
        val pending = raw?.opt("pending") == true
        val expectedTask = if (command.operation in queryOperations) JSONObject(command.call.argumentsJson).getString("task_id") else null
        val recordedOk = raw?.opt("ok") as? Boolean
        val receiptMissing = recordedOk == null || recordedOk && when {
            expectedTask != null && taskId != expectedTask -> true
            pending || command.operation == VIDEO -> taskId == null
            else -> result.artifacts.isEmpty()
        }
        val ok = !receiptMissing && recordedOk == true
        val code = if (ok) null else raw?.optString("code")?.ifBlank { raw.optString("error") }
            ?.takeIf(codePattern::matches) ?: "DIRECT_MEDIA_RECEIPT_MISSING"
        return JSONObject().put("ok", ok).put("operation", command.operation).put("retry_safe", false).apply {
            code?.let { put("code", it) }
            if (receiptMissing || raw?.opt("outcome_unknown") == true) put("outcome_unknown", true)
            if (pending && taskId != null && ok) put("pending", true)
            taskId?.takeIf { expectedTask == null || it == expectedTask }?.let { put("task_id", it) }
            raw?.optString("task_status")?.takeIf { it in setOf("PENDING", "RUNNING", "SUCCEEDED", "FAILED", "CANCELED", "UNKNOWN") }
                ?.let { put("task_status", it) }
            if (raw?.opt("query_retry_safe") == true) put("query_retry_safe", true)
            if (raw?.opt("reused_request") == true) put("reused_request", true)
            val safeModelId = Regex("[A-Za-z0-9_][A-Za-z0-9_./:-]{0,95}")
            for (field in listOf("provider_id", "provider", "model")) {
                raw?.optString(field)?.takeIf { safeModelId.matches(it) && !it.contains("://") }?.let { put(field, it) }
            }
            if (ok && result.artifacts.isNotEmpty()) put("files", JSONArray(result.artifacts.distinctBy { it.id }.take(8)
                .map { JSONObject().put("artifact_id", it.id) }))
        }
    }

    fun resultArtifacts(result: AgentRuntimeWire.RunResult): List<RunArtifactReference> =
        if (result.operation == AgentRuntimeWire.OP_DIRECT_MEDIA) runCatching {
            AgentArtifactReferenceCodec.decode(JSONObject(result.content).optJSONArray("artifacts"))
        }.getOrDefault(emptyList()) else emptyList()

    fun displayResult(result: AgentRuntimeWire.RunResult): String {
        val receipt = runCatching { JSONObject(result.content) }.getOrNull()
        val task = receipt?.optString("task_id")?.takeIf(::validTaskId)
        val operation = receipt?.optString("operation")
        val video = operation in setOf(VIDEO, VIDEO_STATUS)
        val kind = if (video) "视频" else "图片"
        return when {
            !result.ok -> result.error ?: "媒体操作未完成。"
            receipt?.optBoolean("pending") == true -> "${kind}任务尚未完成。请在直接媒体菜单查询原任务，不要重新提交。任务 ID：$task"
            operation == MUSIC -> "音乐已生成。"
            operation == SPEECH -> "配音已生成。"
            operation == EDIT -> "图片编辑已完成。"
            video -> "视频已生成。"
            else -> "图片已生成。"
        }
    }

    /** Coroutine-native direct media execution without `runBlocking`. */
    suspend fun executeSuspend(
        request: AgentRuntimeWire.RunRequest,
        command: Command,
        authorize: suspend (AgentToolProtocol.ToolCall) -> CapabilityAuthorization,
        dispatch: suspend (Command) -> AgentToolProtocol.ToolResult,
        checkActive: () -> Unit,
        event: (AgentEvent) -> Unit,
    ): AgentRuntimeWire.RunResult {
        val call = command.call
        checkActive()
        val authorization = authorize(call)
        if (authorization is CapabilityAuthorization.Denied) {
            return AgentRuntimeWire.RunResult(
                request.runId, false, "", authorization.reason,
                operation = request.operation, failureCode = authorization.code,
            )
        }
        checkActive()
        event(AgentEvent.ToolStarted(call.round, call.id, call.name, argsPreview = "{}"))
        val result = try {
            dispatch(command)
        } catch (suspended: io.github.zhh_lgtm.nexo.kernel.api.RunSuspendedForApprovalException) {
            throw suspended
        } catch (failure: Exception) {
            event(AgentEvent.ToolFinished(
                call.round, call.id, call.name, "ok=false", 0, 0,
                success = false, effectUnknown = true, failureCode = "DIRECT_MEDIA_RECEIPT_MISSING",
            ))
            throw failure
        }
        val receipt = safeReceipt(command, result)
        val ok = receipt.getBoolean("ok")
        val code = receipt.optString("code").takeIf(String::isNotBlank)
        val effectUnknown = receipt.optBoolean("outcome_unknown")
        val taskId = receipt.optString("task_id").takeIf(::validTaskId)
        val artifacts = result.artifacts.distinctBy { it.id }.take(8)
        receipt.put("artifacts", AgentArtifactReferenceCodec.encode(artifacts))
        event(AgentEvent.ToolFinished(
            call.round, call.id, call.name, "ok=$ok", result.images.size,
            result.images.sumOf { it.bytes }, success = ok, artifactId = artifacts.firstOrNull()?.id,
            artifactName = artifacts.firstOrNull()?.name, effectUnknown = effectUnknown, artifacts = artifacts, failureCode = code,
            mediaTraceLabel = MediaRunTrace.label(call.name, result.copy(content = receipt.toString(), artifacts = artifacts)),
        ))
        val runResult = AgentRuntimeWire.RunResult(
            request.runId, ok, receipt.toString(),
            error = if (ok) null else directMediaErrorMessage(command, code, taskId, effectUnknown),
            operation = request.operation, failureCode = code,
        )
        return if (ok) {
            runResult.copy(transcript = directMediaTranscript(request.runId, runResult, artifacts))
        } else {
            runResult
        }
    }

    private fun directMediaTranscript(
        runId: String,
        result: AgentRuntimeWire.RunResult,
        artifacts: List<RunArtifactReference>,
    ): List<ConversationMessage> {
        val summary = displayResult(result).ifBlank { "媒体操作已完成。" }
        val artifactLines = if (artifacts.isEmpty()) "" else {
            "\n产物列表：" + artifacts.joinToString("；") { "${it.name} (${it.mediaType}, artifact_id=${it.id})" }
        }
        val imageRefs = artifacts
            .filter { it.mediaType?.startsWith("image/", ignoreCase = true) == true }
            .map { "artifact://${it.id}" }
            .distinct()
            .take(8)
        return listOf(
            ConversationMessage(
                role = "assistant",
                content = "$summary$artifactLines",
                messageId = "assistant-$runId",
                historyRunId = runId,
                imageRefs = imageRefs,
            ),
        )
    }

    private fun directMediaErrorMessage(command: Command, code: String?, taskId: String?, effectUnknown: Boolean): String = when {
        taskId != null -> "媒体任务未能确认完成。请查询原任务，不要重新提交。任务 ID：$taskId"
        effectUnknown || code == "request_id_conflict" -> "媒体请求结果未确认；请先核对原请求，不要重新提交。"
        code == "media_task_not_found_in_current_subject" -> "当前会话中没有这个媒体任务；没有重新提交生成请求。"
        command.operation in queryOperations -> "媒体任务查询未完成；没有重新提交生成请求。"
        code == "cloud_credentials_missing" -> "此媒体能力未配置服务商凭据，未提交请求。"
        code in setOf("cloud_operation_disabled", "cloud_tools_disabled") -> "此媒体能力已停用，未提交请求。"
        code == "DIRECT_MEDIA_SUBJECT_UNAVAILABLE" -> "媒体请求所属会话不可用，未提交请求。"
        code == "direct_video_model_changed" -> "视频模型配置已变更，未提交请求。"
        code in setOf("music_model_not_configured", "music_model_not_selected") -> "默认音乐模型不可用或已变更，未提交请求。"
        code == "DIRECT_SPEECH_ROUTE_CHANGED" -> "配音服务已变更，未提交请求。"
        code?.startsWith("SPEECH_") == true -> "配音未完成，请检查所选服务与音色。"
        code == "image_model_not_found" -> "指定的图片模型不可用，未提交请求。"
        else -> "媒体操作未完成。"
    }

    /** One gate decision, at most one dispatch, no model, retry loop, or automatic follow-up call. */
    fun execute(
        request: AgentRuntimeWire.RunRequest,
        command: Command,
        authorize: (AgentToolProtocol.ToolCall) -> CapabilityAuthorization,
        dispatch: (Command) -> AgentToolProtocol.ToolResult,
        checkActive: () -> Unit,
        event: (AgentEvent) -> Unit,
    ): AgentRuntimeWire.RunResult {
        val call = command.call
        checkActive()
        val authorization = authorize(call)
        if (authorization is CapabilityAuthorization.Denied) {
            return AgentRuntimeWire.RunResult(request.runId, false, "", authorization.reason,
                operation = request.operation, failureCode = authorization.code)
        }
        checkActive()
        // No prompt, source reference, raw provider error, or URI in telemetry.
        event(AgentEvent.ToolStarted(call.round, call.id, call.name, argsPreview = "{}"))
        val result = try {
            dispatch(command)
        } catch (failure: Exception) {
            event(AgentEvent.ToolFinished(call.round, call.id, call.name, "ok=false", 0, 0,
                success = false, effectUnknown = true, failureCode = "DIRECT_MEDIA_RECEIPT_MISSING"))
            throw failure
        }
        val receipt = safeReceipt(command, result)
        val ok = receipt.getBoolean("ok")
        val code = receipt.optString("code").takeIf(String::isNotBlank)
        val effectUnknown = receipt.optBoolean("outcome_unknown")
        val taskId = receipt.optString("task_id").takeIf(::validTaskId)
        val artifacts = result.artifacts.distinctBy { it.id }.take(8)
        receipt.put("artifacts", AgentArtifactReferenceCodec.encode(artifacts))
        event(AgentEvent.ToolFinished(call.round, call.id, call.name, "ok=$ok", result.images.size,
            result.images.sumOf { it.bytes }, success = ok, artifactId = artifacts.firstOrNull()?.id,
            artifactName = artifacts.firstOrNull()?.name, effectUnknown = effectUnknown, artifacts = artifacts, failureCode = code,
            mediaTraceLabel = MediaRunTrace.label(call.name, result.copy(content = receipt.toString(), artifacts = artifacts))))
        // Once a receipt exists, preserve it even if stop arrived after the provider settled.
        val runResult = AgentRuntimeWire.RunResult(request.runId, ok, receipt.toString(),
            error = if (ok) null else directMediaErrorMessage(command, code, taskId, effectUnknown),
            operation = request.operation, failureCode = code)
        return if (ok) {
            runResult.copy(transcript = directMediaTranscript(request.runId, runResult, artifacts))
        } else {
            runResult
        }
    }
}
