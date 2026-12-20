package io.github.mangi.nexo.agent.capability

import io.github.mangi.nexo.agent.workflow.GoalPlanNotepadStore
import android.content.Context
import io.github.mangi.nexo.agent.accessibility.AgentAccessibilityBridge
import io.github.mangi.nexo.agent.approval.PendingApprovalNotifier
import io.github.mangi.nexo.agent.device.toolCapabilities
import io.github.mangi.nexo.agent.permission.AgentPermissionPolicy
import io.github.mangi.nexo.agent.runtime.AgentBoundaryStore
import io.github.mangi.nexo.agent.tool.GuiTargetInspector
import io.github.mangi.nexo.fork.a2a.A2AAccessRuntimeGuard
import io.github.mangi.nexo.fork.a2a.A2ADatabase
import org.json.JSONObject

internal val toolExecutionPolicy = ToolExecutionPolicy(NexoToolDescriptors.effects)

internal val NexoExecutionGate = RuntimeExecutionGate(
    policy = toolExecutionPolicy,
    directoryFor = ::appCapabilityDirectory,
    permissions = AgentPermissionPolicy,
    workflowStore = { GoalPlanNotepadStore.get(it) },
    toolAllowed = { AgentBoundaryStore.load().isAllowed(it) },
    capture = { toolCapabilities.capture(it) },
    authorizedPeer = { context, runId, toolName ->
        A2AAccessRuntimeGuard.resolveGrant(context, A2ADatabase.get(context).dao(), runId, toolName)
            .takeIf { it.allowed }?.peerId
    },
    defaultGuiInspection = { context, args -> inspectToolTarget(context, args, null) },
    notifications = PendingApprovalNotifier,
)

internal suspend fun inspectToolTarget(
    context: Context,
    arguments: JSONObject,
    observation: (() -> GuiTargetInspector.Observation)?,
) = GuiTargetInspector.inspectForApproval({ AgentAccessibilityBridge.client(context) }, arguments, observation)
