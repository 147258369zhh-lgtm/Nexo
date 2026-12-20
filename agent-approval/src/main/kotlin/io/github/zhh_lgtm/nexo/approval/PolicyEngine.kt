package io.github.zhh_lgtm.nexo.approval

import io.github.zhh_lgtm.nexo.kernel.api.HardRedLine
import io.github.zhh_lgtm.nexo.kernel.api.PolicyDecision
import io.github.zhh_lgtm.nexo.kernel.api.PolicyOrigin
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRequest
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRisk

/**
 * Single deterministic unified PolicyEngine across local runs, nexo_control, plugins, and A2A inbound
 * (pure Kotlin, zero Android imports, zero LLM calls).
 */
object PolicyEngine {

    fun evaluate(request: PolicyRequest, mode: AgentPermissionMode): PolicyDecision {
        // 1. Unbypassable invariants -> Deny
        if (request.isSelfPermissionElevation) {
            return PolicyDecision.Deny(
                reasonCode = "PERMISSION_MODE_LOCAL_USER_ONLY",
                message = "代理不能自行修改或提升权限模式，请用户在应用内权限设置页手动修改。",
                settingsRoute = "settings/permissions",
            )
        }
        if (request.isForbiddenPluginHost) {
            return PolicyDecision.Deny(
                reasonCode = "PLUGIN_FORBIDDEN_HOST",
                message = request.pluginDeniedReason?.takeIf { it.isNotBlank() }
                    ?: "插件无权访问宿主特权能力（root/shell/adb/系统控制）。",
                settingsRoute = request.pluginDeniedSettingsRoute,
            )
        }
        if (request.origin == PolicyOrigin.PLUGIN_RUNTIME && !request.pluginDeniedReason.isNullOrBlank()) {
            return PolicyDecision.Deny(
                reasonCode = "PLUGIN_PERMISSION_DENIED",
                message = request.pluginDeniedReason!!,
                settingsRoute = request.pluginDeniedSettingsRoute,
            )
        }
        if (request.origin == PolicyOrigin.A2A_REMOTE && !request.a2aPeerAllowed) {
            return PolicyDecision.Deny(
                reasonCode = "A2A_PEER_TOOL_NOT_ALLOWED",
                message = "远端 A2A 对等体未被允许调用该工具。",
                settingsRoute = "settings/a2a",
            )
        }

        // 2. Option B 4 Hard Red Lines -> ALWAYS AskUser in EVERY mode (including FULL_ACCESS)
        val redLine = HardRedLineDetector.detect(request)
        if (redLine != null) {
            return PolicyDecision.AskUser(
                reasonCode = "HARD_RED_LINE_${redLine.name}",
                title = "安全红线确认：${redLine.displayLabel}",
                who = actorLabel(request),
                what = whatLabel(request),
                target = targetLabel(request),
                reason = redLineReason(redLine),
                redLine = redLine,
                allowForThisRunOption = false,
                learnable = false,
            )
        }

        if (request.actionName == "project_git" && "project_confirm_once" in request.extraTags) {
            return PolicyDecision.AskUser(
                reasonCode = "PROJECT_CONFIRM_ONCE", title = "确认本次项目操作",
                who = actorLabel(request), what = whatLabel(request), target = targetLabel(request),
                reason = "此操作会访问 GitHub 或覆盖工作副本内容，仅本次有效。",
            )
        }

        // Inbound MCP is a stateless external caller. No previous local consent carries over.
        if (request.origin == PolicyOrigin.MCP_REMOTE) {
            val decision = evaluateManual(request.copy(runSessionGranted = false))
            return if (decision is PolicyDecision.AskUser) decision.copy(
                reasonCode = "MCP_CONFIRM_ONCE", title = "本地 MCP 操作确认",
                reason = "外部应用请求写入，需在本机确认本次操作。",
                allowForThisRunOption = false, learnable = false,
            ) else decision
        }
        // 3. Clamp A2A inbound so remote peers NEVER inherit FULL_ACCESS
        val effectiveMode = if (request.origin == PolicyOrigin.A2A_REMOTE && mode == AgentPermissionMode.FULL_ACCESS) {
            AgentPermissionMode.SMART_APPROVAL
        } else {
            mode
        }
        val remoteRequest = request.origin == PolicyOrigin.A2A_REMOTE
        val effectiveRequest = if (remoteRequest) request.copy(runSessionGranted = false) else request
        val effectiveLearnable = request.learnableScope && !remoteRequest

        // 4. Evaluate by effective mode outside the 4 hard red lines
        return when (effectiveMode) {
            AgentPermissionMode.FULL_ACCESS -> PolicyDecision.Allow(
                reasonCode = "FULL_ACCESS_ALLOWED",
                auditTag = "full_access:${request.origin.wireValue}",
            )

            AgentPermissionMode.SMART_APPROVAL -> evaluateSmart(effectiveRequest, effectiveLearnable)

            AgentPermissionMode.MANUAL_APPROVAL -> {
                val decision = evaluateManual(effectiveRequest)
                if (remoteRequest && decision is PolicyDecision.AskUser) {
                    decision.copy(allowForThisRunOption = false, learnable = false)
                } else decision
            }
        }
    }

