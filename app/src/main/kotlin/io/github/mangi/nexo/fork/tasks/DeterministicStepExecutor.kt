package io.github.mangi.nexo.fork.tasks

import android.content.Context
import io.github.mangi.nexo.agent.approval.PendingApprovalInboxRepository
import io.github.mangi.nexo.agent.approval.PendingApprovalNotifier
import io.github.mangi.nexo.agent.approval.RunSessionApprovalGrants
import io.github.mangi.nexo.agent.capability.A2AToolCallIdentity
import io.github.mangi.nexo.agent.capability.ApiConnectorSnapshot
import io.github.mangi.nexo.agent.capability.NexoRunHosts
import io.github.mangi.nexo.agent.capability.RunHostBinding
import io.github.mangi.nexo.agent.capability.UnifiedCapabilityBusRegistry
import io.github.mangi.nexo.agent.cli.NexoCliBridgeRegistryImpl
import io.github.mangi.nexo.agent.connector.CloudDriveCapabilityBusAdapter
import io.github.mangi.nexo.agent.connector.CloudDriveRunSnapshot
import io.github.mangi.nexo.agent.connector.ConnectorTool
import io.github.mangi.nexo.agent.connector.MailCapabilityBusAdapter
import io.github.mangi.nexo.agent.connector.MailRunSnapshot
import io.github.mangi.nexo.agent.mcp.McpRunSnapshot
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.permission.AgentPermissionPolicy
import io.github.mangi.nexo.agent.plugin2.Plugin2InvocationDenied
import io.github.mangi.nexo.agent.plugin2.Plugin2RuntimeManager
import io.github.zhh_lgtm.nexo.application.api.CapabilityActivation
import io.github.zhh_lgtm.nexo.application.api.CapabilityDirectory
import io.github.zhh_lgtm.nexo.application.api.CapabilitySummary
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.approval.PolicyEngine
import io.github.zhh_lgtm.nexo.kernel.api.CapabilityBusKind
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeRegistry
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeRequest
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeResponse
import io.github.zhh_lgtm.nexo.kernel.api.DataSensitivity
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalItem
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalStatus
import io.github.zhh_lgtm.nexo.kernel.api.PolicyDecision
import io.github.zhh_lgtm.nexo.kernel.api.PolicyOrigin
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRequest
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRisk
import io.github.zhh_lgtm.nexo.kernel.api.ToolDescriptor
import io.github.zhh_lgtm.nexo.kernel.api.UnifiedCapabilityRegistration
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import org.json.JSONObject

/**
 * Executes deterministic workflow steps (`CLI`, `CAPABILITY`, `PLUGIN2`, `NOTIFY`) with
 * **0 LLM tokens** and mandatory [PolicyEngine] (`PolicyOrigin.AUTOMATION_TASK`) enforcement.
 *
 * Whenever [PolicyEngine] returns [PolicyDecision.AskUser] (including Option B's 4 hard red lines),
 * execution suspends cleanly to [AgentTaskExecutionResult.AuthRequired] (`WAITING_AUTH`) and
 * enqueues a durable item in the Pending Approval Inbox — never bypassing policy.
 */
