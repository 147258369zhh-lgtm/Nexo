package io.github.mangi.nexo.agent.cli

import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.approval.ApprovalActionScope
import io.github.zhh_lgtm.nexo.approval.PolicyEngine
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeCommand
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeRegistry
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeRequest
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeResponse
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalItem
import io.github.zhh_lgtm.nexo.kernel.api.PolicyDecision
import io.github.zhh_lgtm.nexo.kernel.api.PolicyOrigin
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRisk
import org.json.JSONObject

/**
 * 仅监听 127.0.0.1 的 `nexo` CLI 桥接服务：
 * - Chroot（独立 mount ns）、PRoot、Android Shell 均可无缝复用，不受 Unix socket 挂载/SELinux 限制；
 * - 256-bit 运行时随机 Bearer Token（常量时间校验），并把 `(origin, runId, sessionKey, a2aPeerId, a2aPeerAllowedTools)`
 *   绑定到令牌，防止自动化/A2A/插件子进程提权为 `LOCAL_USER`；
 * - 所有命令执行前强制经过统一 [PolicyEngine] 审批裁决：Allow 执行 / AskUser 持久化入收件箱并返回 42 / Deny 返回 43。
 */
abstract class CliBridgeRuntime protected constructor(
    private val registry: CliBridgeRegistry,
    private val openAiProxyEnabled: Boolean,
    permissionModeProvider: suspend () -> AgentPermissionMode,
    loadProtectedPackages: suspend () -> Set<String>?,
    protectedPackagesUnavailable: PolicyDecision.Deny,
    canonicalDigest: (JSONObject) -> String,
    approvalRecorder: ((CliBridgeRequest, PolicyDecision.AskUser) -> String)?,
    approvalTtlMs: Long,
) : AutoCloseable {
    protected open fun toolsAllowed(tools: Set<String>): Boolean = true
    protected abstract val proxy: NexoCliOpenAiProxy
    protected abstract fun learnedPreference(scope: ApprovalActionScope): Boolean
    protected abstract suspend fun persistApproval(item: PendingApprovalItem)
    protected abstract suspend fun resolveLiveA2aGrant(runId: String?, toolName: String): Boolean?

    private val sessions = CliTokenSessions(::resolveLiveA2aGrant)
    private val approvals = CliApprovalPolicy(
        sessions, permissionModeProvider, loadProtectedPackages, protectedPackagesUnavailable,
        canonicalDigest, ::learnedPreference, approvalRecorder, approvalTtlMs, ::persistApproval, ::toolsAllowed,
    )
    private val listener = CliLoopbackServer(::handleClient)
    val defaultToken: String get() = sessions.defaultToken
    val isRunning: Boolean get() = listener.isRunning
    val port: Int get() = listener.port
    val baseUrl: String? get() = listener.baseUrl

    fun start(): String = listener.start()

    fun issueScopedToken(
        origin: PolicyOrigin,
        runId: String? = null,
        sessionKey: String? = null,
        a2aPeerId: String? = null,
        a2aPeerAllowedTools: Set<String>? = null,
        boundary: CliRunBoundary? = null,
    ): String {
        val token = sessions.issueScopedToken(origin, runId, sessionKey, a2aPeerId, a2aPeerAllowedTools, boundary)
        try {
            boundary?.onFinish?.invoke { revokeToken(token) }
        } catch (error: Throwable) {
            revokeToken(token)
            throw error
        }
        return token
    }

    fun revokeToken(token: String) = sessions.revokeToken(token)

    fun envForShell(
        origin: PolicyOrigin = PolicyOrigin.LOCAL_USER,
        runId: String? = null,
        sessionKey: String? = null,
        a2aPeerId: String? = null,
        a2aPeerAllowedTools: Set<String>? = null,
        includeOpenAiEnv: Boolean = openAiProxyEnabled,
        boundary: CliRunBoundary? = null,
    ): Map<String, String> {
        val url = start()
        val token = if (
            origin == PolicyOrigin.LOCAL_USER &&
            runId == null &&
            sessionKey == null &&
            a2aPeerId == null &&
            a2aPeerAllowedTools == null && boundary == null
        ) {
            defaultToken
        } else {
            issueScopedToken(
                origin = origin,
                runId = runId,
                sessionKey = sessionKey,
                a2aPeerId = a2aPeerId,
                a2aPeerAllowedTools = a2aPeerAllowedTools, boundary = boundary,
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

    override fun close() {
        sessions.revokeAllScoped()
        listener.close()
    }

    private suspend fun handleClient(parsed: CliHttpRequestReader.Request): OpenAiProxyReply {
        val binding = sessions.authenticate(parsed.headers["authorization"])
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
            args = mapOf("body_digest" to java.security.MessageDigest.getInstance("SHA-256")
                .digest(rawBody.toByteArray()).joinToString("") { "%02x".format(it) }),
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
        return approvals.authorize(binding, syntheticReq, cmdMeta, proxy = true) {
            val timeoutMs = CliProtocol.resolveCommandTimeoutMs(
                namespace = namespace,
                action = action,
                requestedTimeoutSec = headers["x-nexo-timeout-sec"]?.toIntOrNull(),
            )
            CliProtocol.proxy(proxy, kind, rawBody, timeoutMs)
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
            ?: return CliProtocol.error(404, "UNKNOWN_ACTION", "Unsupported CLI action", CliBridgeResponse.EXIT_NOT_FOUND)

        return approvals.authorize(binding, request, commandMeta, proxy = false) {
            val response = CliProtocol.execute(handler, request, timeoutMs)
            if (response.ok) sessions.recordSuccess(binding, request, commandMeta)
            CliProtocol.result(response)
        }
    }

    private companion object {
        const val DEFAULT_DEV_HOST: String = "127.0.0.1"
        const val DEFAULT_DEV_PORT_RANGE: String = "18000-18999"
    }
}
