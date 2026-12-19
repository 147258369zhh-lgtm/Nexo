package io.github.mangi.nexo.agent.capability

import io.github.mangi.nexo.agent.approval.executionAudit
import android.content.Context
import android.view.Display
import io.github.mangi.nexo.agent.accessibility.AgentAccessibilityBridge
import io.github.mangi.nexo.agent.tool.AgentLocalTools
import io.github.mangi.nexo.agent.tool.GuiTargetInspector
import io.github.mangi.nexo.agent.tool.GuiTargetInspector.LiveGuiContext
import io.github.zhh_lgtm.nexo.approval.ApprovalActionScope
import io.github.zhh_lgtm.nexo.approval.linkApprovalToolCall
import io.github.mangi.nexo.agent.connector.CloudDriveCapabilityBusAdapter
import io.github.mangi.nexo.agent.connector.MailCapabilityBusAdapter
import io.github.mangi.nexo.agent.control.NexoAppControlConfirmation
import io.github.mangi.nexo.agent.control.NexoControlCapabilityInfo
import io.github.mangi.nexo.agent.control.NexoControlDanger
import io.github.mangi.nexo.agent.control.NexoControlException
import io.github.mangi.nexo.agent.control.NexoControlSchema
import io.github.mangi.nexo.agent.control.SettingsControlSnapshots
import io.github.mangi.nexo.agent.model.AgentTerminalToolCatalog
import io.github.mangi.nexo.agent.permission.AgentPermissionPolicy
import io.github.mangi.nexo.agent.plugin2.Plugin2AgentTool
import io.github.mangi.nexo.agent.runtime.AgentBoundaryStore
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.agent.runtime.AgentRunPauseException
import io.github.mangi.nexo.agent.runtime.AgentRuntimeWire
import io.github.mangi.nexo.agent.runtime.NexoRunMapper
import io.github.mangi.nexo.agent.runtime.RunDataBoundary
import io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope
import io.github.mangi.nexo.agent.tool.AgentToolCapabilities
import io.github.mangi.nexo.agent.workflow.GoalPlanNotepadStore
import io.github.mangi.nexo.fork.a2a.A2AAccessRuntimeGuard
import io.github.mangi.nexo.fork.a2a.A2ADatabase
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
import io.github.zhh_lgtm.nexo.kernel.api.RunMode
import io.github.zhh_lgtm.nexo.kernel.api.RunSource
import io.github.zhh_lgtm.nexo.kernel.api.ToolDescriptor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Mandatory execution-side counterpart to capability activation, unified over [PolicyEngine]. */
internal object NexoExecutionGate {
    @Volatile
    internal var guiContextInspectorForTests: ((Context, String, JSONObject) -> LiveGuiContext?)? = null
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
        guiObservation: (() -> GuiTargetInspector.Observation)? = null,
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
            !AgentBoundaryStore.load().isAllowed(toolName)
        ) {
            return CapabilityAuthorization.Denied("TOOL_NOT_ALLOWED_BY_RUNTIME_POLICY", "工具不在本次运行权限范围内")
        }
        val nexoControlAction = if (toolName == "nexo_control") arguments.optString("action").lowercase() else ""
        val delegatedNexoControl = nexoControlAction in setOf("execute", "undo")
        val directory = NexoCapabilityDirectory.get(context)
        val nativeDescriptor = directory.describe(toolName)
        val browserCookieExport = isBrowserCookieExportCall(toolName, arguments)
        val rawDescriptor = toolDescriptor ?: nativeDescriptor ?: externalDescriptor(toolName)
        val authoritativeDescriptor = nativeDescriptor ?: rawDescriptor
        val provenReadOnly = NexoToolDescriptors.effects.isProvenReadOnlyCall(
            toolId = toolName,
            arguments = arguments,
            descriptor = authoritativeDescriptor,
            allowFixedTerminalRead = true,
        )
        val resolvedEffect = NexoToolDescriptors.effects.resolveEffectiveClass(
            toolId = toolName,
            arguments = arguments,
            descriptor = authoritativeDescriptor,
            allowFixedTerminalRead = true,
        )
        val localDescriptor = (nativeDescriptor ?: externalDescriptor(toolName)).let { local ->
            if (provenReadOnly) local.copy(effectClass = EffectClass.READ) else local
        }
        val descriptor = toolDescriptor ?: localDescriptor
        require(descriptor.id == toolName) { "TOOL_DESCRIPTOR_MISMATCH" }
        val effectiveDescriptor = when {
            provenReadOnly -> descriptor.copy(effectClass = EffectClass.READ)
            nativeDescriptor != null -> descriptor.copy(effectClass = localDescriptor.effectClass)
            else -> descriptor
        }
        val requestIdentity = NexoRunMapper.fromLegacy(request).request
        val requestMode = requestIdentity.mode
        val executingMode = controller.executionIdentity?.mode
        val goalScopedRun = requestMode == RunMode.GOAL || executingMode == RunMode.GOAL ||
            controller.workflowPolicy?.mode == RunMode.GOAL ||
            (controller.executionIdentity?.source ?: requestIdentity.source) == RunSource.GOAL
        val runGoalId = controller.executionIdentity?.goalId
        val pausedGoalId = runGoalId ?: if (goalScopedRun && workflowScopeId != null) {
            runCatching { GoalPlanNotepadStore.get(context).executionSnapshot(workflowScopeId).goal?.goalId }.getOrNull()
        } else null
        val workflowTerminal = controller.isWorkflowTerminal || (workflowScopeId != null && runGoalId != null &&
            runCatching { GoalPlanNotepadStore.get(context).isTerminalGoal(workflowScopeId, runGoalId) }
                .getOrDefault(false))
        if (workflowTerminal && !workflowTerminalAllows(toolName, arguments, localDescriptor, effectiveDescriptor)) {
            return CapabilityAuthorization.Denied(
                "WORKFLOW_TERMINAL_SIDE_EFFECT_DENIED",
                "目标已进入终态，本 Run 不再执行新的写入或副作用；只读操作仍可继续",
            )
        }
        fun pausedDenial(): CapabilityAuthorization.Denied? {
            if (workflowScopeId == null || pausedGoalId == null) return null
            val paused = runCatching {
                GoalPlanNotepadStore.get(context).isPausedGoal(workflowScopeId, pausedGoalId)
            }.getOrDefault(false)
            if (!paused || workflowPausedAllows(toolName, arguments, localDescriptor, effectiveDescriptor)) return null
            return CapabilityAuthorization.Denied(
                "WORKFLOW_PAUSED_SIDE_EFFECT_DENIED",
                "目标已暂停，本 Run 不再执行新的写入或副作用；只读查询、计划修订和本机确认继续仍可使用",
            )
        }
        pausedDenial()?.let { return it }
        val workflowPolicy = controller.workflowPolicy
        val workflowEffect = NexoToolDescriptors.effects.resolveEffectiveClass(
            toolId = toolName,
            arguments = arguments,
            descriptor = effectiveDescriptor,
            allowFixedTerminalRead = false,
        )
        if (workflowPolicy != null && !workflowPolicy.allows(
                toolName,
                workflowEffect,
                arguments,
                child = controller.executionIdentity?.runId?.value?.let { it != workflowPolicy.runId } == true,
            )
        ) {
            return CapabilityAuthorization.Denied(
                "WORKFLOW_STAGE_DENIED",
                workflowPolicy.stageDenialReason(toolName, workflowEffect),
            )
        }
        if (workflowPolicy == null && (!planModeAllows(requestMode, toolName, localDescriptor, arguments) ||
                !planModeAllows(executingMode, toolName, localDescriptor, arguments))
        ) {
            return CapabilityAuthorization.Denied(
                "PLAN_MODE_SIDE_EFFECT_DENIED",
                "计划模式只允许只读调研和计划、目标、记事本草稿；本次工具未执行",
            )
        }
        val highRisk = effectiveDescriptor.effectClass == EffectClass.HIGH_RISK
        if (highRisk && request.handoff?.source == "a2a") {
            return CapabilityAuthorization.Denied("REMOTE_HIGH_RISK_DENIED", "远端 Agent 不能触发本机高风险能力")
        }
        val a2aGrant = if (request.handoff?.source == "a2a") {
            A2AAccessRuntimeGuard.resolveGrant(context, A2ADatabase.get(context).dao(), request.runId, toolName)
        } else null
        if (a2aGrant != null && !a2aGrant.allowed) {
            return CapabilityAuthorization.Denied("A2A_CURRENT_GRANT_DENIED", "当前入站授权已撤销或任务已停止")
        }
        val schema = directory.schema(toolName) ?: inputSchema
            ?: return CapabilityAuthorization.Denied("UNKNOWN_TOOL", "工具未在本次运行中登记")
        try {
            val cleaned = JSONObject(arguments.toString())
            io.github.mangi.nexo.agent.model.AgentToolArgumentSanitizer.stripNullFields(cleaned)
            NexoControlSchema.validate(schema, cleaned)
        } catch (invalid: NexoControlException) {
            return CapabilityAuthorization.Denied("INVALID_TOOL_ARGUMENT", invalid.message)
        }
        AgentTerminalToolCatalog.missingActionParameter(toolName, arguments)?.let { field ->
            return CapabilityAuthorization.Denied("INVALID_TOOL_ARGUMENT", "当前终端动作需要非空参数 $field。")
        }

        val permissionMode = AgentPermissionPolicy.effectiveMode(controller)
        val fullAccessLocal = permissionMode == AgentPermissionMode.FULL_ACCESS && !controller.isRemoteA2AInbound
        val capabilities = AgentToolCapabilities.capture(context)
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
            if (toolName == "browser_use" && provenReadOnly && !NexoToolDescriptors.effects.isBrowserSensitiveRead(toolName, arguments)) {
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
            inspectLiveGuiContext(context, toolName, arguments, guiObservation)
        } catch (gone: AgentLocalTools.DisplayRoutingException) {
            return CapabilityAuthorization.Denied("DISPLAY_GONE", checkNotNull(gone.message))
        }
        val protectedPackages = AgentPermissionPolicy.loadProtectedPackages()
            ?: AgentPermissionPolicy.protectedPackagesUnavailable.let { return CapabilityAuthorization.Denied(it.reasonCode, it.message) }
        val resolvedTargetPackage = extractPackage(arguments)
            ?: liveGui?.targetNodePackage
            ?: liveGui?.foregroundPackage
            ?: if (isMailSend) MAIL_POLICY_PACKAGE else null
        val resolvedButtonLabel = extractButtonLabel(toolName, arguments)
            ?: liveGui?.targetNodeLabel
        val resolvedTarget = extractTarget(toolName, arguments, resolvedTargetPackage)
        val resolvedExtraTags = buildSet {
            if (isMailSend) add("social_send")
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
            buttonOrControlLabel = resolvedButtonLabel,
            urlOrRecipient = extractRecipient(arguments),
            protectedPackages = protectedPackages,
            explicitUserIntentText = request.prompt.ifBlank { session?.task.orEmpty() },
            isProtectedRoot = rootAvailable && rootIdentityTool && !explicitUserIdentity,
            a2aPeerAllowed = a2aGrant?.allowed ?: true,
            a2aPeerId = a2aGrant?.peerId,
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
        val policyDecision = if (delegatedNexoControl) {
            PolicyDecision.Allow("DELEGATED_TO_NEXO_CONTROL", "delegated")
        } else {
            PolicyEngine.evaluate(policyRequest, permissionMode)
        }
        if (policyDecision is PolicyDecision.Deny) {
            return CapabilityAuthorization.Denied(policyDecision.reasonCode, policyDecision.message)
        }
        val askDecision = policyDecision as? PolicyDecision.AskUser
        val redLine = askDecision?.redLine
        val requiresConfirmation = !delegatedNexoControl && (askDecision != null || dataReason != null)

        val approved = if (requiresConfirmation) {
            val details = JSONObject().put("tool", toolName).put("host_id", toolHostId?.value ?: descriptor.hostKind.name)
                .put("effect", descriptor.effectClass.name).put("expires_at", grantExpiresAt)
                .put("approval_mode", permissionMode.wireValue)
                .put("run_id", runId).put("parameters", arguments)
            try {
                NexoAppControlConfirmation.awaitApproval(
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
            } catch (pause: AgentRunPauseException) {
                if (controller.isRemoteA2AInbound && askDecision != null) {
                    A2APolicyAdapter.enqueueInboxForAuthRequired(
                        context = context,
                        runId = runId,
                        toolName = toolName,
                        decision = askDecision,
                        effect = effectiveDescriptor.effectClass,
                        argumentsDigest = argumentsDigest,
                        toolCallId = toolCallId,
                    )
                }
                throw pause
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
        controller.throwIfCancelled()
        dataAuthorization()?.let { current ->
            if (current != dataReason || controller.dataBoundary.snapshot() != reviewedOrigins) {
                return denyDataAction(current)
            }
        }
        pausedDenial()?.let { return it }
        if (workflowPolicy != null && !workflowPolicy.allows(
                toolName,
                workflowEffect,
                arguments,
                child = controller.executionIdentity?.runId?.value?.let { it != workflowPolicy.runId } == true,
            )
        ) {
            return CapabilityAuthorization.Denied("WORKFLOW_STAGE_DENIED", "工作流阶段已改变，本次操作未执行。")
        }
        val latestMode = AgentPermissionPolicy.effectiveMode(controller)
        if (!delegatedNexoControl && latestMode != permissionMode &&
            PolicyEngine.evaluate(policyRequest, latestMode) is PolicyDecision.AskUser &&
            !requiresConfirmation
        ) {
            return authorize(
                context, request, toolName, arguments, controller, grantExpiresAt,
                approvalTimeoutMillis, inputSchema, toolDescriptor, toolHostId, workflowScopeId, toolCallId,
                guiObservation = guiObservation,
                resolveRecipient = resolveRecipient,
                onSensitiveEgressApproved = onSensitiveEgressApproved,
            )
        }
        if (!request.toolPolicy.isAllowed(toolName) ||
            controller.approvalPolicy?.toolPolicy?.isAllowed(toolName) == false ||
            !AgentBoundaryStore.load().isAllowed(toolName)
        ) {
            return CapabilityAuthorization.Denied("TOOL_NOT_ALLOWED_BY_RUNTIME_POLICY", "本次运行的工具授权已撤销")
        }
        if (!approved) {
            return CapabilityAuthorization.Denied("LOCAL_CONFIRMATION_DENIED", "用户未批准高风险工具")
        }
        if (recipientDigest != null && resolveRecipient() != recipientDigest) {
            return denyDataAction(RunDataBoundary.Reason.SENSITIVE_EGRESS)
        }
        if (requiresConfirmation) {
            // An ordinary approval does not cover a newly protected target.
            val currentPackages = AgentPermissionPolicy.loadProtectedPackages()
                ?: AgentPermissionPolicy.protectedPackagesUnavailable.let {
                    return CapabilityAuthorization.Denied(it.reasonCode, it.message)
                }
            if (currentPackages != protectedPackages) {
                val latest = PolicyEngine.evaluate(policyRequest.copy(protectedPackages = currentPackages), latestMode)
                if (latest is PolicyDecision.Deny) return CapabilityAuthorization.Denied(latest.reasonCode, latest.message)
                if (latest is PolicyDecision.AskUser && latest.redLine != null && latest.redLine != redLine) {
                    return CapabilityAuthorization.Denied("PROTECTED_PACKAGES_CHANGED", "受保护应用设置已变化，请重新确认操作")
                }
            }
            controller.throwIfCancelled()
        }
        val now = System.currentTimeMillis()
        return NexoCapabilityPolicyAdapter.authorize(
            descriptor = effectiveDescriptor,
            capabilities = AgentToolCapabilities.capture(context),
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

    private fun resolveOrigin(controller: AgentRunController, source: RunSource): PolicyOrigin = when {
        controller.isRemoteA2AInbound || source == RunSource.A2A_INBOUND -> PolicyOrigin.A2A_REMOTE
        controller.sourcePluginIds.isNotEmpty() -> PolicyOrigin.PLUGIN_DRAFT_CONFIRMED
        source == RunSource.AUTOMATION -> PolicyOrigin.AUTOMATION_TASK
        else -> PolicyOrigin.LOCAL_USER
    }

    internal fun dataSensitivityForTool(toolName: String, boundary: RunDataBoundary): DataSensitivity =
        if (MailCapabilityBusAdapter.dataSensitivityFor(toolName) == DataSensitivity.PRIVATE_READ_ONLY) {
            DataSensitivity.PRIVATE_READ_ONLY
        } else {
            boundary.sensitivity()
        }

    internal fun dataSensitivityForTool(
        toolName: String,
        arguments: JSONObject,
        boundary: RunDataBoundary,
    ): DataSensitivity = if (isBrowserCookieExportCall(toolName, arguments)) {
        DataSensitivity.PRIVATE_READ_ONLY
    } else {
        dataSensitivityForTool(toolName, boundary)
    }

    internal fun isBrowserCookieExportCall(toolName: String, arguments: JSONObject): Boolean =
        toolName == "browser_use" && arguments.optString("action").trim().equals("export_cookies", ignoreCase = true)

    private suspend fun inspectLiveGuiContext(
        context: Context,
        toolName: String,
        arguments: JSONObject,
        observation: (() -> GuiTargetInspector.Observation)?,
    ): LiveGuiContext? {
        if (toolName !in GUI_INTERACTION_TOOLS) return null
        guiContextInspectorForTests?.let { inspector -> return inspector(context, toolName, arguments) }
        return withContext(Dispatchers.IO) {
            val published = observation?.invoke() ?: GuiTargetInspector.Observation(
                arguments.optInt("display_id", -1).takeIf { it >= 0 } ?: Display.DEFAULT_DISPLAY,
            )
            GuiTargetInspector.inspect(AgentAccessibilityBridge.client(context), arguments, published)
        }
    }

    private fun extractTarget(toolName: String, arguments: JSONObject, fallbackPackage: String? = null): String =
        listOf("path", "url", "to", "account_id", "provider", "folder_id", "package", "packageName", "package_name", "command", "target")
            .firstNotNullOfOrNull { key -> arguments.optString(key).trim().takeIf(String::isNotEmpty) }
            ?: fallbackPackage
            ?: toolName

    private fun extractRecipient(arguments: JSONObject): String? =
        listOf("url", "to", "recipient", "email")
            .firstNotNullOfOrNull { key -> arguments.optString(key).trim().takeIf(String::isNotEmpty) }

    private fun extractPackage(arguments: JSONObject): String? =
        listOf("package", "packageName", "package_name", "app_package", "target_package")
            .firstNotNullOfOrNull { key -> arguments.optString(key).trim().takeIf(String::isNotEmpty) }

    private fun extractButtonLabel(toolName: String, arguments: JSONObject): String? {
        val keys = if (toolName in TEXT_INPUT_GUI_TOOLS) {
            listOf("button", "button_label", "label", "control_label", "target_text")
        } else {
            listOf("button", "button_label", "label", "control_label", "text", "target_text")
        }
        return keys.firstNotNullOfOrNull { key -> arguments.optString(key).trim().takeIf(String::isNotEmpty) }
    }

    private fun externalDescriptor(toolName: String): ToolDescriptor {
        val effect = NexoToolEffectClassifier.classify(toolName)
        val namespace = when {
            toolName in MailCapabilityBusAdapter.TOOL_NAMES -> MailCapabilityBusAdapter.NAMESPACE
            toolName in CloudDriveCapabilityBusAdapter.TOOL_NAMES -> CloudDriveCapabilityBusAdapter.NAMESPACE
            else -> toolName.substringBefore('_', "external")
        }
        val hostKind = when {
            toolName.startsWith("mcp_") -> HostKind.MCP
            toolName.startsWith("plugin__") -> HostKind.PLUGIN
            toolName.startsWith("a2a_") -> HostKind.A2A
            toolName in MailCapabilityBusAdapter.TOOL_NAMES ||
                toolName in CloudDriveCapabilityBusAdapter.TOOL_NAMES -> HostKind.CONNECTOR
            else -> HostKind.NATIVE_ANDROID
        }
        return ToolDescriptor(
            id = toolName,
            namespace = namespace,
            shortDescription = "外部能力 $toolName",
            modelDescription = "外部能力 $toolName",
            inputSchemaRef = "nexo-tool://$toolName/input",
            effectClass = effect,
            replayPolicy = NexoToolEffectClassifier.replayPolicy(effect),
            timeoutMs = 120_000,
            hostKind = hostKind,
        )
    }

    internal fun planModeAllows(
        mode: RunMode?,
        toolName: String,
        localDescriptor: ToolDescriptor?,
        arguments: JSONObject? = null,
    ): Boolean {
        if (mode != RunMode.PLAN) return true
        val args = arguments ?: JSONObject()
        if (NexoToolDescriptors.effects.isProvenReadOnlyCall(toolName, args, localDescriptor, allowFixedTerminalRead = false)) {
            return true
        }
        if (toolName !in PLAN_MODE_CONTROL_TOOLS) return false
        val action = args.optString("action", "status").trim().lowercase()
        return when (toolName) {
            "plan_manage" -> action in setOf("", "status", "revision", "set", "replace")
            "goal_manage" -> action in setOf("", "status", "revision")
            "notepad_manage" -> action in setOf("", "read", "revision")
            else -> false
        }
    }

    private fun workflowTerminalAllows(
        toolName: String,
        arguments: JSONObject,
        localDescriptor: ToolDescriptor,
        effectiveDescriptor: ToolDescriptor,
    ): Boolean {
        if (localDescriptor.effectClass == EffectClass.READ &&
            effectiveDescriptor.effectClass == EffectClass.READ
        ) return true
        if (toolName !in PLAN_MODE_CONTROL_TOOLS) return false
        val action = arguments.optString("action").trim().lowercase()
        return action.isEmpty() || action in TERMINAL_READ_ACTIONS
    }

    private fun workflowPausedAllows(
        toolName: String,
        arguments: JSONObject,
        localDescriptor: ToolDescriptor,
        effectiveDescriptor: ToolDescriptor,
    ): Boolean {
        if (localDescriptor.effectClass == EffectClass.READ &&
            effectiveDescriptor.effectClass == EffectClass.READ
        ) return true
        if (toolName !in PLAN_MODE_CONTROL_TOOLS) return false
        val action = arguments.optString("action").trim().lowercase()
        return when (toolName) {
            "goal_manage" -> when (action) {
                "status", "revision", "revise", "pause", "cancel", "increase_budget" -> true
                "transition" -> arguments.optString("transition").trim().lowercase() in setOf("resume", "fail", "cancel")
                else -> false
            }
            "plan_manage" -> action in setOf("status", "revision", "replace", "adopt")
            "notepad_manage" -> action in setOf("read", "revision")
            else -> false
        }
    }

    private val PLAN_MODE_CONTROL_TOOLS = setOf("goal_manage", "plan_manage", "notepad_manage")
    private val TERMINAL_READ_ACTIONS = setOf("status", "read", "revision")
    private val ROOT_IDENTITY_TOOLS = setOf(
        "terminal", "terminal_job", "terminal_daemon",
        "read_file", "file_sha256", "write_file", "edit_file", "copy_file", "move_file", "delete_file",
        "make_directory", "list_directory", "stat_file", "glob_files", "grep_files",
    )
    private val NEXO_CONTROL_READ_ACTIONS = setOf("list", "search", "get", "audit")
    private val LEARNABLE_EXACT_FILE_TOOLS = setOf("delete_file", "write_file", "edit_file", "copy_file", "move_file", "make_directory")
    internal val GUI_INTERACTION_TOOLS = setOf(
        "tap", "tap_area", "tap_element", "long_press", "long_press_element",
        "click", "click_element", "swipe", "scroll", "scroll_element",
        "type_text", "input_text", "replace_text", "clear_text", "paste_text", "press_key",
    )
    private val TEXT_INPUT_GUI_TOOLS = setOf("type_text", "input_text", "replace_text", "paste_text")
    private val BROWSER_NEVER_READ_ONLY_ACTIONS = setOf(
        "export_cookies", "profile_save", "profile_switch", "profile_list", "profile_delete",
        "macro_record_start", "macro_record_stop", "macro_list", "macro_run", "macro_delete",
    )
    private const val MAIL_POLICY_PACKAGE = "com.android.email"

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
