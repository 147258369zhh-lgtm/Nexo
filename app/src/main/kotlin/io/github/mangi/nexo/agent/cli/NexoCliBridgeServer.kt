package io.github.mangi.nexo.agent.cli

import android.content.Context
import io.github.zhh_lgtm.nexo.approval.ApprovalActionScope
import io.github.mangi.nexo.agent.approval.ApprovalLearningStore
import io.github.mangi.nexo.agent.approval.PendingApprovalInboxRepository
import io.github.mangi.nexo.agent.approval.PendingApprovalNotifier
import io.github.zhh_lgtm.nexo.approval.RunSessionApprovalGrants
import io.github.mangi.nexo.agent.capability.A2AToolCallIdentity
import io.github.mangi.nexo.agent.permission.AgentPermissionPolicy
import io.github.mangi.nexo.fork.a2a.A2AAccessRuntimeGuard
import io.github.mangi.nexo.fork.a2a.A2ADatabase
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.approval.PolicyEngine
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeCommand
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeRequest
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeResponse
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeRegistry
import io.github.zhh_lgtm.nexo.kernel.api.DataSensitivity
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.HardRedLine
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalItem
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalStatus
import io.github.zhh_lgtm.nexo.kernel.api.PolicyDecision
import io.github.zhh_lgtm.nexo.kernel.api.PolicyOrigin
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRequest
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRisk
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONArray
import org.json.JSONObject

internal data class CliTokenBinding(
    val token: String,
    val origin: PolicyOrigin,
    val runId: String? = null,
    val sessionKey: String? = null,
    val a2aPeerId: String? = null,
    val a2aPeerAllowedTools: Set<String>? = null,
)

/**
 * 仅监听 127.0.0.1 的 `nexo` CLI 桥接服务：
 * - Chroot（独立 mount ns）、PRoot、Android Shell 均可无缝复用，不受 Unix socket 挂载/SELinux 限制；
 * - 256-bit 运行时随机 Bearer Token（常量时间校验），并把 `(origin, runId, sessionKey, a2aPeerId, a2aPeerAllowedTools)`
 *   绑定到令牌，防止自动化/A2A/插件子进程提权为 `LOCAL_USER`；
 * - 所有命令执行前强制经过统一 [PolicyEngine] 审批裁决：Allow 执行 / AskUser 持久化入收件箱并返回 42 / Deny 返回 43。
 */
