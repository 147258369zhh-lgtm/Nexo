package io.github.mangi.nexo.agent.cli

import android.content.Context
import io.github.mangi.nexo.agent.approval.ActionScope
import io.github.mangi.nexo.agent.approval.ApprovalLearningStore
import io.github.mangi.nexo.agent.approval.PendingApprovalInboxRepository
import io.github.mangi.nexo.agent.approval.PendingApprovalNotifier
import io.github.mangi.nexo.agent.approval.RunSessionApprovalGrants
import io.github.mangi.nexo.agent.capability.A2AToolCallIdentity
import io.github.mangi.nexo.agent.permission.AgentPermissionPolicy
import io.github.mangi.nexo.fork.a2a.A2AAccessRuntimeGuard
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
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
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
    private val learnedPreferenceResolver: ((ActionScope) -> Boolean)? = null,
) : AutoCloseable {

    private val running = AtomicBoolean(false)
    private val startLock = Any()
    private val random = SecureRandom()
    private val tokenBindings = ConcurrentHashMap<String, CliTokenBinding>()
    private val privateDataTaintedTokens = ConcurrentHashMap.newKeySet<String>()
    private val privateDataTaintedRuns = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var serverScope: CoroutineScope? = null
    @Volatile private var appContext: Context? = null
    private val defaultOpenAiProxy: NexoCliOpenAiProxy by lazy {
        NexoCliOpenAiProxy.default { appContext }
    }

    val defaultToken: String = generateToken().also { token ->
        tokenBindings[token] = CliTokenBinding(token = token, origin = PolicyOrigin.LOCAL_USER)
    }

    val isRunning: Boolean
        get() = running.get() && serverSocket?.isClosed == false

    val port: Int
        get() = serverSocket?.localPort ?: -1

    val baseUrl: String?
        get() = port.takeIf { it > 0 }?.let { "http://127.0.0.1:$it" }

    internal fun attachContext(context: Context) {
        appContext = context.applicationContext ?: context
    }

    fun start(): String {
        synchronized(startLock) {
            baseUrl?.takeIf { isRunning }?.let { return it }
            val socket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            serverSocket = socket
            serverScope = scope
            running.set(true)
            scope.launch { acceptLoop(socket, scope) }
            return "http://127.0.0.1:${socket.localPort}"
        }
    }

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

    override fun close() {
        synchronized(startLock) {
            running.set(false)
            runCatching { serverSocket?.close() }
            serverSocket = null
            runCatching { serverScope?.cancel() }
            serverScope = null
        }
    }

    private fun acceptLoop(socket: ServerSocket, scope: CoroutineScope) {
        while (running.get() && !socket.isClosed) {
            val client = try {
                socket.accept()
            } catch (_: IOException) {
                break
            }
            scope.launch {
                try {
                    handleClient(client)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    runCatching { client.close() }
                }
            }
        }
    }

    private suspend fun handleClient(client: Socket) {
        client.use { socket ->
            socket.soTimeout = SOCKET_TIMEOUT_MS
            val input = BufferedInputStream(socket.getInputStream())
            val parsed = parseHttpRequest(input) ?: run {
                writeJsonResponse(socket, 400, CliBridgeResponse.EXIT_ERROR, errorJson("BAD_REQUEST", "Malformed HTTP request", CliBridgeResponse.EXIT_ERROR))
                return
            }
            val authToken = extractBearerToken(parsed.headers["authorization"])
            val binding = verifyTokenConstantTime(authToken)
            if (binding == null) {
                writeJsonResponse(
                    socket,
                    401,
                    CliBridgeResponse.EXIT_UNAUTHORIZED,
                    errorJson("UNAUTHORIZED", "Missing or invalid NEXO_CLI_TOKEN", CliBridgeResponse.EXIT_UNAUTHORIZED),
                )
                return
            }

            when {
                parsed.method == "GET" && parsed.path == "/v1/commands" -> {
                    val commands = JSONArray().apply {
                        registry.listCommands().forEach { cmd ->
                            put(
                                JSONObject()
                                    .put("namespace", cmd.namespace)
                                    .put("action", cmd.action)
                                    .put("summary", cmd.summary)
                                    .put("effect_class", cmd.effectClass.name),
                            )
                        }
                    }
                    val body = JSONObject().put("ok", true).put("exit_code", 0).put("commands", commands).toString()
                    writeJsonResponse(socket, 200, CliBridgeResponse.EXIT_OK, body)
                }

                parsed.method == "POST" && parsed.path == "/v1/invoke" -> {
                    handleInvoke(socket, binding, parsed.headers, parsed.body)
                }

                openAiProxyEnabled && parsed.method == "GET" && parsed.path == "/v1/models" -> {
                    handleOpenAiEndpoint(socket, binding, parsed.headers, "models", "")
                }

                openAiProxyEnabled && parsed.method == "POST" && parsed.path == "/v1/chat/completions" -> {
                    handleOpenAiEndpoint(socket, binding, parsed.headers, "chat", parsed.body)
                }

                openAiProxyEnabled && parsed.method == "POST" && parsed.path == "/v1/embeddings" -> {
                    handleOpenAiEndpoint(socket, binding, parsed.headers, "embeddings", parsed.body)
                }

                else -> {
                    writeJsonResponse(
                        socket,
                        404,
                        CliBridgeResponse.EXIT_NOT_FOUND,
                        errorJson("NOT_FOUND", "Unknown endpoint ${parsed.method} ${parsed.path}", CliBridgeResponse.EXIT_NOT_FOUND),
                    )
                }
            }
        }
    }

    private suspend fun handleOpenAiEndpoint(
        socket: Socket,
        binding: CliTokenBinding,
        headers: Map<String, String>,
        kind: String,
        rawBody: String,
    ) {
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
        val protectedPackages = protectedPackagesProvider()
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
        when (effectiveDecision) {
            is PolicyDecision.Allow -> {
                val timeoutMs = resolveCommandTimeoutMs(
                    namespace = namespace,
                    action = action,
                    requestedTimeoutSec = headers["x-nexo-timeout-sec"]?.toIntOrNull(),
                )
                socket.soTimeout = timeoutMs
                val proxy = openAiProxy ?: defaultOpenAiProxy
                val reply = try {
                    withTimeout(timeoutMs.toLong()) {
                        when (kind) {
                            "models" -> proxy.handleModels()
                            "embeddings" -> proxy.handleEmbeddings(rawBody)
                            else -> proxy.handleChatCompletions(rawBody)
                        }
                    }
                } catch (_: TimeoutCancellationException) {
                    NexoCliOpenAiProxy.openAiError(
                        504,
                        "timeout_error",
                        "request_timeout",
                        "OpenAI proxy request timed out after ${timeoutMs / 1000}s",
                    )
                }
                writeHttpResponse(socket, reply.statusCode, reply.exitCode, reply.contentType, reply.body)
            }

            is PolicyDecision.AskUser -> {
                val approvalId = recordPendingApproval(binding, syntheticReq, cmdMeta, policyRequest, effectiveDecision, argsDigest)
                val reply = NexoCliOpenAiProxy.openAiError(202, "approval_required", "WAITING_FOR_APPROVAL", "${effectiveDecision.reason} (approval_id=$approvalId)", exitCode = CliBridgeResponse.EXIT_APPROVAL_REQUIRED)
                writeHttpResponse(socket, reply.statusCode, reply.exitCode, reply.contentType, reply.body)
            }
            is PolicyDecision.Deny -> {
                val reply = NexoCliOpenAiProxy.openAiError(403, "policy_denied", effectiveDecision.reasonCode.ifBlank { "POLICY_DENIED" }, effectiveDecision.message, exitCode = CliBridgeResponse.EXIT_POLICY_DENIED)
                writeHttpResponse(socket, reply.statusCode, reply.exitCode, reply.contentType, reply.body)
            }
        }
    }

    private suspend fun handleInvoke(
        socket: Socket,
        binding: CliTokenBinding,
        headers: Map<String, String>,
        rawBody: String,
    ) {
        val json = runCatching { JSONObject(rawBody) }.getOrNull() ?: run {
            writeJsonResponse(socket, 400, CliBridgeResponse.EXIT_ERROR, errorJson("INVALID_JSON", "Request body must be valid JSON", CliBridgeResponse.EXIT_ERROR))
            return
        }
        val namespace = json.optString("namespace").trim().lowercase()
        val action = json.optString("action").trim().lowercase()
        val request = runCatching {
            CliBridgeRequest(
                namespace = namespace,
                action = action,
                args = json.optJSONObject("args")?.toStringMap().orEmpty(),
                positional = json.optJSONArray("positional")?.toStringList().orEmpty(),
                origin = binding.origin,
                runId = binding.runId,
                sessionKey = binding.sessionKey,
                jsonOutput = json.optBoolean("json_output", true),
            )
        }.getOrElse { failure ->
            writeJsonResponse(
                socket,
                400,
                CliBridgeResponse.EXIT_ERROR,
                errorJson("INVALID_REQUEST", failure.message ?: "Invalid CLI bridge request", CliBridgeResponse.EXIT_ERROR),
            )
            return
        }

        val handler = registry.resolve(request.namespace)
        if (handler == null) {
            writeJsonResponse(
                socket,
                404,
                CliBridgeResponse.EXIT_NOT_FOUND,
                errorJson("NAMESPACE_NOT_FOUND", "No CLI bridge handler registered for '${request.namespace}'", CliBridgeResponse.EXIT_NOT_FOUND),
            )
            return
        }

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
        val protectedPackages = protectedPackagesProvider()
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

        when (decision) {
            is PolicyDecision.Allow -> {
                val requestedTimeoutSec = json.optInt("timeout_sec", -1).takeIf { it > 0 }
                    ?: request.args["timeout"]?.toIntOrNull()?.takeIf { it > 0 }
                    ?: headers["x-nexo-timeout-sec"]?.toIntOrNull()?.takeIf { it > 0 }
                val effectiveTimeoutMs = resolveCommandTimeoutMs(request.namespace, request.action, requestedTimeoutSec)
                socket.soTimeout = effectiveTimeoutMs
                val response = try {
                    withTimeout(effectiveTimeoutMs.toLong()) {
                        handler.handle(request)
                    }
                } catch (cancelled: TimeoutCancellationException) {
                    CliBridgeResponse.error(
                        "COMMAND_TIMEOUT",
                        "CLI command '${request.fullCommandName}' timed out after ${effectiveTimeoutMs / 1000}s",
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (err: Throwable) {
                    CliBridgeResponse.error("HANDLER_FAILED", err.message ?: err.javaClass.simpleName)
                }
                if (response.ok && isPrivateReadCommand(request, commandMeta)) {
                    privateDataTaintedTokens.add(binding.token)
                    binding.runId?.takeIf(String::isNotBlank)?.let(privateDataTaintedRuns::add)
                }
                val httpStatus = when {
                    response.ok -> 200
                    response.errorCode == "COMMAND_TIMEOUT" -> 504
                    response.exitCode == CliBridgeResponse.EXIT_APPROVAL_REQUIRED -> 202
                    response.exitCode == CliBridgeResponse.EXIT_POLICY_DENIED -> 403
                    response.exitCode == CliBridgeResponse.EXIT_NOT_FOUND -> 404
                    else -> 400
                }
                val envelope = JSONObject()
                    .put("ok", response.ok)
                    .put("exit_code", response.exitCode)
                    .put("data", parseJsonValue(response.payloadJson))
                response.errorCode?.let { envelope.put("error_code", it) }
                if (response.message.isNotBlank()) envelope.put("message", response.message)
                response.approvalId?.let { envelope.put("approval_id", it) }
                writeJsonResponse(socket, httpStatus, response.exitCode, envelope.toString())
            }

            is PolicyDecision.AskUser -> {
                val approvalId = recordPendingApproval(binding, request, commandMeta, policyRequest, decision, argsDigest)
                val payload = JSONObject().put("ok", false).put("status", "waiting_for_approval")
                    .put("exit_code", CliBridgeResponse.EXIT_APPROVAL_REQUIRED).put("error_code", "WAITING_FOR_APPROVAL")
                    .put("approval_id", approvalId).put("reason_code", decision.reasonCode)
                    .put("red_line", decision.redLine?.wireValue ?: JSONObject.NULL)
                    .put("title", decision.title).put("message", decision.reason)
                writeJsonResponse(socket, 202, CliBridgeResponse.EXIT_APPROVAL_REQUIRED, payload.toString())
            }
            is PolicyDecision.Deny -> {
                val payload = JSONObject().put("ok", false).put("exit_code", CliBridgeResponse.EXIT_POLICY_DENIED)
                    .put("code", "POLICY_DENIED").put("error_code", decision.reasonCode.ifBlank { "POLICY_DENIED" })
                    .put("message", decision.message)
                writeJsonResponse(socket, 403, CliBridgeResponse.EXIT_POLICY_DENIED, payload.toString())
            }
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
    ): ActionScope? {
        if (decision.redLine != null) return null
        return ActionScope(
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
        actionScope: ActionScope?,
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
                    runCatching { ApprovalLearningStore(ctx).matching(actionScope)?.isCandidate == true }.getOrDefault(false)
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
        val ctx = appContext ?: return approvalId
        runCatching {
            PendingApprovalInboxRepository(ctx).enqueue(item)
            PendingApprovalNotifier.notifyPending(ctx, item)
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
        return runCatching { A2AAccessRuntimeGuard.resolveGrant(ctx, runId, toolName).allowed }.getOrNull()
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

    private data class ParsedHttpRequest(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        val body: String,
    )

    private fun parseHttpRequest(input: BufferedInputStream): ParsedHttpRequest? {
        val headerBytes = ByteArrayOutputStream()
        var matched = 0
        while (headerBytes.size() < MAX_HEADER_BYTES) {
            val b = input.read()
            if (b < 0) return null
            headerBytes.write(b)
            matched = when {
                (matched == 0 || matched == 2) && b == '\r'.code -> matched + 1
                (matched == 1 || matched == 3) && b == '\n'.code -> matched + 1
                else -> if (b == '\r'.code) 1 else 0
            }
            if (matched == 4) break
        }
        if (matched != 4) return null
        val headerLines = headerBytes.toString(Charsets.UTF_8.name()).split("\r\n")
        val requestLine = headerLines.firstOrNull()?.split(' ') ?: return null
        if (requestLine.size < 2) return null
        val method = requestLine[0].uppercase()
        val path = requestLine[1].substringBefore('?')
        val headers = linkedMapOf<String, String>()
        headerLines.drop(1).forEach { line ->
            val colon = line.indexOf(':')
            if (colon > 0) {
                headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
            }
        }
        val isChunked = headers["transfer-encoding"]
            ?.split(',')
            ?.any { it.trim().equals("chunked", ignoreCase = true) } == true
        val bodyText = if (isChunked) {
            val decoded = readChunkedBody(input, MAX_BODY_BYTES) ?: return null
            String(decoded, Charsets.UTF_8)
        } else {
            val contentLength = headers["content-length"]?.toIntOrNull()?.coerceIn(0, MAX_BODY_BYTES) ?: 0
            val bodyBytes = ByteArray(contentLength)
            var readTotal = 0
            while (readTotal < contentLength) {
                val n = input.read(bodyBytes, readTotal, contentLength - readTotal)
                if (n < 0) break
                readTotal += n
            }
            String(bodyBytes, 0, readTotal, Charsets.UTF_8)
        }
        return ParsedHttpRequest(method, path, headers, bodyText)
    }

    private fun readChunkedBody(input: BufferedInputStream, maxBytes: Int): ByteArray? {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (true) {
            val sizeLine = readAsciiLine(input) ?: return null
            val sizeHex = sizeLine.substringBefore(';').trim()
            if (sizeHex.isEmpty()) return null
            val chunkSize = sizeHex.toIntOrNull(16) ?: return null
            if (chunkSize < 0 || out.size() + chunkSize > maxBytes) return null
            if (chunkSize == 0) {
                // Consume optional trailer headers until the terminating blank line.
                while (true) {
                    val trailer = readAsciiLine(input) ?: break
                    if (trailer.isEmpty()) break
                }
                break
            }
            var remaining = chunkSize
            while (remaining > 0) {
                val n = input.read(buf, 0, minOf(buf.size, remaining))
                if (n < 0) return null
                out.write(buf, 0, n)
                remaining -= n
            }
            // Consume CRLF (or LF) terminating the chunk payload.
            val crOrLf = input.read()
            if (crOrLf == '\r'.code) {
                if (input.read() != '\n'.code) return null
            } else if (crOrLf != '\n'.code) {
                return null
            }
        }
        return out.toByteArray()
    }

    private fun readAsciiLine(input: BufferedInputStream, maxLen: Int = 2048): String? {
        val line = ByteArrayOutputStream()
        while (line.size() < maxLen) {
            val b = input.read()
            if (b < 0) return if (line.size() == 0) null else line.toString(Charsets.US_ASCII.name())
            if (b == '\n'.code) {
                val raw = line.toByteArray()
                val end = if (raw.isNotEmpty() && raw.last() == '\r'.code.toByte()) raw.size - 1 else raw.size
                return String(raw, 0, end, Charsets.US_ASCII)
            }
            line.write(b)
        }
        return null
    }

    private fun extractBearerToken(header: String?): String? {
        if (header.isNullOrBlank()) return null
        if (!header.startsWith("Bearer ", ignoreCase = true)) return null
        return header.substring(7).trim().takeIf(String::isNotEmpty)
    }

    private fun writeJsonResponse(socket: Socket, statusCode: Int, exitCode: Int, jsonBody: String) {
        writeHttpResponse(socket, statusCode, exitCode, "application/json; charset=utf-8", jsonBody)
    }

    private fun writeHttpResponse(
        socket: Socket,
        statusCode: Int,
        exitCode: Int,
        contentType: String,
        body: String,
    ) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val reason = when (statusCode) {
            200 -> "OK"
            202 -> "Accepted"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            403 -> "Forbidden"
            404 -> "Not Found"
            500 -> "Internal Server Error"
            502 -> "Bad Gateway"
            504 -> "Gateway Timeout"
            else -> "Error"
        }
        val header = buildString {
            append("HTTP/1.1 ").append(statusCode).append(' ').append(reason).append("\r\n")
            append("Content-Type: ").append(contentType).append("\r\n")
            append("Content-Length: ").append(bytes.size).append("\r\n")
            append("X-Nexo-Exit-Code: ").append(exitCode).append("\r\n")
            append("Connection: close\r\n\r\n")
        }
        val out = socket.getOutputStream()
        out.write(header.toByteArray(Charsets.US_ASCII))
        out.write(bytes)
        out.flush()
    }

    private fun errorJson(code: String, message: String, exitCode: Int): String =
        JSONObject()
            .put("ok", false)
            .put("exit_code", exitCode)
            .put("error_code", code)
            .put("message", message)
            .toString()

    private fun parseJsonValue(raw: String): Any {
        val trimmed = raw.trim()
        return runCatching {
            when {
                trimmed.startsWith("{") -> JSONObject(trimmed)
                trimmed.startsWith("[") -> JSONArray(trimmed)
                else -> JSONObject().put("raw", trimmed)
            }
        }.getOrElse { JSONObject().put("raw", trimmed) }
    }

    private fun JSONObject.toStringMap(): Map<String, String> = buildMap {
        val it = keys()
        while (it.hasNext()) {
            val k = it.next()
            put(k, optString(k))
        }
    }

    private fun JSONArray.toStringList(): List<String> = buildList {
        for (i in 0 until length()) {
            add(optString(i))
        }
    }

    companion object {
        internal const val DEFAULT_DEV_HOST: String = "127.0.0.1"
        internal const val DEFAULT_DEV_PORT_RANGE: String = "18000-18999"
        private const val SOCKET_TIMEOUT_MS: Int = 15_000
        internal const val DEFAULT_FAST_TIMEOUT_MS: Int = 30_000
        internal const val DEFAULT_IO_TIMEOUT_MS: Int = 180_000
        internal const val DEFAULT_AI_TIMEOUT_MS: Int = 300_000
        internal const val MIN_TIMEOUT_SEC: Int = 1
        internal const val MAX_TIMEOUT_SEC: Int = 600
        private const val MAX_HEADER_BYTES: Int = 16 * 1024
        private const val MAX_BODY_BYTES: Int = 2 * 1024 * 1024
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
        ): Int {
            if (requestedTimeoutSec != null && requestedTimeoutSec > 0) {
                return requestedTimeoutSec.coerceIn(MIN_TIMEOUT_SEC, MAX_TIMEOUT_SEC) * 1_000
            }
            return when (namespace.trim().lowercase()) {
                "llm", "speech", "vision" -> DEFAULT_AI_TIMEOUT_MS
                "embed", "bus", "mcp", "browser", "plugin", "web", "mail", "drive", "automation" -> DEFAULT_IO_TIMEOUT_MS
                else -> DEFAULT_FAST_TIMEOUT_MS
            }
        }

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
