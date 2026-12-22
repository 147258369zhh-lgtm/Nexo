package io.github.mangi.nexo.ui.screens.tasks

import io.github.zhh_lgtm.nexo.ui.foundation.NexoSingleLineText
import android.Manifest
import android.content.Intent
import android.net.Uri
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.rememberLazyListState
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.control.NexoAppControlEvents
import io.github.mangi.nexo.fork.tasks.*
import io.github.mangi.nexo.ui.components.*
import io.github.mangi.nexo.ui.markdown.MarkdownImage
import io.github.mangi.nexo.ui.markdown.MarkdownImageBlock
import io.github.mangi.nexo.ui.markdown.MarkdownTone
import io.github.mangi.nexo.ui.markdown.StaticMarkdown
import io.github.zhh_lgtm.nexo.ui.automation.BriefingPage
import io.github.zhh_lgtm.nexo.ui.automation.DigestHistory
import io.github.zhh_lgtm.nexo.ui.automation.briefingHistoryItem
import io.github.zhh_lgtm.nexo.ui.automation.BriefingTopics
import io.github.zhh_lgtm.nexo.ui.automation.briefingBodyWithoutDuplicateTopics
import io.github.zhh_lgtm.nexo.ui.automation.isSafeBriefingWebUrl
import androidx.compose.ui.platform.LocalUriHandler
import org.json.JSONException
import org.json.JSONObject
import io.github.mangi.nexo.ui.navigation.AppRoute
import io.github.zhh_lgtm.nexo.ui.automation.ProactiveBriefingDialog
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

private val DefaultProactiveChatPromptHandler: (String) -> Unit = {}
private val ProactiveTimeFormatter: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")

