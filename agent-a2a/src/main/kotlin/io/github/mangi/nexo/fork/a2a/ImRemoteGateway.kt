package io.github.mangi.nexo.fork.a2a

import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.approval.HardRedLineDetector
import io.github.zhh_lgtm.nexo.approval.PolicyEngine
import io.github.zhh_lgtm.nexo.kernel.api.ApprovalGrantScope
import io.github.zhh_lgtm.nexo.kernel.api.DataSensitivity
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.HardRedLine
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalItem
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalStatus
import io.github.zhh_lgtm.nexo.kernel.api.PolicyDecision
import io.github.zhh_lgtm.nexo.kernel.api.PolicyOrigin
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRequest
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRisk
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

data class ImWorkspaceArtifactSummary(
    val name: String,
    val relativePath: String,
    val sizeBytes: Long,
    val mimeType: String = "application/octet-stream",
    val sha256: String? = null,
)

data class RemoteTaskDispatchRequest(
    val taskId: String,
    val channel: ImGatewayChannel,
    val senderId: String,
    val chatId: String,
    val messageId: String,
    val prompt: String,
    val origin: PolicyOrigin = PolicyOrigin.A2A_REMOTE,
    val effectivePermissionMode: AgentPermissionMode = AgentPermissionMode.SMART_APPROVAL,
    val inheritsFullAccess: Boolean = false,
) {
    init {
        require(taskId.isNotBlank()) { "taskId must not be blank" }
        require(prompt.isNotBlank()) { "prompt must not be blank" }
        require(origin == PolicyOrigin.A2A_REMOTE) { "Remote IM tasks must use PolicyOrigin.A2A_REMOTE" }
        require(!inheritsFullAccess && effectivePermissionMode != AgentPermissionMode.FULL_ACCESS) {
            "Remote IM Gateway tasks must NEVER inherit FULL_ACCESS"
        }
    }
}

data class RemoteTaskDispatchResult(
    val ok: Boolean,
    val taskId: String,
    val statusSummary: String,
    val outputText: String = "",
    val pendingApprovalId: String? = null,
    val pendingApprovalRedLine: HardRedLine? = null,
    val artifacts: List<ImWorkspaceArtifactSummary> = emptyList(),
)

fun interface RemoteTaskDispatcher {
    suspend fun dispatch(request: RemoteTaskDispatchRequest): RemoteTaskDispatchResult
}

data class ImRuntimeStatusSnapshot(
    val healthy: Boolean = true,
    val activeTaskCount: Int = 0,
    val pendingApprovalCount: Int = 0,
    val pendingApprovalLines: List<String> = emptyList(),
    val summary: String = "在线",
)

sealed interface ImApprovalResolution {
    data class Resolved(val approvalId: String, val approved: Boolean, val grantScope: ApprovalGrantScope?, val summary: String) : ImApprovalResolution
    data class RejectedHardRedLine(val approvalId: String, val redLine: HardRedLine, val message: String = ImRemoteGateway.HARD_RED_LINE_LOCAL_ONLY_MESSAGE) : ImApprovalResolution
    data class NotFound(val approvalId: String) : ImApprovalResolution
    data class Forbidden(val reason: String) : ImApprovalResolution
    data class AlreadySettled(val approvalId: String, val status: PendingApprovalStatus) : ImApprovalResolution
}

interface ImPendingApprovalBridge {
    suspend fun findApproval(approvalId: String): PendingApprovalItem?
    suspend fun isBoundToSession(item: PendingApprovalItem, channel: ImGatewayChannel, senderId: String, chatId: String): Boolean
    suspend fun resolveNonRedLine(approvalId: String, approved: Boolean, channel: ImGatewayChannel, senderId: String, note: String): ImApprovalResolution
    suspend fun runtimeStatus(channel: ImGatewayChannel, senderId: String, chatId: String): ImRuntimeStatusSnapshot
}

