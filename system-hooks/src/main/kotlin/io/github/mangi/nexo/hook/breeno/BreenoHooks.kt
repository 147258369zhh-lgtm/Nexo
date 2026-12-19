package io.github.mangi.nexo.hook.breeno

import android.content.pm.ApplicationInfo
import io.github.libxposed.api.XposedModule
import io.github.mangi.nexo.config.Prefs
import io.github.mangi.nexo.core.DexKitTargets
import io.github.mangi.nexo.core.HookInstallation
import io.github.mangi.nexo.core.HookRegistrar
import io.github.mangi.nexo.core.HookSupport
import io.github.mangi.nexo.core.ModuleLogger
import io.github.mangi.nexo.core.safeLogType
import io.github.zhh_lgtm.nexo.kernel.api.HookModuleId
import java.io.File

/**
 * Official built-in module [HookModuleId.BREENO_TAKEOVER].
 *
 * Ultra-thin forwarding shell: resolves Breeno protocol targets, wraps every hook callback with
 * [HookRegistrar.interceptGuarded] (hot toggle + 2-strike auto circuit breaker), and forwards
 * requests to Nexo Runtime via [BreenoForwardingBridge] with zero Goal/App heavy coupling.
 */
internal object BreenoHooks {
    private const val EXPERIMENTAL_PREFIX = "/agent "
    private const val EXPERIMENTAL_ADB_PREFIX = "/agent%20"
    private const val AI_CHAT_TYPE_QUERY = 1
    private const val AI_CHAT_TYPE_ANSWER = 2

    @Volatile
    private var protocolTargets: BreenoTargets? = null

    fun install(
        module: XposedModule,
        rootLogger: ModuleLogger,
        classLoader: ClassLoader,
        applicationInfo: ApplicationInfo,
    ): HookInstallation {
        val hooks = HookRegistrar(module, rootLogger, "Breeno")
        val logger = hooks.logger
        var incompatible = false
        var incompatibleDetail = ""
        val installation = hooks.install {
            val targets = DexKitTargets(
                apkPath = applicationInfo.sourceDir,
                classLoader = classLoader,
                logger = logger,
                cacheDirectory = File(applicationInfo.dataDir, "cache/nexo-dexkit"),
                moduleNativeLibraryDirectory = module.moduleApplicationInfo.nativeLibraryDir,
                moduleApkPath = module.moduleApplicationInfo.sourceDir,
            ).use { BreenoTargets.resolve(classLoader, it) }
            protocolTargets = targets
            if (targets.missingBridgeMethods.isNotEmpty()) {
                incompatible = true
                incompatibleDetail = "小布交付链路不完整：${targets.missingBridgeMethods.joinToString()}"
                missing(
                    id = "breeno.runtime-contract",
                    description = "Breeno Runtime bridge",
                    detail = incompatibleDetail,
                )
                return@install
            }
            hookOutboundMessage(hooks, classLoader)
            hookInboundMessage(hooks)
            hookCdmTextRequest(hooks)
            hookAIChatDataCenter(hooks, classLoader)
            BreenoForwardingBridge.schedulePendingResultDrains(logger, classLoader, targets)
        }
        hooks.reportTelemetry(
            moduleId = HookModuleId.BREENO_TAKEOVER,
            installIncompatible = incompatible,
            incompatibleDetail = incompatibleDetail,
        )
        return installation
    }

    private fun hookOutboundMessage(hooks: HookRegistrar, classLoader: ClassLoader) {
        val logger = hooks.logger
        val method = protocolTargets?.outboundMessage ?: run {
            hooks.missing("breeno.outbound-message", "MessageQueueManager.send", "未找到唯一出站消息方法，保留原生处理")
            return
        }
        hooks.interceptGuarded(
            moduleId = HookModuleId.BREENO_TAKEOVER,
            id = "breeno.outbound-message",
            executable = method,
            description = "Breeno outbound message",
        ) { chain ->
            val message = chain.args.getOrNull(0)
            if (maybeForwardOutboundMessage(logger, classLoader, message)) {
                return@interceptGuarded null
            }
            runCatching { logger.debug { "outbound: ${BreenoDirectiveAdapter.summarizeOutboundMessage(message)}" } }
                .onFailure { logger.warnThrottled("breeno_outbound_log_failed") { "记录出站消息失败，type=${it.safeLogType()}" } }
            chain.proceed()
        }
    }

