package io.github.mangi.nexo.hook.breeno

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.annotation.StringRes
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.model.AgentModelClient
import io.github.mangi.nexo.agent.runtime.AgentAppContext
import io.github.mangi.nexo.agent.runtime.AgentEvent
import io.github.mangi.nexo.core.HookSupport
import io.github.mangi.nexo.core.ModuleLogger
import io.github.mangi.nexo.core.safeLogType
import io.github.mangi.nexo.core.toSafeLogToken
import io.github.mangi.nexo.hook.NexoInjectedStrings
import org.json.JSONArray
import org.json.JSONObject

/**
 * Breeno protocol directive filtering, StreamTextCard rendering/injection, and CDM image caching.
 */
internal object BreenoDirectiveAdapter {
    private const val DIRECTIVE_CLASS = "com.heytap.speech.engine.protocol.directive.Directive"
    private const val DIRECTIVE_HEADER_CLASS = "com.heytap.speech.engine.protocol.directive.DirectiveHeader"
    private const val DIRECTIVE_PAYLOAD_CLASS = "com.heytap.speech.engine.protocol.directive.DirectivePayload"
    private const val STREAM_TEXT_CARD_CLASS = "com.heytap.speech.engine.protocol.directive.myai.StreamTextCard"
    private const val MAX_PROTOCOL_EVENTS = 32
    private const val MAX_INBOUND_DIRECTIVE_CHARS = 512 * 1024
    private const val BREENO_STREAM_FLUSH_DELAY_MS = 80L
    private const val BREENO_STREAM_FLUSH_CHARS = 48

    fun injected(
        context: Context?,
        @StringRes resourceId: Int,
        englishFallback: String,
        vararg formatArgs: Any,
    ): String = NexoInjectedStrings.get(context, resourceId, englishFallback, *formatArgs)

    fun breenoReasoningState(): String = injected(
        AgentAppContext.resolve(),
        R.string.injected_reasoning_label,
        "Reasoning",
    )

    fun filterClaimedNativeDirectives(logger: ModuleLogger, content: String?): String? {
        if (content.isNullOrBlank() || BreenoHookTrackers.claimedAgentRooms.isEmpty()) return content
        if (content.length > MAX_INBOUND_DIRECTIVE_CHARS) {
            logger.warnThrottled("breeno_native_directive_too_large") { "入站指令超过解析上限，保留原始消息" }
            return content
        }
        return try {
            val json = JSONObject(content)
            val roomId = json.optString("roomId")
            if (roomId.isBlank() || !BreenoHookTrackers.isClaimedAgentRoom(roomId, BreenoHookTrackers.NATIVE_DIRECTIVE_SUPPRESS_TTL_MS)) {
                return content
            }
            if (json.optJSONObject("extend")?.optString(BreenoHookTrackers.INJECTED_MARKER_KEY) == "true") {
                return content
            }
            val directives = json.optJSONArray("directives") ?: return content
            val kept = JSONArray()
            var removed = 0
            for (index in 0 until directives.length()) {
                val directive = directives.optJSONObject(index)
                if (directive == null) {
                    kept.put(directives.opt(index))
                    continue
                }
                val header = directive.optJSONObject("header")
                val namespace = header?.optString("namespace").orEmpty()
                val name = header?.optString("name").orEmpty()
                if (shouldSuppressNativeDirective(namespace, name)) removed++ else kept.put(directive)
            }
            if (removed == 0) return content
            logger.debug { "native directives suppressed: removed=$removed, kept=${kept.length()}" }
            if (kept.length() == 0) null else json.put("directives", kept).toString()
        } catch (exception: Exception) {
            logger.warnThrottled("breeno_native_directive_filter_failed") {
                "过滤原生指令失败，type=${exception.safeLogType()}"
            }
            content
        }
    }

    fun shouldSuppressNativeDirective(namespace: String, name: String): Boolean = when (namespace) {
        "MyAI" -> name == "LoadingStateCard" || name == "StreamTextCard"
        "App", "AnalogClick", "System", "SystemScreen", "Sms", "PhoneCall", "Ocr" -> true
        "SpeechSynthesizer", "Recommend" -> true
        "Tracking" -> name == "BreenoFeedback"
        "SpeechRecognizer" -> name == "ExpectSpeech"
        else -> false
    }

