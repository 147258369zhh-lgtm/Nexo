package io.github.mangi.nexo.fork.tasks

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.core.app.NotificationCompat
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.approval.PendingApprovalInboxRepository
import io.github.mangi.nexo.agent.approval.RunSessionApprovalGrants
import io.github.mangi.nexo.agent.permission.AgentPermissionPolicy
import io.github.mangi.nexo.agent.plugin2.Plugin2ProactiveProposalEmitter
import io.github.mangi.nexo.agent.plugin2.Plugin2WatcherEngine
import io.github.mangi.nexo.core.NexoUiContract
import io.github.mangi.nexo.storage.NexoAutomationDatabase
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.approval.PolicyEngine
import io.github.zhh_lgtm.nexo.kernel.api.DataSensitivity
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalItem
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalStatus
import io.github.zhh_lgtm.nexo.kernel.api.PolicyDecision
import io.github.zhh_lgtm.nexo.kernel.api.PolicyOrigin
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRequest
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRisk
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal data class ProactiveProposalDraft(
    val dedupKey: String,
    val category: ProactiveProposalCategory,
    val urgency: ProactiveProposalUrgency,
    val title: String,
    val shortSummary: String,
    val sourcePackage: String? = null,
    val actionType: String,
    val actionPayloadJson: String = "{}",
    val ttlMs: Long = ProactiveProposalRepository.DEFAULT_TTL_MS,
    val cooldownMs: Long = AttentionGovernanceEngine.DEFAULT_COOLDOWN_MS,
)

internal data class ProactiveSubmitResult(
    val proposal: ProactiveProposalEntity?,
    val deliveryMode: ProactiveDeliveryMode,
    val reason: String,
)

internal sealed interface ProactiveUiAction {
    data class OpenDigest(val title: String, val body: String) : ProactiveUiAction
    data class LaunchChatPrompt(val prompt: String, val attachmentUri: String? = null) : ProactiveUiAction
    data class OpenPluginPage(val pluginId: String, val page: String = "") : ProactiveUiAction
}

internal sealed interface ProactiveExecutionResult {
    data class Executed(
        val message: String,
        val proposal: ProactiveProposalEntity,
        val uiAction: ProactiveUiAction? = null,
    ) : ProactiveExecutionResult
    data class PendingApproval(val approvalId: String, val message: String) : ProactiveExecutionResult
    data class Denied(val message: String) : ProactiveExecutionResult
    data class NotFound(val message: String = "建议已失效") : ProactiveExecutionResult
}

/**
 * Durable repository & UI-safe facade for the `proactive_proposals` table in `nexo_automation.db`.
 * Enforces dedup cooldowns, Attention Governance routing, and Option B [PolicyEngine] gating on execution.
 */