    private fun hookInboundMessage(hooks: HookRegistrar) {
        val logger = hooks.logger
        val method = protocolTargets?.inboundMessage ?: run {
            hooks.missing("breeno.inbound-message", "MessageProcessor.processMessage", "未找到唯一入站消息方法，保留原生处理")
            return
        }
        hooks.interceptGuarded(
            moduleId = HookModuleId.BREENO_TAKEOVER,
            id = "breeno.inbound-message",
            executable = method,
            description = "Breeno inbound message",
        ) { chain ->
            val content = chain.args.getOrNull(1) as? String
            val filteredContent = BreenoDirectiveAdapter.filterClaimedNativeDirectives(logger, content)
            runCatching {
                if (filteredContent == null && content != null) logger.debug { "inbound suppressed" }
                else logger.debug { "inbound: ${BreenoDirectiveAdapter.summarizeInboundMessage(filteredContent ?: content)}" }
            }.onFailure { logger.warnThrottled("breeno_inbound_log_failed") { "记录入站消息失败，type=${it.safeLogType()}" } }
            when {
                filteredContent == null && content != null -> null
                filteredContent != null && filteredContent != content -> {
                    val args = chain.args.toTypedArray()
                    args[1] = filteredContent
                    chain.proceed(args)
                }
                else -> chain.proceed()
            }
        }
    }

    private fun hookCdmTextRequest(hooks: HookRegistrar) {
        val logger = hooks.logger
        val method = protocolTargets?.cdmTextRequest ?: run {
            hooks.missing("breeno.cdm-text-request", "CdmNode.voiceStart", "未找到唯一文本请求方法，保留原生处理")
            return
        }
        hooks.interceptGuarded(
            moduleId = HookModuleId.BREENO_TAKEOVER,
            id = "breeno.cdm-text-request",
            executable = method,
            description = "Breeno text request",
        ) { chain ->
            val parameter = chain.args.getOrNull(0)
            runCatching { logger.debug { "CDM request: ${BreenoDirectiveAdapter.summarizeDmParameter(parameter)}" } }
            runCatching { BreenoDirectiveAdapter.cacheCdmImages(logger, parameter) }
                .onFailure { logger.warnThrottled("breeno_cdm_image_cache_failed") { "缓存 CdmNode 图片引用失败，type=${it.safeLogType()}" } }
            chain.proceed()
        }
    }

    private fun hookAIChatDataCenter(hooks: HookRegistrar, classLoader: ClassLoader) {
        val logger = hooks.logger
        val method = protocolTargets?.chatDispatch ?: run {
            hooks.missing("breeno.ai-chat-data-center", "AIChatDataCenter.addChatBean", "未找到唯一对话派发方法，保留原生处理")
            return
        }
        hooks.interceptGuarded(
            moduleId = HookModuleId.BREENO_TAKEOVER,
            id = "breeno.ai-chat-data-center",
            executable = method,
            description = "Breeno chat dispatch",
        ) { chain ->
            val bean = chain.args.getOrNull(0)
            when (BreenoHistoryAdapter.invokeInt(bean, "getChatType")) {
                AI_CHAT_TYPE_QUERY -> {
                    handleAIChatQuery(logger, classLoader, bean)
                    chain.proceed()
                }
                AI_CHAT_TYPE_ANSWER -> if (shouldBlockAIChatAnswer(logger, bean)) null else chain.proceed()
                else -> chain.proceed()
            }
        }
    }

    private fun maybeForwardOutboundMessage(logger: ModuleLogger, classLoader: ClassLoader, message: Any?): Boolean {
        val targets = protocolTargets
        val extracted = BreenoDirectiveAdapter.extractTextRequest(classLoader, targets, message) ?: return false
        val prompt = resolveCustomModelPrompt(extracted.text) ?: return false
        if (prompt.isBlank()) return false
        val enriched = extracted.copy(
            history = BreenoHistoryAdapter.currentBreenoHistory(classLoader, targets, extracted.roomId, extracted.recordId, extracted.text),
        )
        return BreenoForwardingBridge.startAgentRequest(logger, classLoader, targets, enriched, prompt, logSource = "text")
    }

