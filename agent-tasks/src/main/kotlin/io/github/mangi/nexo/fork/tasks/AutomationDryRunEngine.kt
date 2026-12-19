package io.github.mangi.nexo.fork.tasks

import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.PolicyDecision
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRequest
import java.time.ZoneId
import org.json.JSONArray
import org.json.JSONObject

enum class DryRunStepOutcomeKind(val wireValue: String) {
    EXECUTED_READ_ONLY("executed_read_only"),
    PREVIEW_WRITE_ALLOWED("preview_write_allowed"),
    WOULD_REQUIRE_APPROVAL("would_require_approval"),
    WOULD_BE_DENIED("would_be_denied"),
    PREVIEW_AI_NODE("preview_ai_node"),
    SKIPPED_BY_CONDITION("skipped_by_condition"),
    PREVIEW_WAIT("preview_wait"),
    FAILED_READ_ONLY("failed_read_only"),
}

data class DryRunStepPreview(
    val stepId: String,
    val title: String,
    val kind: WorkflowStepKind,
    val outcome: DryRunStepOutcomeKind,
    val deterministic: Boolean,
    val tokensUsed: Int = 0,
    val elapsedMs: Long = 0L,
    val summary: String,
    val policyReasonCode: String = "",
    val redLine: String? = null,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("stepId", stepId)
        .put("title", title)
        .put("kind", kind.name)
        .put("outcome", outcome.wireValue)
        .put("deterministic", deterministic)
        .put("tokensUsed", tokensUsed)
        .put("elapsedMs", elapsedMs)
        .put("summary", summary)
        .put("policyReasonCode", policyReasonCode)
        .put("redLine", redLine ?: JSONObject.NULL)
}

data class AutomationDryRunReport(
    val pureDeterministic: Boolean,
    val tokensUsed: Int,
    val totalElapsedMs: Long,
    val conditionEvaluation: DeterministicConditionEvaluation,
    val wakeupPlan: TaskWakeupPlan,
    val steps: List<DryRunStepPreview>,
    val sideEffectsExecuted: Boolean = false,
) {
    val wouldExecute: Boolean
        get() = conditionEvaluation.matched && steps.none { it.outcome == DryRunStepOutcomeKind.WOULD_BE_DENIED }

    fun toJson(): JSONObject = JSONObject()
        .put("ok", true)
        .put("dryRun", true)
        .put("sideEffectsExecuted", sideEffectsExecuted)
        .put("pureDeterministic", pureDeterministic)
        .put("tokensUsed", tokensUsed)
        .put("totalElapsedMs", totalElapsedMs)
        .put("wouldExecute", wouldExecute)
        .put("condition", conditionEvaluation.toTraceJson())
        .put("wakeup", wakeupPlan.toJson())
        .put("steps", JSONArray(steps.map { it.toJson() }))
}

/**
 * Live zero-side-effect dry-run / trial verification engine for Scheduled Tasks.
 *
 * - Evaluates deterministic conditions live (recording real `<10ms` latency and 0 tokens).
 * - Executes strictly read-only deterministic steps (`EffectClass.READ`) live so the user sees real data.
 * - Previews write / plugin / capability steps via the host policy (`AUTOMATION_TASK`) without mutating state.
 * - Previews AI (`AGENT`/`SKILL`) steps without invoking any LLM (0 tokens spent during dry-run).
 */