    fun extractTextRequest(classLoader: ClassLoader, targets: BreenoTargets?, message: Any?): BreenoTextRequest? {
        if (message == null) return null
        val events = HookSupport.invokeNoArgs(message, "getEvents") as? Iterable<*> ?: return null
        val eventList = events.asSequence().take(MAX_PROTOCOL_EVENTS).toList()
        val recordId = BreenoHistoryAdapter.invokeString(message, "getRecordId").orEmpty()
        val originalRecordId = BreenoHistoryAdapter.invokeString(message, "getOriginalRecordId").orEmpty()
        val sessionId = BreenoHistoryAdapter.invokeString(message, "getSessionId").orEmpty()
        val roomId = BreenoHistoryAdapter.invokeString(message, "getRoomId").orEmpty()
        var text: String? = null
        var imageSnapshot = BreenoRequestImages.Empty
        var messageThinkingEnabledOverride: Boolean? = null
        for (event in eventList) {
            val header = HookSupport.invokeNoArgs(event ?: continue, "getHeader")
            val namespace = BreenoHistoryAdapter.invokeString(header, "getNamespace")
            val name = BreenoHistoryAdapter.invokeString(header, "getName")
            val payload = HookSupport.invokeNoArgs(event, "getPayload")
            val capturedImages = BreenoRequestImages.capturePayload(namespace, name, payload)
            if (!capturedImages.isEmpty) imageSnapshot = BreenoRequestImages.merge(imageSnapshot, capturedImages)
            if (namespace == "Nlp" && name == "Text" && text == null) {
                text = BreenoHistoryAdapter.invokeString(payload, "getText")
            }
            if (namespace == "Client" && name == "ThinkingModeSwitch") {
                messageThinkingEnabledOverride =
                    thinkingEnabledFromMode(BreenoHistoryAdapter.invokeString(payload, "getThinkMode"))
                        ?: messageThinkingEnabledOverride
            }
        }
        if (messageThinkingEnabledOverride != null) {
            BreenoHookTrackers.lastBreenoThinkingEnabledOverride = messageThinkingEnabledOverride
        }
        val thinkingEnabledOverride = messageThinkingEnabledOverride
            ?: BreenoHookTrackers.lastBreenoThinkingEnabledOverride
            ?: BreenoHistoryAdapter.currentBreenoThinkingEnabledOverride(classLoader, targets)
        val requestText = text ?: return null
        val pendingClientImages = BreenoHookTrackers.pendingClientImageCache.consume(
            listOf(recordId, originalRecordId, sessionId, roomId),
        )
        val cdmImages = BreenoHookTrackers.cdmImageCache.consume(
            listOf(recordId, originalRecordId, sessionId, roomId),
        )
        return BreenoTextRequest(
            runId = BreenoHookTrackers.newCompactId(),
            text = requestText,
            imageSnapshot = when {
                !pendingClientImages.isEmpty -> pendingClientImages
                !imageSnapshot.isEmpty -> imageSnapshot
                else -> cdmImages
            },
            recordId = recordId,
            originalRecordId = originalRecordId,
            sessionId = sessionId,
            roomId = roomId,
            thinkingEnabledOverride = thinkingEnabledOverride,
        )
    }