/** Standalone ColorOS screen for Proactive Assistant (Muse), decoupled from Scheduled Automation. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ProactiveAssistantScreen(
    onBack: () -> Unit,
    @Suppress("UNUSED_PARAMETER") onNavigate: (AppRoute) -> Unit = {},
    onOpenChatPrompt: (String) -> Unit = DefaultProactiveChatPromptHandler,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    val repository = remember(context) { ProactiveProposalRepository.forContext(context) }
    val governance = remember(repository) { repository.governanceEngine() }
    val inboxSettings = remember(governance, context) {
        ProactiveInboxSettings(governance) { ProactiveDigestScheduler.sync(context) }
    }

    val allProposals by remember(repository) { repository.observeActive() }.collectAsStateWithLifecycle(initialValue = emptyList())
    val activeIds = remember(allProposals) { allProposals.map { it.id } }
    var historyPage by remember { mutableStateOf(BriefingPage()) }
    val historyCount by remember(repository, activeIds) {
        repository.digestHistoryCount(activeIds)
    }.collectAsStateWithLifecycle(initialValue = 0)
    val page = historyPage.move(0, historyCount)
    val pastDigests by remember(repository, activeIds, page) {
        repository.digestHistoryRows(activeIds, page.limit, page.offset)
    }.collectAsStateWithLifecycle(initialValue = emptyList())
    val historyItems = remember(pastDigests) {
        pastDigests.map { briefingHistoryItem(it.id, it.dedupKey, it.title, it.summary, it.createdAt) }
    }
    val (primaryProposals, silentBatchProposals) = remember(allProposals) { groupInboxProposals(allProposals) }

    val settings by remember(governance) { governance.observeSettings() }.collectAsStateWithLifecycle(initialValue = governance.settings())
    val demotedKeys by remember(governance) { governance.observeDemotedKeys() }.collectAsStateWithLifecycle(initialValue = governance.demotedCategories())
    val lastRunHealth by remember(governance) { governance.observeLastRunHealth() }.collectAsStateWithLifecycle(initialValue = governance.lastRunHealth())

    val demotedCategories = remember(demotedKeys) { governance.demotedCategoryList(demotedKeys) }

    var permissionHealth by remember(context) { mutableStateOf(AutomationTriggers.inspectProactivePermissions(context)) }
    var statusBanner by remember { mutableStateOf<String?>(null) }
    var busyProposalId by remember { mutableStateOf<String?>(null) }
    var activeDigest by remember { mutableStateOf<ProactiveUiAction.OpenDigest?>(null) }
    var editingDigestTime by remember { mutableStateOf<ProactiveDigestPeriod?>(null) }
    var showDeliveryChannelDialog by remember { mutableStateOf(false) }
    var showCustomTopicsDialog by remember { mutableStateOf(false) }
    var expandAllInbox by remember { mutableStateOf(false) }
    var expandSilentBatch by remember { mutableStateOf(false) }
    var calendarPromptedThisSession by remember { mutableStateOf(false) }
    var pendingCalendarContinuation by remember { mutableStateOf<(() -> Unit)?>(null) }

    val snoozedMsg = stringResource(R.string.proactive_snoozed_toast)
    val dismissedMsg = stringResource(R.string.proactive_dismissed_toast)

    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                permissionHealth = AutomationTriggers.inspectProactivePermissions(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val calendarPermissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        permissionHealth = AutomationTriggers.inspectProactivePermissions(context)
        val next = pendingCalendarContinuation
        pendingCalendarContinuation = null
        next?.invoke()
        if (!granted) statusBanner = "未授日历权限，将仅汇总其他来源的上下文建议"
    }

    val notifPermissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        permissionHealth = AutomationTriggers.inspectProactivePermissions(context)
        if (!granted) {
            ProactiveSettingsNavigation.openAppNotificationSettings(context)
        }
    }

    fun runWithOptionalCalendarPermission(action: () -> Unit) {
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED
        if (granted || calendarPromptedThisSession) {
            action()
        } else {
            calendarPromptedThisSession = true
            pendingCalendarContinuation = action
            calendarPermissionLauncher.launch(Manifest.permission.READ_CALENDAR)
        }
    }

    fun dispatchPrompt(prompt: String, attachmentUri: String?) {
        if (attachmentUri.isNullOrBlank() && onOpenChatPrompt !== DefaultProactiveChatPromptHandler) {
            onOpenChatPrompt(prompt)
        } else {
            launchProactiveChatPrompt(context, prompt, attachmentUri)
        }
    }

    fun triggerManualGeneration() {
        runWithOptionalCalendarPermission {
            ProactiveDigestScheduler.triggerImmediateScan(context, manual = true)
            statusBanner = "已开始扫描日程、待办、任务与最新简报，片刻后自动刷新…"
        }
    }

    fun handleExecute(proposal: ProactiveProposalEntity) {
        busyProposalId = proposal.id
        scope.launch {
            try {
                val result = repository.executeProposal(proposal.id)
                statusBanner = result.message
                when (val uiAction = result.uiAction) {
                    is ProactiveUiAction.OpenDigest -> activeDigest = uiAction
                    is ProactiveUiAction.LaunchChatPrompt -> dispatchPrompt(uiAction.prompt, uiAction.attachmentUri)
                    is ProactiveUiAction.OpenPluginPage -> {
                        val key = if (uiAction.page.isNotBlank()) "plugin_app:${uiAction.pluginId}|${uiAction.page}" else "plugin_app:${uiAction.pluginId}"
                        NexoAppControlEvents.navigate(key)
                    }
                    null -> Unit
                }
            } finally {
                busyProposalId = null
            }
        }
    }

    fun handleSnooze(proposal: ProactiveProposalEntity) {
        busyProposalId = proposal.id
        scope.launch {
            try {
                repository.snooze(proposal.id)
                statusBanner = snoozedMsg
            } finally {
                busyProposalId = null
            }
        }
    }

    fun handleDismiss(proposal: ProactiveProposalEntity) {
        busyProposalId = proposal.id
        scope.launch {
            try {
                repository.dismiss(proposal.id)
                statusBanner = dismissedMsg
            } finally {
                busyProposalId = null
            }
        }
    }

    MiuixScaffoldPage(title = "主动助手", onBack = onBack, listState = listState) {
        statusBanner?.takeIf(String::isNotBlank)?.let { banner ->
            item(key = "muse_status_banner") {
                NexoSettingsCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
                    Text(
                        text = banner,
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.primary,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                    )
                }
            }
        }

        // 1. Live Permission Health Strip (Bug 8)
        item(key = "muse_permission_health") {
            MusePermissionHealthCard(
                health = permissionHealth,
                onRequestCalendar = { calendarPermissionLauncher.launch(Manifest.permission.READ_CALENDAR) },
                onOpenNotificationListener = { ProactiveSettingsNavigation.openNotificationListenerSettings(context) },
                onOpenUsageAccess = { ProactiveSettingsNavigation.openUsageAccessSettings(context) },
                onRequestNotifications = {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    } else {
                        ProactiveSettingsNavigation.openAppNotificationSettings(context)
                    }
                },
            )
        }

        // 2. Clean Inbox Header + Human-Centric Proposal Cards
        item(key = "muse_inbox_header") {
            Row(
                modifier = Modifier.fillMaxWidth().padding(end = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val title = if (primaryProposals.isNotEmpty()) "待你确认的建议 · ${primaryProposals.size}" else "待你确认的建议"
                NexoSettingsSmallTitle(text = title, modifier = Modifier.weight(1f).padding(start = 4.dp))
                NexoCompactAction(
                    text = "立即扫描",
                    icon = NexoIcons.Refresh,
                    selected = settings.enabled,
                    enabled = settings.enabled,
                    onClick = ::triggerManualGeneration,
                )
            }
        }

        if (primaryProposals.isEmpty()) {
            item(key = "muse_inbox_empty") {
                NexoSettingsCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        NexoIconTile(NexoIcons.AutoAwesome, tone = NexoIconTone.AUTOMATION, size = 36.dp, glyphSize = 19.dp)
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text("当前很安静，暂无待处理建议", style = MiuixTheme.textStyles.body2, fontWeight = FontWeight.Medium)
                            Text(
                                text = if (settings.enabled) "有临近日程、取件码、待办到期或晨晚报时，会以清晰卡片出现在这里" else "开启下方总开关后，主动助手会在需要时温和提醒你",
                                style = MiuixTheme.textStyles.footnote1,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        } else {
            val visiblePrimary = if (expandAllInbox) primaryProposals else primaryProposals.take(3)
            visiblePrimary.forEach { proposal ->
                item(key = "muse_proposal:${proposal.id}") {
                    val busy = busyProposalId == proposal.id
                    MuseProposalCard(
                        proposal = proposal,
                        enabled = !busy,
                        onExecute = { handleExecute(proposal) },
                        onSnooze = { handleSnooze(proposal) },
                        onDismiss = { handleDismiss(proposal) },
                    )
                }
            }
            if (primaryProposals.size > 3) {
                item(key = "muse_inbox_toggle_more") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 2.dp)
                            .clip(smoothShape(12.dp))
                            .clickable { expandAllInbox = !expandAllInbox }
                            .padding(vertical = 8.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = if (expandAllInbox) "收起其余建议" else "展开全部 ${primaryProposals.size} 条建议",
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.primary,
                            fontWeight = FontWeight.Medium,
                        )
                        Icon(
                            imageVector = if (expandAllInbox) NexoIcons.ExpandLess else NexoIcons.ExpandMore,
                            contentDescription = null,
                            tint = MiuixTheme.colorScheme.primary,
                        )
                    }
                }
            }
        }

        // 3. Collapsible DIGEST_BATCH Silent Rollup Drawer (Bug 1)
        if (silentBatchProposals.isNotEmpty()) {
            item(key = "muse_silent_batch_header") {
                NexoSettingsCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { expandSilentBatch = !expandSilentBatch }
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = "静默汇总建议 · ${silentBatchProposals.size} 条",
                                style = MiuixTheme.textStyles.body2,
                                fontWeight = FontWeight.Medium,
                            )
                            Text(
                                text = "低优先级 / 免打扰时段 / 降权条目，已自动归入晨晚报正文",
                                style = MiuixTheme.textStyles.footnote2,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                        }
                        Icon(
                            imageVector = if (expandSilentBatch) NexoIcons.ExpandLess else NexoIcons.ExpandMore,
                            contentDescription = null,
                            tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                }
            }
            if (expandSilentBatch) {
                silentBatchProposals.forEach { proposal ->
                    item(key = "muse_silent:${proposal.id}") {
                        val busy = busyProposalId == proposal.id
                        MuseProposalCard(
                            proposal = proposal,
                            enabled = !busy,
                            onExecute = { handleExecute(proposal) },
                            onSnooze = { handleSnooze(proposal) },
                            onDismiss = { handleDismiss(proposal) },
                        )
                    }
                }
            }
        }

        if (historyCount > 0) {
            item(key = "muse_digest_history_title") {
                NexoSettingsSmallTitle(text = "简报历史", modifier = Modifier.padding(start = 4.dp))
            }
            item(key = "muse_digest_history") {
                NexoSettingsGroup {
                    DigestHistory(historyItems, historyCount, page, { historyPage = it }) { id ->
                        scope.launch {
                            try {
                                val proposal = repository.getById(id)
                                if (proposal == null) statusBanner = "简报已不存在"
                                else activeDigest = digestFromHistory(proposal)
                            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                            catch (_: Exception) { statusBanner = "简报读取失败，请重试" }
                        }
                    }
                }
            }
        }

        item(key = "muse_group_basic_title") {
            NexoSettingsSmallTitle(text = "基础播报", modifier = Modifier.padding(start = 4.dp))
        }
        item(key = "muse_group_basic") {
            MuseBasicBroadcastGroup(
                settings = settings,
                health = lastRunHealth,
                onEnabledChange = { enabled ->
                    inboxSettings.setEnabled(enabled)
                    statusBanner = if (enabled) "主动助手已开启" else "主动助手已关闭，插件 2.0 实时空间监控不受影响"
                },
                onMorningToggle = { enabled ->
                    if (enabled) runWithOptionalCalendarPermission {
                        inboxSettings.setDigestEnabled(ProactiveDigestPeriod.MORNING, true)
                    } else {
                        inboxSettings.setDigestEnabled(ProactiveDigestPeriod.MORNING, false)
                    }
                },
                onMorningTimeClick = { editingDigestTime = ProactiveDigestPeriod.MORNING },
                onEveningToggle = { enabled ->
                    if (enabled) runWithOptionalCalendarPermission {
                        inboxSettings.setDigestEnabled(ProactiveDigestPeriod.EVENING, true)
                    } else {
                        inboxSettings.setDigestEnabled(ProactiveDigestPeriod.EVENING, false)
                    }
                },
                onEveningTimeClick = { editingDigestTime = ProactiveDigestPeriod.EVENING },
                onDeliveryChannelClick = { showDeliveryChannelDialog = true },
                onCustomTopicsClick = { showCustomTopicsDialog = true },
            )
        }

        item(key = "muse_group_triggers_title") {
            NexoSettingsSmallTitle(text = "主动触发开关", modifier = Modifier.padding(start = 4.dp))
        }
        item(key = "muse_group_triggers") {
            MuseTriggerSwitchesGroup(
                settings = settings,
                onUpcomingChange = { enabled ->
                    governance.setUpcomingContextEnabled(enabled)
                    if (enabled && !permissionHealth.calendarGranted) {
                        calendarPermissionLauncher.launch(Manifest.permission.READ_CALENDAR)
                    }
                },
                onNotificationChange = { enabled ->
                    governance.setNotificationClassifierEnabled(enabled)
                    if (enabled && !permissionHealth.notificationListenerGranted) {
                        statusBanner = "请先在顶部权限体检中开启「通知使用权」，以便捕获取件码与账单"
                    }
                },
                onCommitmentChange = { governance.setCommitmentFollowUpEnabled(it) },
                onStatusAlertChange = { governance.setStatusAlertEnabled(it) },
                onRoutineChange = { enabled ->
                    governance.setRoutineInferenceEnabled(enabled)
                    if (enabled && !permissionHealth.usageAccessGranted) {
                        statusBanner = "如需识别应用打开习惯，可在顶部权限体检中开启「使用情况」权限"
                    }
                },
                onCheckInChange = { governance.setProactiveCheckInEnabled(it) },
            )
        }

        item(key = "muse_group_governance_title") {
            NexoSettingsSmallTitle(text = "打扰治理", modifier = Modifier.padding(start = 4.dp))
        }
        item(key = "muse_group_governance") {
            MuseDistractionGovernanceGroup(
                settings = settings,
                demotedCategories = demotedCategories,
                onDailyCapCycle = {
                    val next = inboxSettings.cycleDailyCap(settings.dailyProactiveCap)
                    statusBanner = "每日主动提醒上限已设为 $next 条"
                },
                onQuietHoursCycle = {
                    inboxSettings.cycleQuietHours(settings)
                },
                onResetCategory = { category ->
                    governance.resetDemotion(category)
                    statusBanner = "已恢复「${category.label}」的主动提醒"
                },
                onResetAll = {
                    governance.resetAllDemotions()
                    statusBanner = "已恢复全部被降权的建议分类"
                },
            )
        }

        item(key = "muse_bottom_spacer") { Spacer(modifier = Modifier.height(20.dp)) }
    }

    activeDigest?.let { digest ->
        ProactiveBriefingDialog(
            title = digest.title,
            onDismiss = { activeDigest = null },
            content = { BriefingContent(digest) },
            actions = {
                MiuixDialogActions(
                    confirmText = "去对话安排",
                    cancelText = "关闭",
                    onCancel = { activeDigest = null },
                    onConfirm = {
                        val prompt = "请根据这份简报帮我安排优先级和行动计划：\n${digest.title}\n${digest.body}"
                        activeDigest = null
                        dispatchPrompt(prompt, null)
                    },
                )
            },
        )
    }

    editingDigestTime?.let { period ->
        val isMorning = period == ProactiveDigestPeriod.MORNING
        CompactDigestTimeWheelDialog(
            title = if (isMorning) "设置晨报时间" else "设置晚报时间",
            initialMinuteOfDay = if (isMorning) settings.morningDigestMinute else settings.eveningDigestMinute,
            isMorning = isMorning,
            onDismiss = { editingDigestTime = null },
            onConfirm = { minuteOfDay ->
                inboxSettings.setDigestTime(period, minuteOfDay)
                statusBanner = "${if (isMorning) "晨报" else "晚报"}时间已设为 ${ProactiveGovernanceSettings.formatMinute(minuteOfDay)}"
                editingDigestTime = null
            },
        )
    }

    if (showDeliveryChannelDialog) {
        DigestDeliveryChannelDialog(
            selected = settings.digestDeliveryChannel,
            onDismiss = { showDeliveryChannelDialog = false },
            onSelect = { channel ->
                governance.setDigestDeliveryChannel(channel)
                statusBanner = "晨晚报推送方式已设为「${channel.label}」"
                showDeliveryChannelDialog = false
            },
        )
    }

    if (showCustomTopicsDialog) {
        DigestCustomTopicsDialog(
            topics = settings.customDigestTopics,
            onAddTopic = { topic -> governance.addCustomDigestTopic(topic) },
            onRemoveTopic = { topic -> governance.removeCustomDigestTopic(topic) },
            onDismiss = { showCustomTopicsDialog = false },
        )
    }
}

@Composable
private fun MuseBasicBroadcastGroup(
    settings: ProactiveGovernanceSettings,
    health: ProactiveLastRunHealth?,
    onEnabledChange: (Boolean) -> Unit,
    onMorningToggle: (Boolean) -> Unit,
    onMorningTimeClick: () -> Unit,
    onEveningToggle: (Boolean) -> Unit,
    onEveningTimeClick: () -> Unit,
    onDeliveryChannelClick: () -> Unit,
    onCustomTopicsClick: () -> Unit,
) {
    val pillText = when {
        !settings.enabled -> "已关闭"
        health?.status == ProactiveDigestWork.STATUS_DEFERRED -> "等待重试"
        health?.status == ProactiveDigestWork.STATUS_FAILED -> "需关注"
        else -> "运行中"
    }
    val pillTone = when {
        !settings.enabled -> NexoStatusTone.Neutral
        health?.status == ProactiveDigestWork.STATUS_DEFERRED || health?.status == ProactiveDigestWork.STATUS_FAILED -> NexoStatusTone.Warning
        else -> NexoStatusTone.Positive
    }
    NexoSettingsGroup {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                NexoIconTile(NexoIcons.AutoAwesome, tone = if (settings.enabled) NexoIconTone.AUTOMATION else NexoIconTone.MODEL, size = 40.dp, glyphSize = 22.dp)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("主动助手", style = MiuixTheme.textStyles.main, fontWeight = FontWeight.SemiBold)
                        NexoStatusPill(text = pillText, tone = pillTone)
                    }
                    Text(
                        text = "统一控制晨晚报与主动提醒；插件 2.0 实时监控独立运行",
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
                Switch(checked = settings.enabled, onCheckedChange = onEnabledChange, colors = nexoGlassSwitchColors())
            }
            val healthLine = when {
                !settings.enabled -> "已暂停主动感知 · 插件 2.0 实时空间监控不受影响"
                health != null && health.timestampMs > 0L -> {
                    val timeStr = Instant.ofEpochMilli(health.timestampMs).atZone(ZoneId.systemDefault()).format(ProactiveTimeFormatter)
                    "最近感知 $timeStr · ${health.reason}"
                }
                else -> "待机感知中 · 自动遵循每日上限与免打扰时段"
            }
            Text(healthLine, style = MiuixTheme.textStyles.footnote1, color = MiuixTheme.colorScheme.onSurfaceVariantSummary, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
        NexoSettingsSwitchPreference(checked = settings.morningDigestEnabled, onCheckedChange = onMorningToggle, title = "晨报", summary = "每日汇总日程、账单、静默建议与订阅主题", enabled = settings.enabled)
        if (settings.morningDigestEnabled) {
            NexoSettingsArrowPreference(title = "晨报时间", summary = "${ProactiveGovernanceSettings.formatMinute(settings.morningDigestMinute)}（点击自选时间）", enabled = settings.enabled, onClick = onMorningTimeClick)
        }
        NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
        NexoSettingsSwitchPreference(checked = settings.eveningDigestEnabled, onCheckedChange = onEveningToggle, title = "晚报", summary = "每晚复盘今日完成的任务与对话、账单与明日日程", enabled = settings.enabled)
        if (settings.eveningDigestEnabled) {
            NexoSettingsArrowPreference(title = "晚报时间", summary = "${ProactiveGovernanceSettings.formatMinute(settings.eveningDigestMinute)}（点击自选时间）", enabled = settings.enabled, onClick = onEveningTimeClick)
        }
        NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
        NexoSettingsArrowPreference(
            title = "推送方式",
            summary = if (settings.digestDeliveryChannel.sendsNotification) DigestDeliveryChannel.NOTIFICATION_ONLY.label else DigestDeliveryChannel.CARD_ONLY.label,
            enabled = settings.enabled,
            onClick = onDeliveryChannelClick,
        )
        NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
        val topicsSummary = if (settings.customDigestTopics.isEmpty()) {
            "未设置（复用你的联网搜索配置，支持 AI 动态等主题简报）"
        } else {
            val preview = settings.customDigestTopics.take(2).joinToString("、")
            val suffix = if (settings.customDigestTopics.size > 2) " 等 ${settings.customDigestTopics.size} 项" else ""
            "已关注：$preview$suffix"
        }
        NexoSettingsArrowPreference(
            title = "自定义关注主题",
            summary = topicsSummary,
            enabled = settings.enabled,
            onClick = onCustomTopicsClick,
        )
    }
}

@Composable
private fun MuseTriggerSwitchesGroup(
    settings: ProactiveGovernanceSettings,
    onUpcomingChange: (Boolean) -> Unit,
    onNotificationChange: (Boolean) -> Unit,
    onCommitmentChange: (Boolean) -> Unit,
    onStatusAlertChange: (Boolean) -> Unit,
    onRoutineChange: (Boolean) -> Unit,
    onCheckInChange: (Boolean) -> Unit,
) {
    NexoSettingsGroup {
        NexoSettingsSwitchPreference(checked = settings.upcomingContextEnabled, onCheckedChange = onUpcomingChange, title = "临近日程、航旅与账单提醒", summary = "会前准备、出发前清单与账单核对", enabled = settings.enabled)
        NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
        NexoSettingsSwitchPreference(checked = settings.notificationClassifierEnabled, onCheckedChange = onNotificationChange, title = "通知语义捕获", summary = "自动提取取件码、账单与截止日（严格排除验证码）", enabled = settings.enabled)
        NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
        NexoSettingsSwitchPreference(checked = settings.commitmentFollowUpEnabled, onCheckedChange = onCommitmentChange, title = "待办与承诺到期跟进", summary = "记事本提醒与待办临期/逾期时温和跟进", enabled = settings.enabled)
        NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
        NexoSettingsSwitchPreference(checked = settings.statusAlertEnabled, onCheckedChange = onStatusAlertChange, title = "后台任务异常主动报信", summary = "自动任务失败或等待处理时主动告知并支持一键重试", enabled = settings.enabled)
        NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
        NexoSettingsSwitchPreference(checked = settings.routineInferenceEnabled, onCheckedChange = onRoutineChange, title = "高频习惯建议（默认关闭）", summary = "离线识别多日重复习惯，建议一键转为自动任务", enabled = settings.enabled)
        NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
        NexoSettingsSwitchPreference(checked = settings.proactiveCheckInEnabled, onCheckedChange = onCheckInChange, title = "主动关怀与轻聊（默认关闭）", summary = "超过 18 小时未互动时轻柔问候，严格遵守每日上限与免打扰", enabled = settings.enabled)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MuseDistractionGovernanceGroup(
    settings: ProactiveGovernanceSettings,
    demotedCategories: List<ProactiveProposalCategory>,
    onDailyCapCycle: () -> Unit,
    onQuietHoursCycle: () -> Unit,
    onResetCategory: (ProactiveProposalCategory) -> Unit,
    onResetAll: () -> Unit,
) {
    NexoSettingsGroup {
        NexoSettingsArrowPreference(
            title = "每日主动提醒上限",
            summary = "每天最多 ${settings.dailyProactiveCap} 条非简报提醒（点击切换 2 / 3 / 5 / 8）",
            enabled = settings.enabled,
            onClick = onDailyCapCycle,
        )
        NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
        NexoSettingsArrowPreference(
            title = "免打扰时段",
            summary = "${settings.quietWindowLabel()}（期间降级为静默简报并暂停轻聊）",
            enabled = settings.enabled,
            onClick = onQuietHoursCycle,
        )
        NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
        if (demotedCategories.isEmpty()) {
            NexoSettingsArrowPreference(
                title = "重置降权类别",
                summary = "暂无被静默的建议分类（连续忽略 2 次会自动降权）",
                enabled = false,
                onClick = {},
            )
        } else {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("已降权分类 · 点击单个恢复", style = MiuixTheme.textStyles.body2, fontWeight = FontWeight.Medium)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    demotedCategories.forEach { category ->
                        NexoChoiceChip(text = "${category.label} · 恢复", selected = true, onClick = { onResetCategory(category) })
                    }
                }
                NexoEqualButtonRow(actions = listOf(NexoDialogActionSpec("一键恢复全部已降权分类", onResetAll)), buttonHeight = 40.dp)
            }
        }
    }
}

@Composable
private fun MuseProposalCard(
    proposal: ProactiveProposalEntity,
    enabled: Boolean,
    onExecute: () -> Unit,
    onSnooze: () -> Unit,
    onDismiss: () -> Unit,
) {
    val category = proposal.parsedCategory()
    val copy = remember(proposal.id, proposal.actionType, proposal.actionPayloadJson, proposal.sourcePackage) {
        describeProactiveAction(proposal)
    }
    val tone = when (proposal.parsedUrgency()) {
        ProactiveProposalUrgency.HIGH -> NexoStatusTone.Warning
        ProactiveProposalUrgency.NORMAL -> if (category == ProactiveProposalCategory.DIGEST) NexoStatusTone.Positive else NexoStatusTone.Neutral
        ProactiveProposalUrgency.LOW -> NexoStatusTone.Neutral
    }
    NexoSettingsCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 5.dp)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                NexoStatusPill(text = category.label, tone = tone)
                NexoSingleLineText(
                    text = copy.sourceLabel,
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
            Text(
                text = proposal.title,
                style = MiuixTheme.textStyles.main,
                fontWeight = FontWeight.SemiBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (proposal.shortSummary.isNotBlank()) {
                Text(
                    text = proposal.shortSummary,
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                text = copy.effectHint,
                style = MiuixTheme.textStyles.footnote2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.85f),
            )
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                NexoCompactAction(
                    text = copy.primaryButtonLabel,
                    icon = NexoIcons.MirroredArrowForward,
                    selected = true,
                    enabled = enabled,
                    onClick = onExecute,
                )
                Spacer(Modifier.weight(1f))
                NexoCompactAction(
                    text = "稍后",
                    icon = NexoIcons.Schedule,
                    enabled = enabled,
                    onClick = onSnooze,
                )
                NexoCompactAction(
                    text = "忽略",
                    icon = NexoIcons.Close,
                    enabled = enabled,
                    onClick = onDismiss,
                )
            }
        }
    }
}

internal fun digestFromHistory(proposal: ProactiveProposalEntity): ProactiveUiAction.OpenDigest {
    val body = try {
        formatDigestBody(proposal, JSONObject(proposal.actionPayloadJson))
    } catch (_: JSONException) {
        proposal.shortSummary
    }
    return ProactiveUiAction.OpenDigest(proposal.title, body, proposal.actionPayloadJson)
}

@Composable
internal fun BriefingContent(digest: ProactiveUiAction.OpenDigest) {
    val uriHandler = LocalUriHandler.current
    val context = LocalContext.current
    var linkError by remember { mutableStateOf(false) }
    StaticMarkdown(content = briefingBodyWithoutDuplicateTopics(digest.body, digest.payloadJson), tone = MarkdownTone.Answer)
    BriefingTopics(
        payload = digest.payloadJson,
        onOpenLink = { url ->
            try { uriHandler.openUri(url); linkError = false } catch (_: Exception) { linkError = true }
        },
        onOpenAttachment = { value ->
            try {
                val uri = Uri.parse(value)
                if (uri.scheme == "content") {
                    context.startActivity(Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(uri, context.contentResolver.getType(uri) ?: "application/octet-stream")
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    })
                } else if (isSafeBriefingWebUrl(value)) {
                    uriHandler.openUri(value)
                } else {
                    throw IllegalArgumentException("Unsupported attachment URI")
                }
                linkError = false
            } catch (_: Exception) {
                linkError = true
            }
        },
        image = { uri, title -> MarkdownImageBlock(MarkdownImage(offset = 0, url = uri, alt = title)) },
    )
    if (linkError) top.yukonga.miuix.kmp.basic.Text("链接或附件无法打开")
}