class AutomationDryRunEngine(
    private val stateProvider: suspend (AutomationCondition) -> AutomationState,
    private val evaluatePolicy: suspend (WorkflowStep, String, String) -> Pair<PolicyRequest, PolicyDecision>,
    private val executeReadOnly: suspend (WorkflowStep, String, String) -> DeterministicStepOutcome,
    private val wakeupPlan: (Long) -> TaskWakeupPlan,
    private val clock: () -> Long = System::currentTimeMillis,
    private val zoneId: ZoneId = ZoneId.systemDefault(),
) {
    suspend fun dryRun(
        spec: AutomationSpec,
        taskPrompt: String = "",
        triggerPayload: JSONObject = JSONObject(),
    ): AutomationDryRunReport {
        val startNanos = System.nanoTime()
        spec.validate()
        val nowMs = clock()
        val deviceState = stateProvider(spec.condition)
        val condEval = DeterministicConditionEvaluator.evaluate(
            condition = spec.condition,
            state = deviceState,
            triggerPayload = triggerPayload,
            nowEpochMs = nowMs,
            zoneId = zoneId,
        )
        val wakeup = wakeupPlan(nowMs)
        val previews = mutableListOf<DryRunStepPreview>()

        if (condEval.matched) {
            var index = 0
            var previousOutput = ""
            val runId = "dryrun-$nowMs"
            while (index < spec.steps.size) {
                val step = spec.steps[index]
                when (step.kind) {
                    WorkflowStepKind.CONDITION -> {
                        val branch = DeterministicConditionEvaluator.evaluate(
                            condition = step.conditions,
                            state = deviceState,
                            triggerPayload = triggerPayload,
                            nowEpochMs = nowMs,
                            zoneId = zoneId,
                        )
                        previews += DryRunStepPreview(
                            stepId = step.id,
                            title = step.title,
                            kind = step.kind,
                            outcome = if (branch.matched) {
                                DryRunStepOutcomeKind.EXECUTED_READ_ONLY
                            } else {
                                DryRunStepOutcomeKind.SKIPPED_BY_CONDITION
                            },
                            deterministic = true,
                            tokensUsed = 0,
                            elapsedMs = branch.elapsedMs,
                            summary = if (branch.matched) "条件成立，进入下一步" else "条件未满足（${branch.reason.orEmpty()}），跳过 ${step.skipOnFalse} 步",
                        )
                        index = if (branch.matched) index + 1 else index + 1 + step.skipOnFalse
                    }
                    WorkflowStepKind.WAIT -> {
                        previews += DryRunStepPreview(
                            stepId = step.id,
                            title = step.title,
                            kind = step.kind,
                            outcome = DryRunStepOutcomeKind.PREVIEW_WAIT,
                            deterministic = true,
                            tokensUsed = 0,
                            summary = "预览等待 ${step.waitSeconds} 秒（试运行不阻塞）",
                        )
                        index++
                    }
                    WorkflowStepKind.NOTIFY -> {
                        val body = step.prompt.ifBlank { previousOutput.ifBlank { taskPrompt } }.take(240)
                        previews += DryRunStepPreview(
                            stepId = step.id,
                            title = step.title,
                            kind = step.kind,
                            outcome = DryRunStepOutcomeKind.PREVIEW_WRITE_ALLOWED,
                            deterministic = true,
                            tokensUsed = 0,
                            summary = "预览发送本地通知：${step.title} — $body",
                            policyReasonCode = "DRY_RUN_NOTIFY_PREVIEW",
                        )
                        index++
                    }
                    WorkflowStepKind.CLI,
                    WorkflowStepKind.CAPABILITY,
                    WorkflowStepKind.PLUGIN2,
                    -> {
                        val (policyReq, decision) = evaluatePolicy(step, runId, taskPrompt)
                        val preview = when (decision) {
                            is PolicyDecision.Deny -> DryRunStepPreview(
                                stepId = step.id,
                                title = step.title,
                                kind = step.kind,
                                outcome = DryRunStepOutcomeKind.WOULD_BE_DENIED,
                                deterministic = true,
                                summary = decision.message,
                                policyReasonCode = decision.reasonCode,
                            )
                            is PolicyDecision.AskUser -> DryRunStepPreview(
                                stepId = step.id,
                                title = step.title,
                                kind = step.kind,
                                outcome = DryRunStepOutcomeKind.WOULD_REQUIRE_APPROVAL,
                                deterministic = true,
                                summary = "${decision.title}：${decision.reason}",
                                policyReasonCode = decision.reasonCode,
                                redLine = decision.redLine?.wireValue,
                            )
                            is PolicyDecision.Allow -> {
                                if (policyReq.effectClass == EffectClass.READ) {
                                    val live = executeReadOnly(step, runId, taskPrompt)
                                    when (val r = live.result) {
                                        is AgentTaskExecutionResult.Succeeded -> {
                                            previousOutput = r.output.take(1_000)
                                            DryRunStepPreview(
                                                stepId = step.id,
                                                title = step.title,
                                                kind = step.kind,
                                                outcome = DryRunStepOutcomeKind.EXECUTED_READ_ONLY,
                                                deterministic = true,
                                                elapsedMs = live.elapsedMs,
                                                summary = r.output.take(400),
                                                policyReasonCode = decision.reasonCode,
                                            )
                                        }
                                        is AgentTaskExecutionResult.Failed -> DryRunStepPreview(
                                            stepId = step.id,
                                            title = step.title,
                                            kind = step.kind,
                                            outcome = DryRunStepOutcomeKind.FAILED_READ_ONLY,
                                            deterministic = true,
                                            elapsedMs = live.elapsedMs,
                                            summary = "${r.code}: ${r.message}",
                                            policyReasonCode = decision.reasonCode,
                                        )
                                        else -> DryRunStepPreview(
                                            stepId = step.id,
                                            title = step.title,
                                            kind = step.kind,
                                            outcome = DryRunStepOutcomeKind.WOULD_REQUIRE_APPROVAL,
                                            deterministic = true,
                                            elapsedMs = live.elapsedMs,
                                            summary = "需要进一步确认",
                                            policyReasonCode = decision.reasonCode,
                                        )
                                    }
                                } else {
                                    DryRunStepPreview(
                                        stepId = step.id,
                                        title = step.title,
                                        kind = step.kind,
                                        outcome = DryRunStepOutcomeKind.PREVIEW_WRITE_ALLOWED,
                                        deterministic = true,
                                        summary = "策略放行（试运行未执行写入副作用）：${policyReq.actionName}",
                                        policyReasonCode = decision.reasonCode,
                                    )
                                }
                            }
                        }
                        previews += preview
                        index++
                    }
                    WorkflowStepKind.AGENT,
                    WorkflowStepKind.SKILL,
                    -> {
                        previews += DryRunStepPreview(
                            stepId = step.id,
                            title = step.title,
                            kind = step.kind,
                            outcome = DryRunStepOutcomeKind.PREVIEW_AI_NODE,
                            deterministic = false,
                            tokensUsed = 0,
                            summary = "预览 AI 节点（target=${step.target}，试运行 0 Token）：${step.prompt.take(160)}",
                        )
                        index++
                    }
                }
            }
        }

        val totalElapsedMs = ((System.nanoTime() - startNanos).coerceAtLeast(0L)) / 1_000_000L
        return AutomationDryRunReport(
            pureDeterministic = spec.isPureDeterministic(),
            tokensUsed = 0,
            totalElapsedMs = totalElapsedMs,
            conditionEvaluation = condEval,
            wakeupPlan = wakeup,
            steps = previews,
            sideEffectsExecuted = false,
        )
    }
}