internal class ProactiveProposalRepository(
    context: Context,
    private val clock: () -> Long = System::currentTimeMillis,
    private val governance: AttentionGovernanceEngine = AttentionGovernanceEngine(context, clock),
    private val permissionModeProvider: suspend () -> AgentPermissionMode = {
        AgentPermissionPolicy.effectiveMode()
    },
    private val headsUpNotifier: (Context, String, String, String) -> Unit = { ctx, id, title, text ->
        runCatching { postProactiveHeadsUpNotification(ctx, id, title, text) }
    },
) {
    private val appContext = context.applicationContext ?: context

    private fun db(): NexoAutomationDatabase = NexoAutomationDatabase.get(appContext)
    private fun proposalDao(): ProactiveProposalDao = db().proactiveProposalDao()

    fun governanceEngine(): AttentionGovernanceEngine = governance

    suspend fun submit(
        draft: ProactiveProposalDraft,
        allowHeadsUpNotification: Boolean = true,
    ): ProactiveSubmitResult = withContext(Dispatchers.IO) {
        submitMutex.withLock {
            val now = clock()
            val dedup = draft.dedupKey.trim().ifBlank { "auto:${draft.category.name}:${draft.title.hashCode()}" }
            val decision = governance.evaluate(
                category = draft.category,
                urgency = draft.urgency,
                dedupKey = dedup,
                sourcePackage = draft.sourcePackage,
                cooldownMs = draft.cooldownMs,
                nowMs = now,
            )
            if (decision.deliveryMode == ProactiveDeliveryMode.SUPPRESSED) {
                return@withLock ProactiveSubmitResult(null, decision.deliveryMode, decision.reason)
            }

            val existing = proposalDao().latestByDedupKey(dedup)
            if (existing != null) {
                val withinCooldown = draft.cooldownMs > 0L && now - existing.createdAt in 0L until draft.cooldownMs
                val stillPending = existing.status == ProactiveProposalStatus.PENDING.name &&
                    (existing.expiresAt?.let { it > now } ?: true)
                if (withinCooldown || stillPending) {
                    return@withLock ProactiveSubmitResult(
                        proposal = null,
                        deliveryMode = ProactiveDeliveryMode.SUPPRESSED,
                        reason = "db_dedup_cooldown",
                    )
                }
            }

            if (draft.category != ProactiveProposalCategory.DIGEST) {
                val startOfDayMs = Instant.ofEpochMilli(now)
                    .atZone(ZoneId.systemDefault())
                    .toLocalDate()
                    .atStartOfDay(ZoneId.systemDefault())
                    .toInstant()
                    .toEpochMilli()
                val todayNonDigest = proposalDao().countNonDigestSince(startOfDayMs)
                val dailyCap = governance.settings().dailyProactiveCap
                if (todayNonDigest >= dailyCap) {
                    return@withLock ProactiveSubmitResult(
                        proposal = null,
                        deliveryMode = ProactiveDeliveryMode.SUPPRESSED,
                        reason = "daily_proactive_cap_reached",
                    )
                }
            }

            val entity = ProactiveProposalEntity(
                id = UUID.randomUUID().toString(),
                dedupKey = dedup.take(180),
                category = draft.category.name,
                urgency = draft.urgency.name,
                deliveryMode = decision.deliveryMode.name,
                status = ProactiveProposalStatus.PENDING.name,
                title = draft.title.trim().take(60),
                shortSummary = draft.shortSummary.trim().take(80),
                sourcePackage = draft.sourcePackage?.trim()?.take(160)?.takeIf(String::isNotEmpty),
                actionType = draft.actionType.trim().take(64),
                actionPayloadJson = draft.actionPayloadJson.take(4_096),
                createdAt = now,
                snoozeUntil = null,
                expiresAt = if (draft.ttlMs > 0L) now + draft.ttlMs else null,
            )
            proposalDao().insert(entity)
            governance.recordEmitted(
                dedupKey = dedup,
                deliveryMode = decision.deliveryMode,
                nowMs = now,
                countTowardHeadsUpBudget = draft.category != ProactiveProposalCategory.DIGEST,
            )

            if (decision.deliveryMode == ProactiveDeliveryMode.HEADS_UP && allowHeadsUpNotification) {
                val summaryText = entity.shortSummary.ifBlank { entity.title }
                headsUpNotifier(appContext, "proactive:${entity.id}", entity.title, summaryText)
            }
            ProactiveSubmitResult(entity, decision.deliveryMode, decision.reason)
        }
    }

    fun observeActive(): Flow<List<ProactiveProposalEntity>> =
        proposalDao().observePendingOrSnoozed().map { rows ->
            val now = clock()
            rows.filter { row ->
                val notExpired = row.expiresAt?.let { it > now } ?: true
                val awake = row.status == ProactiveProposalStatus.PENDING.name ||
                    (row.status == ProactiveProposalStatus.SNOOZED.name && (row.snoozeUntil?.let { it <= now } ?: true))
                notExpired && awake
            }
        }

    suspend fun listActive(limit: Int = 50): List<ProactiveProposalEntity> = withContext(Dispatchers.IO) {
        val now = clock()
        proposalDao().expireStale(now)
        proposalDao().activeNow(now, limit)
    }

    suspend fun listRecent(limit: Int = 50): List<ProactiveProposalEntity> = withContext(Dispatchers.IO) {
        proposalDao().recentAll(limit)
    }

    suspend fun getById(id: String): ProactiveProposalEntity? = withContext(Dispatchers.IO) {
        proposalDao().getById(id)
    }

    suspend fun accept(id: String): ProactiveProposalEntity? = withContext(Dispatchers.IO) {
        val current = proposalDao().getById(id) ?: return@withContext null
        proposalDao().updateStatus(id, ProactiveProposalStatus.ACCEPTED.name, snoozeUntil = null)
        governance.recordAccepted(current.parsedCategory(), current.sourcePackage)
        current.copy(status = ProactiveProposalStatus.ACCEPTED.name, snoozeUntil = null)
    }

    suspend fun dismiss(id: String): ProactiveProposalEntity? = withContext(Dispatchers.IO) {
        val current = proposalDao().getById(id) ?: return@withContext null
        proposalDao().updateStatus(id, ProactiveProposalStatus.DISMISSED.name, snoozeUntil = null)
        governance.recordDismissed(current.parsedCategory(), current.sourcePackage)
        current.copy(status = ProactiveProposalStatus.DISMISSED.name, snoozeUntil = null)
    }

    suspend fun snooze(
        id: String,
        durationMs: Long = DEFAULT_SNOOZE_MS,
    ): ProactiveProposalEntity? = withContext(Dispatchers.IO) {
        val current = proposalDao().getById(id) ?: return@withContext null
        val until = clock() + durationMs.coerceAtLeast(60_000L)
        proposalDao().updateStatus(id, ProactiveProposalStatus.SNOOZED.name, snoozeUntil = until)
        current.copy(status = ProactiveProposalStatus.SNOOZED.name, snoozeUntil = until)
    }

    suspend fun markExecuted(id: String): ProactiveProposalEntity? = withContext(Dispatchers.IO) {
        val current = proposalDao().getById(id) ?: return@withContext null
        proposalDao().updateStatus(id, ProactiveProposalStatus.EXECUTED.name, snoozeUntil = null)
        governance.recordAccepted(current.parsedCategory(), current.sourcePackage)
        current.copy(status = ProactiveProposalStatus.EXECUTED.name, snoozeUntil = null)
    }

    suspend fun pruneExpired(): Int = withContext(Dispatchers.IO) {
        val now = clock()
        val expired = proposalDao().expireStale(now)
        val pruned = proposalDao().pruneTerminalOlderThan(now - TERMINAL_RETENTION_MS)
        expired + pruned
    }

    /**
     * Executes a user-tapped proposal action under Option B [PolicyEngine] + 4 Hard Red Lines +
     * Pending Approval Inbox. Proactive watchers never invoke this automatically.
     */
    suspend fun executeProposal(id: String): ProactiveExecutionResult = withContext(Dispatchers.IO) {
        val proposal = proposalDao().getById(id) ?: return@withContext ProactiveExecutionResult.NotFound()
        val payload = runCatching { JSONObject(proposal.actionPayloadJson) }.getOrDefault(JSONObject())
        val (risk, effect) = classifyActionRisk(proposal.actionType, payload)
        val sensitivity = if (payload.optBoolean("sensitiveData", false)) {
            DataSensitivity.PRIVATE_READ_ONLY
        } else {
            DataSensitivity.NORMAL
        }
        val runId = "proactive:${proposal.id}"
        val actionName = "proactive:${proposal.actionType.lowercase()}"
        val policyRequest = PolicyRequest(
            origin = PolicyOrigin.LOCAL_USER,
            actionName = actionName,
            risk = risk,
            effectClass = effect,
            dataSensitivity = sensitivity,
            runId = runId,
            actorLabel = "主动建议",
            target = proposal.title,
            summary = proposal.shortSummary,
            argumentsSummary = payload.toString().take(240),
            targetPackage = proposal.sourcePackage,
            urlOrRecipient = payload.optString("urlOrRecipient").takeIf(String::isNotBlank),
            explicitUserIntentText = proposal.title,
        )
        val mode = runCatching { permissionModeProvider() }.getOrDefault(AgentPermissionMode.SMART_APPROVAL)
        val preGranted = RunSessionApprovalGrants.isGrantedForRun(runId, actionName) ||
            RunSessionApprovalGrants.consumeOnce(runId, actionName, null)
        if (preGranted) {
            val (msg, uiAction) = performAllowedLocalAction(proposal, payload)
            val updated = markExecuted(proposal.id) ?: proposal.copy(status = ProactiveProposalStatus.EXECUTED.name)
            return@withContext ProactiveExecutionResult.Executed(msg, updated, uiAction)
        }
        when (val decision = PolicyEngine.evaluate(policyRequest, mode)) {
            is PolicyDecision.Deny -> ProactiveExecutionResult.Denied(decision.message)

            is PolicyDecision.AskUser -> {
                val now = clock()
                val inbox = PendingApprovalInboxRepository(appContext, clock)
                val existingPending = inbox.latestForRun(runId)
                    ?.takeIf { it.status == PendingApprovalStatus.PENDING && !it.isExpiredAt(now) }
                if (existingPending != null) {
                    return@withContext ProactiveExecutionResult.PendingApproval(
                        existingPending.approvalId,
                        "该建议已在待审批队列中，请前往审批",
                    )
                }
                val approvalId = "proactive-approval-${UUID.randomUUID()}"
                val item = PendingApprovalItem(
                    approvalId = approvalId,
                    runId = runId,
                    toolName = actionName,
                    origin = PolicyOrigin.LOCAL_USER,
                    risk = risk,
                    status = PendingApprovalStatus.PENDING,
                    title = decision.title,
                    who = decision.who,
                    what = decision.what,
                    target = decision.target,
                    reason = decision.reason,
                    redLine = decision.redLine,
                    allowForThisRunOption = decision.allowForThisRunOption,
                    learnable = decision.learnable,
                    reasonCode = decision.reasonCode,
                    createdAtMs = now,
                    expiresAtMs = now + PendingApprovalInboxRepository.DEFAULT_TTL_MS,
                )
                inbox.enqueue(item)
                ProactiveExecutionResult.PendingApproval(approvalId, "已转入待审批队列")
            }

            is PolicyDecision.Allow -> {
                val (msg, uiAction) = performAllowedLocalAction(proposal, payload)
                val updated = markExecuted(proposal.id) ?: proposal.copy(status = ProactiveProposalStatus.EXECUTED.name)
                ProactiveExecutionResult.Executed(msg, updated, uiAction)
            }
        }
    }

    /**
     * Resumes and executes a proactive proposal that the user explicitly approved in Pending Approval Inbox.
     */
    suspend fun resumeApprovedProposal(proposalId: String): ProactiveExecutionResult = withContext(Dispatchers.IO) {
        val proposal = proposalDao().getById(proposalId) ?: return@withContext ProactiveExecutionResult.NotFound()
        if (proposal.status == ProactiveProposalStatus.EXECUTED.name) {
            return@withContext ProactiveExecutionResult.Executed("该建议已执行", proposal)
        }
        val payload = runCatching { JSONObject(proposal.actionPayloadJson) }.getOrDefault(JSONObject())
        val (msg, uiAction) = performAllowedLocalAction(proposal, payload)
        val updated = markExecuted(proposal.id) ?: proposal.copy(status = ProactiveProposalStatus.EXECUTED.name)
        ProactiveExecutionResult.Executed(msg, updated, uiAction)
    }

    private suspend fun performAllowedLocalAction(
        proposal: ProactiveProposalEntity,
        payload: JSONObject,
    ): Pair<String, ProactiveUiAction?> = when (proposal.actionType) {
        ACTION_COPY_CODE -> {
            val code = payload.optString("code").trim()
            if (code.isNotEmpty()) {
                runCatching {
                    val cm = appContext.getSystemService(ClipboardManager::class.java)
                    cm?.setPrimaryClip(ClipData.newPlainText("取件码", code))
                }
                "已复制 $code" to null
            } else {
                "已查看" to null
            }
        }

        ACTION_CREATE_REMINDER_TASK -> {
            val quote = payload.optString("quote").ifBlank { proposal.title }
            val dueAt = payload.optLong("dueAt", 0L)
            val zoneId = payload.optString("zoneId").ifBlank { ZoneId.systemDefault().id }
            val key = UUID.nameUUIDFromBytes("proactive-reminder:${proposal.id}".toByteArray(Charsets.UTF_8)).toString()
            if (dueAt > clock()) {
                val created = AutomationRepository(db()).createNotebookReminder(key, quote, dueAt, zoneId)
                if (created) {
                    runCatching { AgentTaskWorkScheduler.refreshNextDeadline(appContext) }
                    "已加入定时任务" to null
                } else {
                    "提醒时间已过期" to null
                }
            } else {
                "已确认提醒" to null
            }
        }

        ACTION_CREATE_ROUTINE_TASK -> {
            val label = payload.optString("label").ifBlank { proposal.title }
            val hour = payload.optInt("hour", 9).coerceIn(0, 23)
            val minute = payload.optInt("minute", 0).coerceIn(0, 59)
            val literal = label.replace('{', '｛').replace('}', '｝')
            val taskId = UUID.nameUUIDFromBytes("proactive-routine:${proposal.dedupKey}".toByteArray(Charsets.UTF_8)).toString()
            if (db().agentTaskDao().definition(taskId) == null) {
                AutomationRepository(db()).save(
                    existing = null,
                    title = "习惯提醒 · ${literal.take(40)}",
                    prompt = literal,
                    spec = AutomationSpec(
                        steps = listOf(WorkflowStep("notify", WorkflowStepKind.NOTIFY, "习惯提醒", literal)),
                        allowedTools = emptyList(),
                    ),
                    trigger = null,
                    schedule = AgentScheduleRule(
                        kind = AgentScheduleKind.DAILY,
                        startAt = clock(),
                        localHour = hour,
                        localMinute = minute,
                        timeZoneId = ZoneId.systemDefault().id,
                    ),
                    kind = AgentTaskRunKind.MAINTENANCE,
                    newId = taskId,
                )
                runCatching { AgentTaskWorkScheduler.refreshNextDeadline(appContext) }
            }
            "已创建每日任务" to null
        }

        ACTION_OPEN_DIGEST -> {
            val body = formatDigestBody(proposal, payload)
            "已打开简报" to ProactiveUiAction.OpenDigest(title = proposal.title, body = body)
        }

        ACTION_SCREENSHOT_QUICK_ACTIONS -> {
            val mediaUri = payload.optString("mediaUri").trim().takeIf(String::isNotEmpty)
            val prompt = "请识别这张截屏中的关键信息（取件码/账单/日程）并给出整理建议"
            "已带入对话识别" to ProactiveUiAction.LaunchChatPrompt(prompt = prompt, attachmentUri = mediaUri)
        }

        ACTION_OPEN_TRAVEL_BRIEF -> {
            val prompt = buildTravelChatPrompt(proposal, payload)
            "已带入行程简报" to ProactiveUiAction.LaunchChatPrompt(prompt = prompt)
        }

        ACTION_REVIEW_BILL -> {
            val prompt = buildBillChatPrompt(proposal, payload)
            "已带入账单核对" to ProactiveUiAction.LaunchChatPrompt(prompt = prompt)
        }

        ACTION_PREPARE_MEETING_BRIEF -> {
            val prompt = buildMeetingChatPrompt(proposal, payload)
            "已带入会前准备" to ProactiveUiAction.LaunchChatPrompt(prompt = prompt)
        }

        ACTION_COMMITMENT_FOLLOW_UP -> {
            val title = payload.optString("title").trim().ifBlank { proposal.title }
            val overdue = payload.optBoolean("overdue", false)
            val prompt = buildString {
                append("请帮我跟进这条").append(if (overdue) "已到期" else "即将到期").append("的待办/承诺：").append(title)
                append("\n给出下一步可执行建议，或帮我重新安排提醒时间。")
            }
            "已带入待办跟进" to ProactiveUiAction.LaunchChatPrompt(prompt = prompt)
        }

        ACTION_STATUS_ALERT -> {
            val taskTitle = payload.optString("taskTitle").trim().ifBlank { proposal.title }
            val summary = payload.optString("summary").trim()
            val prompt = buildString {
                append("后台任务「").append(taskTitle).append("」需要关注。")
                if (summary.isNotBlank()) append("\n详情：").append(summary)
                append("\n请帮我排查原因并决定是否重试。")
            }
            "已带入状态排查" to ProactiveUiAction.LaunchChatPrompt(prompt = prompt)
        }

        ACTION_PROACTIVE_CHECK_IN -> {
            val prompt = payload.optString("prompt").trim()
                .ifBlank { "帮我一起梳理一下今天的重点安排，或者随便聊聊近况。" }
            "已开启今日轻聊" to ProactiveUiAction.LaunchChatPrompt(prompt = prompt)
        }

        ACTION_LOCAL_REVIEW_ONLY -> {
            val pluginId = payload.optString("pluginId").trim()
                .ifBlank { proposal.sourcePackage?.removePrefix("plugin2:")?.trim().orEmpty() }
            val page = payload.optString("page").trim()
                .ifBlank { payload.optString("pagePath").trim() }
            if (pluginId.isNotEmpty()) {
                "已打开插件页" to ProactiveUiAction.OpenPluginPage(pluginId = pluginId, page = page)
            } else {
                val summary = payload.optString("summary").trim().ifBlank { proposal.shortSummary.ifBlank { proposal.title } }
                "已查看详情" to ProactiveUiAction.OpenDigest(title = proposal.title, body = summary)
            }
        }

        else -> {
            val fallbackPrompt = buildString {
                append("请协助处理这条主动建议：").append(proposal.title)
                if (proposal.shortSummary.isNotBlank()) append("\n摘要：").append(proposal.shortSummary)
            }
            "已带入对话处理" to ProactiveUiAction.LaunchChatPrompt(prompt = fallbackPrompt)
        }
    }

    private fun formatDigestBody(proposal: ProactiveProposalEntity, payload: JSONObject): String {
        val explicitBody = payload.optString("body").trim()
        if (explicitBody.isNotEmpty()) return explicitBody
        return buildString {
            val date = payload.optString("date").trim()
            if (date.isNotEmpty()) appendLine("日期：$date")
            val meetingCount = payload.optInt("meetingCount", 0)
            val nextMeeting = payload.optString("nextMeeting").trim()
            val meetingsArr = payload.optJSONArray("meetings")
            if (meetingsArr != null && meetingsArr.length() > 0) {
                appendLine("日程安排（${meetingsArr.length()} 项）：")
                for (i in 0 until meetingsArr.length()) {
                    val line = meetingsArr.optString(i).trim()
                    if (line.isNotEmpty()) appendLine("• $line")
                }
            } else if (meetingCount > 0 || nextMeeting.isNotEmpty()) {
                append("日程：$meetingCount 项")
                if (nextMeeting.isNotEmpty()) append("（下一项：$nextMeeting）")
                appendLine()
            }
            val travelCount = payload.optInt("travelCount", 0)
            val nextTravel = payload.optString("nextTravel").trim()
            val travelsArr = payload.optJSONArray("travels")
            if (travelsArr != null && travelsArr.length() > 0) {
                appendLine("出行安排（${travelsArr.length()} 项）：")
                for (i in 0 until travelsArr.length()) {
                    val line = travelsArr.optString(i).trim()
                    if (line.isNotEmpty()) appendLine("• $line")
                }
            } else if (travelCount > 0 || nextTravel.isNotEmpty()) {
                append("行程：$travelCount 项")
                if (nextTravel.isNotEmpty()) append("（下一项：$nextTravel）")
                appendLine()
            }
            val pending = payload.optInt("pendingProposals", 0)
            val activeTasks = payload.optInt("activeTasks", 0)
            if (pending > 0) appendLine("待处理建议：$pending 条")
            if (activeTasks > 0) appendLine("已启用自动任务：$activeTasks 项")
            if (isEmpty()) appendLine(proposal.shortSummary.ifBlank { "今日安排平稳，暂无待办。" })
        }.trim()
    }

    private fun buildTravelChatPrompt(proposal: ProactiveProposalEntity, payload: JSONObject): String = buildString {
        appendLine("请帮我整理以下行程的出行要点与检查清单：")
        appendLine("事项：${proposal.title}")
        payload.optString("number").trim().takeIf(String::isNotEmpty)?.let { appendLine("班次：$it") }
        payload.optString("status").trim().takeIf(String::isNotEmpty)?.let { appendLine("状态：$it") }
        payload.optString("gate").trim().takeIf(String::isNotEmpty)?.let { appendLine("登机/检票口：$it") }
        val origin = payload.optString("origin").trim()
        val dest = payload.optString("destination").trim()
        if (origin.isNotEmpty() || dest.isNotEmpty()) appendLine("路线：$origin -> $dest")
        payload.optLong("departAtMs", 0L).takeIf { it > 0L }?.let {
            appendLine("出发时间：${formatLocalTime(it)}")
        }
        payload.optString("snippet").trim().takeIf(String::isNotEmpty)?.let { appendLine("详情：$it") }
    }.trim()

    private fun buildBillChatPrompt(proposal: ProactiveProposalEntity, payload: JSONObject): String = buildString {
        appendLine("请帮我核对以下账单信息（仅分析核对与整理建议，不执行支付）：")
        appendLine("事项：${proposal.title}")
        payload.optString("label").trim().ifBlank { payload.optString("title").trim() }
            .takeIf(String::isNotEmpty)?.let { appendLine("商户/项目：$it") }
        payload.optString("amount").trim().takeIf(String::isNotEmpty)?.let { appendLine("金额：$it") }
        if (payload.optBoolean("isRenewal", false)) appendLine("类型：自动续费/订阅扣款")
        payload.optString("snippet").trim().takeIf(String::isNotEmpty)?.let { appendLine("通知原文：$it") }
    }.trim()

    private fun buildMeetingChatPrompt(proposal: ProactiveProposalEntity, payload: JSONObject): String = buildString {
        appendLine("请帮我准备以下会议的会前要点与待办清单：")
        val title = payload.optString("title").trim().ifBlank { proposal.title }
        appendLine("会议：$title")
        payload.optLong("startAtMs", 0L).takeIf { it > 0L }?.let {
            appendLine("开始时间：${formatLocalTime(it)}")
        }
        payload.optString("location").trim().takeIf(String::isNotEmpty)?.let { appendLine("地点：$it") }
        payload.optString("snippet").trim().takeIf(String::isNotEmpty)?.let { appendLine("备注：$it") }
    }.trim()

    private fun formatLocalTime(epochMs: Long): String = runCatching {
        Instant.ofEpochMilli(epochMs).atZone(ZoneId.systemDefault())
            .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))
    }.getOrDefault(epochMs.toString())

    private fun classifyActionRisk(actionType: String, payload: JSONObject): Pair<PolicyRisk, EffectClass> =
        when (actionType) {
            ACTION_COPY_CODE,
            ACTION_OPEN_DIGEST,
            ACTION_OPEN_TRAVEL_BRIEF,
            ACTION_PREPARE_MEETING_BRIEF,
            ACTION_REVIEW_BILL,
            ACTION_SCREENSHOT_QUICK_ACTIONS,
            ACTION_LOCAL_REVIEW_ONLY,
            ACTION_COMMITMENT_FOLLOW_UP,
            ACTION_STATUS_ALERT,
            ACTION_PROACTIVE_CHECK_IN,
            -> PolicyRisk.READ_ONLY to EffectClass.READ

            ACTION_CREATE_REMINDER_TASK,
            ACTION_CREATE_ROUTINE_TASK,
            -> PolicyRisk.STANDARD_WRITE to EffectClass.REVERSIBLE_WRITE

            else -> if (payload.optBoolean("externalEgress", false)) {
                PolicyRisk.EXTERNAL_EGRESS to EffectClass.EXTERNAL_SIDE_EFFECT
            } else {
                PolicyRisk.STANDARD_WRITE to EffectClass.REVERSIBLE_WRITE
            }
        }

    companion object {
        private val submitMutex = Mutex()
        const val HEADS_UP_CHANNEL_ID = "nexo-proactive-heads-up"
        const val DEFAULT_TTL_MS = 24L * 60L * 60L * 1_000L

        internal fun postProactiveHeadsUpNotification(
            context: Context,
            id: String,
            title: String,
            text: String,
        ) {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            if (!manager.areNotificationsEnabled()) return
            manager.createNotificationChannel(
                NotificationChannel(
                    HEADS_UP_CHANNEL_ID,
                    "主动助手重要提醒",
                    NotificationManager.IMPORTANCE_HIGH,
                ),
            )
            val open = PendingIntent.getActivity(
                context,
                id.hashCode(),
                NexoUiContract.launchIntent(context),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val notification = NotificationCompat.Builder(context, HEADS_UP_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(title.take(100))
                .setContentText(text.take(300))
                .setStyle(NotificationCompat.BigTextStyle().bigText(text.take(2_000)))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_REMINDER)
                .setContentIntent(open)
                .setAutoCancel(true)
                .build()
            manager.notify(id.hashCode(), notification)
        }
        const val DEFAULT_SNOOZE_MS = 60L * 60L * 1_000L
        const val TERMINAL_RETENTION_MS = 14L * 24L * 60L * 60L * 1_000L

        const val ACTION_COPY_CODE = "COPY_CODE"
        const val ACTION_OPEN_TRAVEL_BRIEF = "OPEN_TRAVEL_BRIEF"
        const val ACTION_REVIEW_BILL = "REVIEW_BILL"
        const val ACTION_PREPARE_MEETING_BRIEF = "PREPARE_MEETING_BRIEF"
        const val ACTION_OPEN_DIGEST = "OPEN_DIGEST"
        const val ACTION_SCREENSHOT_QUICK_ACTIONS = "SCREENSHOT_QUICK_ACTIONS"
        const val ACTION_CREATE_REMINDER_TASK = "CREATE_REMINDER_TASK"
        const val ACTION_CREATE_ROUTINE_TASK = "CREATE_ROUTINE_TASK"
        const val ACTION_LOCAL_REVIEW_ONLY = "LOCAL_REVIEW_ONLY"
        const val ACTION_COMMITMENT_FOLLOW_UP = "COMMITMENT_FOLLOW_UP"
        const val ACTION_STATUS_ALERT = "STATUS_ALERT"
        const val ACTION_PROACTIVE_CHECK_IN = "PROACTIVE_CHECK_IN"

        fun forContext(context: Context): ProactiveProposalRepository =
            ProactiveProposalRepository(context.applicationContext ?: context)

        suspend fun resumeApprovedProposal(
            context: Context,
            proposalId: String,
        ): ProactiveExecutionResult = forContext(context).resumeApprovedProposal(proposalId)

        /**
         * Binds [Plugin2WatcherEngine.globalProposalEmitter] so Live Space plugin watchers
         * (`emitProposal = true`) route into [ProactiveProposalRepository] via [AttentionGovernanceEngine].
         */
        fun installPluginWatcherBridge(
            context: Context,
            scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
            repositoryProvider: (Context) -> ProactiveProposalRepository = ::forContext,
        ) {
            val app = context.applicationContext ?: context
            Plugin2WatcherEngine.globalProposalEmitter = Plugin2ProactiveProposalEmitter {
                pluginId, watcherId, title, summary, urgency, actionPayloadJson, dedupKey ->
                val draft = buildPluginWatcherDraft(
                    pluginId = pluginId,
                    watcherId = watcherId,
                    title = title,
                    summary = summary,
                    urgency = urgency,
                    actionPayloadJson = actionPayloadJson,
                    dedupKey = dedupKey,
                )
                scope.launch {
                    runCatching { repositoryProvider(app).submit(draft) }
                }
            }
        }

        internal fun buildPluginWatcherDraft(
            pluginId: String,
            watcherId: String,
            title: String,
            summary: String,
            urgency: String,
            actionPayloadJson: String,
            dedupKey: String,
        ): ProactiveProposalDraft {
            val mappedUrgency = when (urgency.trim().lowercase()) {
                "critical", "high" -> ProactiveProposalUrgency.HIGH
                "low" -> ProactiveProposalUrgency.LOW
                else -> ProactiveProposalUrgency.NORMAL
            }
            val payloadObj = runCatching { JSONObject(actionPayloadJson) }.getOrDefault(JSONObject())
            payloadObj.put("pluginId", pluginId).put("watcherId", watcherId)
            return ProactiveProposalDraft(
                dedupKey = dedupKey.trim().ifBlank { "plugin2:$pluginId:$watcherId:${summary.hashCode()}" },
                category = ProactiveProposalCategory.PLUGIN,
                urgency = mappedUrgency,
                title = title.trim().ifBlank { pluginId }.take(60),
                shortSummary = summary.trim().take(80),
                sourcePackage = "plugin2:${pluginId.trim()}",
                actionType = ACTION_LOCAL_REVIEW_ONLY,
                actionPayloadJson = payloadObj.toString(),
                ttlMs = DEFAULT_TTL_MS,
                cooldownMs = AttentionGovernanceEngine.DEFAULT_COOLDOWN_MS,
            )
        }
    }
}