    fun injectStreamTextCard(
        classLoader: ClassLoader,
        targets: BreenoTargets?,
        request: BreenoTextRequest,
        content: String,
        reasoningContent: String,
        reasoningState: String? = if (reasoningContent.isNotBlank()) breenoReasoningState() else null,
        isFinal: Boolean = true,
        type: Int = 2,
        uniqueId: String = System.currentTimeMillis().toString(),
    ) {
        val directiveClass = Class.forName(DIRECTIVE_CLASS, false, classLoader)
        val headerClass = Class.forName(DIRECTIVE_HEADER_CLASS, false, classLoader)
        val payloadClass = Class.forName(DIRECTIVE_PAYLOAD_CLASS, false, classLoader)
        val streamTextCardClass = Class.forName(STREAM_TEXT_CARD_CLASS, false, classLoader)

        val header = headerClass.getDeclaredConstructor().newInstance()
        BreenoHistoryAdapter.invokeCompatible(header, "setId", BreenoHookTrackers.newCompactId())
        BreenoHistoryAdapter.invokeCompatible(header, "setNamespace", "MyAI")
        BreenoHistoryAdapter.invokeCompatible(header, "setName", "StreamTextCard")
        BreenoHistoryAdapter.invokeCompatible(header, "setNamespaceVersion", "2.0.0")
        BreenoHistoryAdapter.invokeCompatible(header, "setVersion", "3.2")

        val payload = streamTextCardClass.getDeclaredConstructor().newInstance()
        BreenoHistoryAdapter.invokeCompatible(payload, "setContent", content)
        BreenoHistoryAdapter.invokeCompatible(payload, "setRoomId", request.roomId)
        BreenoHistoryAdapter.invokeCompatible(payload, "setFinal", isFinal)
        BreenoHistoryAdapter.invokeCompatible(payload, "setType", type)
        BreenoHistoryAdapter.invokeCompatible(payload, "setQuery", request.text)
        BreenoHistoryAdapter.invokeCompatible(payload, "setHtml", false)
        BreenoHistoryAdapter.invokeCompatible(payload, "setCharPerSec", 50)
        if (reasoningContent.isNotBlank()) {
            BreenoHistoryAdapter.invokeCompatible(payload, "setReasoningContent", reasoningContent)
        }
        if (!reasoningState.isNullOrBlank()) {
            BreenoHistoryAdapter.invokeCompatible(payload, "setReasoningState", reasoningState)
        }

        val directive = directiveClass.getDeclaredConstructor().newInstance()
        BreenoHistoryAdapter.invokeCompatible(directive, "setHeader", header)
        directiveClass.getDeclaredMethod("setPayload", payloadClass).apply { isAccessible = true }.invoke(directive, payload)

        val directives = arrayListOf(directive)
        val origin = buildInjectedDownstreamJson(header, content, reasoningContent, reasoningState, request, isFinal, type, uniqueId)
        val agent = getAgent(classLoader) ?: error("HeytapSpeechEngine.mAgent is null")
        requireNotNull(targets?.dispatchDirectives).invoke(agent, directives, origin)
    }

    fun buildStreamTextCardJson(
        headerId: String,
        content: String,
        reasoningContent: String,
        reasoningState: String?,
        request: BreenoTextRequest,
        isFinal: Boolean,
        type: Int,
    ): JSONObject = JSONObject()
        .put(
            "header",
            JSONObject()
                .put("id", headerId)
                .put("namespace", "MyAI")
                .put("name", "StreamTextCard")
                .put("namespaceVersion", "2.0.0")
                .put("version", "3.2"),
        )
        .put(
            "payload",
            JSONObject()
                .put("content", content)
                .put("roomId", request.roomId)
                .put("isFinal", isFinal)
                .put("type", type)
                .put("query", request.text)
                .put("isHtml", false)
                .put("charPerSec", 50)
                .apply {
                    if (reasoningContent.isNotBlank()) put("reasoningContent", reasoningContent)
                    if (!reasoningState.isNullOrBlank()) put("reasoningState", reasoningState)
                },
        )

    fun summarizeOutboundMessage(message: Any?): String {
        if (message == null) return "message=null"
        val events = HookSupport.invokeNoArgs(message, "getEvents") as? Iterable<*>
        val eventSummaries = events?.mapNotNull { event ->
            val header = HookSupport.invokeNoArgs(event ?: return@mapNotNull null, "getHeader")
            protocolEventLabel(
                BreenoHistoryAdapter.invokeString(header, "getNamespace"),
                BreenoHistoryAdapter.invokeString(header, "getName"),
            )
        }.orEmpty()
        return "eventCount=${eventSummaries.size}, events=${eventSummaries.joinToString(prefix = "[", postfix = "]")}"
    }

    fun summarizeInboundMessage(content: String?): String {
        if (content.isNullOrBlank()) return "content=blank"
        val json = JSONObject(content)
        val directives = json.optJSONArray("directives")
        val names = if (directives == null) emptyList() else (0 until directives.length()).map { index ->
            val directive = directives.optJSONObject(index)
            val header = directive?.optJSONObject("header")
            val payload = directive?.optJSONObject("payload")
            val label = protocolEventLabel(header?.optString("namespace"), header?.optString("name"))
            if (payload?.has("isFinal") == true) "$label, isFinal=${payload.optBoolean("isFinal")}" else label
        }
        return "contentChars=${content.length}, directives=${names.joinToString(prefix = "[", postfix = "]")}"
    }

