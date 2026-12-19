package io.github.mangi.nexo.fork.tasks

import io.github.mangi.nexo.agent.capability.A2AToolCallIdentity
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.approval.PolicyEngine
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeHandler
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeRegistry
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeRequest
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeResponse
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalItem
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalStatus
import io.github.zhh_lgtm.nexo.kernel.api.PolicyDecision
import io.github.zhh_lgtm.nexo.kernel.api.PolicyOrigin
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRequest
import java.util.UUID
import org.json.JSONObject

/**
 * Executes deterministic workflow steps (`CLI`, `CAPABILITY`, `PLUGIN2`, `NOTIFY`) with
 * **0 LLM tokens** and mandatory [PolicyEngine] (`PolicyOrigin.AUTOMATION_TASK`) enforcement.
 *
 * Whenever [PolicyEngine] returns [PolicyDecision.AskUser] (including Option B's 4 hard red lines),
 * execution suspends cleanly to [AgentTaskExecutionResult.AuthRequired] (`WAITING_AUTH`) and
 * enqueues a durable item in the Pending Approval Inbox — never bypassing policy.
 */
class DeterministicStepExecutor(
    private val cliRegistry: CliBridgeRegistry,
    private val permissionModeProvider: suspend () -> AgentPermissionMode,
    private val protectedPackagesProvider: suspend () -> Set<String>?,
    private val protectedPackagesUnavailable: PolicyDecision.Deny,
    private val approvals: AutomationStepDecisions,
    private val pendingApprovalEnqueuer: suspend (PendingApprovalItem) -> Unit,
    private val notifyInvoker: suspend (String, String, String) -> Unit,
    private val capabilityMetadata: suspend (WorkflowStep, String) -> AgentTaskExecutionResult,
    private val executeCapability: suspend (WorkflowStep, JSONObject, String) -> AgentTaskExecutionResult,
    private val executePlugin2: suspend (WorkflowStep, JSONObject, String) -> AgentTaskExecutionResult,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private fun resolveCli(step: WorkflowStep) =
        if (step.kind == WorkflowStepKind.CLI) cliRegistry.resolve(step.cliNamespace) else null

    suspend fun evaluatePolicy(
        step: WorkflowStep,
        runId: String,
        explicitUserIntentText: String = "",
    ): Pair<PolicyRequest, PolicyDecision> = evaluatePolicy(step, runId, explicitUserIntentText, resolveCli(step))

    private suspend fun evaluatePolicy(
        step: WorkflowStep,
        runId: String,
        explicitUserIntentText: String,
        handler: CliBridgeHandler?,
    ): Pair<PolicyRequest, PolicyDecision> {
        val protectedPackages = protectedPackagesProvider()
        val descriptor = handler?.descriptor(step)
        val request = DeterministicStepPolicy.request(
            descriptor, step, runId, explicitUserIntentText, protectedPackages.orEmpty(),
        )
        if (protectedPackages == null) return request to protectedPackagesUnavailable
        if (handler != null && descriptor == null) {
            return request to PolicyDecision.Deny("CLI_COMMAND_UNDECLARED", "CLI 动作声明缺失或不唯一")
        }
        val mode = permissionModeProvider()
        return request to PolicyEngine.evaluate(request, mode)
    }

    suspend fun readStepDecision(
        runId: String, ticket: String, step: WorkflowStep, prompt: String,
    ): StepDecision? {
        val digest = A2AToolCallIdentity.canonicalArgumentsDigest(DeterministicStepPolicy.parseArgs(step.actionArgsJson))
        val (request, decision) = evaluatePolicy(step, runId, prompt)
        if (decision is PolicyDecision.Deny) return null
        val call = AutomationStepApproval(
            runId, step.id, request.actionName, digest, request.risk,
            (decision as? PolicyDecision.AskUser)?.redLine,
        )
        return approvals.readDecision(call, ticket)
    }

    /** Recheck immediately before preview. Never consume grants or enqueue an approval. */
    suspend fun executeReadOnly(
        step: WorkflowStep,
        runId: String,
        explicitUserIntentText: String,
    ): DeterministicStepOutcome {
        val start = System.nanoTime()
        val handler = resolveCli(step)
        val (request, decision) = evaluatePolicy(step, runId, explicitUserIntentText, handler)
        val blocked = AgentTaskExecutionResult.Failed("DRY_RUN_NOT_READ_ONLY", "无法确认此步骤为只读，试运行未执行")
        val result = when {
            decision !is PolicyDecision.Allow || request.effectClass != EffectClass.READ -> blocked
            step.kind == WorkflowStepKind.CLI -> {
                if (!isCurrent(handler, step, request)) blocked
                else invokeDeterministicCli(requireNotNull(handler), step, DeterministicStepPolicy.parseArgs(step.actionArgsJson), runId)
            }
            step.kind == WorkflowStepKind.CAPABILITY &&
                (step.cliAction.equals("status", true) || step.cliAction.equals("inspect", true)) ->
                capabilityMetadata(step, runId)
            // An arbitrary plugin/connector can attach effects even to a command named "read".
            else -> blocked
        }
        return DeterministicStepOutcome(result, elapsedMsSince(start))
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
        val args = try {
            DeterministicStepPolicy.parseArgs(step.actionArgsJson)
        } catch (_: org.json.JSONException) {
            return DeterministicStepOutcome(
                AgentTaskExecutionResult.Failed("INVALID_STEP_ARGS", "确定性步骤参数必须是有效 JSON 对象"),
                elapsedMsSince(startNanos),
            )
        }
        val argsDigest = A2AToolCallIdentity.canonicalArgumentsDigest(args)
        val handler = resolveCli(step)
        val (policyRequest, decision) = evaluatePolicy(step, effectiveTaskRunId, explicitUserIntentText, handler)
        if (decision is PolicyDecision.Deny) {
            return DeterministicStepOutcome(
                result = AgentTaskExecutionResult.Failed(decision.reasonCode, decision.message),
                elapsedMs = elapsedMsSince(startNanos),
                policyDecisionTag = "deny:${decision.reasonCode}",
            )
        }
        val approval = AutomationStepApproval(
            effectiveTaskRunId, step.id, policyRequest.actionName, argsDigest, policyRequest.risk,
            (decision as? PolicyDecision.AskUser)?.redLine,
        )
        if (pendingApprovalId != null || decision is PolicyDecision.AskUser) {
            if (argsDigest.isNotBlank() && approvals.claim(approval, pendingApprovalId)) {
                return DeterministicStepOutcome(
                    result = dispatchStep(step, args, runId, previousOutput, handler, policyRequest),
                    elapsedMs = elapsedMsSince(startNanos),
                    policyDecisionTag = "approved_resume:${pendingApprovalId ?: "run_grant"}",
                )
            }
            // A mode change cannot turn a failed approval lookup into an unconditional Allow.
            if (argsDigest.isBlank() || pendingApprovalId != null) {
                return DeterministicStepOutcome(
                    AgentTaskExecutionResult.Failed("AUTOMATION_APPROVAL_INVALID", "未找到有效的步骤审批"),
                    elapsedMsSince(startNanos),
                )
            }
        }
        if (decision is PolicyDecision.AskUser) {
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
                scopeKey = approval.scopeKey,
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
        check(decision is PolicyDecision.Allow)
        return DeterministicStepOutcome(
            result = dispatchStep(step, args, runId, previousOutput, handler, policyRequest),
            elapsedMs = elapsedMsSince(startNanos),
            policyDecisionTag = decision.auditTag,
        )
    }

    private fun CliBridgeHandler.descriptor(step: WorkflowStep) =
        commands().singleOrNull { it.action.equals(step.cliAction, ignoreCase = true) }
            ?.takeIf { it.namespace.equals(step.cliNamespace, ignoreCase = true) }

    private fun isCurrent(handler: CliBridgeHandler?, step: WorkflowStep, request: PolicyRequest): Boolean {
        val command = handler?.descriptor(step) ?: return false
        if (cliRegistry.resolve(step.cliNamespace) !== handler) return false
        return command.effectClass == request.effectClass && command.policyRisk == request.risk &&
            command.dataSensitivity == request.dataSensitivity
    }

    private suspend fun dispatchStep(
        step: WorkflowStep,
        args: JSONObject,
        runId: String,
        previousOutput: String,
        handler: CliBridgeHandler?,
        request: PolicyRequest,
    ): AgentTaskExecutionResult = when (step.kind) {
        WorkflowStepKind.CLI -> when {
            handler == null -> AgentTaskExecutionResult.Failed(
                "CLI_NAMESPACE_NOT_FOUND", "未找到 CLI 命名空间：${step.cliNamespace}",
            )
            !isCurrent(handler, step, request) -> AgentTaskExecutionResult.Failed(
                "CLI_COMMAND_CHANGED", "CLI 动作声明缺失或已变化，未执行操作",
            )
            else -> invokeDeterministicCli(handler, step, args, runId)
        }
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

    private fun elapsedMsSince(startNanos: Long): Long =
        ((System.nanoTime() - startNanos).coerceAtLeast(0L)) / 1_000_000L

    companion object {
        private const val PENDING_APPROVAL_TTL_MS = 24L * 60L * 60L * 1_000L
    }
}

suspend fun invokeDeterministicCli(
    handler: CliBridgeHandler,
    step: WorkflowStep,
    args: JSONObject,
    runId: String,
): AgentTaskExecutionResult {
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
