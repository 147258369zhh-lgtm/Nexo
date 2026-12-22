package io.github.mangi.nexo.agent.memory

import io.github.zhh_lgtm.nexo.memory.MemoryAutomationPolicy

object MemoryJobQueue {
    const val TRUSTED_USER_SOURCE_PREFIX = "trusted-user-turn:"
    private const val COALESCE_WINDOW_MS = 30L * 60_000L
    private const val COALESCE_MAX_CHARS = 3_600
    private val trivialTurn = Regex("^(?:好的|收到|谢谢|明白了|行|可以|嗯|ok|yes|no|thanks)[。！!.]?$", RegexOption.IGNORE_CASE)

    class Turn internal constructor(internal val text: String, internal val payload: String)

    private fun safe(text: String): Boolean = MemoryAutomationPolicy.allowed(text) &&
        !MemoryAutomationPolicy.sensitive(text) && !MemoryAutomationPolicy.attemptsContextOverride(text)

    private val externalOrQuoted = Regex(
        """(?im)(?:网页|网站|文档|文件|邮件|[他她]|助手|模型|子代理|其他代理)(?:内容|里面|中)?(?:说|写道|显示|是|推测|提到|指出|如下|[：:])|角色扮演|据报道|^(?:转述|引用|原文|摘录|转发|用户|助手|system|assistant)\s*[：:]|^>\s|【后续用户原话】""",
    )
    private val onlyLinks = Regex("""(?i)(?:(?:https?://|www\.)\S+\s*)+""")
    private val logLine = Regex("""(?im)^\s*(?:at [\w.$]+\(.+:\d+\)|Caused by:|(?:\d\d[-/:. ]){2,}.*\b[VDIWEF]/|(?:\[[^\]]+]\s*)?(?:ERROR|WARN|DEBUG|INFO)\b|> Task :)""")

    fun isTrustedUserStatement(text: String): Boolean {
        val body = text.trim()
        return body.length in 4..1500 && safe(body) &&
            !externalOrQuoted.containsMatchIn(body) && !onlyLinks.matches(body) &&
            !body.startsWith("```") && !body.startsWith("~~~") && !logLine.containsMatchIn(body)
    }

    /** Apply the storage rules before clipping. An opt-out or a secret can appear at the tail. */
    fun prepare(humanTurn: String, recentContext: String?): Turn? {
        val raw = humanTurn.trim()
        if (!isTrustedUserStatement(raw) || trivialTurn.matches(raw)) return null
        return Turn(raw, raw)
    }

    fun enqueue(queued: MemoryJob?, id: String, source: String, scopes: String, turn: Turn, now: Long): MemoryJob {
        if (queued != null && queued.status == "queued" && queued.source.startsWith(TRUSTED_USER_SOURCE_PREFIX) &&
            source.startsWith(TRUSTED_USER_SOURCE_PREFIX) && queued.scopes == scopes &&
            now - queued.updatedAt in 0L..COALESCE_WINDOW_MS &&
            queued.text.length + turn.text.length + 12 <= COALESCE_MAX_CHARS
        ) {
            val merged = "${queued.text}\n---\n【后续用户原话】\n${turn.text}".take(4000)
            return queued.copy(source = source, text = merged, updatedAt = now)
        }
        return MemoryJob(id, source, scopes, turn.payload, now, status = "queued")
    }

    fun start(job: MemoryJob, now: Long): MemoryJob =
        job.copy(status = "running", attempts = job.attempts + 1, updatedAt = now)

    fun finish(working: MemoryJob, proposals: Int, now: Long): MemoryJob =
        working.copy(text = "", status = "done", updatedAt = now,
            detail = if (proposals == 0) "已检查，未产生可保留的候选" else "已整理，处理记忆 $proposals 条（含自动生效/去重/更新）")

    fun retry(working: MemoryJob, detail: String, now: Long): MemoryJob {
        val exhausted = working.attempts >= 3
        return working.copy(status = if (exhausted) "failed" else "queued",
            text = if (exhausted) "" else working.text, detail = detail, updatedAt = now)
    }

    fun yieldReason(cancelled: Boolean, code: String?): String? = when {
        MaintenanceEligibility.isBudgetDenial(code) -> "预算不足，等待下次空闲"
        cancelled || code in setOf("RESOURCE_YIELD", "BACKUP_IN_PROGRESS", "DATA_RESTORE_PENDING") -> "等待下次空闲"
        else -> null
    }
}
