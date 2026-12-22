package io.github.mangi.nexo.ui.screens.control

import androidx.compose.runtime.*
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.mangi.nexo.agent.control.NexoAppControlConfirmation
import io.github.mangi.nexo.agent.control.NexoAppControlConfirmationRequest

private val INTERNAL_DEBUG_PARAM_KEYS: Set<String> = setOf(
    "host_id",
    "approval_mode",
    "run_id",
    "expires_at",
    "effect",
    "tool",
    "parameters",
    "call_id",
    "arguments_digest",
    "scope_key",
    "request_id",
    "session_id",
    "trace_id",
    "timestamp",
    "created_at",
    "updated_at",
    "origin",
    "risk",
    "reason_code",
)

private val PREFERRED_TARGET_KEYS: List<String> = listOf(
    "path",
    "rootDisplayName",
    "url",
    "uri",
    "command",
    "package",
    "app",
    "target",
    "name",
)

private val UUID_REGEX = Regex("""^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$""")
private val EPOCH_MILLIS_REGEX = Regex("""^\d{13}$""")

internal fun canPresentApproval(
    owner: String?, runId: String, selected: String?, home: Boolean, foreground: Boolean,
): Boolean = foreground && if (owner == null) runId.isBlank() else home && owner == selected

@Composable
internal fun NexoAppControlConfirmationHost(isHome: Boolean, selectedChatId: String?) {
    val state by androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    val foreground = state == androidx.lifecycle.Lifecycle.State.RESUMED
    val inbox = io.github.mangi.nexo.application.approval.PendingApprovalInboxService
    val scope by inbox.sheetConversationId.collectAsStateWithLifecycle()
    if (foreground && (scope == null || (isHome && scope == selectedChatId))) {
        key(scope) { PendingApprovalInboxSheet() }
    }
    val pending by NexoAppControlConfirmation.pending.collectAsStateWithLifecycle()
    val request = pending ?: return
    val owner = request.conversationId
    if (!canPresentApproval(owner, request.runId, selectedChatId, isHome, foreground)) {
        if (request.runId.isNotBlank()) LaunchedEffect(request.id) {
            NexoAppControlConfirmation.deferToInbox(request.id)
        }
        return
    }
    key(owner, request.id) {
        val content = remember(request) { buildConfirmationSummary(request) }
        val redLine = request.redLine
        val highRisk = request.parameters.any { it.first == "effect" && it.second in setOf("HIGH_RISK", "DESTRUCTIVE") }
        io.github.zhh_lgtm.nexo.ui.chat.LiveApprovalDialog(
            title = request.title,
            warning = redLine?.let { "红线 · ${it.displayLabel}" } ?: "高风险操作".takeIf { highRisk },
            redLine = redLine != null,
            details = listOf("发起方" to content.who, "操作说明" to content.what, "目标对象" to content.target) + content.extraDetails,
            onDismiss = { NexoAppControlConfirmation.dismiss(request.id) },
            approve = { NexoAppControlConfirmation.approve(request.id) },
            approveRun = if (!request.allowForThisRunOption || redLine != null) null
                else ({ NexoAppControlConfirmation.approveForRun(request.id) }),
            later = if (request.runId.isBlank()) null else ({ NexoAppControlConfirmation.deferToInbox(request.id) }),
            deny = { NexoAppControlConfirmation.reject(request.id) },
        )
    }
}

private data class ConfirmationCardContent(
    val who: String,
    val what: String,
    val target: String,
    val extraDetails: List<Pair<String, String>>,
)

private fun buildConfirmationSummary(request: NexoAppControlConfirmationRequest): ConfirmationCardContent {
    val cleanParams = request.parameters
        .filter { (key, value) -> isUserFacingParameter(key, value) }
    val preferredTarget = PREFERRED_TARGET_KEYS.firstNotNullOfOrNull { key ->
        cleanParams.firstOrNull { it.first == key }?.second
    }
    val rawTarget = request.target.removePrefix("runtime_tool:").trim()
    val resolvedTarget = when {
        preferredTarget != null && (rawTarget.isBlank() || rawTarget == request.capabilityId || !rawTarget.any { it.code > 127 }) ->
            preferredTarget
        rawTarget.isNotBlank() -> rawTarget
        preferredTarget != null -> preferredTarget
        else -> request.title
    }
    val operationText = listOf(request.what.trim(), request.reason.trim())
        .filter { it.isNotEmpty() && !isDebugNoiseValue(it) }
        .distinct()
        .joinToString(" · ")
        .ifBlank { request.title }

    val extraDetails = cleanParams
        .filterNot { (_, value) -> value == resolvedTarget }
        .take(3)
        .map { (key, value) -> key.confirmationFieldLabel() to value }

    return ConfirmationCardContent(
        who = request.who.trim().ifBlank { "本地对话任务" },
        what = operationText,
        target = resolvedTarget,
        extraDetails = extraDetails,
    )
}

private fun isUserFacingParameter(key: String, rawValue: String): Boolean {
    val normalizedKey = key.trim().lowercase()
    if (normalizedKey.isEmpty() || normalizedKey in INTERNAL_DEBUG_PARAM_KEYS) return false
    if (normalizedKey.endsWith("_id") || normalizedKey.endsWith("_ms") || normalizedKey.endsWith("_at")) return false
    val value = rawValue.trim()
    if (value.isEmpty() || isDebugNoiseValue(value)) return false
    return true
}

private fun isDebugNoiseValue(value: String): Boolean {
    if (value.startsWith("{") || value.startsWith("[")) return true
    if (UUID_REGEX.matches(value)) return true
    if (EPOCH_MILLIS_REGEX.matches(value)) return true
    return false
}

private fun String.confirmationFieldLabel(): String = when (this) {
    "command" -> "命令"
    "path" -> "文件路径"
    "url" -> "网址"
    "uri" -> "目标地址"
    "package", "app" -> "应用"
    "action" -> "动作"
    "target" -> "目标"
    "environment" -> "环境"
    "identity" -> "执行身份"
    "amount" -> "金额"
    "currency" -> "币种"
    "enabled" -> "状态"
    "providerId" -> "提供商"
    "modelId" -> "模型"
    "name" -> "名称"
    "rootDisplayName" -> "文件夹"
    "source" -> "来源"
    else -> this
}