    fun summarizeDmParameter(parameter: Any?): String {
        if (parameter == null) return "parameter=null"
        val data = BreenoHistoryAdapter.invokeString(parameter, "getData")
        return "requestType=${BreenoHistoryAdapter.invokeString(parameter, "getRequestType").toSafeLogToken()}, " +
            "dataChars=${data?.length ?: 0}, hasRoute=${!BreenoHistoryAdapter.invokeString(parameter, "getRoute").isNullOrBlank()}"
    }

    fun cacheCdmImages(logger: ModuleLogger, parameter: Any?) {
        if (parameter == null) return
        val snapshot = BreenoRequestImages.captureText(BreenoHistoryAdapter.invokeString(parameter, "getData"), "cdm.data")
        if (snapshot.isEmpty) return
        val keys = listOfNotNull(
            BreenoHistoryAdapter.invokeString(parameter, "getRecordId"),
            BreenoHistoryAdapter.invokeString(parameter, "getCurrentRecordId"),
            BreenoHistoryAdapter.invokeString(parameter, "getSessionId"),
        ).filter { it.isNotBlank() }.distinct()
        logImageCacheResult(logger, "breeno_image_cache", BreenoHookTrackers.cdmImageCache.store(keys, snapshot), keys.size, snapshot.inputCount)
    }

    fun cachePendingClientImages(logger: ModuleLogger, recordId: String, roomId: String, snapshot: BreenoRequestImages.Snapshot) {
        val aliases = listOf(recordId, roomId).filter { it.isNotBlank() }.distinct()
        logImageCacheResult(logger, "breeno_pending_image_cache", BreenoHookTrackers.pendingClientImageCache.store(aliases, snapshot), aliases.size, snapshot.inputCount)
    }

    fun localizedImageFailure(context: Context, failure: BreenoRequestImages.Resolution.Failure): String = when (failure.code) {
        BreenoRequestImages.FailureCode.IMAGE_DATA_LIMIT_EXCEEDED -> injected(context, R.string.injected_image_data_limit, "Image data exceeds the safe limit. Resize the image and try again")
        BreenoRequestImages.FailureCode.IMAGE_COUNT_LIMIT_EXCEEDED -> injected(context, R.string.injected_image_count_limit, "You can attach up to %1\$d images at a time. Remove some images and try again", 4)
        BreenoRequestImages.FailureCode.IMAGE_INPUT_LIMIT_EXCEEDED -> injected(context, R.string.injected_image_input_limit, "The image input is too complex. Remove some images or simplify the image data")
        BreenoRequestImages.FailureCode.IMAGE_REFERENCE_CACHE_LIMIT_EXCEEDED -> injected(context, R.string.injected_image_cache_limit, "Image reference data is too large to cache safely. Choose the images again or use remote image links")
        BreenoRequestImages.FailureCode.IMAGE_REFERENCE_UNREADABLE -> injected(context, R.string.injected_image_unreadable, "Some images could not be read. Choose the images again and retry")
    }

    private fun buildInjectedDownstreamJson(
        header: Any,
        content: String,
        reasoningContent: String,
        reasoningState: String?,
        request: BreenoTextRequest,
        isFinal: Boolean,
        type: Int,
        uniqueId: String,
    ): String {
        val directive = buildStreamTextCardJson(
            headerId = BreenoHistoryAdapter.invokeString(header, "getId") ?: BreenoHookTrackers.newCompactId(),
            content = content,
            reasoningContent = reasoningContent,
            reasoningState = reasoningState,
            request = request,
            isFinal = isFinal,
            type = type,
        )
        return JSONObject()
            .put("version", "3.0")
            .put("originalRecordId", request.originalRecordId.ifBlank { request.recordId })
            .put("recordId", request.recordId)
            .put("sessionId", request.sessionId)
            .put("roomId", request.roomId)
            .put("uniqueId", uniqueId)
            .put("sequenceId", 0)
            .put("extend", JSONObject().put(BreenoHookTrackers.INJECTED_MARKER_KEY, "true"))
            .put("directives", JSONArray().put(directive))
            .toString()
    }

