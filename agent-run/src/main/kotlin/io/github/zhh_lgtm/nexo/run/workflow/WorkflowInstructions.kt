package io.github.zhh_lgtm.nexo.run.workflow

import io.github.zhh_lgtm.nexo.kernel.api.PlanDocument
import io.github.zhh_lgtm.nexo.kernel.api.RunMode

/** Builds the mode-specific instructions sent to an agent for a workflow run. */
object WorkflowInstructions {
    private const val DECISION = "只有缺少影响后续方向的关键决策时才单独调用 request_user_input，给出简洁选项或填写框；普通回答不能代替权限审批。"
    private const val DELIVERY = "需要向用户交付文件时，先确认文件内容正确再调用 deliver_file 登记交付。"

    fun forRun(
        mode: RunMode,
        reviewOnly: Boolean,
        planReviewStage: Boolean,
        approved: PlanDocument?,
        waiting: String?,
        toolsSupported: Boolean,
        goalObjective: String?,
        goalConstraints: List<String>,
        completionCriteria: List<String>,
        checkpoint: PlanDocument?,
    ): String = buildString {
        if (waiting != null) {
            append("本轮只读。").append(waiting).append(" 请清晰说明当前状态，不启动新的修改。")
            return@buildString
        }
        when (mode) {
            RunMode.PLAN -> when {
                planReviewStage -> {
                    append("当前处于【计划模式 · 只读规划期】。")
                    if (toolsSupported) {
                        append("你可以自由使用所有只读工具（文件读取、搜索、网络、设备状态、只读子任务以及浏览器的只读查询动作）充分调研；禁止执行任何写入或副作用操作。")
                        append("建议用 plan_manage(action=\"set\", steps=[...]) 把拆解好的清晰步骤同步到界面计划卡，并在正文给出完整中文方案（范围、步骤、风险与验证方式）。")
                        append(DECISION)
                    } else {
                        append("请在正文给出完整清晰的中文实施方案（范围、步骤、风险与验证方式）。")
                    }
                    append("提交方案后即可自然结束，等待用户确认后再动手执行。")
                    return@buildString
                }
                approved != null -> {
                    appendLine("当前处于【计划模式 · 已获批执行期】。用户已批准以下计划，请直接按步骤落地并实时用 plan_manage(action=\"update_step\", ...) 更新每步状态（running/done/blocked）：")
                    approved.originalRequest?.takeIf(String::isNotBlank)?.let { appendLine("原始需求：$it") }
                    approved.proposal?.takeIf(String::isNotBlank)?.let { appendLine("已批方案：\n$it") }
                    appendCheckpoint(this, approved)
                }
                else -> {
                    append("当前处于【计划模式 · 直接执行】。请先用 plan_manage(action=\"set\", steps=[...]) 列出清晰步骤，再逐步执行并更新进度。")
                }
            }
            RunMode.GOAL -> {
                if (reviewOnly) {
                    append("本轮只读审阅，不修改或推进当前持久目标。")
                    return@buildString
                }
                appendLine("当前处于【持久目标模式】——目标已启动运行，请自主想尽办法推进直到达成，不要中途频繁停下来询问是否继续。")
                appendLine("遇到普通报错、命令失败或方案受阻时，主动排查原因并换路尝试；仅在撞上必须人工授权/输入或客观物理限制时才暂停。")
                goalObjective?.let { appendLine("目标：$it") }
                if (goalConstraints.isNotEmpty()) appendLine("约束：\n${goalConstraints.joinToString("\n")}")
                if (goalObjective != null && completionCriteria.isNotEmpty() &&
                    completionCriteria != listOf(goalObjective)
                ) {
                    appendLine("验收条件：\n${completionCriteria.joinToString("\n") { "- $it" }}")
                }
                checkpoint?.let { appendCheckpoint(this, it) }
                if (toolsSupported) {
                    appendLine("用 plan_manage(action=\"set\"/\"update_step\") 维护步骤进度；所有条件核验完成后调用 goal_manage(action=\"finish\", summary=\"...\") 结案；确遇客观不可解阻塞时调用 goal_manage(action=\"pause\", reason=\"...\") 并清晰说明已尝试的路径与卡点。")
                }
            }
            RunMode.CHAT -> {
                append("当前是普通会话。简单问答或 1–2 步操作直接完成；遇到 3 步以上的复杂多步任务时，")
                if (toolsSupported) {
                    append("主动调用 plan_manage(action=\"set\", steps=[...]) 列出步骤并用 update_step 实时打勾，让用户看着进度一步一步完成，无需中途停下等待确认。")
                } else {
                    append("清晰分步回答即可。")
                }
            }
            else -> return@buildString
        }
        if (toolsSupported) {
            append(DELIVERY).append(DECISION)
        }
    }

    private fun appendCheckpoint(target: StringBuilder, plan: PlanDocument) {
        if (plan.steps.isEmpty()) return
        target.appendLine("当前步骤检查点：")
        plan.steps.forEach { step ->
            val status = plan.progress[step.id]
            target.append("- [").append(status?.state?.name ?: "PENDING").append("] ")
            target.append(step.id).append(" ").append(step.title)
            if (step.description.isNotBlank()) target.append("：").append(step.description)
            if (!status?.detail.isNullOrBlank()) target.append("（").append(status?.detail).append("）")
            if (status?.recoveryVerification == true) target.append(" [仅只读核对，不重发操作]")
            target.appendLine()
        }
    }
}
