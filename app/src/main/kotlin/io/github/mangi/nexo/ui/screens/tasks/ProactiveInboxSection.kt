package io.github.mangi.nexo.ui.screens.tasks

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.control.NexoAppControlEvents
import io.github.mangi.nexo.fork.tasks.ProactiveDigestScheduler
import io.github.mangi.nexo.fork.tasks.ProactiveDigestPeriod
import io.github.mangi.nexo.fork.tasks.ProactiveInboxSettings
import io.github.mangi.nexo.fork.tasks.ProactiveGovernanceSettings
import io.github.mangi.nexo.fork.tasks.ProactiveProposalCategory
import io.github.mangi.nexo.fork.tasks.ProactiveProposalEntity
import io.github.mangi.nexo.fork.tasks.ProactiveProposalRepository
import io.github.mangi.nexo.fork.tasks.ProactiveProposalUrgency
import io.github.mangi.nexo.fork.tasks.ProactiveUiAction
import io.github.mangi.nexo.fork.tasks.describeProactiveAction
import io.github.mangi.nexo.ui.MainActivity
import io.github.mangi.nexo.ui.components.MiuixDialogActions
import io.github.mangi.nexo.ui.components.NexoCompactAction
import io.github.mangi.nexo.ui.components.NexoIconTile
import io.github.mangi.nexo.ui.components.NexoIconTone
import io.github.mangi.nexo.ui.components.NexoSettingsArrowPreference
import io.github.mangi.nexo.ui.components.NexoSettingsCard
import io.github.mangi.nexo.ui.components.NexoSettingsSmallTitle
import io.github.mangi.nexo.ui.components.NexoSettingsSwitchPreference
import io.github.mangi.nexo.ui.components.NexoStatusPill
import io.github.mangi.nexo.ui.components.NexoStatusTone
import io.github.mangi.nexo.ui.components.NexoWindowDialog
import io.github.mangi.nexo.ui.components.nexoGlassSwitchColors
import io.github.zhh_lgtm.nexo.ui.automation.AutomationCardChrome
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * Minimalist Proactive Proposal Inbox & Digest settings section hosted inside [AgentTaskCenterScreen].
 * Talks exclusively to [ProactiveProposalRepository] and its governance engine (zero direct DB/DataStore refs).
 */
