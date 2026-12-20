package io.github.mangi.nexo.agent.memory

import android.content.Context
import androidx.room.RoomDatabase
import io.github.mangi.nexo.storage.withTransaction
import io.github.mangi.nexo.agent.model.ConversationMessage
import io.github.zhh_lgtm.nexo.memory.AgentMemoryScope
import io.github.zhh_lgtm.nexo.memory.LayeredMemoryRouting
import io.github.zhh_lgtm.nexo.memory.MemoryAutomationPolicy
import io.github.zhh_lgtm.nexo.memory.SubjectMemory

/** Captures user turns and job receipts under the same backup lock and database owner. */
abstract class MemoryCaptureEngine<DB : RoomDatabase>(
    private val settings: (Context) -> MemoryAutomationSettings,
    private val enabled: suspend () -> Boolean,
    private val database: (Context) -> DB,
    private val daoFor: (DB) -> MemoryAutomationDao,
    private val schedule: (Context) -> Unit,
) {
    protected abstract suspend fun <T> exclusive(block: suspend () -> T): T
    protected abstract suspend fun <T> transaction(db: DB, block: suspend (MemoryReviewStore) -> T): T

    data class ExplicitReceipt(val message: String)

    suspend fun captureTurn(
        context: Context,
        runId: String,
        source: String,
        text: String,
        scopes: List<AgentMemoryScope>,
        history: List<ConversationMessage>,
    ): ExplicitReceipt? {
        val recent = recentContext(history)
        return capture(
            context, runId, source, text, scopes, humanTurn = text,
            confirmedConclusion = history.lastOrNull()?.takeIf {
                it.role == "assistant" && !it.contextSummary && it.toolCallsJson.isBlank() && it.contentJson.isBlank()
            }?.content,
            recentContext = recent,
        )
    }

    suspend fun capture(context: Context, runId: String, source: String, text: String, scopes: List<AgentMemoryScope>,
        allowExplicitNote: Boolean = true, confirmedConclusion: String? = null, humanTurn: String = text,
        recentContext: String? = null): ExplicitReceipt? {
        val s = settings(context)
        val memoryEnabled = enabled()
        val allowsAutomatic = s.extractMemory && memoryEnabled
        val db by lazy { database(context) }
        val now = System.currentTimeMillis()
        val safeSource = source.take(256)
        val encodedScopes = scopes.distinctBy { it.key }.joinToString("\n") { it.key }
        // Commands from the human turn do not depend on an extraction model or idle conditions.
        // A durable, content-free receipt makes replay idempotent, even after a later forget.
        val direct = SubjectMemory.isCommand(humanTurn)
        val preference = if (!direct && MemoryJobQueue.isTrustedUserStatement(humanTurn) && allowExplicitNote && allowsAutomatic && s.capturePreferences)
            LayeredMemoryRouting.preference(humanTurn, scopes) else null
        val working = if (!direct && MemoryJobQueue.isTrustedUserStatement(humanTurn) && allowExplicitNote && allowsAutomatic && s.captureDecisions)
            LayeredMemoryRouting.workingNote(humanTurn, scopes) else null
        val command = if (allowExplicitNote && direct) SubjectMemory.command(humanTurn, scopes) else preference ?: working
        if (command != null || direct && !memoryEnabled) {
            if (!allowExplicitNote) return null
            if (!memoryEnabled) return ExplicitReceipt("记忆已关闭，未修改任何记忆。")
            return exclusive {
                transaction(db) { repository ->
                    val dao = daoFor(db)
                    dao.job(runId)?.let { prior ->
                        return@transaction ExplicitReceipt(if (prior.detail.startsWith(RECEIPT_PREFIX))
                            prior.detail.removePrefix(RECEIPT_PREFIX) + "（原请求回执，未重复写入）"
                        else "此请求已处理，未重复写入。")
                    }
                    val detail = when (command) {
                        is SubjectMemory.Command.Write -> {
                            val saved = repository.writeActive(command.scope, command.layer, command.topic, command.content,
                                humanTurn.trim(), safeSource, MemoryWriteOrigin.USER,
                                if (command.scope.type.path in setOf("global", "project") || command.scope == AgentMemoryScope.GLOBAL) null
                                else MemoryAutomationPolicy.layerExpiry(command.layer, command.scope, s.retentionDays, now),
                                preserveExistingRetention = command.preserveExistingRetention)
                            if (saved != null) if (command.correction) "已更正并生效" else "已记入${if (command.scope == AgentMemoryScope.GLOBAL) "个人" else if (command.scope.type.path == "project") "项目" else "当前会话"}记忆"
                            else "未保存：内容不符合写入规则"
                        }
                        is SubjectMemory.Command.Forget -> {
                            val forgotten = repository.forget(command.scope, command.target)
                            if (forgotten > 0) "已忘记 $forgotten 条同名记忆" else "当前范围没有精确匹配的记忆"
                        }
                        null -> "未保存：范围、格式或敏感内容不符合要求"
                    }
                    dao.insertJob(MemoryJob(runId, safeSource, encodedScopes, "", now, status = "done", detail = RECEIPT_PREFIX + detail))
                    ExplicitReceipt(detail)
                }
            }
        }
        if (!MemoryAutomationPolicy.allowed(text)) return null
        val conclusion = confirmedConclusion?.takeIf { allowsAutomatic && s.captureDecisions && allowExplicitNote &&
            it.length in 7..1200 && MemoryAutomationPolicy.allowed(it) && !MemoryAutomationPolicy.sensitive(it) &&
            confirmation.matches(humanTurn.trim()) }
        val owner = scopes.lastOrNull { it != AgentMemoryScope.GLOBAL }
        if (conclusion != null && owner != null) {
            exclusive {
                transaction(db) { repository ->
                    val dao = daoFor(db)
                    if (dao.job(runId) != null) return@transaction
                    val saved = repository.writeActive(owner, "long_term", "已确认结论",
                        conclusion, humanTurn.trim(), safeSource, MemoryWriteOrigin.USER,
                        MemoryAutomationPolicy.layerExpiry("long_term", owner, s.retentionDays, now))
                    val detail = when (saved?.status) {
                        "active" -> "用户确认的结论已生效"
                        null -> "确认的结论未通过写入规则"
                        else -> "已收到确认，结论与已有记忆冲突"
                    }
                    dao.insertJob(MemoryJob(runId, safeSource, encodedScopes, "", now, status = "done", detail = detail))
                }
            }
            return null
        }
        if (allowsAutomatic && allowExplicitNote && !direct) {
            val turn = MemoryJobQueue.prepare(humanTurn, recentContext) ?: return null
            exclusive {
                db.withTransaction {
                    val dao = daoFor(db)
                    val jobId = "auto:$runId"
                    if (dao.job(jobId) != null || dao.job(runId) != null) return@withTransaction
                    val queued = dao.queuedJobForScopes(encodedScopes)
                    val next = MemoryJobQueue.enqueue(queued, jobId, MemoryJobQueue.TRUSTED_USER_SOURCE_PREFIX + safeSource, encodedScopes, turn, now)
                    if (next.id == queued?.id) dao.updateJob(next) else dao.insertJob(next)
                }
            }
            schedule(context)
        }
        return null
    }

    internal companion object {
        const val RECEIPT_PREFIX = "显式记忆 · "
        val confirmation = Regex("^(?:确认结论|确认决议|就按这个方案定了|按这个方案定了)[。！!！]?$")

        fun recentContext(history: List<ConversationMessage>): String? {
            if (history.isEmpty()) return null
            val recent = history.asReversed()
                .asSequence()
                .filter { !it.contextSummary && it.role in setOf("user", "assistant") && it.toolCallsJson.isBlank() && it.contentJson.isBlank() }
                .mapNotNull { msg ->
                    val clean = msg.content.trim()
                    if (clean.isEmpty()) return@mapNotNull null
                    val label = if (msg.role == "user") "用户" else "助手"
                    "$label：${clean.take(280)}"
                }
                .take(2)
                .toList()
                .asReversed()
            return recent.takeIf { it.isNotEmpty() }?.joinToString("\n")
        }
    }
}