/** Pure-Kotlin in-memory approval bridge tracking explicit IM session ownership per approval item. */
class InMemoryImPendingApprovalBridge(
    private val clockMs: () -> Long = System::currentTimeMillis,
) : ImPendingApprovalBridge {
    private val items = ConcurrentHashMap<String, PendingApprovalItem>()
    private val sessionBindings = ConcurrentHashMap<String, String>()
    @Volatile var activeTaskCount: Int = 0

    fun register(item: PendingApprovalItem, channel: ImGatewayChannel, senderId: String, chatId: String) {
        items[item.approvalId] = item
        sessionBindings[item.approvalId] = sessionKey(channel, senderId, chatId)
    }

    fun get(approvalId: String): PendingApprovalItem? = items[approvalId]
    override suspend fun findApproval(approvalId: String): PendingApprovalItem? = items[approvalId]

    override suspend fun isBoundToSession(item: PendingApprovalItem, channel: ImGatewayChannel, senderId: String, chatId: String): Boolean =
        sessionBindings[item.approvalId] == sessionKey(channel, senderId, chatId)

    override suspend fun resolveNonRedLine(
        approvalId: String,
        approved: Boolean,
        channel: ImGatewayChannel,
        senderId: String,
        note: String,
    ): ImApprovalResolution {
        val current = items[approvalId] ?: return ImApprovalResolution.NotFound(approvalId)
        val now = clockMs()
        if (current.isExpiredAt(now)) {
            items[approvalId] = current.copy(status = PendingApprovalStatus.EXPIRED, decidedAtMs = now)
            return ImApprovalResolution.AlreadySettled(approvalId, PendingApprovalStatus.EXPIRED)
        }
        if (current.status != PendingApprovalStatus.PENDING) {
            return ImApprovalResolution.AlreadySettled(approvalId, current.status)
        }
        ImRemoteGateway.detectHardRedLine(current)?.let {
            return ImApprovalResolution.RejectedHardRedLine(approvalId, it)
        }
        val nextStatus = if (approved) PendingApprovalStatus.APPROVED_ONCE else PendingApprovalStatus.REJECTED
        val grantScope = if (approved) ApprovalGrantScope.ONCE else null
        items[approvalId] = current.copy(status = nextStatus, decidedAtMs = now, grantScope = grantScope, resolutionNote = note.take(240))
        return ImApprovalResolution.Resolved(
            approvalId = approvalId,
            approved = approved,
            grantScope = grantScope,
            summary = if (approved) "已远程单次批准 $approvalId" else "已远程拒绝 $approvalId",
        )
    }

    override suspend fun runtimeStatus(channel: ImGatewayChannel, senderId: String, chatId: String): ImRuntimeStatusSnapshot {
        val key = sessionKey(channel, senderId, chatId)
        val now = clockMs()
        val pending = items.values.filter {
            sessionBindings[it.approvalId] == key && it.status == PendingApprovalStatus.PENDING && !it.isExpiredAt(now)
        }
        val lines = pending.take(5).map { item ->
            val rl = ImRemoteGateway.detectHardRedLine(item)
            val tag = if (rl != null) "[仅本机:${rl.displayLabel}]" else "[/approve ${item.approvalId}]"
            "- ${item.approvalId} ${item.toolName} $tag"
        }
        return ImRuntimeStatusSnapshot(true, activeTaskCount, pending.size, lines, "运行正常")
    }

    private fun sessionKey(channel: ImGatewayChannel, senderId: String, chatId: String): String =
        "${channel.wireValue}|${senderId.trim()}|${chatId.trim()}"
}

sealed interface ImGatewayCommand {
    data object Status : ImGatewayCommand
    data class Approve(val approvalId: String) : ImGatewayCommand
    data class Deny(val approvalId: String) : ImGatewayCommand
    data class RunTask(val prompt: String) : ImGatewayCommand
    data class Invalid(val usage: String) : ImGatewayCommand
}

data class ImGatewayHandleResult(
    val httpStatus: Int,
    val accepted: Boolean,
    val errorCode: String? = null,
    val replyText: String = "",
    val outboundPayload: ImOutboundPayload? = null,
    val challengeJson: String? = null,
    val command: ImGatewayCommand? = null,
    val taskResult: RemoteTaskDispatchResult? = null,
    val approvalResolution: ImApprovalResolution? = null,
)

/**
 * Remote IM Control Gateway for Feishu, Telegram, and Generic Signed Webhook.
 *
 * Option B invariants:
 * - Signature / secret verification + ±300s replay dedup + fail-closed per-channel sender allowlist.
 * - Remote commands always dispatch with [PolicyOrigin.A2A_REMOTE] and NEVER inherit `FULL_ACCESS`.
 * - Non-red-line session approvals may be resolved once via signed `/approve <id>` / `/deny <id>`.
 * - ALL 4 Hard Red Lines (RL1/RL2/RL3/RL4) strictly refuse remote resolution (`高危红线操作仅支持本机确认`).
 */
