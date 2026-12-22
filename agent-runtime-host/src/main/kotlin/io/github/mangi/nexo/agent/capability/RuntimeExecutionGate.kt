package io.github.mangi.nexo.agent.capability

import io.github.zhh_lgtm.nexo.toolpermissions.ToolCapabilityFacts
import io.github.mangi.nexo.agent.permission.RuntimePermissionPolicy
import io.github.mangi.nexo.agent.tool.DisplayRoutingException
import io.github.mangi.nexo.agent.tool.LiveGuiContext
import io.github.mangi.nexo.agent.approval.executionAudit
import android.content.Context
import io.github.zhh_lgtm.nexo.approval.ApprovalActionScope
import io.github.zhh_lgtm.nexo.approval.linkApprovalToolCall
import io.github.mangi.nexo.agent.connector.MailCapabilityBusAdapter
import io.github.mangi.nexo.agent.control.NexoControlCapabilityInfo
import io.github.mangi.nexo.agent.control.NexoControlDanger
import io.github.mangi.nexo.agent.control.SettingsControlSnapshots
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.agent.runtime.AgentRuntimeWire
import io.github.mangi.nexo.agent.runtime.NexoRunMapper
import io.github.mangi.nexo.agent.runtime.RunDataBoundary
import io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope
import io.github.mangi.nexo.agent.workflow.WorkflowStoreEngine
import io.github.zhh_lgtm.nexo.application.api.CapabilityAuthorization
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.approval.PolicyEngine
import io.github.zhh_lgtm.nexo.kernel.api.DataSensitivity
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.HardRedLine
import io.github.zhh_lgtm.nexo.kernel.api.HostId
import io.github.zhh_lgtm.nexo.kernel.api.HostKind
import io.github.zhh_lgtm.nexo.kernel.api.PolicyDecision
import io.github.zhh_lgtm.nexo.kernel.api.PolicyOrigin
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRequest
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRisk
import io.github.zhh_lgtm.nexo.kernel.api.RunSource
import io.github.zhh_lgtm.nexo.kernel.api.ToolDescriptor
import org.json.JSONArray
import org.json.JSONObject