internal class NexoCliBridgeServer(
    private val registry: CliBridgeRegistry = NexoCliBridgeRegistryImpl.shared,
    private val permissionModeProvider: suspend () -> AgentPermissionMode = { AgentPermissionPolicy.effectiveMode() },
    private val approvalRecorder: ((CliBridgeRequest, PolicyDecision.AskUser) -> String)? = null,
    private val protectedPackagesProvider: suspend () -> Set<String> = { AgentPermissionPolicy.protectedPackages() },
    private val pendingApprovalPersister: (suspend (PendingApprovalItem) -> Unit)? = null,
    private val a2aGrantResolver: (suspend (runId: String, toolName: String) -> Boolean)? = null,
    private val openAiProxy: NexoCliOpenAiProxy? = null,
    private val openAiProxyEnabled: Boolean = true,
    private val learnedPreferenceResolver: ((ApprovalActionScope) -> Boolean)? = null,
) : AutoCloseable {

    private val listener = CliLoopbackServer(::handleClient)
    private val random = SecureRandom()
    private val tokenBindings = ConcurrentHashMap<String, CliTokenBinding>()
    private val privateDataTaintedTokens = ConcurrentHashMap.newKeySet<String>()
    private val privateDataTaintedRuns = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var appContext: Context? = null
    private val defaultOpenAiProxy: NexoCliOpenAiProxy by lazy {
        NexoCliOpenAiProxy.default { appContext }
    }

    val defaultToken: String = generateToken().also { token ->
        tokenBindings[token] = CliTokenBinding(token = token, origin = PolicyOrigin.LOCAL_USER)
    }

    val isRunning: Boolean get() = listener.isRunning
    val port: Int get() = listener.port
    val baseUrl: String? get() = listener.baseUrl

    internal fun attachContext(context: Context) {
        appContext = context.applicationContext ?: context
    }

    fun start(): String = listener.start()

    fun issueScopedToken(
        origin: PolicyOrigin,
        runId: String? = null,
        sessionKey: String? = null,
        a2aPeerId: String? = null,
        a2aPeerAllowedTools: Set<String>? = null,
    ): String {
        val token = generateToken()
        tokenBindings[token] = CliTokenBinding(
            token = token,
            origin = origin,
            runId = runId,
            sessionKey = sessionKey,
            a2aPeerId = a2aPeerId,
            a2aPeerAllowedTools = a2aPeerAllowedTools,
        )
        return token
    }

    fun revokeToken(token: String) {
        if (token != defaultToken) {
            tokenBindings.remove(token)
        }
        privateDataTaintedTokens.remove(token)
    }

    fun envForShell(
        origin: PolicyOrigin = PolicyOrigin.LOCAL_USER,
        runId: String? = null,
        sessionKey: String? = null,
        a2aPeerId: String? = null,
        a2aPeerAllowedTools: Set<String>? = null,
        includeOpenAiEnv: Boolean = openAiProxyEnabled,
    ): Map<String, String> {
        val url = start()
        val token = if (
            origin == PolicyOrigin.LOCAL_USER &&
            runId == null &&
            sessionKey == null &&
            a2aPeerId == null &&
            a2aPeerAllowedTools == null
        ) {
            defaultToken
        } else {
            issueScopedToken(
                origin = origin,
                runId = runId,
                sessionKey = sessionKey,
                a2aPeerId = a2aPeerId,
                a2aPeerAllowedTools = a2aPeerAllowedTools,
            )
        }
        return buildMap {
            put("NEXO_CLI_URL", url)
            put("NEXO_CLI_TOKEN", token)
            put("NEXO_DEV_HOST", DEFAULT_DEV_HOST)
            put("NEXO_DEV_PORT_RANGE", DEFAULT_DEV_PORT_RANGE)
            if (includeOpenAiEnv) {
                put("NEXO_OPENAI_BASE_URL", "$url/v1")
                put("NEXO_OPENAI_API_KEY", token)
            }
            if (!runId.isNullOrBlank()) put("NEXO_RUN_ID", runId)
        }
    }

    override fun close() = listener.close()

    private suspend fun handleClient(parsed: CliHttpRequestReader.Request): OpenAiProxyReply {
        val binding = verifyTokenConstantTime(extractBearerToken(parsed.headers["authorization"]))
            ?: return CliProtocol.error(
                401, "UNAUTHORIZED", "Missing or invalid NEXO_CLI_TOKEN", CliBridgeResponse.EXIT_UNAUTHORIZED,
            )
        return when {
            parsed.method == "GET" && parsed.path == "/v1/commands" -> CliProtocol.commands(registry)
            parsed.method == "POST" && parsed.path == "/v1/invoke" -> CliProtocol.invoke(
                parsed.body, parsed.headers, binding.origin, binding.runId, binding.sessionKey,
            ) { request, timeout -> handleInvoke(binding, request, timeout) }
            openAiProxyEnabled && parsed.method == "GET" && parsed.path == "/v1/models" ->
                handleOpenAiEndpoint(binding, parsed.headers, "models", "")
            openAiProxyEnabled && parsed.method == "POST" && parsed.path == "/v1/chat/completions" ->
                handleOpenAiEndpoint(binding, parsed.headers, "chat", parsed.body)
            openAiProxyEnabled && parsed.method == "POST" && parsed.path == "/v1/embeddings" ->
                handleOpenAiEndpoint(binding, parsed.headers, "embeddings", parsed.body)
            else -> CliProtocol.error(
                404, "NOT_FOUND", "Unknown endpoint ${parsed.method} ${parsed.path}", CliBridgeResponse.EXIT_NOT_FOUND,
            )
        }
    }

    private suspend fun handleOpenAiEndpoint(
        binding: CliTokenBinding,
        headers: Map<String, String>,
        kind: String,
        rawBody: String,
    ): OpenAiProxyReply {
        val (namespace, action, summary) = when (kind) {
            "models" -> Triple("llm", "models", "List available Nexo models via localhost OpenAI proxy")
            "embeddings" -> Triple("embed", "text", "Compute embeddings via localhost OpenAI proxy")
            else -> Triple("llm", "complete", "Complete chat via localhost OpenAI proxy")
        }
        val syntheticReq = CliBridgeRequest(
            namespace = namespace,
            action = action,
            origin = binding.origin,
            runId = binding.runId,
            sessionKey = binding.sessionKey,
        )
        val cmdMeta = CliBridgeCommand(
            namespace = namespace,
            action = action,
            summary = summary,
            effectClass = EffectClass.READ,
            policyRisk = PolicyRisk.READ_ONLY,
        )
        val activeMode = permissionModeProvider()
        val protectedPackages = AgentPermissionPolicy.loadProtectedPackages(protectedPackagesProvider)
        if (protectedPackages == null) {
            val denied = AgentPermissionPolicy.protectedPackagesUnavailable
            return NexoCliOpenAiProxy.openAiError(403, "policy_denied", denied.reasonCode,
                denied.message, exitCode = CliBridgeResponse.EXIT_POLICY_DENIED)
        }
        val policyRequest = buildPolicyRequest(binding, syntheticReq, cmdMeta, protectedPackages)
        val rawDecision = PolicyEngine.evaluate(policyRequest, activeMode)
        val effectiveRunId = resolveEffectiveRunId(binding, syntheticReq)
        val argsDigest = computeArgsDigest(syntheticReq)
        val effectiveDecision = if (rawDecision is PolicyDecision.AskUser) {
            val scope = buildActionScope(binding, syntheticReq, cmdMeta, policyRequest, rawDecision, argsDigest)
            if (isPreApproved(activeMode, effectiveRunId, policyRequest.actionName, argsDigest, scope, rawDecision)) {
                PolicyDecision.Allow(reasonCode = "CLI_APPROVAL_GRANT", auditTag = "cli_pre_approved")
            } else {
                rawDecision
            }
        } else {
            rawDecision
        }
        return when (effectiveDecision) {
            is PolicyDecision.Allow -> {
                val timeoutMs = resolveCommandTimeoutMs(
                    namespace = namespace,
                    action = action,
                    requestedTimeoutSec = headers["x-nexo-timeout-sec"]?.toIntOrNull(),
                )
                CliProtocol.proxy(openAiProxy ?: defaultOpenAiProxy, kind, rawBody, timeoutMs)
            }

            is PolicyDecision.AskUser -> {
                val approvalId = recordPendingApproval(binding, syntheticReq, cmdMeta, policyRequest, effectiveDecision, argsDigest)
                NexoCliOpenAiProxy.openAiError(202, "approval_required", "WAITING_FOR_APPROVAL", "${effectiveDecision.reason} (approval_id=$approvalId)", exitCode = CliBridgeResponse.EXIT_APPROVAL_REQUIRED)
            }
            is PolicyDecision.Deny -> {
                NexoCliOpenAiProxy.openAiError(403, "policy_denied", effectiveDecision.reasonCode.ifBlank { "POLICY_DENIED" }, effectiveDecision.message, exitCode = CliBridgeResponse.EXIT_POLICY_DENIED)
            }
        }
    }

    private suspend fun handleInvoke(
        binding: CliTokenBinding,
        request: CliBridgeRequest,
        timeoutMs: Int,
    ): OpenAiProxyReply {
        val handler = registry.resolve(request.namespace) ?: return CliProtocol.error(
            404, "NAMESPACE_NOT_FOUND", "No CLI bridge handler registered for '${request.namespace}'",
            CliBridgeResponse.EXIT_NOT_FOUND,
        )
        val commandMeta = handler.commands().firstOrNull { it.action == request.action }
            ?: CliBridgeCommand(
                namespace = request.namespace,
                action = request.action,
                summary = "Execute ${request.fullCommandName}",
                effectClass = EffectClass.HIGH_RISK,
                policyRisk = PolicyRisk.HIGH_RISK_IRREVERSIBLE,
                dataSensitivity = DataSensitivity.NORMAL,
            )

        val activeMode = permissionModeProvider()
        val protectedPackages = AgentPermissionPolicy.loadProtectedPackages(protectedPackagesProvider)
        if (protectedPackages == null) {
            val denied = AgentPermissionPolicy.protectedPackagesUnavailable
            return CliProtocol.error(403, denied.reasonCode, denied.message, CliBridgeResponse.EXIT_POLICY_DENIED)
        }
        val policyRequest = buildPolicyRequest(binding, request, commandMeta, protectedPackages)
        val rawDecision = PolicyEngine.evaluate(policyRequest, activeMode)
        val effectiveRunId = resolveEffectiveRunId(binding, request)
        val argsDigest = computeArgsDigest(request)
        val decision = if (rawDecision is PolicyDecision.AskUser) {
            val scope = buildActionScope(binding, request, commandMeta, policyRequest, rawDecision, argsDigest)
            if (isPreApproved(activeMode, effectiveRunId, policyRequest.actionName, argsDigest, scope, rawDecision)) {
                PolicyDecision.Allow(reasonCode = "CLI_APPROVAL_GRANT", auditTag = "cli_pre_approved")
            } else {
                rawDecision
            }
        } else {
            rawDecision
        }

        return when (decision) {
            is PolicyDecision.Allow -> {
                val response = CliProtocol.execute(handler, request, timeoutMs)
                if (response.ok && isPrivateReadCommand(request, commandMeta)) {
                    privateDataTaintedTokens.add(binding.token)
                    binding.runId?.takeIf(String::isNotBlank)?.let(privateDataTaintedRuns::add)
                }
                CliProtocol.result(response)
            }
            is PolicyDecision.AskUser -> {
                val id = recordPendingApproval(binding, request, commandMeta, policyRequest, decision, argsDigest)
                CliProtocol.approval(decision, id)
            }
            is PolicyDecision.Deny -> CliProtocol.denied(decision)
        }
    }

    private fun resolveEffectiveRunId(binding: CliTokenBinding, request: CliBridgeRequest): String =
        request.runId?.takeIf(String::isNotBlank)
            ?: binding.runId?.takeIf(String::isNotBlank)
            ?: request.sessionKey?.takeIf(String::isNotBlank)
            ?: binding.sessionKey?.takeIf(String::isNotBlank)
            ?: "cli-session:${shortTokenDigest(binding.token)}"

    private fun shortTokenDigest(token: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(token.toByteArray(Charsets.UTF_8))
            .take(8)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun computeArgsDigest(request: CliBridgeRequest): String =
        A2AToolCallIdentity.canonicalArgumentsDigest(
            JSONObject(request.args).put("_positional", JSONArray(request.positional)),
        )

    private fun buildActionScope(
        binding: CliTokenBinding,
        request: CliBridgeRequest,
        command: CliBridgeCommand,
        policyRequest: PolicyRequest,
        decision: PolicyDecision.AskUser,
        argsDigest: String,
    ): ApprovalActionScope? {
        if (decision.redLine != null) return null
        return ApprovalActionScope(
            tool = policyRequest.actionName,
            hostIdentity = "nexo-cli",
            schemaDigest = "${request.namespace}:${request.action}:${command.effectClass.name}",
            effect = command.effectClass,
            project = binding.sessionKey?.takeIf(String::isNotBlank) ?: "nexo-cli:${request.origin.wireValue}",
            argumentsDigest = argsDigest,
            learnable = decision.learnable,
            targetLabel = decision.target.take(120),
        )
    }

    private fun isPreApproved(
        activeMode: AgentPermissionMode,
        effectiveRunId: String,
        actionName: String,
        argsDigest: String,
        actionScope: ApprovalActionScope?,
        decision: PolicyDecision.AskUser,
    ): Boolean {
        if (decision.redLine == null && RunSessionApprovalGrants.isGrantedForRun(effectiveRunId, actionName, actionScope?.key)) {
            return true
        }
        if (RunSessionApprovalGrants.consumeOnce(effectiveRunId, actionName, argsDigest)) {
            return true
        }
        if (activeMode == AgentPermissionMode.SMART_APPROVAL &&
            decision.redLine == null &&
            decision.learnable &&
            actionScope != null
        ) {
            val learned = learnedPreferenceResolver?.invoke(actionScope)
                ?: appContext?.let { ctx ->
                    cliResult { ApprovalLearningStore(ctx).matching(actionScope)?.isCandidate == true }.getOrDefault(false)
                }
                ?: false
            if (learned) return true
        }
        return false
    }

    private suspend fun recordPendingApproval(
        binding: CliTokenBinding,
        request: CliBridgeRequest,
        command: CliBridgeCommand,
        policyRequest: PolicyRequest,
        decision: PolicyDecision.AskUser,
        argsDigest: String = computeArgsDigest(request),
    ): String {
        approvalRecorder?.let { return it(request, decision) }
        val approvalId = "cli-apr-${UUID.randomUUID()}"
        val now = System.currentTimeMillis()
        val effectiveRunId = resolveEffectiveRunId(binding, request)
        val actionScope = buildActionScope(binding, request, command, policyRequest, decision, argsDigest)
        val item = PendingApprovalItem(
            approvalId = approvalId,
            runId = effectiveRunId,
            toolName = policyRequest.actionName,
            origin = request.origin,
            risk = command.policyRisk,
            status = PendingApprovalStatus.PENDING,
            title = decision.title,
            who = decision.who,
            what = decision.what,
            target = decision.target,
            reason = decision.reason,
            redLine = decision.redLine,
            allowForThisRunOption = decision.allowForThisRunOption,
            learnable = decision.learnable,
            reasonCode = decision.reasonCode,
            scopeKey = actionScope?.key,
            argumentsDigest = argsDigest,
            learningScopeJson = if (decision.learnable) actionScope?.json()?.toString() else null,
            createdAtMs = now,
            expiresAtMs = now + PendingApprovalInboxRepository.DEFAULT_TTL_MS,
        )
        pendingApprovalPersister?.let { persister ->
            persister(item)
            return approvalId
        }
        val ctx = checkNotNull(appContext) { "CLI approval inbox unavailable" }
        PendingApprovalInboxRepository(ctx).enqueue(item)
        // A notification failure cannot invalidate an already persisted approval.
        cliResult { PendingApprovalNotifier.notifyPending(ctx, item) }.onFailure {
            io.github.mangi.nexo.core.AndroidAgentLogger.warn("CLI approval notification failed: ${it.javaClass.simpleName}")
        }
        return approvalId
    }

    private suspend fun isA2aPeerAllowed(
        binding: CliTokenBinding,
        request: CliBridgeRequest,
        command: CliBridgeCommand,
    ): Boolean {
        if (request.origin != PolicyOrigin.A2A_REMOTE) return true
        if (command.effectClass == EffectClass.HIGH_RISK || command.effectClass == EffectClass.DESTRUCTIVE) {
            return false
        }
        val candidates = requiredA2aToolNames(request.namespace, request.action)
        val allowlist = binding.a2aPeerAllowedTools
        if (allowlist != null) {
            val matched = candidates.firstOrNull { it in allowlist } ?: return false
            val liveCheck = resolveLiveA2aGrant(binding.runId, matched)
            return liveCheck ?: true
        }
        val runId = binding.runId?.takeIf(String::isNotBlank) ?: return false
        for (candidate in candidates) {
            if (resolveLiveA2aGrant(runId, candidate) == true) return true
        }
        return false
    }

    private suspend fun resolveLiveA2aGrant(runId: String?, toolName: String): Boolean? {
        if (runId.isNullOrBlank()) return null
        a2aGrantResolver?.let { return it(runId, toolName) }
        val ctx = appContext ?: return null
        return A2AAccessRuntimeGuard.resolveGrant(ctx, A2ADatabase.get(ctx).dao(), runId, toolName).allowed
    }

    private suspend fun buildPolicyRequest(
        binding: CliTokenBinding,
        request: CliBridgeRequest,
        command: CliBridgeCommand,
        protectedPackages: Set<String>,
    ): PolicyRequest {
        val target = request.args["url"]
            ?: request.args["target"]
            ?: request.args["path"]
            ?: request.positional.firstOrNull().orEmpty()
        val isTainted = binding.token in privateDataTaintedTokens ||
            (binding.runId != null && binding.runId in privateDataTaintedRuns)
        val baseSensitivity = request.args["sensitivity"]
            ?.let(DataSensitivity::fromWireValue)
            ?: command.dataSensitivity
        val effectiveSensitivity = if (
            isTainted &&
            (command.effectClass == EffectClass.EXTERNAL_SIDE_EFFECT || command.policyRisk == PolicyRisk.EXTERNAL_EGRESS)
        ) {
            DataSensitivity.PRIVATE_READ_ONLY
        } else {
            baseSensitivity
        }
        val calledBusTool = if (request.namespace in setOf("bus", "mcp") && request.action == "call") {
            (request.args["tool"] ?: request.positional.getOrNull(1)).orEmpty().trim().lowercase()
        } else ""
        val explicitRedLine = if (calledBusTool in SOCIAL_SEND_BUS_TOOLS) {
            HardRedLine.UNSOLICITED_SOCIAL_MESSAGE
        } else {
            null
        }
        val peerAllowed = isA2aPeerAllowed(binding, request, command)
        return PolicyRequest(
            origin = request.origin,
            actionName = "nexo_cli.${request.namespace}.${request.action}",
            risk = command.policyRisk,
            effectClass = command.effectClass,
            dataSensitivity = effectiveSensitivity,
            runId = request.runId,
            actorLabel = binding.a2aPeerId?.takeIf(String::isNotBlank)?.let {
                "nexo CLI (${request.origin.wireValue}:$it)"
            } ?: "nexo CLI (${request.origin.wireValue})",
            target = target,
            summary = command.summary,
            argumentsSummary = request.args.entries.joinToString(",") { "${it.key}=${it.value.take(64)}" },
            targetPackage = request.args["package"]
                ?: request.args["packageName"]
                ?: request.args["package_name"]
                ?: if (request.namespace == "app" && request.action == "launch") request.positional.firstOrNull() else null,
            urlOrRecipient = request.args["url"]
                ?: request.args["uri"]
                ?: request.args["recipient"]
                ?: if (request.namespace == "intent" && request.action == "open") request.positional.firstOrNull() else null,
            protectedPackages = protectedPackages,
            a2aPeerAllowed = peerAllowed,
            a2aPeerId = binding.a2aPeerId,
            isUserSelectedLlmProvider = request.namespace in setOf("llm", "embed", "vision") && request.action in setOf("complete", "models", "text", "compute", "ocr", "ask"),
            explicitRedLine = explicitRedLine,
            extraTags = setOf("nexo_cli", request.namespace),
        )
    }

    private fun isPrivateReadCommand(request: CliBridgeRequest, command: CliBridgeCommand): Boolean {
        if (command.dataSensitivity == DataSensitivity.PRIVATE_READ_ONLY) return true
        if (request.namespace == "bus" && request.action == "call") {
            val tool = (request.args["tool"] ?: request.positional.getOrNull(1)).orEmpty().trim().lowercase()
            if (tool == "mail_check_inbox") return true
        }
        return false
    }

    private fun verifyTokenConstantTime(candidate: String?): CliTokenBinding? {
        if (candidate.isNullOrBlank()) return null
        val candidateBytes = candidate.toByteArray(Charsets.UTF_8)
        var matched: CliTokenBinding? = null
        tokenBindings.values.forEach { binding ->
            val expectedBytes = binding.token.toByteArray(Charsets.UTF_8)
            if (MessageDigest.isEqual(expectedBytes, candidateBytes)) {
                matched = binding
            }
        }
        return matched
    }

    private fun generateToken(): String {
        val bytes = ByteArray(32)
        random.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    private fun extractBearerToken(header: String?): String? {
        if (header.isNullOrBlank()) return null
        if (!header.startsWith("Bearer ", ignoreCase = true)) return null
        return header.substring(7).trim().takeIf(String::isNotEmpty)
    }

    companion object {
        internal const val DEFAULT_DEV_HOST: String = "127.0.0.1"
        internal const val DEFAULT_DEV_PORT_RANGE: String = "18000-18999"
        private val SOCIAL_SEND_BUS_TOOLS = setOf(
            "mail_send", "send_mail", "send_email", "send_message", "send_sms",
            "send_wechat", "send_qq", "send_telegram", "send_discord", "send_slack",
            "post_social", "publish_post", "reply_message", "post_comment",
        )

        val shared: NexoCliBridgeServer by lazy { NexoCliBridgeServer() }

        internal fun resolveCommandTimeoutMs(
            namespace: String,
            action: String,
            requestedTimeoutSec: Int? = null,
        ): Int = CliProtocol.resolveCommandTimeoutMs(namespace, action, requestedTimeoutSec)

        internal fun requiredA2aToolNames(namespace: String, action: String): Set<String> {
            val ns = namespace.trim().lowercase()
            val act = action.trim().lowercase()
            val fullCli = "nexo_cli.$ns.$act"
            val mapped = when (ns) {
                "memory" -> setOf("memory_get", "memory_search")
                "browser" -> setOf("browser_use")
                "artifact" -> setOf("read_file", "list_directory")
                "capabilities" -> setOf("get_current_context", "device_status")
                "plugin" -> setOf("plugin")
                "notify" -> setOf("notify")
                "llm" -> setOf("llm", "llm_complete")
                "embed" -> setOf("embed", "local_embed")
                "speech" -> setOf("speech", "voice_synthesize", "speech_asr")
                "vision" -> setOf("vision", "vision_ocr", "vision_ask")
                "bus" -> setOf("bus", "connector_call")
                "mcp" -> setOf("mcp", "mcp_call")
                "device" -> setOf("device_status", "network_info")
                "clipboard" -> setOf("clipboard", "clipboard_get", "clipboard_set")
                "share" -> setOf("deliver_file", "share")
                "schedule" -> setOf("schedule_list", "list_schedules")
                "app" -> setOf("launch_app", "search_apps")
                "intent" -> setOf("open_uri")
                "web" -> setOf("web_search", "fetch_url")
                "note" -> setOf("search_notes", "read_note", "create_note")
                "calendar" -> setOf("list_calendars", "search_calendar", "read_calendar_event", "create_calendar_event")
                "knowledge" -> setOf("knowledge_search", "knowledge_read_section", "knowledge_table_query")
                "control" -> setOf("nexo_control")
                "workflow" -> setOf("plan_manage", "goal_manage", "notepad_manage")
                "automation" -> setOf("automation_manage")
                "personal" -> setOf("search_notification_history", "app_usage_summary", "search_contacts", "search_messages")
                "mail" -> setOf("mail_list_accounts", "mail_check_inbox")
                "drive" -> setOf("drive_status", "drive_list_folder")
                else -> setOf(ns, "${ns}_$act")
            }
            return mapped + fullCli
        }

        fun ensureStartedForContext(context: Context): NexoCliBridgeServer {
            val app = context.applicationContext ?: context
            shared.attachContext(app)
            NexoCliBuiltInHandlers.registerDefaults(app, NexoCliBridgeRegistryImpl.shared)
            shared.start()
            return shared
        }

        fun envForCurrentProcess(
            context: Context? = null,
            origin: PolicyOrigin = PolicyOrigin.PLUGIN_RUNTIME,
            runId: String? = null,
            sessionKey: String? = null,
        ): Map<String, String> {
            val ctx = context?.applicationContext ?: shared.appContext
            val server = if (ctx != null) ensureStartedForContext(ctx) else shared.also { it.start() }
            return server.envForShell(origin = origin, runId = runId, sessionKey = sessionKey)
        }
    }
}
