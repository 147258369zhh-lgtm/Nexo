package io.github.mangi.nexo.ui.screens.memory

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DataUsage
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import io.github.mangi.nexo.R
import io.github.mangi.nexo.ui.components.NexoSettingsTabs
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.agent.memory.*
import io.github.mangi.nexo.agent.skill.SkillEvolution
import io.github.mangi.nexo.agent.control.NexoSettingsControlPlane
import io.github.mangi.nexo.application.memory.MemoryWorkspaceFacade
import io.github.mangi.nexo.data.model.ModelRoleSettings
import io.github.mangi.nexo.data.repository.ProviderRepository
import io.github.mangi.nexo.data.repository.RuntimeConfigRepository
import io.github.zhh_lgtm.nexo.ui.foundation.LocalNexoThemeTokens
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.mangi.nexo.ui.components.NexoCompactAction
import io.github.mangi.nexo.ui.components.NexoIconTile
import io.github.mangi.nexo.ui.components.NexoIconTone
import io.github.mangi.nexo.ui.components.NexoSettingsArrowPreference
import io.github.mangi.nexo.ui.components.NexoStatusPill
import io.github.mangi.nexo.ui.components.NexoStatusTone
import top.yukonga.miuix.kmp.basic.*
import io.github.mangi.nexo.ui.components.NexoSettingsCard as Card
import io.github.mangi.nexo.ui.components.NexoSettingsSwitchPreference as SwitchPreference
import io.github.mangi.nexo.ui.components.NexoSettingsDropdownPreference as OverlayDropdownPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** Compact settings for the memory workspace; the learning screen still uses its own maintenance panel. */
@Composable
internal fun MemoryAutomationSettingsPanel(
    memoryEnabled: Boolean? = null,
    onMemoryEnabledChange: ((Boolean) -> Unit)? = null,
    onOpenSystemEnhance: (() -> Unit)? = null,
    onOpenModelSettings: (() -> Unit)? = null,
) {
    val context = LocalContext.current.applicationContext
    val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
    val scope = rememberCoroutineScope()
    val workspaceFacade = remember(context) { MemoryWorkspaceFacade(context) }
    val masterOn = memoryEnabled != false
    var settings by remember(context) { mutableStateOf(MemoryAutomationSettingsStore.read(context)) }
    var diagnostics by remember(context) { mutableStateOf(MemoryAutomationSettingsStore.readDiagnostics(context)) }
    val queueSize by remember(workspaceFacade) {
        workspaceFacade.observeQueueSize()
    }.collectAsStateWithLifecycle(initialValue = 0)
    val modelRoles by remember(context) { RuntimeConfigRepository.modelRoleSettingsFlow() }
        .collectAsStateWithLifecycle(initialValue = ModelRoleSettings())
    val providers by remember(context) { ProviderRepository.providersFlow() }
        .collectAsStateWithLifecycle(initialValue = emptyList())
    val extractionModelLabel by produceState("检测中…", modelRoles, providers) {
        value = withContext(Dispatchers.IO) {
            resolveMemoryExtractionModelLabel(modelRoles, providers) { MemoryMaintenanceWorker.resolveBackgroundLightModelConfig() }
        }
    }
    var skillEnabled by remember(context) { mutableStateOf(SkillEvolution.enabled(context)) }
    var episodicEnabled by remember(context) { mutableStateOf(EpisodicCapsuleSettingsStore.isEnabled(context)) }
    var showConditions by rememberSaveable { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(context) {
        MemoryAutomationSettingsStore.observe(context).collect { settings = it }
    }
    LaunchedEffect(context) {
        MemoryAutomationSettingsStore.observeDiagnostics(context).collect { diagnostics = it }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        skillEnabled = SkillEvolution.enabled(context)
        episodicEnabled = EpisodicCapsuleSettingsStore.isEnabled(context)
    }

    fun persist(errorMessage: String, write: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = null
        scope.launch {
            try {
                withContext(Dispatchers.IO) { write() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                error = errorMessage
            } finally {
                settings = MemoryAutomationSettingsStore.read(context)
                skillEnabled = SkillEvolution.enabled(context)
                episodicEnabled = EpisodicCapsuleSettingsStore.isEnabled(context)
                busy = false
            }
        }
    }

    fun updateSettings(next: MemoryAutomationSettings) {
        persist("记忆提取设置未能应用，请重试。") {
            NexoSettingsControlPlane.get(context).applyLocalMemoryPolicy(next)
        }
    }

    Column(
        Modifier.fillMaxWidth().padding(vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Card(Modifier.fillMaxWidth().padding(horizontal = pageHorizontal), insideMargin = PaddingValues(0.dp)) {
            if (memoryEnabled != null) {
                SwitchPreference(
                    title = stringResource(R.string.ui_enable_memory_4b69b7),
                    checked = memoryEnabled,
                    enabled = onMemoryEnabledChange != null,
                    onCheckedChange = { onMemoryEnabledChange?.invoke(it) },
                )
                NexoHairlineDivider(Modifier.padding(horizontal = 16.dp))
            }
            SwitchPreference(
                title = "主动记忆提取",
                checked = settings.extractMemory,
                enabled = !busy && masterOn,
                onCheckedChange = { enabled ->
                    if (settings.extractMemory != enabled) {
                        updateSettings(settings.copy(extractMemory = enabled))
                    }
                },
            )
            NexoHairlineDivider(Modifier.padding(horizontal = 16.dp))
            SwitchPreference(
                title = "夜间情景胶囊",
                summary = "按日提炼通知、笔记与日程为情景时间线",
                checked = episodicEnabled,
                enabled = !busy && masterOn,
                onCheckedChange = { enabled ->
                    persist("情景胶囊设置未能应用，请重试。") {
                        EpisodicCapsuleSettingsStore.setEnabled(context, enabled)
                    }
                },
            )
            NexoHairlineDivider(Modifier.padding(horizontal = 16.dp))
            SwitchPreference(
                title = "Skill 自进化",
                checked = skillEnabled,
                enabled = !busy,
                onCheckedChange = { enabled ->
                    persist("Skill 自进化设置未能应用，请重试。") {
                        SkillEvolution.setEnabled(context, enabled)
                    }
                },
            )
            NexoHairlineDivider(Modifier.padding(horizontal = 16.dp))
            NexoSettingsArrowPreference(
                title = "记忆整理模型",
                summary = "在云端模型与路由的「模型策略」中可单独指定",
                trailingValue = extractionModelLabel,
                enabled = !busy,
                onClick = onOpenModelSettings,
            )
        }

        MemoryPolicyGroup(
            title = "提取类型",
            icon = Icons.Rounded.Memory,
            tone = NexoIconTone.MEMORY,
            status = when {
                !masterOn -> "记忆已关闭"
                settings.extractMemory -> "自动提取"
                else -> "已暂停"
            },
            statusTone = if (masterOn && settings.extractMemory) NexoStatusTone.Positive else NexoStatusTone.Neutral,
        ) {
            SwitchPreference(
                title = "偏好与习惯",
                checked = settings.capturePreferences,
                enabled = !busy && masterOn && settings.extractMemory,
                onCheckedChange = { updateSettings(settings.copy(capturePreferences = it)) },
            )
            SwitchPreference(
                title = "事实与会话决定",
                checked = settings.captureDecisions,
                enabled = !busy && masterOn && settings.extractMemory,
                onCheckedChange = { updateSettings(settings.copy(captureDecisions = it)) },
            )
            SwitchPreference(
                title = "经验与排错方法",
                checked = settings.captureProcedures,
                enabled = !busy && masterOn && settings.extractMemory,
                onCheckedChange = { updateSettings(settings.copy(captureProcedures = it)) },
            )
        }

        val conditionSummary = remember(settings.chargingOnly, settings.screenOffOnly, settings.unmeteredOnly) {
            listOfNotNull(
                "仅充电".takeIf { settings.chargingOnly },
                "仅熄屏".takeIf { settings.screenOffOnly },
                "仅 Wi-Fi".takeIf { settings.unmeteredOnly },
            ).ifEmpty { listOf("无额外限制") }.joinToString(" · ")
        }
        MemoryPolicyGroup(
            title = "空闲整理与预算",
            icon = Icons.Rounded.Schedule,
            tone = NexoIconTone.AUTOMATION,
            status = when {
                !masterOn -> "记忆已关闭"
                settings.idleEnabled -> "每日 ${settings.dailyLimit} 次"
                else -> "仅手动"
            },
            statusTone = if (masterOn && settings.idleEnabled) NexoStatusTone.Positive else NexoStatusTone.Neutral,
        ) {
            SwitchPreference(
                title = "空闲时自动整理",
                checked = settings.idleEnabled,
                enabled = !busy && masterOn,
                onCheckedChange = { updateSettings(settings.copy(idleEnabled = it)) },
            )
            NumberChoice(
                "每日请求上限",
                listOf(6, 12, 24, 36, 50),
                settings.dailyLimit,
                "次",
                enabled = !busy && masterOn,
            ) {
                updateSettings(settings.copy(dailyLimit = it))
            }
            NumberChoice("局部记忆有效期", listOf(7, 14, 30, 90, 180), settings.retentionDays, "天", enabled = !busy && masterOn) {
                updateSettings(settings.copy(retentionDays = it))
            }
            NexoHairlineDivider(Modifier.padding(horizontal = 16.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(enabled = !busy && masterOn) { showConditions = !showConditions }
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "后台整理条件",
                        style = MiuixTheme.textStyles.body1,
                        color = if (masterOn) MiuixTheme.colorScheme.onSurface else MiuixTheme.colorScheme.disabledOnSurface,
                    )
                    Text(
                        text = "$conditionSummary · 每 ${settings.intervalMinutes} 分钟",
                        style = MiuixTheme.textStyles.footnote2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Icon(
                    imageVector = if (showConditions) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                    contentDescription = if (showConditions) "收起后台整理条件" else "展开后台整理条件",
                    tint = MiuixTheme.colorScheme.onSurfaceVariantActions,
                )
            }
            AnimatedVisibility(visible = showConditions) {
                Column(Modifier.fillMaxWidth()) {
                    SwitchPreference(
                        title = "仅充电时",
                        checked = settings.chargingOnly,
                        enabled = !busy && masterOn && settings.idleEnabled,
                        onCheckedChange = { updateSettings(settings.copy(chargingOnly = it)) },
                    )
                    SwitchPreference(
                        title = "仅熄屏时",
                        checked = settings.screenOffOnly,
                        enabled = !busy && masterOn && settings.idleEnabled,
                        onCheckedChange = { updateSettings(settings.copy(screenOffOnly = it)) },
                    )
                    SwitchPreference(
                        title = "仅非计费网络 (Wi-Fi)",
                        checked = settings.unmeteredOnly,
                        enabled = !busy && masterOn && settings.idleEnabled,
                        onCheckedChange = { updateSettings(settings.copy(unmeteredOnly = it)) },
                    )
                    NumberChoice(
                        "检查间隔",
                        listOf(15, 30, 60, 180, 360),
                        settings.intervalMinutes,
                        "分钟",
                        enabled = !busy && masterOn && settings.idleEnabled,
                    ) { updateSettings(settings.copy(intervalMinutes = it)) }
                    NumberChoice(
                        "任务结束后等待",
                        listOf(1, 5, 10, 30, 60),
                        settings.quietMinutes,
                        "分钟",
                        enabled = !busy && masterOn && settings.idleEnabled,
                    ) { updateSettings(settings.copy(quietMinutes = it)) }
                }
            }
            NexoHairlineDivider(Modifier.padding(horizontal = 16.dp))
            Column(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val lastRunLabel = if (diagnostics.lastRunAt > 0L) {
                    java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date(diagnostics.lastRunAt))
                } else "暂无"
                Text(
                    text = "状态：${diagnostics.status.ifBlank { "尚未整理" }} · 待整理 $queueSize 条",
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
                Text(
                    text = "今日产出 ${diagnostics.todayExtracted} 条 · 跳过 ${diagnostics.todaySkipped} · 失败 ${diagnostics.todayFailed} · 上次 $lastRunLabel",
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
                if (diagnostics.lastError.isNotBlank()) {
                    Text(
                        text = "最近异常：${diagnostics.lastError}",
                        style = MiuixTheme.textStyles.footnote2,
                        color = MiuixTheme.colorScheme.error,
                    )
                }
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    NexoCompactAction(
                        text = "立即整理与提取",
                        enabled = !busy && masterOn && settings.extractMemory,
                        onClick = {
                            MemoryMaintenanceScheduler.enqueueManual(context)
                        },
                    )
                }
            }
        }

        ColorOsBreenoSyncCard(onOpenSystemEnhance = onOpenSystemEnhance)

        error?.let {
            Text(
                text = it,
                modifier = Modifier.padding(horizontal = 20.dp),
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.error,
            )
        }
    }
}

internal class MemoryAutomationSettingsPanelState(
    val error: String?,
    val listState: LazyListState,
    val tabs: @Composable () -> Unit,
    val content: @Composable () -> Unit,
)

@Composable
internal fun rememberMemoryAutomationSettingsPanel(): MemoryAutomationSettingsPanelState {
    val context = LocalContext.current.applicationContext
    var settings by remember { mutableStateOf(MemoryAutomationSettingsStore.read(context)) }
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var section by rememberSaveable { mutableIntStateOf(0) }
    val captureListState = rememberLazyListState()
    val scheduleListState = rememberLazyListState()
    val limitsListState = rememberLazyListState()
    LaunchedEffect(context) { MemoryAutomationSettingsStore.observe(context).collect { settings = it } }
    fun update(value: MemoryAutomationSettings) {
        if (busy) return
        busy = true
        scope.launch {
            error = null
            try {
                withContext(Dispatchers.IO) {
                    NexoSettingsControlPlane.get(context).applyLocalMemoryPolicy(value)
                }
                settings = MemoryAutomationSettingsStore.read(context)
            } catch (cancelled: CancellationException) { throw cancelled
            } catch (_: Exception) { error = "策略未保存，请重试"
            } finally { busy = false }
        }
    }
    return MemoryAutomationSettingsPanelState(
        error = error,
        listState = when (section) { 0 -> captureListState; 1 -> scheduleListState; else -> limitsListState },
        tabs = {
        NexoSettingsTabs(
            tabs = listOf(
                stringResource(R.string.settings_tab_memory_capture),
                stringResource(R.string.settings_tab_memory_schedule),
                stringResource(R.string.settings_tab_memory_limits),
            ),
            selectedTab = section,
            onTabSelected = { section = it },
        )
        },
        content = {
    Column(Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        error?.let { Text(it, Modifier.padding(horizontal = 16.dp), style = MiuixTheme.textStyles.footnote1, color = MiuixTheme.colorScheme.error) }
        if (section == 0) MemoryPolicyGroup(
            title = "记忆提取",
            icon = Icons.Rounded.Memory,
            tone = NexoIconTone.MEMORY,
            status = if (settings.extractMemory) "自动提取" else "已停止",
            statusTone = if (settings.extractMemory) NexoStatusTone.Positive else NexoStatusTone.Neutral,
        ) {
            SwitchPreference(title = "自动提取记忆", checked = settings.extractMemory,
                onCheckedChange = { update(settings.copy(extractMemory = it)) })
            SwitchPreference(title = "偏好与习惯", checked = settings.capturePreferences,
                onCheckedChange = { update(settings.copy(capturePreferences = it)) })
            SwitchPreference(title = "事实与会话决定", checked = settings.captureDecisions,
                onCheckedChange = { update(settings.copy(captureDecisions = it)) })
            SwitchPreference(title = "从真实回执积累经验", checked = settings.captureProcedures,
                onCheckedChange = { update(settings.copy(captureProcedures = it)) })
        }
        if (section == 1) MemoryPolicyGroup(
            title = "空闲整理",
            icon = Icons.Rounded.Schedule,
            tone = NexoIconTone.AUTOMATION,
            status = if (settings.idleEnabled) "已计划" else "关闭",
            statusTone = if (settings.idleEnabled) NexoStatusTone.Positive else NexoStatusTone.Neutral,
        ) {
            SwitchPreference(title = "空闲时自动整理", checked = settings.idleEnabled,
                onCheckedChange = { update(settings.copy(idleEnabled = it)) })
            SwitchPreference(title = "仅充电时", checked = settings.chargingOnly, enabled = settings.idleEnabled,
                onCheckedChange = { update(settings.copy(chargingOnly = it)) })
            SwitchPreference(title = "仅熄屏时", checked = settings.screenOffOnly, enabled = settings.idleEnabled,
                onCheckedChange = { update(settings.copy(screenOffOnly = it)) })
            SwitchPreference(title = "仅非计费网络", checked = settings.unmeteredOnly, enabled = settings.idleEnabled,
                onCheckedChange = { update(settings.copy(unmeteredOnly = it)) })
            NumberChoice("检查间隔", listOf(15, 30, 60, 180, 360), settings.intervalMinutes, "分钟") { update(settings.copy(intervalMinutes = it)) }
            NumberChoice("任务结束后等待", listOf(1, 5, 10, 30, 60), settings.quietMinutes, "分钟") { update(settings.copy(quietMinutes = it)) }
        }
        if (section == 2) MemoryPolicyGroup(
            title = "用量与保留",
            icon = Icons.Rounded.DataUsage,
            tone = NexoIconTone.DATA,
            status = "每日 ${settings.dailyLimit} 次",
        ) {
            NumberChoice("每日请求上限", listOf(6, 12, 24, 36, 50), settings.dailyLimit, "次") { update(settings.copy(dailyLimit = it)) }
            NumberChoice("每次整理来源数", listOf(1, 2, 3, 5), settings.batchSize, "个") { update(settings.copy(batchSize = it)) }
            NumberChoice("局部记忆有效期", listOf(7, 14, 30, 90, 180), settings.retentionDays, "天") { update(settings.copy(retentionDays = it)) }
        }
    }
    })
}

@Composable
private fun MemoryPolicyGroup(
    title: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    tone: NexoIconTone,
    status: String,
    statusTone: NexoStatusTone = NexoStatusTone.Neutral,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
    Card(
        Modifier.fillMaxWidth().padding(horizontal = pageHorizontal),
        colors = CardDefaults.defaultColors(colors.surfaceContainer, colors.onSurface),
    ) {
        Column {
            Row(
                Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, top = 13.dp, bottom = 11.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                NexoIconTile(icon, tone = tone, size = 34.dp, glyphSize = 18.dp, enabled = statusTone != NexoStatusTone.Neutral || status != "关闭")
                Text(title, Modifier.weight(1f), style = MiuixTheme.textStyles.body1, fontWeight = FontWeight.SemiBold)
                NexoStatusPill(status, tone = statusTone)
            }
            NexoHairlineDivider()
            Column(Modifier.fillMaxWidth().padding(vertical = 4.dp), content = content)
        }
    }
}

@Composable
private fun NumberChoice(
    title: String,
    choices: List<Int>,
    value: Int,
    unit: String,
    enabled: Boolean = true,
    onChange: (Int) -> Unit,
) {
    val values = (choices + value).distinct().sorted()
    OverlayDropdownPreference(
        title = title,
        items = values.map { "$it $unit" },
        selectedIndex = values.indexOf(value),
        enabled = enabled,
        onSelectedIndexChange = { values.getOrNull(it)?.let(onChange) },
    )
}
