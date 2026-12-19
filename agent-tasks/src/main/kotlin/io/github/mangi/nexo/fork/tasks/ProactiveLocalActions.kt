package io.github.mangi.nexo.fork.tasks

import io.github.mangi.nexo.fork.tasks.ProactiveActions.ACTION_COPY_CODE
import io.github.mangi.nexo.fork.tasks.ProactiveActions.ACTION_OPEN_TRAVEL_BRIEF
import io.github.mangi.nexo.fork.tasks.ProactiveActions.ACTION_REVIEW_BILL
import io.github.mangi.nexo.fork.tasks.ProactiveActions.ACTION_PREPARE_MEETING_BRIEF
import io.github.mangi.nexo.fork.tasks.ProactiveActions.ACTION_OPEN_DIGEST
import io.github.mangi.nexo.fork.tasks.ProactiveActions.ACTION_SCREENSHOT_QUICK_ACTIONS
import io.github.mangi.nexo.fork.tasks.ProactiveActions.ACTION_CREATE_REMINDER_TASK
import io.github.mangi.nexo.fork.tasks.ProactiveActions.ACTION_CREATE_ROUTINE_TASK
import io.github.mangi.nexo.fork.tasks.ProactiveActions.ACTION_LOCAL_REVIEW_ONLY
import io.github.mangi.nexo.fork.tasks.ProactiveActions.ACTION_COMMITMENT_FOLLOW_UP
import io.github.mangi.nexo.fork.tasks.ProactiveActions.ACTION_STATUS_ALERT
import io.github.mangi.nexo.fork.tasks.ProactiveActions.ACTION_PROACTIVE_CHECK_IN
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import org.json.JSONObject

internal class ActionUnavailable : Exception()

internal class ProactiveLocalActions(
    private val tasks: AgentTaskDao,
    private val automation: AutomationRepository,
    private val clock: () -> Long,
    private val copyCode: (String) -> Boolean,
) {
    suspend fun perform(
        proposal: ProactiveProposalEntity,
        payload: JSONObject,
    ): Pair<String, ProactiveUiAction?> = when (proposal.actionType) {
        ACTION_COPY_CODE -> {
            val code = payload.optString("code").trim()
            if (code.isNotEmpty()) {
                if (!copyCode(code)) throw ActionUnavailable()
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
            if (payload.has("dueAt")) {
                if (dueAt <= clock() || !automation.createNotebookReminder(key, quote, dueAt, zoneId)) {
                    throw ActionUnavailable()
                }
                "已加入定时任务" to null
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
            if (tasks.definition(taskId) == null) {
                automation.save(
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
}
