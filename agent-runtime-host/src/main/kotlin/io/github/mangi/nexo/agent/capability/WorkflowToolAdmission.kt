package io.github.mangi.nexo.agent.capability

import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.agent.workflow.WorkflowRunPolicyEngine
import io.github.mangi.nexo.agent.workflow.WorkflowStoreEngine
import io.github.zhh_lgtm.nexo.application.api.CapabilityAuthorization
import io.github.zhh_lgtm.nexo.kernel.api.RunMode
import io.github.zhh_lgtm.nexo.kernel.api.RunRequest
import io.github.zhh_lgtm.nexo.kernel.api.RunSource
import org.json.JSONObject

/** One authorization attempt keeps its original workflow owner while reading fresh pause and stage state. */
internal class WorkflowToolAdmission(
    private val policy: ToolExecutionPolicy,
    private val controller: AgentRunController,
    private val toolName: String,
    private val arguments: JSONObject,
    resolution: ToolExecutionPolicy.Resolution,
    requestIdentity: RunRequest,
    private val workflowScopeId: String?,
    private val store: () -> WorkflowStoreEngine,
) {
    private val localDescriptor = resolution.local
    private val effectiveDescriptor = resolution.effective
    private val requestMode = requestIdentity.mode
    private val executingMode = controller.executionIdentity?.mode
    private val goalScopedRun = requestMode == RunMode.GOAL || executingMode == RunMode.GOAL ||
        controller.workflowPolicy?.mode == RunMode.GOAL ||
        (controller.executionIdentity?.source ?: requestIdentity.source) == RunSource.GOAL
    private val runGoalId = controller.executionIdentity?.goalId
    private val pausedGoalId = runGoalId ?: workflowScopeId?.takeIf { goalScopedRun }?.let { scope ->
        runCatching { store().executionSnapshot(scope).goal?.goalId }.getOrNull()
    }
    private val workflowTerminal = controller.isWorkflowTerminal || storedTerminal()

    private fun storedTerminal(): Boolean {
        val scope = workflowScopeId ?: return false
        val goal = runGoalId ?: return false
        return runCatching { store().isTerminalGoal(scope, goal) }.getOrDefault(false)
    }

    private var workflowPolicy: WorkflowRunPolicyEngine? = null
    val workflowEffect by lazy(LazyThreadSafetyMode.NONE) {
        policy.effects.resolveEffectiveClass(
            toolId = toolName,
            arguments = arguments,
            descriptor = effectiveDescriptor,
            allowFixedTerminalRead = false,
        )
    }

    fun initialDenial(): CapabilityAuthorization.Denied? {
        if (workflowTerminal && !policy.workflowTerminalAllows(toolName, arguments, localDescriptor, effectiveDescriptor)) {
            return CapabilityAuthorization.Denied(
                "WORKFLOW_TERMINAL_SIDE_EFFECT_DENIED",
                "目标已进入终态，本 Run 不再执行新的写入或副作用；只读操作仍可继续",
            )
        }
        pausedDenial()?.let { return it }
        workflowPolicy = controller.workflowPolicy
        val workflowPolicy = this.workflowPolicy
        if (workflowPolicy != null && !workflowPolicy.allows(
                toolName,
                workflowEffect,
                arguments,
                child = controller.executionIdentity?.runId?.value?.let { it != workflowPolicy.runId } == true,
                descriptor = effectiveDescriptor,
            )
        ) {
            return CapabilityAuthorization.Denied(
                "WORKFLOW_STAGE_DENIED",
                workflowPolicy.stageDenialReason(toolName, workflowEffect),
            )
        }
        if (workflowPolicy == null && (!policy.planModeAllows(requestMode, toolName, localDescriptor, arguments) ||
                !policy.planModeAllows(executingMode, toolName, localDescriptor, arguments))
        ) {
            return CapabilityAuthorization.Denied(
                "PLAN_MODE_SIDE_EFFECT_DENIED",
                "计划模式只允许只读调研和计划、目标草稿；本次工具未执行",
            )
        }
        return null
    }

    fun denialAfterApproval(): CapabilityAuthorization.Denied? {
        val workflowPolicy = this.workflowPolicy
        pausedDenial()?.let { return it }
        if (workflowPolicy != null && !workflowPolicy.allows(
                toolName,
                workflowEffect,
                arguments,
                child = controller.executionIdentity?.runId?.value?.let { it != workflowPolicy.runId } == true,
                descriptor = effectiveDescriptor,
            )
        ) {
            return CapabilityAuthorization.Denied("WORKFLOW_STAGE_DENIED", "工作流阶段已改变，本次操作未执行。")
        }
        return null
    }

    private fun pausedDenial(): CapabilityAuthorization.Denied? {
        val scope = workflowScopeId ?: return null
        val goal = pausedGoalId ?: return null
        val paused = runCatching { store().isPausedGoal(scope, goal) }.getOrDefault(false)
        if (!paused || policy.workflowPausedAllows(toolName, arguments, localDescriptor, effectiveDescriptor)) return null
        return CapabilityAuthorization.Denied(
            "WORKFLOW_PAUSED_SIDE_EFFECT_DENIED",
            "目标已暂停，本 Run 不再执行新的写入或副作用；只读查询、计划修订和本机确认继续仍可使用",
        )
    }
}