    private fun evaluateSmart(request: PolicyRequest, effectiveLearnable: Boolean): PolicyDecision {
        if (request.risk == PolicyRisk.READ_ONLY && !request.isProtectedRoot) {
            return PolicyDecision.Allow(
                reasonCode = "SMART_READ_ONLY",
                auditTag = "smart:read_only:${request.origin.wireValue}",
            )
        }
        if (request.risk == PolicyRisk.STANDARD_WRITE && !request.isProtectedRoot) {
            return PolicyDecision.Allow(
                reasonCode = "SMART_STANDARD_WRITE",
                auditTag = "smart:standard_write:${request.origin.wireValue}",
            )
        }
        if (request.hasPriorRefusalOrRevocation) {
            return PolicyDecision.AskUser(
                reasonCode = "SMART_PRIOR_BLOCK",
                title = "需要重新确认",
                who = actorLabel(request),
                what = whatLabel(request),
                target = targetLabel(request),
                reason = "该操作范围曾被你拒绝或撤销，需要你重新决定。",
                redLine = null,
                allowForThisRunOption = false,
                learnable = false,
            )
        }
        if (request.runSessionGranted) {
            return PolicyDecision.Allow(
                reasonCode = "SMART_RUN_SESSION_GRANT",
                auditTag = "smart:run_grant:${request.origin.wireValue}",
            )
        }
        if (effectiveLearnable && request.hasLearnedUserPreference) {
            return PolicyDecision.Allow(
                reasonCode = "SMART_LEARNED_PREFERENCE",
                auditTag = "smart:learned_preference:${request.origin.wireValue}",
            )
        }
        val reason = when {
            request.isProtectedRoot -> "涉及 Root 特权操作，智能审批需要你的明确确认。"
            request.risk == PolicyRisk.EXTERNAL_EGRESS -> "涉及外部网络或跨边界外发，智能审批需要你的确认。"
            else -> "涉及高风险或不可逆操作，智能审批需要你的确认。"
        }
        return PolicyDecision.AskUser(
            reasonCode = if (request.origin == PolicyOrigin.A2A_REMOTE) "A2A_SMART_CONFIRM" else "SMART_HIGH_RISK_CONFIRM",
            title = if (request.origin == PolicyOrigin.A2A_REMOTE) "远端 A2A 操作确认" else "操作确认",
            who = actorLabel(request),
            what = whatLabel(request),
            target = targetLabel(request),
            reason = reason,
            redLine = null,
            allowForThisRunOption = request.origin != PolicyOrigin.A2A_REMOTE,
            learnable = effectiveLearnable,
        )
    }

    private fun evaluateManual(request: PolicyRequest): PolicyDecision {
        if (request.risk == PolicyRisk.READ_ONLY && !request.isProtectedRoot) {
            return PolicyDecision.Allow(
                reasonCode = "MANUAL_READ_ONLY",
                auditTag = "manual:read_only:${request.origin.wireValue}",
            )
        }
        if (request.runSessionGranted) {
            return PolicyDecision.Allow(
                reasonCode = "MANUAL_RUN_SESSION_GRANT",
                auditTag = "manual:run_grant:${request.origin.wireValue}",
            )
        }
        val reason = if (request.isProtectedRoot) {
            "手动审批模式下，Root 特权操作需要你的确认。"
        } else {
            "当前为手动审批模式，写入、高风险及外部操作需要你的确认。"
        }
        return PolicyDecision.AskUser(
            reasonCode = "MANUAL_MODE_CONFIRM",
            title = "手动审批确认",
            who = actorLabel(request),
            what = whatLabel(request),
            target = targetLabel(request),
            reason = reason,
            redLine = null,
            allowForThisRunOption = true,
            learnable = false,
        )
    }

    private fun actorLabel(request: PolicyRequest): String {
        if (request.actorLabel.isNotBlank()) return request.actorLabel
        return when (request.origin) {
            PolicyOrigin.LOCAL_USER -> "本地对话任务"
            PolicyOrigin.PLUGIN_DRAFT_CONFIRMED -> "已确认的插件草稿任务"
            PolicyOrigin.PLUGIN_RUNTIME -> "MiniApp 插件运行时"
            PolicyOrigin.AUTOMATION_TASK -> "后台自动化任务"
            PolicyOrigin.MCP_REMOTE -> "本地 MCP 客户端"
            PolicyOrigin.A2A_REMOTE -> request.a2aPeerId?.takeIf { it.isNotBlank() }?.let { "远端 A2A 对等体（$it）" }
                ?: "远端 A2A 对等体"
        }
    }

    private fun whatLabel(request: PolicyRequest): String =
        request.summary.takeIf { it.isNotBlank() } ?: request.actionName

    private fun targetLabel(request: PolicyRequest): String =
        request.target.takeIf { it.isNotBlank() }
            ?: request.targetPackage?.takeIf { it.isNotBlank() }
            ?: request.urlOrRecipient?.takeIf { it.isNotBlank() }
            ?: request.actionName

    private fun redLineReason(redLine: HardRedLine): String = when (redLine) {
        HardRedLine.FINANCIAL_TRANSACTION ->
            "命中红线 1（资金与支付操作）：涉及支付、转账、金融或受保护账户操作，在所有权限模式下都必须由你当面确认且不可自动学习。"
        HardRedLine.MASS_IRREVERSIBLE_DESTRUCTION ->
            "命中红线 2（大规模不可逆破坏）：涉及批量文件/媒体删除、系统级递归清理、卸载应用或刷写分区，在所有权限模式下都必须由你确认。"
        HardRedLine.UNSOLICITED_SOCIAL_MESSAGE ->
            "命中红线 3（未经请求的对外社交发送）：当前对话未明确要求对外发消息或发帖，在所有权限模式下都必须由你确认。"
        HardRedLine.SENSITIVE_DATA_EXTERNAL_EGRESS ->
            "命中红线 4（高敏隐私数据外发）：本次任务接触了高敏只读隐私数据，正尝试外发至外部服务或通道，在所有权限模式下都必须由你确认。"
    }
}
