package io.github.mangi.nexo.agent.memory

import io.github.zhh_lgtm.nexo.memory.MemoryAutomationPolicy

object MemoryJobQueue {
    private const val COALESCE_WINDOW_MS = 30L * 60_000L
    private const val COALESCE_MAX_CHARS = 3_600
    private val trivialTurn = Regex("^(?:好的|收到|谢谢|明白了|行|可以|嗯|ok|yes|no|thanks)[。！!.]?$", RegexOption.IGNORE_CASE)

    class Turn internal constructor(internal val text: String, internal val payload: String)

    private fun safe(text: String): Boolean = MemoryAutomationPolicy.allowed(text) &&
        !MemoryAutomationPolicy.sensitive(text) && !MemoryAutomationPolicy.attemptsContextOverride(text)

    /** Apply the storage rules before clipping. An opt-out or a secret can appear at the tail. */
    fun prepare(humanTurn: String, recentContext: String?): Turn? {
        val raw = humanTurn.trim()
        if (raw.length < 8 || trivialTurn.matches(raw) || !safe(raw)) return null
        val text = raw.take(2400)
        val recent = recentContext?.trim()?.takeIf { it.isNotEmpty() && safe(it) }?.take(900)
        val payload = if (recent != null) {
            "【近期对话参考】\n$recent\n\n【本轮用户原话】\n$text".take(3200)
        } else text
        return Turn(text, payload)
    }

    fun enqueue(queued: MemoryJob?, id: String, source: String, scopes: String, turn: Turn, now: Long): MemoryJob {
        if (queued != null && queued.status == "queued" && queued.scopes == scopes &&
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