internal class DeterministicStepExecutor(
    private val context: Context,
    private val cliRegistry: CliBridgeRegistry = NexoCliBridgeRegistryImpl.shared,
    private val permissionModeProvider: suspend () -> AgentPermissionMode = { AgentPermissionPolicy.mode() },
    private val capabilityRegistrationsProvider: suspend () -> List<UnifiedCapabilityRegistration> = {
        UnifiedCapabilityBusRegistry.registrationsSuspend(context.applicationContext)
    },
    private val capabilityInvoker: (suspend (WorkflowStep, JSONObject, String) -> AgentTaskExecutionResult)? = null,
    private val pluginInvoker: suspend (String, String, JSONObject, String) -> JSONObject = { pluginId, action, args, runId ->
        Plugin2RuntimeManager.get(context.applicationContext)
            .invocationBus
            .invokeScheduledAction(
                pluginId = pluginId,
                handlerOrTool = action,
                args = args,
                taskRunId = runId,
            )
    },
    private val notifyInvoker: suspend (String, String, String) -> Unit = { runId, title, text ->
        AutomationNotifications.show(context.applicationContext, runId, title, text)
    },
    private val pendingApprovalEnqueuer: suspend (PendingApprovalItem) -> Unit = { item ->
        runCatching {
            val app = context.applicationContext ?: context
            PendingApprovalInboxRepository(app).enqueue(item)
            PendingApprovalNotifier.notifyPending(app, item)
        }
    },
    private val protectedPackagesProvider: suspend () -> Set<String> = { AgentPermissionPolicy.protectedPackages() },
    private val pendingApprovalFinder: suspend (String) -> PendingApprovalItem? = { approvalId ->
        runCatching {
            val app = context.applicationContext ?: context
            PendingApprovalInboxRepository(app).find(approvalId)
        }.getOrNull()
    },
    private val runHostBindingsProvider: (suspend (UnifiedCapabilityRegistration) -> List<RunHostBinding>)? = null,
    private val genericConnectorInvoker: (suspend (JSONObject) -> JSONObject)? = null,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    fun buildPolicyRequest(
        step: WorkflowStep,
        runId: String,
        explicitUserIntentText: String = "",
        protectedPackages: Set<String> = emptySet(),
    ): PolicyRequest {
        val args = parseArgs(step.actionArgsJson)
        val (actionName, effect, risk, sensitivity, target) = when (step.kind) {
            WorkflowStepKind.CLI -> {
                val cmd = cliRegistry.resolve(step.cliNamespace)
                    ?.commands()
                    ?.firstOrNull { it.action.equals(step.cliAction, ignoreCase = true) }
                val eff = cmd?.effectClass ?: inferEffectFromAction(step.cliAction)
                val r = cmd?.policyRisk ?: PolicyRisk.fromEffectClass(eff)
                val sens = cmd?.dataSensitivity ?: DataSensitivity.NORMAL
                StepPolicyMeta(
                    actionName = "cli:${step.cliNamespace}.${step.cliAction}",
                    effect = eff,
                    risk = r,
                    sensitivity = sens,
                    target = "${step.cliNamespace}.${step.cliAction}",
                )
            }
            WorkflowStepKind.CAPABILITY -> {
                val action = step.cliAction.ifBlank { "invoke" }
                val eff = inferCapabilityEffect(step.capabilityId, action)
                StepPolicyMeta(
                    actionName = "capability:${step.capabilityId}:$action",
                    effect = eff,
                    risk = PolicyRisk.fromEffectClass(eff),
                    sensitivity = inferDataSensitivity(args),
                    target = step.capabilityId,
                )
            }
            WorkflowStepKind.PLUGIN2 -> {
                val eff = inferEffectFromAction(step.cliAction)
                StepPolicyMeta(
                    actionName = "plugin2:${step.pluginId}.${step.cliAction}",
                    effect = eff,
                    risk = PolicyRisk.fromEffectClass(eff),
                    sensitivity = inferDataSensitivity(args),
                    target = "${step.pluginId}.${step.cliAction}",
                )
            }
            WorkflowStepKind.NOTIFY -> StepPolicyMeta(
                actionName = "automation_notify",
                effect = EffectClass.READ,
                risk = PolicyRisk.READ_ONLY,
                sensitivity = DataSensitivity.NORMAL,
                target = step.title.ifBlank { "local_notification" },
            )
            else -> StepPolicyMeta(
                actionName = step.kind.name.lowercase(),
                effect = EffectClass.NON_IDEMPOTENT_WRITE,
                risk = PolicyRisk.STANDARD_WRITE,
                sensitivity = DataSensitivity.NORMAL,
                target = step.id,
            )
        }
        val extraTags = buildSet {
            if (args.optBoolean("socialSend", false) ||
                step.capabilityId.contains("mail", ignoreCase = true) && step.cliAction.equals("send", ignoreCase = true) ||
                step.capabilityId.contains("social", ignoreCase = true)
            ) {
                add("social_send")
            }
            if (args.optBoolean("financial", false)) {
                add("financial_ui")
                add("payment_submit")
            }
        }
        val targetPackage = args.optString("packageName")
            .ifBlank { args.optString("targetPackage") }
            .ifBlank { args.optString("package") }
            .takeIf(String::isNotBlank)
            ?: if ("social_send" in extraTags) MAIL_POLICY_PACKAGE else null
        val urlOrRecipient = args.optString("url")
            .ifBlank { args.optString("recipient") }
            .ifBlank { args.optString("to") }
            .ifBlank { args.optString("endpoint") }
            .takeIf(String::isNotBlank)
        val buttonLabel = args.optString("buttonLabel")
            .ifBlank { args.optString("controlLabel") }
            .takeIf(String::isNotBlank)
        return PolicyRequest(
            origin = PolicyOrigin.AUTOMATION_TASK,
            actionName = actionName,
            risk = risk,
            effectClass = effect,
            dataSensitivity = sensitivity,
            runId = runId,
            actorLabel = "后台确定性自动化步骤（${step.title}）",
            target = target,
            summary = step.title.ifBlank { actionName },
            argumentsSummary = args.toString().take(1_000),
            targetPackage = targetPackage,
            buttonOrControlLabel = buttonLabel,
            urlOrRecipient = urlOrRecipient,
            protectedPackages = protectedPackages,
            explicitUserIntentText = explicitUserIntentText,
            isProtectedRoot = args.optBoolean("root", false),
            extraTags = extraTags,
        )
    }

    suspend fun evaluatePolicy(
        step: WorkflowStep,
        runId: String,
        explicitUserIntentText: String = "",
    ): Pair<PolicyRequest, PolicyDecision> {
        val protectedPackages = protectedPackagesProvider()
        val request = buildPolicyRequest(step, runId, explicitUserIntentText, protectedPackages)
        val mode = permissionModeProvider()
        return request to PolicyEngine.evaluate(request, mode)
    }

    suspend fun execute(
        step: WorkflowStep,
        runId: String,
        previousOutput: String = "",
        explicitUserIntentText: String = "",
        taskRunId: String = runId,
        pendingApprovalId: String? = null,
    ): DeterministicStepOutcome {
        val startNanos = System.nanoTime()
        val effectiveTaskRunId = taskRunId.ifBlank { runId }
        val args = parseArgs(step.actionArgsJson)
        val argsDigest = A2AToolCallIdentity.canonicalArgumentsDigest(args)
        val (policyRequest, decision) = evaluatePolicy(step, effectiveTaskRunId, explicitUserIntentText)
        val stepScopeKey = "${step.id}:${policyRequest.actionName}"
        when (decision) {
            is PolicyDecision.Deny -> {
                return DeterministicStepOutcome(
                    result = AgentTaskExecutionResult.Failed(decision.reasonCode, decision.message),
                    elapsedMs = elapsedMsSince(startNanos),
                    tokensUsed = 0,
                    policyDecisionTag = "deny:${decision.reasonCode}",
                )
            }
            is PolicyDecision.AskUser -> {
                val approvedOnResume = consumeGrantedApproval(
                    taskRunId = effectiveTaskRunId,
                    toolName = policyRequest.actionName,
                    argsDigest = argsDigest,
                    stepScopeKey = stepScopeKey,
                    pendingApprovalId = pendingApprovalId,
                    isRedLine = decision.redLine != null,
                )
                if (approvedOnResume) {
                    val result = dispatchStep(step, args, runId, previousOutput)
                    return DeterministicStepOutcome(
                        result = result,
                        elapsedMs = elapsedMsSince(startNanos),
                        tokensUsed = 0,
                        policyDecisionTag = "approved_resume:${pendingApprovalId ?: "session_grant"}",
                    )
                }
                val now = clock()
                val approvalId = "auto-appr-${UUID.randomUUID()}"
                val item = PendingApprovalItem(
                    approvalId = approvalId,
                    runId = effectiveTaskRunId,
                    toolName = policyRequest.actionName,
                    origin = PolicyOrigin.AUTOMATION_TASK,
                    risk = policyRequest.risk,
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
                    toolCallId = step.id,
                    argumentsDigest = argsDigest,
                    scopeKey = stepScopeKey,
                    createdAtMs = now,
                    expiresAtMs = now + PENDING_APPROVAL_TTL_MS,
                )
                pendingApprovalEnqueuer(item)
                val reason = "${decision.title}：${decision.reason} [approvalId=$approvalId]"
                return DeterministicStepOutcome(
                    result = AgentTaskExecutionResult.AuthRequired(reason, approvalId = approvalId),
                    elapsedMs = elapsedMsSince(startNanos),
                    tokensUsed = 0,
                    policyDecisionTag = "ask:${decision.reasonCode}",
                    approvalId = approvalId,
                )
            }
            is PolicyDecision.Allow -> {
                val result = dispatchStep(step, args, runId, previousOutput)
                return DeterministicStepOutcome(
                    result = result,
                    elapsedMs = elapsedMsSince(startNanos),
                    tokensUsed = 0,
                    policyDecisionTag = decision.auditTag,
                )
            }
        }
    }

    private suspend fun dispatchStep(
        step: WorkflowStep,
        args: JSONObject,
        runId: String,
        previousOutput: String,
    ): AgentTaskExecutionResult = when (step.kind) {
        WorkflowStepKind.CLI -> executeCli(step, args, runId)
        WorkflowStepKind.CAPABILITY -> executeCapability(step, args, runId)
        WorkflowStepKind.PLUGIN2 -> executePlugin2(step, args, runId)
        WorkflowStepKind.NOTIFY -> {
            val text = step.prompt.ifBlank { previousOutput.take(2_000) }
            notifyInvoker(runId, step.title, text)
            AgentTaskExecutionResult.Succeeded("notify:$runId:${step.id}", text)
        }
        else -> AgentTaskExecutionResult.Failed(
            "UNSUPPORTED_DETERMINISTIC_STEP",
            "步骤类型 ${step.kind.name} 不属于确定性执行器",
        )
    }

    private suspend fun consumeGrantedApproval(
        taskRunId: String,
        toolName: String,
        argsDigest: String,
        stepScopeKey: String,
        pendingApprovalId: String?,
        isRedLine: Boolean,
    ): Boolean {
        if (RunSessionApprovalGrants.consumeOnce(taskRunId, toolName, argsDigest)) {
            pendingApprovalId?.let(consumedDurableApprovals::add)
            return true
        }
        if (!isRedLine && RunSessionApprovalGrants.isGrantedForRun(taskRunId, toolName, stepScopeKey)) {
            return true
        }
        val approvalId = pendingApprovalId?.takeIf(String::isNotBlank) ?: return false
        val persisted = pendingApprovalFinder(approvalId) ?: return false
        if (persisted.runId != taskRunId || persisted.toolName != toolName) return false
        if (!persisted.argumentsDigest.isNullOrBlank() && persisted.argumentsDigest != argsDigest) return false
        return when (persisted.status) {
            PendingApprovalStatus.APPROVED_RUN -> !isRedLine
            PendingApprovalStatus.APPROVED_ONCE -> consumedDurableApprovals.add(approvalId)
            else -> false
        }
    }

    private suspend fun executeCli(
        step: WorkflowStep,
        args: JSONObject,
        runId: String,
    ): AgentTaskExecutionResult {
        val handler = cliRegistry.resolve(step.cliNamespace)
            ?: return AgentTaskExecutionResult.Failed(
                "CLI_NAMESPACE_NOT_FOUND",
                "未找到 CLI 命名空间：${step.cliNamespace}",
            )
        val argMap = linkedMapOf<String, String>()
        val keys = args.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val value = args.opt(key)
            if (value != null && value !== JSONObject.NULL) {
                argMap[key] = value.toString()
            }
        }
        val response = handler.handle(
            CliBridgeRequest(
                namespace = step.cliNamespace,
                action = step.cliAction,
                args = argMap,
                origin = PolicyOrigin.AUTOMATION_TASK,
                runId = runId,
                jsonOutput = true,
            ),
        )
        return when {
            response.ok -> AgentTaskExecutionResult.Succeeded(
                resultRef = "cli:${step.cliNamespace}.${step.cliAction}:$runId",
                output = response.payloadJson.ifBlank { response.message },
            )
            response.exitCode == CliBridgeResponse.EXIT_APPROVAL_REQUIRED ->
                AgentTaskExecutionResult.AuthRequired(
                    response.message.ifBlank { "CLI 动作需要用户审批（${response.approvalId.orEmpty()}）" },
                )
            else -> AgentTaskExecutionResult.Failed(
                code = response.errorCode?.takeIf(String::isNotBlank) ?: "CLI_STEP_FAILED",
                message = response.message.ifBlank { "CLI 执行失败（exit=${response.exitCode}）" },
            )
        }
    }

    private suspend fun executeCapability(
        step: WorkflowStep,
        args: JSONObject,
        runId: String,
    ): AgentTaskExecutionResult {
        capabilityInvoker?.let { return it(step, args, runId) }
        val registrations = capabilityRegistrationsProvider()
        val target = registrations.firstOrNull {
            it.registrationId.equals(step.capabilityId, ignoreCase = true) ||
                step.capabilityId in it.toolIds
        } ?: return AgentTaskExecutionResult.Failed(
            "CAPABILITY_NOT_FOUND",
            "统一能力总线未找到能力：${step.capabilityId}",
        )
        if (!target.readyForDispatch) {
            return AgentTaskExecutionResult.Failed(
                "CAPABILITY_NOT_READY",
                "能力 ${target.displayName} 当前不可用（状态：${target.healthStatus}）",
            )
        }
        val action = step.cliAction.ifBlank { "status" }
        if (action.equals("status", ignoreCase = true) || action.equals("inspect", ignoreCase = true)) {
            return AgentTaskExecutionResult.Succeeded(
                resultRef = "capability:${target.registrationId}:$runId",
                output = UnifiedCapabilityBusRegistry.toJson(target).toString(),
            )
        }
        if (target.kind == CapabilityBusKind.PLUGIN2 || target.registrationId.startsWith("plugin2:")) {
            val pluginId = target.metadata["plugin_id"] ?: target.registrationId.removePrefix("plugin2:")
            return executePlugin2(step.copy(pluginId = pluginId, cliAction = action), args, runId)
        }
        val cliHandler = cliRegistry.resolve(target.namespace)
        if (cliHandler != null && cliHandler.commands().any { it.action.equals(action, ignoreCase = true) }) {
            return executeCli(step.copy(cliNamespace = target.namespace, cliAction = action), args, runId)
        }
        return executeRegisteredCapability(target, step, action, args, runId)
    }

    private suspend fun executeRegisteredCapability(
        target: UnifiedCapabilityRegistration,
        step: WorkflowStep,
        action: String,
        args: JSONObject,
        runId: String,
    ): AgentTaskExecutionResult {
        if (target.kind == CapabilityBusKind.GENERIC_CONNECTOR) {
            return executeGenericConnector(target, action, args, runId)
        }
        val bindings = loadRunHostBindings(target)
        if (bindings.isEmpty()) {
            return AgentTaskExecutionResult.Failed(
                "UNSUPPORTED_CAPABILITY_EXECUTION",
                "能力 ${target.displayName} 未提供可执行宿主绑定，无法执行动作：$action",
            )
        }
        val (resolvedToolName, payloadArgs) = resolveCapabilityToolCall(target, step, action, args, bindings)
            ?: return AgentTaskExecutionResult.Failed(
                "UNSUPPORTED_CAPABILITY_EXECUTION",
                "能力 ${target.displayName} 不支持确定性动作：$action",
            )
        val hosts = NexoRunHosts(native = EMPTY_CAPABILITY_DIRECTORY, bindings = bindings)
        return try {
            val call = AgentToolProtocol.ToolCall(
                id = "det-cap-$runId-${step.id}",
                name = resolvedToolName,
                argumentsJson = payloadArgs.toString(),
            )
            val result = hosts.execute(call)
            val parsed = runCatching { JSONObject(result.content) }.getOrNull()
            if (parsed?.optBoolean("ok", true) == false) {
                AgentTaskExecutionResult.Failed(
                    code = parsed.optString("code").ifBlank { "CAPABILITY_EXECUTION_FAILED" },
                    message = parsed.optString("message")
                        .ifBlank { parsed.optString("error") }
                        .ifBlank { result.content.take(240) },
                )
            } else {
                AgentTaskExecutionResult.Succeeded(
                    resultRef = "capability:${target.registrationId}:$resolvedToolName:$runId",
                    output = result.content,
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (err: Throwable) {
            AgentTaskExecutionResult.Failed(
                code = "CAPABILITY_EXECUTION_FAILED",
                message = err.message ?: err.javaClass.simpleName,
            )
        } finally {
            hosts.close()
        }
    }

    private suspend fun executeGenericConnector(
        target: UnifiedCapabilityRegistration,
        action: String,
        args: JSONObject,
        runId: String,
    ): AgentTaskExecutionResult = try {
        val payload = JSONObject(args.toString())
        target.metadata["connector_id"]?.takeIf(String::isNotBlank)?.let { id ->
            if (!payload.has("connection_id")) payload.put("connection_id", id)
        }
        target.metadata["protocol"]?.takeIf(String::isNotBlank)?.let { proto ->
            if (!payload.has("protocol")) payload.put("protocol", proto)
        }
        if (!payload.has("capability") && action.isNotBlank()) {
            payload.put("capability", action)
        }
        val response = genericConnectorInvoker?.invoke(payload)
            ?: ConnectorTool.execute(context.applicationContext ?: context, payload)
        if (response.optBoolean("ok", true)) {
            AgentTaskExecutionResult.Succeeded(
                resultRef = "capability:${target.registrationId}:$action:$runId",
                output = response.toString(),
            )
        } else {
            AgentTaskExecutionResult.Failed(
                code = response.optString("code").ifBlank { "CONNECTOR_EXECUTION_FAILED" },
                message = response.optString("message").ifBlank { response.optString("error").ifBlank { response.toString() } },
            )
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (err: Throwable) {
        AgentTaskExecutionResult.Failed(
            code = "CONNECTOR_EXECUTION_FAILED",
            message = err.message ?: err.javaClass.simpleName,
        )
    }

    private suspend fun loadRunHostBindings(target: UnifiedCapabilityRegistration): List<RunHostBinding> {
        runHostBindingsProvider?.let { return it(target) }
        val app = context.applicationContext ?: context
        return when (target.kind) {
            CapabilityBusKind.MAIL -> MailRunSnapshot.load(app).bindings(app)
            CapabilityBusKind.CLOUD_DRIVE -> CloudDriveRunSnapshot.load(app).bindings(app)
            CapabilityBusKind.OPENAPI -> ApiConnectorSnapshot.load(app).bindings(app)
            CapabilityBusKind.MCP_HTTP, CapabilityBusKind.MCP_STDIO -> McpRunSnapshot.load().bindings()
            else -> emptyList()
        }
    }

    private fun resolveCapabilityToolCall(
        target: UnifiedCapabilityRegistration,
        step: WorkflowStep,
        action: String,
        args: JSONObject,
        bindings: List<RunHostBinding>,
    ): Pair<String, JSONObject>? {
        val availableIds = bindings.flatMap { it.tools }.map { it.id }
        val payload = JSONObject(args.toString())
        val normalizedAction = action.trim().lowercase()
        val candidateNames = buildList {
            if (step.capabilityId in availableIds) add(step.capabilityId)
            if (action.isNotBlank()) add(action.trim())
            when (target.kind) {
                CapabilityBusKind.MAIL -> {
                    when (normalizedAction) {
                        "list_accounts", "list", "accounts" -> add(MailCapabilityBusAdapter.TOOL_LIST_ACCOUNTS)
                        "check_inbox", "check", "inbox" -> add(MailCapabilityBusAdapter.TOOL_CHECK_INBOX)
                        "send", "send_mail", "send_email" -> add(MailCapabilityBusAdapter.TOOL_SEND)
                    }
                    if (!payload.has("account_id")) {
                        target.metadata["preset_id"]?.takeIf(String::isNotBlank)?.let { payload.put("account_id", it) }
                    }
                }
                CapabilityBusKind.CLOUD_DRIVE -> {
                    when (normalizedAction) {
                        "status", "info" -> add(CloudDriveCapabilityBusAdapter.TOOL_STATUS)
                        "list_folder", "list", "files" -> add(CloudDriveCapabilityBusAdapter.TOOL_LIST_FOLDER)
                    }
                    if (!payload.has("provider")) {
                        target.metadata["provider"]?.takeIf(String::isNotBlank)?.let { payload.put("provider", it) }
                    }
                }
                CapabilityBusKind.OPENAPI -> {
                    val connectorId = target.metadata["connector_id"]
                        ?: target.registrationId.removePrefix("openapi:")
                    if (connectorId.isNotBlank() && action.isNotBlank()) {
                        add(ApiConnectorSnapshot.modelToolName(connectorId, action))
                    }
                }
                CapabilityBusKind.MCP_HTTP, CapabilityBusKind.MCP_STDIO -> {
                    val suffixMatch = availableIds.firstOrNull { id ->
                        id.equals(action, ignoreCase = true) || id.endsWith("_$action", ignoreCase = true)
                    }
                    if (suffixMatch != null) add(suffixMatch)
                }
                else -> Unit
            }
        }
        val matched = candidateNames.firstOrNull { candidate ->
            availableIds.any { it.equals(candidate, ignoreCase = true) }
        }?.let { candidate ->
            availableIds.first { it.equals(candidate, ignoreCase = true) }
        } ?: return null
        return matched to payload
    }

    private suspend fun executePlugin2(
        step: WorkflowStep,
        args: JSONObject,
        runId: String,
    ): AgentTaskExecutionResult = runCatching {
        val out = pluginInvoker(step.pluginId, step.cliAction, args, runId)
        AgentTaskExecutionResult.Succeeded(
            resultRef = "plugin2:${step.pluginId}:${step.cliAction}:$runId",
            output = out.optString("text").ifBlank { out.toString() },
        )
    }.getOrElse { err ->
        val code = (err as? Plugin2InvocationDenied)?.code ?: "PLUGIN2_STEP_FAILED"
        AgentTaskExecutionResult.Failed(code = code, message = err.message ?: code)
    }

    private fun parseArgs(raw: String): JSONObject =
        runCatching { if (raw.isBlank()) JSONObject() else JSONObject(raw) }.getOrDefault(JSONObject())

    private fun inferEffectFromAction(action: String): EffectClass {
        val lower = action.trim().lowercase()
        return when {
            lower in READ_ACTIONS -> EffectClass.READ
            lower in DESTRUCTIVE_ACTIONS -> EffectClass.DESTRUCTIVE
            lower in EXTERNAL_ACTIONS -> EffectClass.EXTERNAL_SIDE_EFFECT
            else -> EffectClass.NON_IDEMPOTENT_WRITE
        }
    }

    private fun inferCapabilityEffect(capabilityId: String, action: String): EffectClass {
        val lowerAction = action.trim().lowercase()
        if (lowerAction in READ_ACTIONS) return EffectClass.READ
        val lowerCap = capabilityId.lowercase()
        if (lowerCap.startsWith("mail:") || lowerCap.startsWith("openapi:") || lowerCap.startsWith("mcp:")) {
            return EffectClass.EXTERNAL_SIDE_EFFECT
        }
        return inferEffectFromAction(lowerAction)
    }

    private fun inferDataSensitivity(args: JSONObject): DataSensitivity {
        val sensitivity = args.optString("dataSensitivity").trim()
        if (sensitivity.equals(DataSensitivity.PRIVATE_READ_ONLY.wireValue, ignoreCase = true) ||
            args.optBoolean("containsSensitiveData", false)
        ) {
            return DataSensitivity.PRIVATE_READ_ONLY
        }
        return DataSensitivity.NORMAL
    }

    private fun elapsedMsSince(startNanos: Long): Long =
        ((System.nanoTime() - startNanos).coerceAtLeast(0L)) / 1_000_000L

    private data class StepPolicyMeta(
        val actionName: String,
        val effect: EffectClass,
        val risk: PolicyRisk,
        val sensitivity: DataSensitivity,
        val target: String,
    )

    companion object {
        private const val MAIL_POLICY_PACKAGE = "com.android.email"
        private const val PENDING_APPROVAL_TTL_MS = 24L * 60L * 60L * 1_000L
        private val READ_ACTIONS = setOf("list", "status", "get", "read", "inspect", "search", "bus", "query", "info")
        private val DESTRUCTIVE_ACTIONS = setOf("delete", "remove", "wipe", "uninstall", "format", "purge", "clear_all")
        private val EXTERNAL_ACTIONS = setOf("send", "post", "publish", "upload", "webhook", "transfer", "pay")
        private val consumedDurableApprovals = ConcurrentHashMap.newKeySet<String>()

        private val EMPTY_CAPABILITY_DIRECTORY = object : CapabilityDirectory {
            override fun list(query: String): List<CapabilitySummary> = emptyList()
            override fun describe(toolId: String): ToolDescriptor? = null
            override fun activate(toolId: String, expiresAt: Long): CapabilityActivation =
                error("No native capabilities in deterministic host dispatch")
        }

        internal fun clearConsumedApprovalsForTests() {
            consumedDurableApprovals.clear()
        }
    }
}
