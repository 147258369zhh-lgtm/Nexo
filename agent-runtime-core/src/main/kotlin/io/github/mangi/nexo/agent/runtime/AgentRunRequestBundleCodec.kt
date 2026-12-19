package io.github.mangi.nexo.agent.runtime

import android.os.Bundle
import android.os.Parcel
import android.os.ParcelFileDescriptor
import io.github.mangi.nexo.agent.model.AgentConversationCodec
import io.github.mangi.nexo.agent.model.ConversationMessage
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.model.AssistantScreenContextProjection
import io.github.mangi.nexo.agent.prompt.PromptRunScope
import io.github.mangi.nexo.data.model.CustomBody
import io.github.mangi.nexo.data.model.CustomHeader
import io.github.mangi.nexo.data.model.ModelReasoningCapabilities
import io.github.mangi.nexo.data.model.ProviderAuthModes
import io.github.mangi.nexo.data.model.ReasoningEffort
import io.github.zhh_lgtm.nexo.toolpermissions.AgentToolPolicy
import java.io.File
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** [AgentRuntimeWire.RunRequest] 与跨进程 [Bundle] 的编解码，从 [AgentRuntimeWire] 拆分。 */
internal object AgentRunRequestBundleCodec {
    internal const val KEY_PROMPT = "prompt"
    private const val KEY_RUN_ID = "run_id"
    private const val KEY_COMPACTION_START = "compaction_start"
    private const val KEY_COMPACTION_END = "compaction_end"
    private const val KEY_COMPACTION_RANGES = "compaction_ranges"
    private const val KEY_ASSISTANT_SCREEN_CONTEXT = "assistant_screen_context"
    private const val KEY_MODEL_SESSION_ID = "model_session_id"
    private const val KEY_PROVIDER_ID = "provider_id"
    private const val KEY_PROVIDER_NAME = "provider_name"
    private const val KEY_PROVIDER_TYPE = "provider_type"
    private const val KEY_PROVIDER_SOURCE_TYPE = "provider_source_type"
    private const val KEY_BASE_URL = "base_url"
    private const val KEY_API_KEY = "api_key"
    private const val KEY_AUTH_MODE = "auth_mode"
    private const val KEY_ALLOW_INSECURE_HTTP = "allow_insecure_http"
    private const val KEY_MODEL = "model"
    private const val KEY_MODEL_DISPLAY_NAME = "model_display_name"
    private const val KEY_CONTEXT_WINDOW = "context_window"
    private const val KEY_AUTO_COMPACTION_ENABLED = "auto_compaction_enabled"
    private const val KEY_SYSTEM_PROMPT = "system_prompt"
    private const val KEY_ANTHROPIC_VERSION = "anthropic_version"
    private const val KEY_OPENAI_ENDPOINT_MODE = "openai_endpoint_mode"
    private const val KEY_SUPPORTS_SEARCH_SUGGESTIONS = "supports_search_suggestions"
    private const val KEY_SUPPORTS_TOOLS = "supports_tools"
    private const val KEY_SUPPORTS_STRUCTURED_OUTPUT = "supports_structured_output"
    private const val KEY_SUPPORTS_IMAGE_INPUT = "supports_image_input"
    private const val KEY_HOSTED_WEB_SEARCH_ENABLED = "hosted_web_search_enabled"
    private const val KEY_QUIET_PROGRESS = "quiet_progress"
    private const val KEY_GEMINI_ENDPOINT_MODE = "gemini_endpoint_mode"
    private const val KEY_TERMINAL_TOOLS = "terminal_tools"
    private const val KEY_BROWSER_TOOLS = "browser_tools"
    private const val KEY_DEVICE_DIRECT_TOOLS = "device_direct_tools"
    private const val KEY_DEVICE_SENSITIVE_READ_TOOLS = "device_sensitive_read_tools"
    private const val KEY_DEVICE_SENSITIVE_ACTION_TOOLS = "device_sensitive_action_tools"
    private const val KEY_SUBAGENT_TOOLS = "subagent_tools"
    private const val KEY_THINKING_ENABLED = "thinking_enabled"
    private const val KEY_REASONING_EFFORT = "reasoning_effort"
    private const val KEY_REASONING_CAPABILITIES_JSON = "reasoning_capabilities_json"
    private const val KEY_EXTRA_BODY_JSON = "extra_body_json"
    private const val KEY_CUSTOM_HEADERS_JSON = "custom_headers_json"
    private const val KEY_CUSTOM_BODY_JSON = "custom_body_json"
    private const val KEY_IMAGES = "images"
    private const val KEY_HISTORY = "history"
    private const val KEY_CONTENT = "content"
    private const val KEY_CONTENT_JSON = "content_json"
    private const val KEY_TOOL_CALL_ID = "tool_call_id"
    private const val KEY_TOOL_CALLS_JSON = "tool_calls_json"
    private const val KEY_REASONING_CONTENT = "reasoning_content"
    private const val KEY_ROLE = "role"
    private const val KEY_DATA_URL = "data_url"
    private const val KEY_IMAGE_URL = "image_url"
    private const val KEY_IMAGE_FD = "image_fd"
    private const val KEY_MIME_TYPE = "mime_type"
    private const val KEY_BYTES = "bytes"
    private const val KEY_WIDTH = "width"
    private const val KEY_HEIGHT = "height"
    private const val KEY_SOURCE = "source"
    private const val KEY_PRESERVE_ORIGINAL = "preserve_original"
    private const val KEY_HANDOFF = "handoff"
    private const val KEY_TOOL_ALLOWLIST = "tool_allowlist"
    private const val KEY_TOOL_DENYLIST = "tool_denylist"
    private const val KEY_PROMPT_SCOPE_JSON = "prompt_scope_json"
    private const val KEY_RESUME_FROM_APPROVAL = "resume_from_approval"
    private const val KEY_RESUMED_FROM_RUN_ID = "resumed_from_run_id"
    private const val MAX_START_REQUEST_PARCEL_BYTES = 384 * 1024
    private const val MAX_LEGACY_INLINE_HISTORY_CHARS = 16_384

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
    }

    fun toBundle(
        request: AgentRuntimeWire.RunRequest,
        images: List<AgentRuntimeWire.WireImage>,
        payloadDirectory: File? = null,
    ): Bundle {
        require(images.size == request.images.size) { "图片传输项与请求图片数量不一致" }
        val imageBundles = images.map { image ->
            require((image.remoteUrl == null) xor (image.fileDescriptor == null)) {
                "图片传输项必须且只能包含远程 URL 或文件描述符"
            }
            Bundle().apply {
                image.remoteUrl?.let { putString(KEY_IMAGE_URL, it) }
                image.fileDescriptor?.let { putParcelable(KEY_IMAGE_FD, it) }
                putString(KEY_MIME_TYPE, image.mimeType)
                putInt(KEY_BYTES, image.bytes)
                image.width?.let { putInt(KEY_WIDTH, it) }
                image.height?.let { putInt(KEY_HEIGHT, it) }
                putString(KEY_SOURCE, image.source)
                putBoolean(KEY_PRESERVE_ORIGINAL, image.preserveOriginal)
            }
        }
        return requestBundle(request, imageBundles, payloadDirectory)
    }

    fun toLegacyBundle(request: AgentRuntimeWire.RunRequest): Bundle = requestBundle(
        request = request,
        imageBundles = request.images.map { image ->
            Bundle().apply {
                putString(KEY_DATA_URL, image.reference)
                putString(KEY_MIME_TYPE, image.mimeType)
                putInt(KEY_BYTES, image.bytes)
                image.width?.let { putInt(KEY_WIDTH, it) }
                image.height?.let { putInt(KEY_HEIGHT, it) }
                putString(KEY_SOURCE, image.source)
                putBoolean(KEY_PRESERVE_ORIGINAL, image.preserveOriginal)
            }
        },
    )

    private fun requestBundle(
        request: AgentRuntimeWire.RunRequest,
        imageBundles: List<Bundle>,
        payloadDirectory: File? = null,
    ): Bundle {
        val bundle = Bundle()
        try {
            bundle.encodeRequest(request, imageBundles, payloadDirectory)
            requireStartRequestWithinBinderBudget(bundle)
            return bundle
        } catch (failure: Throwable) {
            // Encoding may fail after offloading history, prompt or system text.
            // Image descriptors are borrowed from PreparedImages and closed by its owner.
            AgentWireText.close(bundle)
            throw failure
        }
    }

    private fun Bundle.encodeRequest(
        request: AgentRuntimeWire.RunRequest,
        imageBundles: List<Bundle>,
        payloadDirectory: File?,
    ) {
        require(request.assistantScreenContext.length <= AssistantScreenContextProjection.MAX_CHARS) {
            "助理屏幕上下文超过容量预算"
        }
        val historyJson = AgentConversationCodec.encodeTranscriptForStorage(request.history)
        AgentWireText.put(this, "history_json", historyJson, payloadDirectory)
        putString(KEY_RUN_ID, request.runId)
        AgentWireText.put(this, KEY_PROMPT, request.prompt, payloadDirectory)
        putString(KEY_ASSISTANT_SCREEN_CONTEXT, request.assistantScreenContext)
        putString(KEY_MODEL_SESSION_ID, request.modelSessionId)
        putString(KEY_PROVIDER_ID, request.config.providerId)
        putString(KEY_PROVIDER_NAME, request.config.providerName)
        putString(KEY_PROVIDER_TYPE, request.config.providerType)
        putString(KEY_PROVIDER_SOURCE_TYPE, request.config.providerSourceType)
        putString(KEY_BASE_URL, request.config.baseUrl)
        putString(KEY_AUTH_MODE, request.config.authMode)
        putBoolean(KEY_ALLOW_INSECURE_HTTP, request.config.allowInsecureHttp)
        putString(KEY_API_KEY, request.config.apiKey.takeIf { request.config.authMode == ProviderAuthModes.API_KEY }.orEmpty())
        putString(KEY_MODEL, request.config.model)
        putString(KEY_MODEL_DISPLAY_NAME, request.config.modelDisplayName)
        putString("operation", request.operation)
        request.directMediaArguments?.let {
            require(request.operation == AgentRuntimeWire.OP_DIRECT_MEDIA && it.length <= AgentRuntimeWire.MAX_DIRECT_MEDIA_ARGUMENT_CHARS)
            putString("direct_media_arguments", it)
        }
        request.compactionSelection?.let { putInt(KEY_COMPACTION_START, it.first); putInt(KEY_COMPACTION_END, it.last) }
        if (request.compactionSelections.isNotEmpty()) {
            val flat = IntArray(request.compactionSelections.size * 2)
            request.compactionSelections.forEachIndexed { idx, r ->
                flat[idx * 2] = r.first
                flat[idx * 2 + 1] = r.last
            }
            putIntArray(KEY_COMPACTION_RANGES, flat)
        }
        request.rewriteTargetMessageId?.let { putString("rewrite_target_message_id", it) }
        request.config.contextWindow?.let { putInt(KEY_CONTEXT_WINDOW, it) }
        putBoolean(KEY_AUTO_COMPACTION_ENABLED, request.config.autoCompactionEnabled)
        AgentWireText.put(this, KEY_SYSTEM_PROMPT, request.config.systemPrompt, payloadDirectory)
        putString(KEY_ANTHROPIC_VERSION, request.config.anthropicVersion)
        putString(KEY_OPENAI_ENDPOINT_MODE, request.config.openAiEndpointMode)
        putBoolean(KEY_HOSTED_WEB_SEARCH_ENABLED, request.config.hostedWebSearchEnabled)
        putString(KEY_GEMINI_ENDPOINT_MODE, request.config.geminiEndpointMode)
        putBoolean(KEY_SUPPORTS_SEARCH_SUGGESTIONS, request.config.supportsSearchSuggestions)
        putBoolean(KEY_SUPPORTS_TOOLS, request.config.supportsTools)
        putBoolean(KEY_SUPPORTS_STRUCTURED_OUTPUT, request.config.supportsStructuredOutput)
        putBoolean(KEY_SUPPORTS_IMAGE_INPUT, request.config.supportsImageInput)
        putBoolean(KEY_TERMINAL_TOOLS, request.config.terminalTools)
        putBoolean(KEY_BROWSER_TOOLS, request.config.browserTools)
        putBoolean(KEY_DEVICE_DIRECT_TOOLS, request.config.deviceDirectTools)
        putBoolean(KEY_DEVICE_SENSITIVE_READ_TOOLS, request.config.deviceSensitiveReadTools)
        putBoolean(KEY_DEVICE_SENSITIVE_ACTION_TOOLS, request.config.deviceSensitiveActionTools)
        putBoolean(KEY_SUBAGENT_TOOLS, request.config.subagentTools)
        putBoolean(KEY_THINKING_ENABLED, request.config.effectiveReasoningEffort.enablesReasoning)
        putString(KEY_REASONING_EFFORT, request.config.effectiveReasoningEffort.wireValue)
        request.config.reasoningCapabilities?.let {
            putString(KEY_REASONING_CAPABILITIES_JSON, json.encodeToString(it))
        }
        putString(KEY_EXTRA_BODY_JSON, request.config.extraBodyJson)
        putString(KEY_CUSTOM_HEADERS_JSON, json.encodeToString(request.config.customHeaders))
        putString(KEY_CUSTOM_BODY_JSON, json.encodeToString(request.config.customBody))
        request.toolPolicy.allowedTools?.let { putStringArrayList(KEY_TOOL_ALLOWLIST, ArrayList(it)) }
        putStringArrayList(KEY_TOOL_DENYLIST, ArrayList(request.toolPolicy.disallowedTools))
        putString(KEY_PROMPT_SCOPE_JSON, request.promptScope.toJson().toString())
        request.handoff?.let { putBundle(KEY_HANDOFF, AgentRuntimeWire.toBundle(it)) }
        if (request.quietProgress) putBoolean(KEY_QUIET_PROGRESS, true)
        if (request.onDeviceOnly) putBoolean("on_device_only", true)
        if (request.resumeFromApproval) putBoolean(KEY_RESUME_FROM_APPROVAL, true)
        request.resumedFromRunId?.takeIf(String::isNotBlank)?.let { putString(KEY_RESUMED_FROM_RUN_ID, it) }
        request.preloadedWorkflowSkill?.let {
            putString("preloaded_workflow_skill", it.id)
            putStringArrayList("preloaded_workflow_skill_tools", ArrayList(it.tools))
        }
        request.a2aLocalApproval?.let { grant ->
            putBundle("a2a_local_approval", Bundle().apply {
                putString("task_id", grant.taskId); putString("message_id", grant.messageId)
                putInt("continuation_count", grant.continuationCount)
                putStringArrayList("allowed_tools", ArrayList(grant.allowedTools))
                putStringArrayList("allowed_tool_effects", ArrayList(grant.allowedToolEffects))
                putString("original_fingerprint", grant.originalGrantFingerprint)
                putString("current_fingerprint", grant.currentGrantFingerprint)
                putString("pending_tool", grant.pendingTool)
                putString("pending_effect", grant.pendingEffect)
                putString("pending_arguments_digest", grant.pendingArgumentsDigest)
            })
        }
        request.a2aContinuationCount?.let { putInt("a2a_continuation_count", it) }
        if (request.a2aSettledCalls.isNotEmpty()) {
            putStringArrayList("a2a_settled_calls", ArrayList(request.a2aSettledCalls))
        }
        if (!AgentWireText.hasDescriptor(this, "history_json") && historyJson.length <= MAX_LEGACY_INLINE_HISTORY_CHARS) {
            putParcelableArrayList(
                KEY_HISTORY,
                ArrayList(AgentConversationCodec.decodeTranscript(AgentLegacyConversationProjection.encode(request.history, AgentLegacyConversationProjection.DIRECT_CHARS)).map { message ->
                    Bundle().apply {
                        putString(KEY_ROLE, message.role)
                        putString(KEY_CONTENT, message.content)
                        putString(KEY_CONTENT_JSON, message.contentJson)
                        putString(KEY_TOOL_CALL_ID, message.toolCallId)
                        putString(KEY_REASONING_CONTENT, message.reasoningContent)
                        putString(KEY_TOOL_CALLS_JSON, message.toolCallsJson)
                    }
                }),
            )
        }
        putParcelableArrayList(KEY_IMAGES, ArrayList(imageBundles))
    }

    fun incomingRunRequestFromBundle(bundle: Bundle): AgentRuntimeWire.IncomingRunRequest {
        val images = mutableListOf<AgentRuntimeWire.WireImage>()
        try {
            bundle.getParcelableArrayList(KEY_IMAGES, Bundle::class.java).orEmpty().forEach { image ->
                val descriptor = image.getParcelable(KEY_IMAGE_FD, ParcelFileDescriptor::class.java)
                val reference = image.getString(KEY_IMAGE_URL) ?: image.getString(KEY_DATA_URL)
                require((reference == null) xor (descriptor == null)) { "图片传输项必须且只能包含引用或文件描述符" }
                images += AgentRuntimeWire.WireImage(
                    remoteUrl = reference,
                    fileDescriptor = descriptor,
                    mimeType = image.getString(KEY_MIME_TYPE).orEmpty(),
                    bytes = image.getInt(KEY_BYTES),
                    width = image.optionalInt(KEY_WIDTH),
                    height = image.optionalInt(KEY_HEIGHT),
                    source = image.getString(KEY_SOURCE).orEmpty(),
                    preserveOriginal = image.getBoolean(KEY_PRESERVE_ORIGINAL, false),
                )
            }
            return AgentRuntimeWire.IncomingRunRequest(
                request = requestFromBundle(bundle, images = emptyList(), readText = false),
                images = images,
                textBundle = bundle,
            )
        } catch (throwable: Throwable) {
            closeImageDescriptors(bundle)
            throw throwable
        }
    }

    fun closeImageDescriptors(bundle: Bundle?) {
        if (bundle != null) AgentWireText.close(bundle)
        runCatching {
            bundle?.getParcelableArrayList(KEY_IMAGES, Bundle::class.java).orEmpty().forEach { image ->
                runCatching { image.getParcelable(KEY_IMAGE_FD, ParcelFileDescriptor::class.java)?.close() }
            }
        }
    }

    fun runRequestFromBundle(bundle: Bundle): AgentRuntimeWire.RunRequest =
        incomingRunRequestFromBundle(bundle).use { incoming ->
            require(incoming.images.none { it.fileDescriptor != null }) { "包含文件描述符的请求必须先在 Runtime 后台物化" }
            incoming.materializeText().copy(
                images = incoming.images.map { image ->
                    AgentToolProtocol.ModelImage(
                        reference = image.remoteUrl.orEmpty(),
                        mimeType = image.mimeType,
                        bytes = image.bytes,
                        width = image.width,
                        height = image.height,
                        source = image.source,
                        preserveOriginal = image.preserveOriginal,
                    )
                },
            )
        }

    internal fun requestFromBundle(
        bundle: Bundle,
        images: List<AgentToolProtocol.ModelImage>,
        readText: Boolean,
    ): AgentRuntimeWire.RunRequest = AgentRuntimeWire.RunRequest(
        runId = bundle.getString(KEY_RUN_ID).orEmpty(),
        prompt = if (readText) AgentWireText.read(bundle, KEY_PROMPT).orEmpty() else bundle.getString(KEY_PROMPT).orEmpty(),
        assistantScreenContext = bundle.getString(KEY_ASSISTANT_SCREEN_CONTEXT).orEmpty().also {
            require(it.length <= AssistantScreenContextProjection.MAX_CHARS) { "助理屏幕上下文超过容量预算" }
        },
        operation = bundle.getString("operation")?.also {
            require(it in setOf(
                AgentRuntimeWire.OP_CHAT, AgentRuntimeWire.OP_RESUME_INPUT, AgentRuntimeWire.OP_COMPACT,
                AgentRuntimeWire.OP_REWRITE_REPLY, AgentRuntimeWire.OP_MODEL_TASK, AgentRuntimeWire.OP_DIRECT_MEDIA,
            ))
        } ?: AgentRuntimeWire.OP_CHAT,
        compactionSelection = if (bundle.containsKey(KEY_COMPACTION_START) && bundle.containsKey(KEY_COMPACTION_END)) {
            bundle.getInt(KEY_COMPACTION_START)..bundle.getInt(KEY_COMPACTION_END)
        } else null,
        compactionSelections = bundle.getIntArray(KEY_COMPACTION_RANGES)?.let { flat ->
            buildList {
                var i = 0
                while (i + 1 < flat.size) {
                    add(flat[i]..flat[i + 1])
                    i += 2
                }
            }
        }.orEmpty(),
        rewriteTargetMessageId = bundle.getString("rewrite_target_message_id")?.also {
            require(it.isNotBlank() && it.length <= 256) { "Invalid rewrite target" }
        },
        modelSessionId = bundle.getString(KEY_MODEL_SESSION_ID).orEmpty(),
        config = ModelConfig(
            providerId = bundle.getString(KEY_PROVIDER_ID).orEmpty(),
            providerName = bundle.getString(KEY_PROVIDER_NAME).orEmpty(),
            providerType = bundle.getString(KEY_PROVIDER_TYPE).orEmpty()
                .ifBlank { io.github.mangi.nexo.data.model.ProviderTypes.OPENAI_COMPATIBLE },
            providerSourceType = bundle.getString(KEY_PROVIDER_SOURCE_TYPE).orEmpty(),
            baseUrl = bundle.getString(KEY_BASE_URL).orEmpty(),
            apiKey = bundle.getString(KEY_API_KEY).orEmpty().takeIf {
                bundle.getString(KEY_AUTH_MODE, ProviderAuthModes.API_KEY) == ProviderAuthModes.API_KEY
            }.orEmpty(),
            authMode = bundle.getString(KEY_AUTH_MODE) ?: ProviderAuthModes.API_KEY,
            allowInsecureHttp = bundle.getBoolean(KEY_ALLOW_INSECURE_HTTP, false),
            model = bundle.getString(KEY_MODEL).orEmpty(),
            modelDisplayName = bundle.getString(KEY_MODEL_DISPLAY_NAME).orEmpty(),
            contextWindow = bundle.optionalInt(KEY_CONTEXT_WINDOW),
            autoCompactionEnabled = bundle.getBoolean(
                KEY_AUTO_COMPACTION_ENABLED,
                ModelConfig.DEFAULT_AUTO_COMPACTION,
            ),
            systemPrompt = if (readText) AgentWireText.read(bundle, KEY_SYSTEM_PROMPT).orEmpty() else "",
            anthropicVersion = bundle.getString(KEY_ANTHROPIC_VERSION).orEmpty()
                .ifBlank { io.github.mangi.nexo.data.model.ProviderTypes.DEFAULT_ANTHROPIC_VERSION },
            openAiEndpointMode = bundle.getString(KEY_OPENAI_ENDPOINT_MODE).orEmpty()
                .ifBlank { io.github.mangi.nexo.data.model.OpenAiEndpointMode.CHAT_COMPLETIONS },
            hostedWebSearchEnabled = bundle.getBoolean(KEY_HOSTED_WEB_SEARCH_ENABLED, false),
            geminiEndpointMode = bundle.getString(KEY_GEMINI_ENDPOINT_MODE).orEmpty(),
            supportsSearchSuggestions = bundle.getBoolean(KEY_SUPPORTS_SEARCH_SUGGESTIONS, false),
            supportsTools = bundle.getBoolean(KEY_SUPPORTS_TOOLS, false),
            supportsStructuredOutput = bundle.getBoolean(KEY_SUPPORTS_STRUCTURED_OUTPUT, false),
            supportsImageInput = bundle.getBoolean(KEY_SUPPORTS_IMAGE_INPUT, false),
            terminalTools = bundle.getBoolean(KEY_TERMINAL_TOOLS),
            browserTools = if (bundle.containsKey(KEY_BROWSER_TOOLS)) bundle.getBoolean(KEY_BROWSER_TOOLS) else true,
            deviceDirectTools = if (bundle.containsKey(KEY_DEVICE_DIRECT_TOOLS)) bundle.getBoolean(KEY_DEVICE_DIRECT_TOOLS) else true,
            deviceSensitiveReadTools = bundle.getBoolean(KEY_DEVICE_SENSITIVE_READ_TOOLS, false),
            deviceSensitiveActionTools = bundle.getBoolean(KEY_DEVICE_SENSITIVE_ACTION_TOOLS, false),
            subagentTools = bundle.getBoolean(
                KEY_SUBAGENT_TOOLS,
                ModelConfig.DEFAULT_SUBAGENT_TOOLS,
            ),
            thinkingEnabled = bundle.getBoolean(KEY_THINKING_ENABLED),
            reasoningEffort = if (bundle.containsKey(KEY_REASONING_EFFORT)) {
                ReasoningEffort.fromWireValue(bundle.getString(KEY_REASONING_EFFORT)) ?: ReasoningEffort.DEFAULT
            } else {
                ReasoningEffort.fromLegacy(bundle.getBoolean(KEY_THINKING_ENABLED))
            },
            reasoningCapabilities = decodeReasoningCapabilities(bundle.getString(KEY_REASONING_CAPABILITIES_JSON)),
            extraBodyJson = bundle.getString(KEY_EXTRA_BODY_JSON).orEmpty(),
            customHeaders = decodeCustomHeaders(bundle.getString(KEY_CUSTOM_HEADERS_JSON)),
            customBody = decodeCustomBody(bundle.getString(KEY_CUSTOM_BODY_JSON)),
        ),
        history = if (!readText) emptyList() else AgentWireText.read(bundle, "history_json")?.let(AgentConversationCodec::decodeTranscript)
            ?: bundle.getParcelableArrayList(KEY_HISTORY, Bundle::class.java).orEmpty().map { message ->
                ConversationMessage(
                    role = message.getString(KEY_ROLE).orEmpty(),
                    content = message.getString(KEY_CONTENT).orEmpty(),
                    contentJson = message.getString(KEY_CONTENT_JSON).orEmpty(),
                    toolCallId = message.getString(KEY_TOOL_CALL_ID).orEmpty(),
                    reasoningContent = message.getString(KEY_REASONING_CONTENT).orEmpty(),
                    toolCallsJson = message.getString(KEY_TOOL_CALLS_JSON).orEmpty(),
                )
            },
        images = images,
        handoff = bundle.getBundle(KEY_HANDOFF)?.let(AgentRuntimeWire::entryHandoffFromBundle),
        toolPolicy = AgentToolPolicy(
            allowedTools = bundle.toolRules(KEY_TOOL_ALLOWLIST),
            disallowedTools = bundle.toolRules(KEY_TOOL_DENYLIST).orEmpty(),
        ),
        promptScope = PromptRunScope.fromJson(bundle.getString(KEY_PROMPT_SCOPE_JSON)),
        a2aLocalApproval = bundle.getBundle("a2a_local_approval")?.let { grant ->
            AgentRuntimeWire.A2ALocalApprovalGrant(
                grant.getString("task_id").orEmpty(), grant.getString("message_id").orEmpty(),
                grant.getInt("continuation_count"), grant.getStringArrayList("allowed_tools").orEmpty().toSet(),
                grant.getStringArrayList("allowed_tool_effects").orEmpty().toSet(),
                grant.getString("original_fingerprint").orEmpty(), grant.getString("current_fingerprint").orEmpty(),
                grant.getString("pending_tool").orEmpty(), grant.getString("pending_effect").orEmpty(),
                grant.getString("pending_arguments_digest").orEmpty(),
            )
        },
        a2aContinuationCount = if (bundle.containsKey("a2a_continuation_count")) bundle.getInt("a2a_continuation_count") else null,
        a2aSettledCalls = bundle.getStringArrayList("a2a_settled_calls").orEmpty().toList(),
        quietProgress = bundle.getBoolean(KEY_QUIET_PROGRESS, false),
        onDeviceOnly = bundle.localOnly(),
        resumeFromApproval = bundle.getBoolean(KEY_RESUME_FROM_APPROVAL, false),
        resumedFromRunId = bundle.getString(KEY_RESUMED_FROM_RUN_ID)?.takeIf(String::isNotBlank),
        preloadedWorkflowSkill = bundle.getString("preloaded_workflow_skill")?.let {
            AgentRuntimeWire.PreloadedWorkflowSkill(it, bundle.getStringArrayList("preloaded_workflow_skill_tools").orEmpty())
        },
        directMediaArguments = bundle.getString("direct_media_arguments")?.also {
            require(bundle.getString("operation") == AgentRuntimeWire.OP_DIRECT_MEDIA && it.length <= AgentRuntimeWire.MAX_DIRECT_MEDIA_ARGUMENT_CHARS)
        },
    )

    // Missing fields are valid for old senders. Malformed restrictions must never become defaults.
    @Suppress("DEPRECATION")
    private fun Bundle.toolRules(key: String): List<String>? {
        if (!containsKey(key)) return null
        val rules = get(key) as? ArrayList<*> ?: throw IllegalArgumentException("Invalid tool policy")
        return rules.map { it as? String ?: throw IllegalArgumentException("Invalid tool policy entry") }
    }

    @Suppress("DEPRECATION")
    private fun Bundle.localOnly(): Boolean {
        if (!containsKey("on_device_only")) return false
        return get("on_device_only") as? Boolean ?: throw IllegalArgumentException("Invalid processing constraint")
    }

    private fun requireStartRequestWithinBinderBudget(bundle: Bundle) {
        val parcel = Parcel.obtain()
        val sizeBytes = try {
            parcel.writeBundle(bundle)
            parcel.dataSize()
        } finally {
            parcel.recycle()
        }
        if (sizeBytes > MAX_START_REQUEST_PARCEL_BYTES) {
            throw AgentRuntimeWire.PayloadTooLargeException(sizeBytes)
        }
    }

    private fun Bundle.optionalInt(key: String): Int? = if (containsKey(key)) getInt(key) else null

    private fun decodeCustomHeaders(raw: String?): List<CustomHeader> =
        if (raw.isNullOrBlank()) emptyList()
        else runCatching { json.decodeFromString<List<CustomHeader>>(raw) }.getOrDefault(emptyList())

    private fun decodeCustomBody(raw: String?): List<CustomBody> =
        if (raw.isNullOrBlank()) emptyList()
        else runCatching { json.decodeFromString<List<CustomBody>>(raw) }.getOrDefault(emptyList())

    private fun decodeReasoningCapabilities(raw: String?): ModelReasoningCapabilities? =
        if (raw.isNullOrBlank()) null
        else runCatching { json.decodeFromString<ModelReasoningCapabilities>(raw) }.getOrNull()
}
