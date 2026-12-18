package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.model.AgentModelFailure
import io.github.zhh_lgtm.nexo.application.api.WorkflowSnapshot
import io.github.zhh_lgtm.nexo.application.api.WorkflowStateEngine
import io.github.zhh_lgtm.nexo.kernel.api.RunMode

/** Explicit continuation may reuse a saved workflow only after its older execution is reconciled. */
internal object WorkflowContinuationCheck {
    private val leading = Regex("""^(?:(?:好的|好|行|可以|嗯|ok|yes)\s*[,，。！!\s]*)?(?:(?:请|帮我)\s*)?""", RegexOption.IGNORE_CASE)
    private val common = Regex("""(?:继续|恢复|接着|确认|同意并|开始|直接)(?:执行|做|推进|实施|动手|开工|修改|改|干)?(?:下去|吧|了)?|(?:resume|continue|proceed|go ahead|implement it)""", RegexOption.IGNORE_CASE)
    private val plan = Regex("""(?:按(?:照)?|照|执行|实施|继续|恢复|接着)(?:执行|上次的|上次|刚才的|之前的|这个|这份|当前|这版|此|该|原|已确认的)*(?:计划|清单|方案)(?:来|去|直接)?(?:执行|实施|推进|做|开工|继续)?(?:吧|了)?|(?:按|照)(?:此|这版|这个)(?:执行|实施|推进|做)|(?:resume|continue|execute|implement) (?:the )?(?:plan|checklist)""", RegexOption.IGNORE_CASE)
    private val goal = Regex("""(?:继续|恢复|接着|执行)(?:执行|上次的|上次|刚才的|这个|当前|之前的|该|原|持久)*(?:目标|目标任务)(?:执行|推进|吧|了)?|(?:resume|continue) (?:the )?goal""", RegexOption.IGNORE_CASE)

    private fun subject(prompt: String) = prompt.trim().replaceFirst(leading, "")
        .trimEnd('。', '!', '！', '.', ' ').trim()
    fun isExplicit(prompt: String): Boolean = subject(prompt).let {
        common.matches(it) || plan.matches(it) || goal.matches(it)
    }

    fun ambiguous(prompt: String, saved: WorkflowSnapshot): Boolean = common.matches(subject(prompt)) &&
        WorkflowCommand.from(saved, RunMode.PLAN) != null && WorkflowCommand.from(saved, RunMode.GOAL) != null

    fun continuationMode(prompt: String, saved: WorkflowSnapshot): RunMode {
        if (!isExplicit(prompt) || io.github.mangi.nexo.agent.workflow.WorkflowRunPolicy.reviewOnly(prompt))
            return RunMode.CHAT
        val target = subject(prompt)
        val hasPlan = WorkflowCommand.from(saved, RunMode.PLAN) != null
        val hasGoal = WorkflowCommand.from(saved, RunMode.GOAL) != null
        return when {
            goal.matches(target) -> if (hasGoal) RunMode.GOAL else RunMode.CHAT
            plan.matches(target) -> if (hasPlan) RunMode.PLAN else RunMode.CHAT
            hasPlan && !hasGoal -> RunMode.PLAN
            hasGoal && !hasPlan -> RunMode.GOAL
            else -> RunMode.CHAT
        }
    }

    fun requiresLedger(mode: RunMode, explicit: Boolean, reviewOnly: Boolean, recoveringInput: Boolean,
        snapshot: () -> WorkflowSnapshot): Boolean =
        mode in setOf(RunMode.PLAN, RunMode.GOAL) && explicit && !reviewOnly && !recoveringInput && hasTarget(mode, snapshot())

    private fun hasTarget(mode: RunMode, snapshot: WorkflowSnapshot): Boolean = when (mode) {
        RunMode.PLAN -> snapshot.checklist != null
        RunMode.GOAL -> snapshot.goal?.let { !WorkflowStateEngine.isTerminal(it.state) } == true
        else -> false
    }

    fun verify(requireSettled: () -> Unit) {
        try { requireSettled() }
        catch (failure: IllegalStateException) {
            if (failure.message != RuntimeGoalEditCommand.REVIEW_REQUIRED) throw failure
            throw AgentModelFailure("WORKFLOW_RECOVERY_EFFECT_REVIEW_REQUIRED", false,
                "上次运行有操作尚未核对。请先检查运行记录，再继续；本次没有发送模型请求或重做旧操作。")
        }
    }
}