@Composable
internal fun ProactiveInboxSection(
    onStatusMessage: (String) -> Unit,
    modifier: Modifier = Modifier,
    onLaunchChatPrompt: ((prompt: String, attachmentUri: String?) -> Unit)? = null,
    onOpenPluginPage: ((pluginId: String, page: String) -> Unit)? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val repository = remember(context) { ProactiveProposalRepository.forContext(context) }
    val governance = remember(repository) { repository.governanceEngine() }
    val inboxSettings = remember(governance, context) {
        ProactiveInboxSettings(governance) { ProactiveDigestScheduler.sync(context) }
    }
    val proposals by remember(repository) { repository.observeActive() }
        .collectAsStateWithLifecycle(initialValue = emptyList())
    val settings by remember(governance) { governance.observeSettings() }
        .collectAsStateWithLifecycle(initialValue = governance.settings())

    var showSettings by remember { mutableStateOf(false) }
    var busyProposalId by remember { mutableStateOf<String?>(null) }
    var demotionTick by remember { mutableStateOf(0) }
    var activeDigest by remember { mutableStateOf<ProactiveUiAction.OpenDigest?>(null) }
    var calendarPromptedThisSession by remember { mutableStateOf(false) }
    var pendingCalendarContinuation by remember { mutableStateOf<(() -> Unit)?>(null) }
    val hasDemotions = remember(demotionTick, proposals) { governance.demotedCategories().isNotEmpty() }

    val scanMsg = stringResource(R.string.proactive_scan_triggered)
    val snoozedMsg = stringResource(R.string.proactive_snoozed_toast)
    val dismissedMsg = stringResource(R.string.proactive_dismissed_toast)
    val demotionsResetMsg = stringResource(R.string.proactive_demotions_reset_toast)

    val calendarPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        val action = pendingCalendarContinuation
        pendingCalendarContinuation = null
        action?.invoke()
        if (!granted) {
            onStatusMessage("未授日历权限，仅汇总其他来源")
        }
    }

    fun runWithOptionalCalendarPermission(action: () -> Unit) {
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_CALENDAR,
        ) == PackageManager.PERMISSION_GRANTED
        if (granted || calendarPromptedThisSession) {
            action()
        } else {
            calendarPromptedThisSession = true
            pendingCalendarContinuation = action
            calendarPermissionLauncher.launch(Manifest.permission.READ_CALENDAR)
        }
    }

    fun dispatchChatPrompt(prompt: String, attachmentUri: String?) {
        if (onLaunchChatPrompt != null) {
            onLaunchChatPrompt(prompt, attachmentUri)
            return
        }
        launchProactiveChatPrompt(context, prompt, attachmentUri)
    }

    fun dispatchPluginPage(pluginId: String, page: String) {
        if (onOpenPluginPage != null) {
            onOpenPluginPage(pluginId, page)
            return
        }
        val key = if (page.isNotBlank()) "plugin_app:$pluginId|$page" else "plugin_app:$pluginId"
        NexoAppControlEvents.navigate(key)
    }

    fun triggerManualScan() {
        runWithOptionalCalendarPermission {
            ProactiveDigestScheduler.triggerImmediateScan(context, manual = true)
            onStatusMessage(scanMsg)
        }
    }

    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(end = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val sectionTitle = stringResource(R.string.proactive_section_title)
            val titleText = if (proposals.isNotEmpty()) "$sectionTitle · ${proposals.size}" else sectionTitle
            NexoSettingsSmallTitle(
                text = titleText,
                modifier = Modifier
                    .weight(1f)
                    .padding(start = 4.dp),
            )
            NexoCompactAction(
                text = stringResource(R.string.proactive_action_scan),
                icon = Icons.Rounded.AutoAwesome,
                enabled = settings.enabled,
                onClick = ::triggerManualScan,
            )
            NexoCompactAction(
                text = stringResource(
                    if (showSettings) R.string.proactive_settings_collapse else R.string.proactive_settings_toggle,
                ),
                icon = Icons.Rounded.Tune,
                selected = showSettings,
                onClick = { showSettings = !showSettings },
            )
        }

        if (showSettings) {
            ProactiveSettingsCard(
                settings = settings,
                hasDemotions = hasDemotions,
                onEnabledChange = { enabled ->
                    inboxSettings.setEnabled(enabled)
                },
                onMorningDigestChange = { enabled ->
                    if (enabled) {
                        runWithOptionalCalendarPermission {
                            inboxSettings.setDigestEnabled(ProactiveDigestPeriod.MORNING, true)
                        }
                    } else {
                        inboxSettings.setDigestEnabled(ProactiveDigestPeriod.MORNING, false)
                    }
                },
                onEveningDigestChange = { enabled ->
                    if (enabled) {
                        runWithOptionalCalendarPermission {
                            inboxSettings.setDigestEnabled(ProactiveDigestPeriod.EVENING, true)
                        }
                    } else {
                        inboxSettings.setDigestEnabled(ProactiveDigestPeriod.EVENING, false)
                    }
                },
                onCycleQuietHours = {
                    inboxSettings.cycleQuietHours(settings)
                },
                onResetDemotions = {
                    governance.resetAllDemotions()
                    demotionTick++
                    onStatusMessage(demotionsResetMsg)
                },
            )
        }

        if (proposals.isEmpty()) {
            NexoSettingsCard(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    NexoIconTile(Icons.Rounded.AutoAwesome, tone = NexoIconTone.AUTOMATION, size = 32.dp, glyphSize = 18.dp)
                    Text(
                        text = stringResource(R.string.proactive_empty_hint),
                        style = MiuixTheme.textStyles.body2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        } else {
            proposals.take(6).forEach { proposal ->
                val busy = busyProposalId == proposal.id
                ProactiveProposalCard(
                    proposal = proposal,
                    enabled = !busy,
                    onExecute = {
                        busyProposalId = proposal.id
                        scope.launch {
                            try {
                                val result = repository.executeProposal(proposal.id)
                                onStatusMessage(result.message)
                                when (val uiAction = result.uiAction) {
                                    is ProactiveUiAction.OpenDigest -> activeDigest = uiAction
                                    is ProactiveUiAction.LaunchChatPrompt ->
                                        dispatchChatPrompt(uiAction.prompt, uiAction.attachmentUri)
                                    is ProactiveUiAction.OpenPluginPage ->
                                        dispatchPluginPage(uiAction.pluginId, uiAction.page)
                                    null -> Unit
                                }
                            } finally {
                                busyProposalId = null
                            }
                        }
                    },
                    onSnooze = {
                        busyProposalId = proposal.id
                        scope.launch {
                            try {
                                repository.snooze(proposal.id)
                                onStatusMessage(snoozedMsg)
                            } finally {
                                busyProposalId = null
                            }
                        }
                    },
                    onDismiss = {
                        busyProposalId = proposal.id
                        scope.launch {
                            try {
                                repository.dismiss(proposal.id)
                                onStatusMessage(dismissedMsg)
                            } finally {
                                busyProposalId = null
                            }
                        }
                    },
                )
            }
        }
        Spacer(modifier = Modifier.height(4.dp))
    }

    activeDigest?.let { digest ->
        NexoWindowDialog(
            show = true,
            title = digest.title,
            onDismissRequest = { activeDigest = null },
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = digest.body,
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurface,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 320.dp)
                        .verticalScroll(rememberScrollState()),
                )
                MiuixDialogActions(
                    confirmText = "去对话",
                    cancelText = "关闭",
                    onCancel = { activeDigest = null },
                    onConfirm = {
                        val prompt = "请根据这份简报帮我安排优先级和行动计划：\n${digest.title}\n${digest.body}"
                        activeDigest = null
                        dispatchChatPrompt(prompt, null)
                    },
                )
            }
        }
    }
}