/** Mandatory execution-side counterpart to capability activation, unified over [PolicyEngine]. */
class RuntimeExecutionGate(
    private val policy: ToolExecutionPolicy,
    private val directoryFor: (Context) -> NexoCapabilityDirectory,
    private val permissions: RuntimePermissionPolicy,
    private val workflowStore: (Context) -> WorkflowStoreEngine,
    private val toolAllowed: (String) -> Boolean,
    private val capture: (Context) -> ToolCapabilityFacts,
    private val authorizedPeer: suspend (Context, String, String) -> String?,
    private val defaultGuiInspection: suspend (Context, JSONObject) -> LiveGuiContext?,
) {
    suspend fun authorize(
        context: Context,
        request: AgentRuntimeWire.RunRequest,
        toolName: String,
        arguments: JSONObject,
        controller: AgentRunController,
        grantExpiresAt: Long,
        approvalTimeoutMillis: Long = 60_000L,
        inputSchema: JSONObject? = null,
        toolDescriptor: ToolDescriptor? = null,
        toolHostId: HostId? = null,
        workflowScopeId: String? = null,
        toolCallId: String? = RuntimeInvocationScope.toolInvocation?.callId,
        inspectGui: suspend (Context, JSONObject) -> LiveGuiContext? = defaultGuiInspection,
        resolveRecipient: () -> String? = { null },
        onSensitiveEgressApproved: (SensitiveEgressApproval) -> Unit = {},
    ): CapabilityAuthorization {
        controller.throwIfCancelled()
        if (!toolName.matches(Regex("[A-Za-z0-9][A-Za-z0-9_./:-]{0,127}"))) {
            return CapabilityAuthorization.Denied("INVALID_TOOL_ID", "工具标识无效")
        }
        if (System.currentTimeMillis() >= grantExpiresAt) {
            return CapabilityAuthorization.Denied("GRANT_EXPIRED", "本次任务授权已过期")
        }
        if (!request.toolPolicy.isAllowed(toolName) ||
            controller.approvalPolicy?.toolPolicy?.isAllowed(toolName) == false ||
            !toolAllowed(toolName)
        ) {
            return CapabilityAuthorization.Denied("TOOL_NOT_ALLOWED_BY_RUNTIME_POLICY", "工具不在本次运行权限范围内")
        }
        val nexoControlAction = if (toolName == "nexo_control") arguments.optString("action").lowercase() else ""
        val delegatedNexoControl = nexoControlAction in setOf("execute", "undo")
        val directory = directoryFor(context)
        val resolution = policy.resolve(directory, toolName, arguments, toolDescriptor)
        val descriptor = resolution.published
        val effectiveDescriptor = resolution.effective
        val browserCookieExport = isBrowserCookieExportCall(toolName, arguments)
        val requestIdentity = NexoRunMapper.fromLegacy(request).request
        val workflow = WorkflowToolAdmission(
            policy, controller, toolName, arguments, resolution, requestIdentity, workflowScopeId,
        ) { workflowStore(context) }
        workflow.initialDenial()?.let { return it }
        val workflowEffect = workflow.workflowEffect
        val highRisk = effectiveDescriptor.effectClass == EffectClass.HIGH_RISK
        if (highRisk && request.handoff?.source == "a2a") {
            return CapabilityAuthorization.Denied("REMOTE_HIGH_RISK_DENIED", "远端 Agent 不能触发本机高风险能力")
        }
        val inbound = request.handoff?.source == "a2a"
        val peerId = if (inbound) {
            authorizedPeer(context, request.runId, toolName)
                ?: return CapabilityAuthorization.Denied("A2A_CURRENT_GRANT_DENIED", "当前入站授权已撤销或任务已停止")
        } else null
        val schema = directory.schema(toolName) ?: inputSchema
            ?: return CapabilityAuthorization.Denied("UNKNOWN_TOOL", "工具未在本次运行中登记")
        policy.invalidArguments(toolName, arguments, schema)?.let { return it }

        val permissionMode = permissions.effectiveMode(controller)
        val fullAccessLocal = permissionMode == AgentPermissionMode.FULL_ACCESS && !controller.isRemoteA2AInbound
        val capabilities = capture(context)
        val rootAvailable = capabilities.rootAvailable
        val rootIdentityTool = toolName in ROOT_IDENTITY_TOOLS
        val explicitUserIdentity = arguments.optString("identity").equals("user", ignoreCase = true)
        val protectedRoot = rootIdentityTool && !explicitUserIdentity &&
            (rootAvailable || arguments.optString("identity").equals("root", ignoreCase = true))
        val runId = controller.executionIdentity?.runId?.value ?: request.runId
        val policyOrigin = resolveOrigin(controller, requestIdentity.source)
        val isLocalOtpFill = controller.dataBoundary.isLocalOtpPlaceholderFill(toolName, arguments, effectiveDescriptor.hostKind)

        fun dataAuthorization(): RunDataBoundary.Reason? {
            if (browserCookieExport) return RunDataBoundary.Reason.SENSITIVE_EGRESS
            if (toolName == "browser_use" && resolution.provenReadOnly && !policy.effects.isBrowserSensitiveRead(toolName, arguments)) {
                return null
            }
            val reason = controller.dataBoundary.requiredAuthorization(
                toolName, arguments, workflowEffect, effectiveDescriptor.hostKind, protectedRoot,
            ) ?: return null
            // Option B: RL4 (SENSITIVE_EGRESS) applies in EVERY mode including FULL_ACCESS;
            // UNTRUSTED_INPUT outside red lines follows active mode.
            return if (reason == RunDataBoundary.Reason.SENSITIVE_EGRESS) reason
            else if (fullAccessLocal) null else reason
        }

        fun denyDataAction(reason: RunDataBoundary.Reason): CapabilityAuthorization.Denied {
            try {
                executionAudit(context).append(
                    JSONObject().put("type", "data_boundary_denied").put("reason", reason.code)
                        .put("run_id", runId)
                        .linkApprovalToolCall(toolCallId)
                        .put("host_id", toolHostId?.value ?: effectiveDescriptor.hostKind.name)
                        .put("origins", JSONArray(controller.dataBoundary.snapshot().map { it.name }.sorted()))
                        .put("tool", toolName).put("effect", workflowEffect.name)
                        .put("arguments_digest", A2AToolCallIdentity.canonicalArgumentsDigest(arguments))
                        .put("at", System.currentTimeMillis()),
                    legacyAudit = null,
                )
            } catch (_: android.database.sqlite.SQLiteException) {
                io.github.mangi.nexo.core.AndroidAgentLogger.warn("Data boundary denial audit unavailable")
            }
            return CapabilityAuthorization.Denied(reason.code, reason.explanation)
        }

        val dataReason = dataAuthorization()
        if (dataReason != null && controller.isRemoteA2AInbound) return denyDataAction(dataReason)

        val reviewedOrigins = controller.dataBoundary.snapshot()
        val argumentsDigest = A2AToolCallIdentity.canonicalArgumentsDigest(arguments)
        val externalEgressHost = effectiveDescriptor.hostKind in setOf(
            HostKind.MCP, HostKind.A2A, HostKind.CONNECTOR, HostKind.PLUGIN,
        )
        // Resolve recipient digest when available; never dead-end local users on missing metadata—prompt RL4 instead.
        val recipientDigest = if (dataReason == RunDataBoundary.Reason.SENSITIVE_EGRESS && externalEgressHost) {
            runCatching { resolveRecipient() }.getOrNull()?.takeIf(String::isNotBlank)
        } else null

        val learnableScope = dataReason == null &&
            (toolHostId == null || toolHostId.value == "native-android") &&
            verifiedLearningScope(toolName, arguments)
        val actionScope = ApprovalActionScope(
            toolName,
            toolHostId?.value ?: "native-android",
            SettingsControlSnapshots.hash(schema),
            effectiveDescriptor.effectClass,
            controller.executionIdentity?.projectId ?: "conversation:${controller.conversationId ?: workflowScopeId.orEmpty()}",
            argumentsDigest,
            learnableScope,
            targetLabel = if (toolName in LEARNABLE_EXACT_FILE_TOOLS) listOf("environment", "identity", "path", "source", "destination")
                .mapNotNull { key -> arguments.optString(key).takeIf(String::isNotBlank)?.let { "$key=$it" } }
                .joinToString(" · ").take(1_000) else "",
            recipientDigest = recipientDigest,
        )

        val session = controller.approvalSession
        val policyRisk = if (dataReason == RunDataBoundary.Reason.SENSITIVE_EGRESS) {
            PolicyRisk.EXTERNAL_EGRESS
        } else {
            PolicyRisk.fromEffectClass(effectiveDescriptor.effectClass)
        }
        val effectiveDataSensitivity = dataSensitivityForTool(toolName, arguments, controller.dataBoundary)
        val isMailSend = toolName == MailCapabilityBusAdapter.TOOL_SEND
        val liveGui = try {
            if (toolName in GUI_INTERACTION_TOOLS) inspectGui(context, arguments) else null
        } catch (gone: DisplayRoutingException) {
            return CapabilityAuthorization.Denied("DISPLAY_GONE", checkNotNull(gone.message))
        }
        val protectedPackages = permissions.loadProtectedPackages()
            ?: permissions.protectedPackagesUnavailable.let { return CapabilityAuthorization.Denied(it.reasonCode, it.message) }
        val isGui = toolName in GUI_INTERACTION_TOOLS
        val packages = listOfNotNull(liveGui?.targetNodePackage, liveGui?.foregroundPackage)
            .mapNotNull { it.trim().takeIf(String::isNotEmpty) } + declaredPackages(arguments)
        val labels = listOfNotNull(liveGui?.targetNodeLabel?.trim()?.takeIf(String::isNotEmpty)) +
            declaredButtonLabels(toolName, arguments)
        val resolvedTargetPackage = packages.firstOrNull() ?: if (isMailSend) MAIL_POLICY_PACKAGE else null
        val declaredTarget = extractTarget(toolName, arguments, resolvedTargetPackage)
        val resolvedTarget = if (isGui) resolvedTargetPackage ?: declaredTarget else declaredTarget
        val resolvedExtraTags = buildSet {
            if (isMailSend) add("social_send")
            if (toolName == "project_git" && arguments.optString("action") in
                setOf("push", "create_pull_request", "restore_snapshot", "pull", "clone")) {
                add("project_confirm_once")
            }
            val pressedKey = arguments.optString("button").ifBlank { arguments.optString("key") }.trim().lowercase()
            if ((toolName == "type_text" && arguments.optBoolean("submit", false)) ||
                (toolName == "press_key" && pressedKey in setOf("enter", "send"))
            ) {
                add("social_send")
            }
        }
        val policyRequest = PolicyRequest(
            origin = policyOrigin,
            actionName = toolName,
            risk = policyRisk,
            effectClass = effectiveDescriptor.effectClass,
            dataSensitivity = effectiveDataSensitivity,
            runId = runId,
            target = resolvedTarget,
            summary = descriptor.shortDescription.ifBlank { toolName },
            argumentsSummary = arguments.toString(),
            targetPackage = resolvedTargetPackage,
            buttonOrControlLabel = labels.firstOrNull(),
            // A send control identifies the action, never the conversation or its recipient.
            urlOrRecipient = if (isGui) null else extractRecipient(arguments),
            protectedPackages = protectedPackages,
            explicitUserIntentText = request.prompt.ifBlank { session?.task.orEmpty() },
            isProtectedRoot = rootAvailable && rootIdentityTool && !explicitUserIdentity,
            a2aPeerAllowed = !inbound || peerId != null,
            a2aPeerId = peerId,
            runSessionGranted = session?.isGrantedForThisRun(runId, toolName, actionScope.key) == true,
            hasLearnedUserPreference = session?.hasLearnedPreference(actionScope) == true,
            hasPriorRefusalOrRevocation = session?.hasPriorBlock(actionScope) == true,
            isLocalOtpFormInjection = isLocalOtpFill,
            learnableScope = learnableScope,
            explicitRedLine = if (dataReason == RunDataBoundary.Reason.SENSITIVE_EGRESS) {
                HardRedLine.SENSITIVE_DATA_EXTERNAL_EGRESS
            } else null,
            extraTags = resolvedExtraTags,
        )
        fun evaluate(request: PolicyRequest, mode: AgentPermissionMode): PolicyDecision =
            if (isGui) evaluateGui(request, mode, packages + declaredTarget, labels)
            else PolicyEngine.evaluate(request, mode)

        val policyDecision = if (delegatedNexoControl) {
            PolicyDecision.Allow("DELEGATED_TO_NEXO_CONTROL", "delegated")
        } else {
            evaluate(policyRequest, permissionMode)
        }
        if (policyDecision is PolicyDecision.Deny) {
            return CapabilityAuthorization.Denied(policyDecision.reasonCode, policyDecision.message)
        }
        val askDecision = policyDecision as? PolicyDecision.AskUser
        val redLine = askDecision?.redLine
        val requiresConfirmation = !delegatedNexoControl && (askDecision != null || dataReason != null)
        val approved = confirm(
            context, controller, arguments, toolHostId, toolCallId, grantExpiresAt,
            approvalTimeoutMillis, permissionMode, policyRequest, policyDecision,
            actionScope, resolution, requiresConfirmation, dataReason,
        )
        controller.throwIfCancelled()
        dataAuthorization()?.let { current ->
            if (current != dataReason || controller.dataBoundary.snapshot() != reviewedOrigins) {
                return denyDataAction(current)
            }
        }
        workflow.denialAfterApproval()?.let { return it }
        val latestMode = permissions.effectiveMode(controller)
        if (!delegatedNexoControl && latestMode != permissionMode &&
            evaluate(policyRequest, latestMode) is PolicyDecision.AskUser &&
            !requiresConfirmation
        ) {
            return authorize(
                context, request, toolName, arguments, controller, grantExpiresAt,
                approvalTimeoutMillis, inputSchema, toolDescriptor, toolHostId, workflowScopeId, toolCallId,
                inspectGui = inspectGui,
                resolveRecipient = resolveRecipient,
                onSensitiveEgressApproved = onSensitiveEgressApproved,
            )
        }
        if (!request.toolPolicy.isAllowed(toolName) ||
            controller.approvalPolicy?.toolPolicy?.isAllowed(toolName) == false ||
            !toolAllowed(toolName)
        ) {
            return CapabilityAuthorization.Denied("TOOL_NOT_ALLOWED_BY_RUNTIME_POLICY", "本次运行的工具授权已撤销")
        }
        if (!approved) {
            return CapabilityAuthorization.Denied("LOCAL_CONFIRMATION_DENIED", "用户未批准高风险工具")
        }
        if (recipientDigest != null && resolveRecipient() != recipientDigest) {
            return denyDataAction(RunDataBoundary.Reason.SENSITIVE_EGRESS)
        }
        // A newly protected target needs a fresh authorization even when the original decision allowed it.
        val currentPackages = permissions.loadProtectedPackages()
            ?: permissions.protectedPackagesUnavailable.let {
                return CapabilityAuthorization.Denied(it.reasonCode, it.message)
            }
        if (currentPackages != protectedPackages) {
            val latest = evaluate(policyRequest.copy(protectedPackages = currentPackages), latestMode)
            if (latest is PolicyDecision.Deny) return CapabilityAuthorization.Denied(latest.reasonCode, latest.message)
            if (latest is PolicyDecision.AskUser && latest.redLine != null && latest.redLine != redLine) {
                return CapabilityAuthorization.Denied("PROTECTED_PACKAGES_CHANGED", "受保护应用设置已变化，请重新确认操作")
            }
        }
        controller.throwIfCancelled()
        val now = System.currentTimeMillis()
        return NexoCapabilityPolicyAdapter.authorize(
            descriptor = effectiveDescriptor,
            capabilities = capture(context),
            taskId = controller.executionIdentity?.runId?.value ?: NexoRunMapper.canonicalRunId(request.runId).value,
            highRiskApproved = approved || delegatedNexoControl,
            now = now,
            validUntil = grantExpiresAt,
            allowedTools = setOf(toolName),
            allowedEffects = setOf(effectiveDescriptor.effectClass),
            resolvedHostId = toolHostId,
        ).also { decision ->
            if (decision is CapabilityAuthorization.Allowed && recipientDigest != null) {
                onSensitiveEgressApproved(
                    SensitiveEgressApproval(toolName, argumentsDigest, recipientDigest, reviewedOrigins, grantExpiresAt),
                )
            }
        }
    }

    private suspend fun confirm(
        context: Context,
        controller: AgentRunController,
        arguments: JSONObject,
        toolHostId: HostId?,
        toolCallId: String?,
        grantExpiresAt: Long,
        approvalTimeoutMillis: Long,
        permissionMode: AgentPermissionMode,
        request: PolicyRequest,
        policyDecision: PolicyDecision,
        actionScope: ApprovalActionScope,
        resolution: ToolExecutionPolicy.Resolution,
        requiresConfirmation: Boolean,
        dataReason: RunDataBoundary.Reason?,
    ): Boolean {
        val toolName = request.actionName
        val descriptor = resolution.published
        val effectiveDescriptor = resolution.effective
        val askDecision = policyDecision as? PolicyDecision.AskUser
        val redLine = askDecision?.redLine
        val runId = checkNotNull(request.runId)
        val policyOrigin = request.origin
        val policyRisk = request.risk
        val highRisk = effectiveDescriptor.effectClass == EffectClass.HIGH_RISK
        val argumentsDigest = actionScope.argumentsDigest
        return if (requiresConfirmation) {
            val details = JSONObject().put("tool", toolName).put("host_id", toolHostId?.value ?: descriptor.hostKind.name)
                .put("effect", descriptor.effectClass.name).put("expires_at", grantExpiresAt)
                .put("approval_mode", permissionMode.wireValue)
                .put("run_id", runId).put("parameters", arguments)
            if (controller.isRemoteA2AInbound) {
                // The A2A task handler persists and owns this pause and its one-shot decision.
                // A generic inbox entry would resume a different run without its replay ledger.
                controller.beginApproval(toolName, effectiveDescriptor.effectClass, argumentsDigest).use {
                    it.isPreapproved
                }
            } else {
                controller.approvals.awaitApproval(
                    info = NexoControlCapabilityInfo(
                        id = "runtime_tool:$toolName",
                        title = askDecision?.title?.ifBlank { null }
                            ?: if (highRisk) "高风险操作需要你的确认" else "此操作需要你的确认",
                        category = "agent_runtime",
                        summary = descriptor.shortDescription,
                        danger = NexoControlDanger.CONFIRM,
                        parameters = details,
                        canRead = false,
                    ),
                    parameters = details,
                    timeoutMillis = approvalTimeoutMillis,
                    effect = effectiveDescriptor.effectClass,
                    argumentsDigest = argumentsDigest,
                    controller = controller,
                    actionScope = actionScope,
                    ownerDecisionOnly = redLine != null || dataReason != null,
                    toolCallId = toolCallId,
                    policyDecision = askDecision,
                    redLine = redLine,
                    origin = policyOrigin,
                    risk = policyRisk,
                    approvalContext = context,
                )
            }
        } else {
            val allowTag = (policyDecision as? PolicyDecision.Allow)?.auditTag ?: "within_run_scope"
            controller.approvalSession?.store?.auditDecision(
                actionScope,
                runId,
                "allow",
                allowTag,
                callId = toolCallId,
            )
            true
        }
    }

    private fun resolveOrigin(controller: AgentRunController, source: RunSource): PolicyOrigin = when {
        controller.isRemoteA2AInbound || source == RunSource.A2A_INBOUND -> PolicyOrigin.A2A_REMOTE
        controller.sourcePluginIds.isNotEmpty() -> PolicyOrigin.PLUGIN_DRAFT_CONFIRMED
        source == RunSource.AUTOMATION -> PolicyOrigin.AUTOMATION_TASK
        else -> PolicyOrigin.LOCAL_USER
    }

    private fun dataSensitivityForTool(toolName: String, boundary: RunDataBoundary): DataSensitivity =
        if (MailCapabilityBusAdapter.dataSensitivityFor(toolName) == DataSensitivity.PRIVATE_READ_ONLY) {
            DataSensitivity.PRIVATE_READ_ONLY
        } else {
            boundary.sensitivity()
        }

    private fun dataSensitivityForTool(
        toolName: String,
        arguments: JSONObject,
        boundary: RunDataBoundary,
    ): DataSensitivity = if (isBrowserCookieExportCall(toolName, arguments)) {
        DataSensitivity.PRIVATE_READ_ONLY
    } else {
        dataSensitivityForTool(toolName, boundary)
    }

    private fun isBrowserCookieExportCall(toolName: String, arguments: JSONObject): Boolean =
        toolName == "browser_use" && arguments.optString("action").trim().equals("export_cookies", ignoreCase = true)

    private fun extractTarget(toolName: String, arguments: JSONObject, fallbackPackage: String? = null): String =
        listOf("path", "url", "to", "account_id", "provider", "folder_id", "package", "packageName", "package_name", "command", "target")
            .firstNotNullOfOrNull { key -> arguments.optString(key).trim().takeIf(String::isNotEmpty) }
            ?: fallbackPackage
            ?: toolName

    private fun extractRecipient(arguments: JSONObject): String? =
        listOf("url", "to", "recipient", "email")
            .firstNotNullOfOrNull { key -> arguments.optString(key).trim().takeIf(String::isNotEmpty) }

    // A foreground app and a control can belong to different windows. Keep the observed target
    // for the prompt, but let any package/control pairing strengthen the same policy decision.
    private fun evaluateGui(
        request: PolicyRequest,
        mode: AgentPermissionMode,
        packages: List<String>,
        labels: List<String>,
    ): PolicyDecision {
        val packageCandidates = packages.distinct().ifEmpty { listOf(null) }
        val labelCandidates = labels.distinct().ifEmpty { listOf(null) }
        var decision = PolicyEngine.evaluate(request, mode)
        if (decision is PolicyDecision.Deny) return decision
        for (pkg in packageCandidates) {
            for (label in labelCandidates) {
                if (pkg == request.targetPackage && label == request.buttonOrControlLabel) continue
                val candidate = request.copy(targetPackage = pkg, buttonOrControlLabel = label)
                val result = PolicyEngine.evaluate(candidate, mode)
                if (result is PolicyDecision.Deny) return result
                if (result is PolicyDecision.AskUser) {
                    // A newly protected foreground package must also invalidate a social-only consent.
                    if (result.redLine == HardRedLine.FINANCIAL_TRANSACTION) return result
                    if (result.redLine != null && (decision as? PolicyDecision.AskUser)?.redLine == null) {
                        decision = result
                    }
                }
            }
        }
        return decision
    }

    private fun declaredPackages(arguments: JSONObject): List<String> =
        listOf("package", "packageName", "package_name", "app_package", "target_package")
            .mapNotNull { key -> arguments.optString(key).trim().takeIf(String::isNotEmpty) }

    private fun declaredButtonLabels(toolName: String, arguments: JSONObject): List<String> {
        val keys = if (toolName in TEXT_INPUT_GUI_TOOLS) {
            listOf("button", "button_label", "label", "control_label", "target_text")
        } else {
            listOf("button", "button_label", "label", "control_label", "text", "target_text")
        }
        return keys.mapNotNull { key -> arguments.optString(key).trim().takeIf(String::isNotEmpty) }
    }

    private val ROOT_IDENTITY_TOOLS = setOf(
        "terminal", "terminal_job", "terminal_daemon",
        "read_file", "file_sha256", "write_file", "edit_file", "copy_file", "move_file", "delete_file",
        "make_directory", "list_directory", "stat_file", "glob_files", "grep_files",
    )
    private val LEARNABLE_EXACT_FILE_TOOLS = setOf("delete_file", "write_file", "edit_file", "copy_file", "move_file", "make_directory")
    private val GUI_INTERACTION_TOOLS = setOf(
        "tap", "tap_area", "tap_element", "long_press", "long_press_element",
        "click", "click_element", "swipe", "scroll", "scroll_element",
        "type_text", "input_text", "replace_text", "clear_text", "paste_text", "press_key",
    )
    private val TEXT_INPUT_GUI_TOOLS = setOf("type_text", "input_text", "replace_text", "paste_text")
    private val MAIL_POLICY_PACKAGE = "com.android.email"

    private fun verifiedLearningScope(tool: String, arguments: JSONObject): Boolean {
        if (tool !in LEARNABLE_EXACT_FILE_TOOLS || arguments.optString("environment") != "android" ||
            arguments.optString("identity") !in setOf("user", "root")
        ) return false
        val paths = if (tool in setOf("copy_file", "move_file")) listOf("source", "destination") else listOf("path")
        return paths.all { key ->
            val path = arguments.optString(key)
            path.startsWith("/") && path != "/" && path.split('/').none { it == ".." }
        }
    }
}