    private fun handleAIChatQuery(logger: ModuleLogger, classLoader: ClassLoader, bean: Any?) {
        if (bean == null) return
        val targets = protocolTargets
        val text = BreenoHistoryAdapter.invokeString(bean, "getContent")?.trim().orEmpty()
        val roomId = BreenoHistoryAdapter.invokeString(bean, "getRoomId").orEmpty()
            .ifBlank { BreenoHistoryAdapter.currentRoomId(classLoader, targets) }
        val recordId = BreenoHistoryAdapter.invokeString(bean, "getRecordId").orEmpty()
        val clientResult = HookSupport.invokeNoArgs(bean, "getClientResult")
        if (BreenoRequestImages.isMultiImageClientResult(clientResult)) {
            BreenoDirectiveAdapter.cachePendingClientImages(logger, recordId, roomId, BreenoRequestImages.captureClientResult(clientResult))
            return
        }
        if (text.isBlank()) return
        val prompt = resolveCustomModelPrompt(text)
        if (prompt.isNullOrBlank()) {
            if (roomId.isNotBlank()) BreenoHookTrackers.claimedAgentRooms.remove(roomId)
            return
        }
        val stableRecordId = recordId.ifBlank { BreenoHookTrackers.newCompactId() }
        val pendingImages = BreenoHookTrackers.pendingClientImageCache.consume(listOf(recordId, roomId))
        val request = BreenoTextRequest(
            runId = BreenoHookTrackers.newCompactId(),
            text = text,
            imageSnapshot = if (pendingImages.isEmpty) BreenoHookTrackers.cdmImageCache.consume(listOf(recordId, roomId)) else pendingImages,
            recordId = stableRecordId,
            originalRecordId = stableRecordId,
            sessionId = "",
            roomId = roomId,
            history = BreenoHistoryAdapter.currentBreenoHistory(classLoader, targets, roomId, stableRecordId, text),
            thinkingEnabledOverride = BreenoHistoryAdapter.currentBreenoThinkingEnabledOverride(classLoader, targets),
            queryPayload = BreenoHistoryAdapter.invokeString(bean, "getPayload"),
            queryClientResult = BreenoHistoryAdapter.serializeForBreenoHistory(targets, clientResult),
        )
        val handled = BreenoForwardingBridge.startAgentRequest(logger, classLoader, targets, request, prompt, logSource = "aichat")
        if (handled && roomId.isNotBlank()) BreenoHookTrackers.rememberClaimedAgentRoom(roomId)
    }

    private fun shouldBlockAIChatAnswer(logger: ModuleLogger, bean: Any?): Boolean {
        val roomId = BreenoHistoryAdapter.invokeString(bean, "getRoomId").orEmpty()
        if (roomId.isBlank() || !BreenoHookTrackers.isClaimedAgentRoom(roomId)) return false
        val content = BreenoHistoryAdapter.invokeString(bean, "getContent").orEmpty()
        if (BreenoHookTrackers.isOwnInjectedAnswer(roomId, content) ||
            BreenoHistoryAdapter.hasClientLocalData(bean, BreenoHookTrackers.INJECTED_MARKER_KEY)
        ) return false
        logger.debug { "Breeno native AIChat answer blocked: contentChars=${content.length}" }
        return true
    }

    private fun resolveCustomModelPrompt(text: String): String? {
        val stripped = when {
            text.startsWith(EXPERIMENTAL_PREFIX) -> text.removePrefix(EXPERIMENTAL_PREFIX).trim()
            text.startsWith(EXPERIMENTAL_ADB_PREFIX) -> text.removePrefix(EXPERIMENTAL_ADB_PREFIX).trim()
            else -> null
        }
        if (stripped != null) return stripped
        if (!Prefs.isEnabled(Prefs.Keys.AGENT_CUSTOM_MODEL)) return null
        if (Prefs.isEnabled(Prefs.Keys.AGENT_REQUIRE_PREFIX)) return null
        return text.trim()
    }
}