    private fun getAgent(classLoader: ClassLoader): Any? {
        val engineClass = Class.forName(BreenoTargets.ENGINE, false, classLoader)
        val engine = getHeytapSpeechEngineInstance(engineClass) ?: return null
        return runCatching { BreenoHistoryAdapter.invokeCompatible(engine, "getMAgent") }.getOrNull()
            ?: runCatching { BreenoHistoryAdapter.invokeCompatible(engine, "getAgent") }.getOrNull()
            ?: runCatching { engine.javaClass.getDeclaredField("mAgent").apply { isAccessible = true }.get(engine) }.getOrNull()
    }

    private fun getHeytapSpeechEngineInstance(engineClass: Class<*>): Any? {
        val staticInstance = runCatching {
            engineClass.getDeclaredMethod("getInstance").apply { isAccessible = true }
                .takeIf { java.lang.reflect.Modifier.isStatic(it.modifiers) }
                ?.invoke(null)
        }.getOrNull()
        if (staticInstance != null) return staticInstance
        val companion = listOf("Companion", "INSTANCE").firstNotNullOfOrNull { fieldName ->
            runCatching { engineClass.getDeclaredField(fieldName).apply { isAccessible = true }.get(null) }.getOrNull()
        } ?: engineClass.declaredFields.firstNotNullOfOrNull { field ->
            runCatching {
                if (!java.lang.reflect.Modifier.isStatic(field.modifiers)) return@runCatching null
                field.isAccessible = true
                field.get(null)?.takeIf { it.javaClass.name.contains("HeytapSpeechEngine") }
            }.getOrNull()
        }
        return companion?.let { BreenoHistoryAdapter.invokeCompatible(it, "getInstance") }
    }

    private fun thinkingEnabledFromMode(mode: String?): Boolean? = when (mode?.trim()?.lowercase()) {
        "origin" -> true
        "fast" -> false
        else -> null
    }

    private fun protocolEventLabel(namespace: String?, name: String?): String =
        "${namespace.toSafeLogToken()}.${name.toSafeLogToken()}"

    private fun logImageCacheResult(
        logger: ModuleLogger,
        prefix: String,
        result: BreenoRequestImages.SnapshotCache.StoreResult,
        keysCount: Int,
        inputCount: Int,
    ) {
        when (result) {
            BreenoRequestImages.SnapshotCache.StoreResult.STORED ->
                logger.debug { "Breeno image refs cached: keys=$keysCount, inputs=$inputCount" }
            BreenoRequestImages.SnapshotCache.StoreResult.STORED_FAILURE ->
                logger.warnThrottled("${prefix}_size_limit") { "Breeno: 图片引用缓存数据超过上限，已保存显式失败状态" }
            BreenoRequestImages.SnapshotCache.StoreResult.EMPTY -> Unit
            BreenoRequestImages.SnapshotCache.StoreResult.TOO_MANY_ALIASES ->
                logger.warnThrottled("${prefix}_alias_limit") { "Breeno: 图片引用缓存别名超过上限，已拒绝缓存" }
            BreenoRequestImages.SnapshotCache.StoreResult.TOO_LARGE ->
                logger.warnThrottled("${prefix}_size_limit") { "Breeno: 图片引用缓存容量不足，无法保存失败状态" }
        }
    }