class ImRemoteGateway(
    private val configProvider: ImGatewayConfigProvider,
    private val taskDispatcher: RemoteTaskDispatcher,
    private val approvalBridge: ImPendingApprovalBridge,
    private val hostPermissionModeProvider: () -> AgentPermissionMode = { AgentPermissionMode.SMART_APPROVAL },
    private val adapters: Map<ImGatewayChannel, ImChannelAdapter> = defaultAdapters(),
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val taskIdGenerator: () -> String = { "im-${UUID.randomUUID().toString().take(12)}" },
) {
    suspend fun handleInbound(channel: ImGatewayChannel, request: ImInboundHttpRequest): ImGatewayHandleResult {
        val config = configProvider.snapshot()
        if (!config.enabled) {
            return ImGatewayHandleResult(403, false, CODE_GATEWAY_DISABLED, "远程 IM 网关未开启")
        }
        if (!config.isChannelEnabled(channel)) {
            return ImGatewayHandleResult(403, false, CODE_CHANNEL_DISABLED, "渠道未启用：${channel.labelZh}")
        }
        val adapter = adapters[channel]
            ?: return ImGatewayHandleResult(400, false, CODE_UNSUPPORTED_CHANNEL, "不支持的渠道")
        val parsed = adapter.parseAndVerify(request, configProvider.loadVerificationSecret(channel), clockMs() / 1_000L)
        return when (parsed) {
            is ImAdapterParseResult.Challenge -> ImGatewayHandleResult(200, true, challengeJson = parsed.responseJson)
            is ImAdapterParseResult.Ignored -> ImGatewayHandleResult(200, true)
            is ImAdapterParseResult.Rejected -> ImGatewayHandleResult(parsed.httpStatus, false, parsed.errorCode, parsed.message)
            is ImAdapterParseResult.Message -> processAuthenticatedMessage(config, adapter, parsed.message)
        }
    }

    private suspend fun processAuthenticatedMessage(
        config: ImGatewayConfigSnapshot,
        adapter: ImChannelAdapter,
        message: ImInboundMessage,
    ): ImGatewayHandleResult {
        val replay = configProvider.checkAndRecordReplay(message.channel, message.timestampSeconds, message.nonce)
        if (replay is ImReplayCheckResult.Rejected) {
            return ImGatewayHandleResult(401, false, replay.code, replay.message)
        }
        if (!config.isSenderAllowed(message.channel, message.senderId, message.chatId)) {
            return ImGatewayHandleResult(403, false, CODE_SENDER_NOT_ALLOWED, "未在白名单内的发送者无权远程控制")
        }
        return when (val command = parseCommand(message.text)) {
            is ImGatewayCommand.Status -> handleStatus(adapter, message, command)
            is ImGatewayCommand.Approve -> handleApprovalDecision(adapter, message, command, approved = true)
            is ImGatewayCommand.Deny -> handleApprovalDecision(adapter, message, command, approved = false)
            is ImGatewayCommand.RunTask -> handleRunTask(adapter, message, command)
            is ImGatewayCommand.Invalid -> ImGatewayHandleResult(
                httpStatus = 200,
                accepted = true,
                replyText = command.usage,
                outboundPayload = adapter.formatReply(message.chatId, message.messageId, command.usage, "Nexo 指令"),
                command = command,
            )
        }
    }

    private suspend fun handleStatus(
        adapter: ImChannelAdapter,
        message: ImInboundMessage,
        command: ImGatewayCommand.Status,
    ): ImGatewayHandleResult {
        val status = approvalBridge.runtimeStatus(message.channel, message.senderId, message.chatId)
        val mode = clampRemotePermissionMode(hostPermissionModeProvider())
        val reply = buildString {
            append("状态：").append(status.summary)
            append(" | 运行任务：").append(status.activeTaskCount)
            append(" | 待审批：").append(status.pendingApprovalCount)
            append(" | 远程模式：").append(mode.wireValue)
            if (status.pendingApprovalLines.isNotEmpty()) append('\n').append(status.pendingApprovalLines.joinToString("\n"))
        }
        return ImGatewayHandleResult(
            httpStatus = 200,
            accepted = true,
            replyText = reply,
            outboundPayload = adapter.formatReply(message.chatId, message.messageId, reply, "Nexo 状态"),
            command = command,
        )
    }

    private suspend fun handleApprovalDecision(
        adapter: ImChannelAdapter,
        message: ImInboundMessage,
        command: ImGatewayCommand,
        approved: Boolean,
    ): ImGatewayHandleResult {
        val approvalId = when (command) {
            is ImGatewayCommand.Approve -> command.approvalId
            is ImGatewayCommand.Deny -> command.approvalId
            else -> ""
        }
        val item = approvalBridge.findApproval(approvalId)
            ?: return respondApproval(adapter, message, command, 404, false, CODE_APPROVAL_NOT_FOUND, "未找到审批单：$approvalId", ImApprovalResolution.NotFound(approvalId))
        if (item.origin != PolicyOrigin.A2A_REMOTE || !approvalBridge.isBoundToSession(item, message.channel, message.senderId, message.chatId)) {
            return respondApproval(adapter, message, command, 403, false, CODE_APPROVAL_SESSION_MISMATCH, "无权操作其他会话的审批单", ImApprovalResolution.Forbidden("approval not bound to session"))
        }
        // Option B Hard Guard: ALL 4 Hard Red Lines remain strictly local-device-only.
        detectHardRedLine(item)?.let { redLine ->
            return respondApproval(
                adapter, message, command, 403, false, CODE_HARD_RED_LINE_LOCAL_ONLY,
                "$HARD_RED_LINE_LOCAL_ONLY_MESSAGE（${redLine.displayLabel}）",
                ImApprovalResolution.RejectedHardRedLine(approvalId, redLine, HARD_RED_LINE_LOCAL_ONLY_MESSAGE),
            )
        }
        val now = clockMs()
        if (item.isExpiredAt(now)) {
            return respondApproval(adapter, message, command, 409, false, CODE_APPROVAL_EXPIRED, "审批单已过期：$approvalId", ImApprovalResolution.AlreadySettled(approvalId, PendingApprovalStatus.EXPIRED))
        }
        if (item.status != PendingApprovalStatus.PENDING) {
            return respondApproval(adapter, message, command, 409, false, CODE_APPROVAL_ALREADY_SETTLED, "审批单已处理（${item.status.wireValue}）", ImApprovalResolution.AlreadySettled(approvalId, item.status))
        }
        val note = "remote_im:${message.channel.wireValue}:${message.senderId}"
        val resolution = approvalBridge.resolveNonRedLine(approvalId, approved, message.channel, message.senderId, note)
        return when (resolution) {
            is ImApprovalResolution.Resolved -> respondApproval(adapter, message, command, 200, true, null, resolution.summary, resolution)
            is ImApprovalResolution.RejectedHardRedLine -> respondApproval(adapter, message, command, 403, false, CODE_HARD_RED_LINE_LOCAL_ONLY, "${resolution.message}（${resolution.redLine.displayLabel}）", resolution)
            is ImApprovalResolution.Forbidden -> respondApproval(adapter, message, command, 403, false, CODE_APPROVAL_SESSION_MISMATCH, resolution.reason, resolution)
            is ImApprovalResolution.NotFound -> respondApproval(adapter, message, command, 404, false, CODE_APPROVAL_NOT_FOUND, "未找到审批单：${resolution.approvalId}", resolution)
            is ImApprovalResolution.AlreadySettled -> respondApproval(adapter, message, command, 409, false, CODE_APPROVAL_ALREADY_SETTLED, "审批单已处理（${resolution.status.wireValue}）", resolution)
        }
    }

    private suspend fun handleRunTask(
        adapter: ImChannelAdapter,
        message: ImInboundMessage,
        command: ImGatewayCommand.RunTask,
    ): ImGatewayHandleResult {
        val dispatchRequest = RemoteTaskDispatchRequest(
            taskId = taskIdGenerator(),
            channel = message.channel,
            senderId = message.senderId,
            chatId = message.chatId,
            messageId = message.messageId,
            prompt = command.prompt,
            origin = PolicyOrigin.A2A_REMOTE,
            effectivePermissionMode = clampRemotePermissionMode(hostPermissionModeProvider()),
            inheritsFullAccess = false,
        )
        val result = taskDispatcher.dispatch(dispatchRequest)
        val reply = formatTaskReply(result)
        return ImGatewayHandleResult(
            httpStatus = 200,
            accepted = true,
            replyText = reply,
            outboundPayload = adapter.formatReply(message.chatId, message.messageId, reply, "任务 ${result.taskId}"),
            command = command,
            taskResult = result,
        )
    }

    private fun respondApproval(
        adapter: ImChannelAdapter,
        message: ImInboundMessage,
        command: ImGatewayCommand,
        httpStatus: Int,
        accepted: Boolean,
        errorCode: String?,
        reply: String,
        resolution: ImApprovalResolution,
    ): ImGatewayHandleResult = ImGatewayHandleResult(
        httpStatus = httpStatus,
        accepted = accepted,
        errorCode = errorCode,
        replyText = reply,
        outboundPayload = adapter.formatReply(message.chatId, message.messageId, reply, "Nexo 审批"),
        command = command,
        approvalResolution = resolution,
    )

    private fun formatTaskReply(result: RemoteTaskDispatchResult): String = buildString {
        append(if (result.ok) "已完成" else "未完成").append(" · ").append(result.statusSummary.trim().take(120))
        if (result.outputText.isNotBlank()) append('\n').append(result.outputText.trim().take(1_600))
        if (result.pendingApprovalId != null) {
            append('\n')
            if (result.pendingApprovalRedLine != null) {
                append("$HARD_RED_LINE_LOCAL_ONLY_MESSAGE（${result.pendingApprovalRedLine.displayLabel}，ID: ${result.pendingApprovalId}）")
            } else {
                append("待审批：${result.pendingApprovalId}（回复 /approve ${result.pendingApprovalId} 或 /deny ${result.pendingApprovalId}）")
            }
        }
        if (result.artifacts.isNotEmpty()) {
            append("\n/workspace 产物（${result.artifacts.size}）：")
            result.artifacts.take(MAX_LISTED_ARTIFACTS).forEach { art ->
                append("\n- ").append(art.name).append(" (").append(formatBytes(art.sizeBytes)).append(") -> ").append(art.relativePath)
            }
        }
    }

    companion object {
        const val HARD_RED_LINE_LOCAL_ONLY_MESSAGE: String = "高危红线操作仅支持本机确认"
        const val CODE_GATEWAY_DISABLED: String = "IM_GATEWAY_DISABLED"
        const val CODE_CHANNEL_DISABLED: String = "IM_CHANNEL_DISABLED"
        const val CODE_UNSUPPORTED_CHANNEL: String = "IM_UNSUPPORTED_CHANNEL"
        const val CODE_SENDER_NOT_ALLOWED: String = "IM_SENDER_NOT_ALLOWED"
        const val CODE_APPROVAL_NOT_FOUND: String = "IM_APPROVAL_NOT_FOUND"
        const val CODE_APPROVAL_SESSION_MISMATCH: String = "IM_APPROVAL_SESSION_MISMATCH"
        const val CODE_HARD_RED_LINE_LOCAL_ONLY: String = "IM_HARD_RED_LINE_LOCAL_ONLY"
        const val CODE_APPROVAL_EXPIRED: String = "IM_APPROVAL_EXPIRED"
        const val CODE_APPROVAL_ALREADY_SETTLED: String = "IM_APPROVAL_ALREADY_SETTLED"
        private const val MAX_PROMPT_CHARS = 4_000
        private const val MAX_LISTED_ARTIFACTS = 8
        private val APPROVAL_ID_PATTERN = Regex("^[A-Za-z0-9._:-]{1,96}$")

        fun defaultAdapters(): Map<ImGatewayChannel, ImChannelAdapter> = mapOf(
            ImGatewayChannel.FEISHU to FeishuImAdapter(),
            ImGatewayChannel.TELEGRAM to TelegramImAdapter(),
            ImGatewayChannel.WEBHOOK to GenericWebhookImAdapter(),
        )

        fun clampRemotePermissionMode(hostMode: AgentPermissionMode): AgentPermissionMode =
            if (hostMode == AgentPermissionMode.FULL_ACCESS) AgentPermissionMode.SMART_APPROVAL else hostMode

        fun evaluateRemotePolicy(
            toolName: String,
            risk: PolicyRisk,
            effectClass: EffectClass,
            hostMode: AgentPermissionMode,
            senderPeerId: String,
            peerAllowed: Boolean = true,
            dataSensitivity: DataSensitivity = DataSensitivity.NORMAL,
            target: String = "",
            argumentsSummary: String = "",
            explicitRedLine: HardRedLine? = null,
        ): PolicyDecision = PolicyEngine.evaluate(
            request = PolicyRequest(
                origin = PolicyOrigin.A2A_REMOTE,
                actionName = toolName,
                risk = risk,
                effectClass = effectClass,
                dataSensitivity = dataSensitivity,
                target = target,
                argumentsSummary = argumentsSummary,
                a2aPeerAllowed = peerAllowed,
                a2aPeerId = senderPeerId,
                explicitRedLine = explicitRedLine,
                learnableScope = false,
            ),
            mode = hostMode,
        )

        fun detectHardRedLine(item: PendingApprovalItem): HardRedLine? {
            item.redLine?.let { return it }
            if (item.reasonCode.startsWith("HARD_RED_LINE_")) {
                HardRedLine.fromWireValue(item.reasonCode.removePrefix("HARD_RED_LINE_"))?.let { return it }
            }
            val inferredSensitivity = if (
                item.risk == PolicyRisk.EXTERNAL_EGRESS &&
                (item.reasonCode.contains("SENSITIVE", ignoreCase = true) || item.reasonCode.contains("EGRESS", ignoreCase = true))
            ) DataSensitivity.PRIVATE_READ_ONLY else DataSensitivity.NORMAL
            val effect = when (item.risk) {
                PolicyRisk.READ_ONLY -> EffectClass.READ
                PolicyRisk.STANDARD_WRITE -> EffectClass.REVERSIBLE_WRITE
                PolicyRisk.HIGH_RISK_IRREVERSIBLE -> EffectClass.DESTRUCTIVE
                PolicyRisk.EXTERNAL_EGRESS -> EffectClass.EXTERNAL_SIDE_EFFECT
            }
            return HardRedLineDetector.detect(
                PolicyRequest(
                    origin = PolicyOrigin.A2A_REMOTE,
                    actionName = item.toolName.ifBlank { "unknown" },
                    risk = item.risk,
                    effectClass = effect,
                    dataSensitivity = inferredSensitivity,
                    target = item.target,
                    summary = item.what,
                    argumentsSummary = item.what,
                    explicitRedLine = item.redLine,
                ),
            )
        }

        fun parseCommand(rawText: String): ImGatewayCommand {
            val trimmed = rawText.trim()
            if (trimmed.isEmpty()) return ImGatewayCommand.Invalid("用法：/status | /run <任务> | /approve <ID> | /deny <ID>")
            if (!trimmed.startsWith("/")) return ImGatewayCommand.RunTask(trimmed.take(MAX_PROMPT_CHARS))
            val parts = trimmed.split(Regex("\\s+"), limit = 2)
            val cmd = parts[0].substringBefore('@').lowercase(Locale.ROOT)
            val arg = parts.getOrNull(1)?.trim().orEmpty()
            return when (cmd) {
                "/status" -> ImGatewayCommand.Status
                "/approve" -> if (APPROVAL_ID_PATTERN.matches(arg)) ImGatewayCommand.Approve(arg) else ImGatewayCommand.Invalid("用法：/approve <审批ID>")
                "/deny" -> if (APPROVAL_ID_PATTERN.matches(arg)) ImGatewayCommand.Deny(arg) else ImGatewayCommand.Invalid("用法：/deny <审批ID>")
                "/run" -> if (arg.isNotEmpty()) ImGatewayCommand.RunTask(arg.take(MAX_PROMPT_CHARS)) else ImGatewayCommand.Invalid("用法：/run <任务描述>")
                else -> ImGatewayCommand.Invalid("未知指令，支持：/status | /run <任务> | /approve <ID> | /deny <ID>")
            }
        }

        private fun formatBytes(bytes: Long): String = when {
            bytes < 1_024L -> "${bytes}B"
            bytes < 1_024L * 1_024L -> "${bytes / 1_024L}KB"
            else -> String.format(Locale.US, "%.1fMB", bytes / (1_024.0 * 1_024.0))
        }
    }
}
