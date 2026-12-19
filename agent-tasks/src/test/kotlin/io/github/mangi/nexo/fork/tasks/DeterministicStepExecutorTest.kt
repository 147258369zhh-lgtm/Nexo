package io.github.mangi.nexo.fork.tasks

import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeCommand
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeHandler
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeRegistry
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeRequest
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeResponse
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.PolicyDecision
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DeterministicStepExecutorTest {
    private var handled = 0
    private var effect = EffectClass.READ
    private fun handler() = object : CliBridgeHandler {
        override val namespace = "sensor"
        override fun commands() = listOf(CliBridgeCommand(namespace, "read", "Read", effect))
        override suspend fun handle(request: CliBridgeRequest): CliBridgeResponse {
            handled++
            return CliBridgeResponse.ok("{}")
        }
    }
    private var current: CliBridgeHandler = handler()
    private val registry = object : CliBridgeRegistry {
        override fun resolve(namespace: String) = current
        override fun register(handler: CliBridgeHandler) { current = handler }
        override fun unregister(namespace: String) = false
        override fun listCommands() = current.commands()
    }
    private val step = WorkflowStep("id", WorkflowStepKind.CLI, "Read", cliNamespace = "sensor", cliAction = "read")

    private fun executor(beforeAllow: () -> Unit) = DeterministicStepExecutor(
        cliRegistry = registry,
        permissionModeProvider = { beforeAllow(); AgentPermissionMode.FULL_ACCESS },
        protectedPackagesProvider = { emptySet() },
        protectedPackagesUnavailable = PolicyDecision.Deny("UNAVAILABLE", "unavailable"),
        approvals = object : AutomationStepDecisions {
            override suspend fun claim(call: AutomationStepApproval, requestedId: String?) = error("unexpected claim")
            override suspend fun readDecision(call: AutomationStepApproval, ticket: String) = error("unexpected decision")
        },
        pendingApprovalEnqueuer = { error("unexpected approval") },
        notifyInvoker = { _, _, _ -> error("unexpected notification") },
        capabilityMetadata = { _, _ -> error("unexpected metadata") },
        executeCapability = { _, _, _ -> error("unexpected capability") },
        executePlugin2 = { _, _, _ -> error("unexpected plugin") },
    )

    @Test fun replacingNamespaceDuringAuthorizationCannotRedirectDispatch() = runBlocking {
        val outcome = executor { current = handler() }.execute(step, "run")
        assertEquals("CLI_COMMAND_CHANGED", (outcome.result as AgentTaskExecutionResult.Failed).code)
        assertEquals(0, handled)
    }

    @Test fun changedEffectsAreRejectedAndStableReadStillRuns() = runBlocking {
        val changed = executor { effect = EffectClass.DESTRUCTIVE }.execute(step, "run")
        assertEquals("CLI_COMMAND_CHANGED", (changed.result as AgentTaskExecutionResult.Failed).code)
        assertEquals(0, handled)
        effect = EffectClass.READ
        assertTrue(executor {}.execute(step, "run").result is AgentTaskExecutionResult.Succeeded)
        assertEquals(1, handled)
    }
}