internal fun launchProactiveChatPrompt(context: Context, prompt: String, attachmentUri: String?) {
    val intent = Intent(context, MainActivity::class.java).apply {
        action = Intent.ACTION_SEND
        putExtra(Intent.EXTRA_TEXT, prompt)
        if (!attachmentUri.isNullOrBlank()) {
            type = "image/*"
            putExtra(Intent.EXTRA_STREAM, Uri.parse(attachmentUri))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } else {
            type = "text/plain"
        }
        addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    runCatching { context.startActivity(intent) }
}

@Composable
private fun ProactiveProposalCard(
    proposal: ProactiveProposalEntity,
    enabled: Boolean,
    onExecute: () -> Unit,
    onSnooze: () -> Unit,
    onDismiss: () -> Unit,
) {
    val category = proposal.parsedCategory()
    val tone = when (proposal.parsedUrgency()) {
        ProactiveProposalUrgency.HIGH -> NexoStatusTone.Warning
        ProactiveProposalUrgency.NORMAL -> if (category == ProactiveProposalCategory.DIGEST) {
            NexoStatusTone.Positive
        } else {
            NexoStatusTone.Neutral
        }
        ProactiveProposalUrgency.LOW -> NexoStatusTone.Neutral
    }
    NexoSettingsCard(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                NexoStatusPill(text = category.label, tone = tone)
                Text(
                    text = proposal.title,
                    style = MiuixTheme.textStyles.body2,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
            if (proposal.shortSummary.isNotBlank()) {
                Text(
                    text = proposal.shortSummary,
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            val copy = remember(proposal.id, proposal.actionType, proposal.actionPayloadJson, proposal.sourcePackage) {
                describeProactiveAction(proposal)
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                NexoCompactAction(
                    text = copy.primaryButtonLabel,
                    icon = Icons.Rounded.PlayArrow,
                    selected = true,
                    enabled = enabled,
                    onClick = onExecute,
                )
                NexoCompactAction(
                    text = stringResource(R.string.proactive_action_snooze),
                    icon = Icons.Rounded.Schedule,
                    enabled = enabled,
                    onClick = onSnooze,
                )
                NexoCompactAction(
                    text = stringResource(R.string.proactive_action_dismiss),
                    icon = Icons.Rounded.Close,
                    enabled = enabled,
                    onClick = onDismiss,
                )
            }
        }
    }
}

@Composable
private fun ProactiveSettingsCard(
    settings: ProactiveGovernanceSettings,
    hasDemotions: Boolean,
    onEnabledChange: (Boolean) -> Unit,
    onMorningDigestChange: (Boolean) -> Unit,
    onEveningDigestChange: (Boolean) -> Unit,
    onCycleQuietHours: () -> Unit,
    onResetDemotions: () -> Unit,
) {
    NexoSettingsCard(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
    ) {
        NexoSettingsSwitchPreference(
            checked = settings.enabled,
            onCheckedChange = onEnabledChange,
            title = stringResource(R.string.proactive_toggle_enabled),
            summary = null,
        )
        NexoSettingsSwitchPreference(
            checked = settings.morningDigestEnabled,
            onCheckedChange = onMorningDigestChange,
            title = stringResource(R.string.proactive_toggle_morning_digest),
            summary = ProactiveGovernanceSettings.formatMinute(settings.morningDigestMinute),
            enabled = settings.enabled,
        )
        NexoSettingsSwitchPreference(
            checked = settings.eveningDigestEnabled,
            onCheckedChange = onEveningDigestChange,
            title = stringResource(R.string.proactive_toggle_evening_digest),
            summary = ProactiveGovernanceSettings.formatMinute(settings.eveningDigestMinute),
            enabled = settings.enabled,
        )
        NexoSettingsArrowPreference(
            title = stringResource(R.string.proactive_toggle_quiet_hours),
            summary = settings.quietWindowLabel(),
            enabled = settings.enabled,
            onClick = onCycleQuietHours,
        )
        if (hasDemotions) {
            NexoSettingsArrowPreference(
                title = stringResource(R.string.proactive_reset_demotions),
                summary = null,
                onClick = onResetDemotions,
            )
        }
    }
}

internal object AppAutomationCardChrome : AutomationCardChrome {
    @Composable
    override fun Card(modifier: Modifier, insideMargin: PaddingValues, content: @Composable ColumnScope.() -> Unit) {
        NexoSettingsCard(modifier = modifier, insideMargin = insideMargin, content = content)
    }

    @Composable
    override fun IconTile(icon: ImageVector, emphasized: Boolean, size: Dp, glyphSize: Dp) {
        NexoIconTile(
            icon,
            tone = if (emphasized) NexoIconTone.AUTOMATION else NexoIconTone.MODEL,
            size = size,
            glyphSize = glyphSize,
        )
    }

    @Composable
    override fun StatusPill(text: String, positive: Boolean) {
        NexoStatusPill(text, tone = if (positive) NexoStatusTone.Positive else NexoStatusTone.Neutral)
    }

    @Composable
    override fun Action(text: String, icon: ImageVector, onClick: () -> Unit) {
        NexoCompactAction(
            text = text,
            icon = icon,
            onClick = onClick,
            modifier = Modifier.fillMaxWidth(),
            horizontalPadding = 8.dp,
        )
    }

    @Composable
    override fun MonitorSwitch(checked: Boolean, onCheckedChange: (Boolean) -> Unit, modifier: Modifier) {
        Switch(checked, onCheckedChange, colors = nexoGlassSwitchColors(), modifier = modifier)
    }

    @Composable
    override fun ConcurrentRunLimit(title: String, value: Int, range: IntRange, onChange: (Int) -> Unit) {
        AutomationNumber(title, value, range, onChange = onChange)
    }
}