    internal class BreenoStreamRenderer(
        private val logger: ModuleLogger,
        private val classLoader: ClassLoader,
        private val targets: BreenoTargets?,
        private val request: BreenoTextRequest,
    ) {
        private val handler = Handler(Looper.getMainLooper())
        private val uniqueId = System.currentTimeMillis().toString()
        private val pendingReasoning = StringBuilder()
        private val flushRunnable = Runnable {
            flushScheduled = false
            flushPending(isFinal = false)
        }
        private var flushScheduled = false
        private var created = false
        private var disabled = false
        private var finished = false
        private var streamedReasoningChars = 0
        private var reasoningState: String? = null

        fun onEvent(event: AgentEvent) {
            if (finished || disabled) return
            when (event) {
                is AgentEvent.AssistantBlockDelta -> if (event.kind == AgentEvent.AssistantBlockKind.THINKING && event.delta.isNotBlank()) {
                    reasoningState = breenoReasoningState()
                    pendingReasoning.append(event.delta)
                    scheduleFlush(force = pendingReasoning.length >= BREENO_STREAM_FLUSH_CHARS)
                }
                is AgentEvent.ToolStarted -> if (created || pendingReasoning.isNotEmpty()) {
                    reasoningState = injected(AgentAppContext.resolve(), R.string.injected_using_tool, "Using %1\$s", event.name.toBreenoToolLabel())
                    scheduleFlush(force = true)
                }
                is AgentEvent.ToolFinished -> if (created || pendingReasoning.isNotEmpty()) {
                    reasoningState = breenoReasoningState()
                    scheduleFlush(force = true)
                }
                else -> Unit
            }
        }

        fun finish(response: io.github.mangi.nexo.agent.model.AgentModelResponse.Text, fallbackRequest: BreenoTextRequest): Boolean {
            if (disabled) return false
            finished = true
            handler.removeCallbacks(flushRunnable)
            flushScheduled = false
            if (!flushPending(isFinal = false)) return false
            val finalRequest = fallbackRequest.copy(text = request.text)
            val missingReasoning = response.reasoningContent.drop(streamedReasoningChars)
            val finalState = if (response.reasoningContent.isNotBlank()) breenoReasoningState() else reasoningState
            return sendFrame(finalRequest, response.content, missingReasoning, finalState, isFinal = true)
        }

        fun cancel() {
            finished = true
            handler.removeCallbacks(flushRunnable)
        }

        private fun scheduleFlush(force: Boolean) {
            if (force) {
                handler.removeCallbacks(flushRunnable)
                flushScheduled = false
                flushPending(isFinal = false)
                return
            }
            if (flushScheduled) return
            flushScheduled = true
            handler.postDelayed(flushRunnable, BREENO_STREAM_FLUSH_DELAY_MS)
        }

        private fun flushPending(isFinal: Boolean): Boolean {
            val reasoningDelta = pendingReasoning.toString()
            if (reasoningDelta.isBlank() && !isFinal) return true
            pendingReasoning.clear()
            return sendFrame(request, "", reasoningDelta, reasoningState, isFinal)
        }

        private fun sendFrame(
            request: BreenoTextRequest,
            content: String,
            reasoningContent: String,
            reasoningState: String?,
            isFinal: Boolean,
        ): Boolean {
            if (disabled) return false
            if (content.isBlank() && reasoningContent.isBlank() && reasoningState.isNullOrBlank() && !isFinal) return true
            val roomId = request.roomId.ifBlank { BreenoHistoryAdapter.currentRoomId(classLoader, targets) }
            if (roomId.isBlank()) return true
            val frameRequest = request.copy(roomId = roomId)
            return runCatching {
                val wasCreated = created
                BreenoHookTrackers.rememberInjectedAnswer(frameRequest, content)
                injectStreamTextCard(
                    classLoader = classLoader,
                    targets = targets,
                    request = frameRequest,
                    content = content,
                    reasoningContent = reasoningContent,
                    reasoningState = reasoningState,
                    isFinal = isFinal,
                    type = if (created) 0 else 2,
                    uniqueId = uniqueId,
                )
                created = true
                streamedReasoningChars += reasoningContent.length
                if (!wasCreated || isFinal) {
                    logger.debug {
                        "Breeno stream frame injected: type=${if (wasCreated) 0 else 2}, final=$isFinal, content=${content.length}, reasoning=${reasoningContent.length}"
                    }
                }
                true
            }.getOrElse { throwable ->
                disabled = true
                logger.warnThrottled("breeno_stream_injection_failed") {
                    "Breeno: 流式注入失败，回退最终注入，type=${throwable.safeLogType()}"
                }
                false
            }
        }

        private fun String.toBreenoToolLabel(): String = when (this) {
            "terminal", "run_command" -> injected(AgentAppContext.resolve(), R.string.injected_system_tool, "system tool")
            "open_app" -> injected(AgentAppContext.resolve(), R.string.injected_app_tool, "app tool")
            "screenshot" -> injected(AgentAppContext.resolve(), R.string.injected_screen_tool, "screen tool")
            else -> injected(AgentAppContext.resolve(), R.string.injected_tool, "tool")
        }
    }
}
