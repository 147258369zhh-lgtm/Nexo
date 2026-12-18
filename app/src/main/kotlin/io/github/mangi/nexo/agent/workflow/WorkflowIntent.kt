package io.github.mangi.nexo.agent.workflow

import io.github.zhh_lgtm.nexo.application.api.WorkflowMode
import io.github.zhh_lgtm.nexo.application.api.WorkflowSnapshot
import io.github.zhh_lgtm.nexo.kernel.api.RunMode

/**
 * Explicit user direction helpers. Ordinary Chat messages are never silently hijacked into
 * read-only Plan Mode or high-budget Goal Mode via fuzzy regexes; only explicit mode selection,
 * explicit UI continuation commands, or `/plan` / `/goal` slash prefixes switch modes.
 */
internal object WorkflowIntent {
    private val PLAN_ONLY = Regex(
        """先.{0,12}(?:方案|计划|清单).{0,16}(?:别|不要|不准|不需要)\s*(?:先)?\s*(?:动|做|执行|修改)|(?:只|仅)\s*(?:看|要|做|出|给|列)?\s*(?:我)?\s*(?:一份|个)?\s*(?:方案|计划|清单)(?=$|[。.!！、,，；;\s])|(?:先\s*(?:别|不要)|(?:别|不要)\s*先)\s*(?:执行|做|动手|修改|改代码)|先\s*不\s*(?:干活|动手|执行|改代码)|等我\s*(?:看完|审批|批准|确认|同意)\s*(?:之后|以后|后)?\s*(?:再|才能)|经我\s*(?:审批|批准|确认|同意)\s*(?:后|再)|\b(?:plan only|do not execute yet)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val slashPlan = Regex("""^\s*/plan(?:\s|$)""", RegexOption.IGNORE_CASE)
    private val slashGoal = Regex("""^\s*/goal(?:\s|$)""", RegexOption.IGNORE_CASE)
    private val stopRegex = Regex(
        """^(?:请|先|现在|帮我)?(?:暂停|停下|先停|取消|不要继续|放一放|停止|pause|stop|cancel)(?:当前|这个|该)?(?:任务|执行|目标|计划|工作)?[吧了。！!，,\s]*$""",
        RegexOption.IGNORE_CASE,
    )

    fun reviewOnly(prompt: String): Boolean = PLAN_ONLY.containsMatchIn(prompt)

    /** Plan Mode always defaults to read-only review first until the user explicitly approves execution. */
    fun requiresReview(@Suppress("UNUSED_PARAMETER") prompt: String): Boolean = true

    fun stopRequested(prompt: String): Boolean = stopRegex.matches(prompt.trim())

    fun route(selected: WorkflowMode, text: String, @Suppress("UNUSED_PARAMETER") state: () -> WorkflowSnapshot): RunMode {
        if (selected == WorkflowMode.SIMPLE) return RunMode.SIMPLE
        if (slashPlan.containsMatchIn(text)) return RunMode.PLAN
        if (slashGoal.containsMatchIn(text)) return RunMode.GOAL
        return RunMode.valueOf(selected.name)
    }
}
