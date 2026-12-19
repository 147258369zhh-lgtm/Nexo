package io.github.mangi.nexo.fork.tasks

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

data class StepDecision(val approved: Boolean, val expiresAt: Long)

/** Validate the exact suspended step before consulting the inbox. Old or ambiguous effects stay untouched. */
internal suspend fun AgentTaskDao.reconcileStepDecisions(
    runner: AgentTaskRunner,
    clock: () -> Long,
    claim: suspend (AgentTaskRunEntity, AgentTaskDefinitionEntity, String, Long) -> Unit,
) {
    for (id in waitingStepIds()) {
        currentCoroutineContext().ensureActive()
        val snapshot = run(id)?.takeIf { it.state == AgentTaskState.WAITING_AUTH } ?: continue
        val definition = definition(snapshot.definitionId) ?: continue
        val (ticket, step) = suspendedStep(snapshot, definition) ?: continue
        val decision = runner.readStepDecision(id, ticket, step, definition.promptTemplate) ?: continue
        val now = clock()
        if (now >= decision.expiresAt) continue
        if (!decision.approved) {
            cancelWaitingApproval(id, ticket, now)
        } else if (definition.enabled || snapshot.idempotencyKey.startsWith("manual:")) {
            claim(snapshot, definition, ticket, decision.expiresAt)
        }
    }
}

internal fun suspendedStep(
    run: AgentTaskRunEntity, definition: AgentTaskDefinitionEntity,
): Pair<String, WorkflowStep>? {
    if (run.state != AgentTaskState.WAITING_AUTH || run.definitionId != definition.id ||
        run.a2aMessageId != null || run.a2aTaskId != null) return null
    return try {
        val checkpoint = WorkflowCheckpoint.parse(run.workflowCheckpointJson)
        val ticket = checkpoint.pendingApprovalId?.takeIf { it.startsWith("auto-appr-") } ?: return null
        // Only a complete cursor emitted by WorkflowCheckpoint.json() is safe to recover automatically.
        if (checkpoint.stepStarted || checkpoint.waitUntil != null || checkpoint.json() != run.workflowCheckpointJson ||
            checkpoint.definitionFingerprint != definition.workflowFingerprint()) return null
        val spec = AutomationSpec.parse(definition.policyJson)
        val step = if (spec.steps.isEmpty()) {
            if (checkpoint.nextStepIndex != 0 || checkpoint.nextIteration != 1) return null
            AutomationPluginAction.parse(definition.policyJson) ?: return null
        } else {
            if (definition.runKind !in setOf(AgentTaskRunKind.CHAT, AgentTaskRunKind.MAINTENANCE)) return null
            spec.steps.getOrNull(checkpoint.nextStepIndex) ?: return null
        }
        if (checkpoint.nextIteration !in 1..step.repeats ||
            step.kind !in setOf(WorkflowStepKind.CLI, WorkflowStepKind.CAPABILITY, WorkflowStepKind.PLUGIN2, WorkflowStepKind.NOTIFY)
        ) return null
        ticket to step
    } catch (_: org.json.JSONException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: IllegalStateException) {
        null
    }
}
