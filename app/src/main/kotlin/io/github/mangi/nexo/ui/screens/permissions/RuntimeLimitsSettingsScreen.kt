package io.github.mangi.nexo.ui.screens.permissions

import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.mangi.nexo.data.repository.AgentRuntimeLimits
import io.github.mangi.nexo.data.repository.AgentRuntimeLimitsStore
import io.github.mangi.nexo.ui.components.MiuixDialogActions
import io.github.mangi.nexo.ui.components.MiuixScaffoldPage
import io.github.mangi.nexo.ui.components.NexoSettingsGroup
import io.github.mangi.nexo.ui.components.NexoSettingsSectionTitle
import io.github.mangi.nexo.ui.components.NexoSettingsSwitchPreference as SwitchPreference
import io.github.mangi.nexo.ui.components.NexoStatusPill
import io.github.mangi.nexo.ui.components.NexoStatusTone
import io.github.mangi.nexo.ui.components.NexoTextButton as TextButton
import io.github.mangi.nexo.ui.components.NexoTextField as TextField
import io.github.mangi.nexo.ui.components.NexoWindowDialog as WindowDialog
import io.github.mangi.nexo.ui.navigation.EntryBackHandler
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

private data class NumericLimitSpec(
    val key: String,
    val title: String,
    val unit: String,
    val min: Int,
    val max: Int,
    val supportsUnlimited: Boolean = false,
    val presets: List<Int>,
    val getter: (AgentRuntimeLimits) -> Int,
    val setter: (AgentRuntimeLimits, Int) -> AgentRuntimeLimits,
    val formatter: (Int) -> String = { v -> if (v == 0 && supportsUnlimited) "不限" else "$v $unit".trim() },
)

private fun formatTokens(value: Int): String = when {
    value >= 1_000_000 && value % 1_000_000 == 0 -> "${value / 1_000_000}M"
    value >= 1_000 -> "${value / 1_000}K"
    else -> value.toString()
}

private val MAIN_LIMIT_SPECS = listOf(
    NumericLimitSpec("main_soft_rounds", "主对话软轮次提示", "轮", 1, AgentRuntimeLimits.MAX_MAIN_HARD_ROUNDS, true, listOf(0, 24, 48, 96, 200), { it.mainSoftRounds }, { l, v -> l.copy(mainSoftRounds = v) }),
    NumericLimitSpec("main_hard_rounds", "主对话硬轮次上限", "轮", 1, AgentRuntimeLimits.MAX_MAIN_HARD_ROUNDS, true, listOf(0, 32, 64, 128, 300), { it.mainHardRounds }, { l, v -> l.copy(mainHardRounds = v) }),
    NumericLimitSpec("main_soft_tools", "主对话软工具提示", "次", 1, AgentRuntimeLimits.MAX_MAIN_HARD_TOOLS, true, listOf(0, 60, 100, 200, 500), { it.mainSoftTools }, { l, v -> l.copy(mainSoftTools = v) }),
    NumericLimitSpec("main_hard_tools", "主对话硬工具上限", "次", 1, AgentRuntimeLimits.MAX_MAIN_HARD_TOOLS, true, listOf(0, 120, 300, 600, 1_500), { it.mainHardTools }, { l, v -> l.copy(mainHardTools = v) }),
    NumericLimitSpec("main_hard_minutes", "主对话单次时长上限", "分钟", 1, AgentRuntimeLimits.MAX_MAIN_HARD_MINUTES, true, listOf(0, 30, 60, 180, 480), { it.mainHardMinutes }, { l, v -> l.copy(mainHardMinutes = v) }),
    NumericLimitSpec("goal_default_rounds", "目标默认轮次预算", "轮", 1, AgentRuntimeLimits.MAX_GOAL_ROUNDS, false, listOf(10, 20, 40, 80, 200), { it.goalDefaultRounds }, { l, v -> l.copy(goalDefaultRounds = v) }),
    NumericLimitSpec("goal_default_tools", "目标默认工具预算", "次", 1, AgentRuntimeLimits.MAX_GOAL_TOOLS, false, listOf(100, 300, 600, 1_000, 2_000), { it.goalDefaultTools }, { l, v -> l.copy(goalDefaultTools = v) }),
)

private val SUBAGENT_LIMIT_SPECS = listOf(
    NumericLimitSpec("subagent_concurrency", "子智能体全局并发上限", "个", 1, AgentRuntimeLimits.MAX_SUBAGENT_CONCURRENCY, false, listOf(2, 4, 8, 12, 16), { it.subagentGlobalMaxConcurrency }, { l, v -> l.copy(subagentGlobalMaxConcurrency = v) }),
    NumericLimitSpec("subagent_rounds", "子智能体默认最大轮次", "轮", 1, AgentRuntimeLimits.MAX_SUBAGENT_ROUNDS, true, listOf(0, 16, 32, 64, 128), { it.subagentDefaultMaxRounds }, { l, v -> l.copy(subagentDefaultMaxRounds = v) }),
    NumericLimitSpec("subagent_tools", "子智能体默认工具调用上限", "次", 1, AgentRuntimeLimits.MAX_SUBAGENT_TOOLS, true, listOf(0, 32, 64, 128, 256, 500), { it.subagentDefaultMaxTools }, { l, v -> l.copy(subagentDefaultMaxTools = v) }),
    NumericLimitSpec("subagent_timeout", "子智能体默认超时时长", "分钟", 1, AgentRuntimeLimits.MAX_SUBAGENT_TIMEOUT_MIN, false, listOf(10, 20, 45, 90, 180), { it.subagentDefaultTimeoutMinutes }, { l, v -> l.copy(subagentDefaultTimeoutMinutes = v) }),
    NumericLimitSpec("subagent_context", "子智能体默认上下文窗口", "tokens", AgentRuntimeLimits.MIN_SUBAGENT_CONTEXT_TOKENS, AgentRuntimeLimits.MAX_SUBAGENT_CONTEXT_TOKENS, false, listOf(32_000, 65_536, 128_000, 256_000, 1_000_000, 2_000_000), { it.subagentDefaultContextTokens }, { l, v -> l.copy(subagentDefaultContextTokens = v) }, formatter = { "${formatTokens(it)} tokens" }),
)

private val MODEL_LIMIT_SPECS = listOf(
    NumericLimitSpec("compaction_threshold", "上下文自动压缩阈值", "%", AgentRuntimeLimits.MIN_COMPACTION_PERCENT, AgentRuntimeLimits.MAX_COMPACTION_PERCENT, false, listOf(60, 70, 80, 85, 90), { it.compactionThresholdPercent }, { l, v -> l.copy(compactionThresholdPercent = v) }, formatter = { "$it%" }),
    NumericLimitSpec("model_read_timeout", "模型流读取超时", "秒", AgentRuntimeLimits.MIN_MODEL_READ_TIMEOUT_S, AgentRuntimeLimits.MAX_MODEL_READ_TIMEOUT_S, false, listOf(60, 120, 240, 360, 600), { it.modelReadTimeoutSeconds }, { l, v -> l.copy(modelReadTimeoutSeconds = v) }),
    NumericLimitSpec("model_max_retries", "模型请求自动重试次数", "次", 0, AgentRuntimeLimits.MAX_MODEL_RETRIES, false, listOf(0, 1, 3, 5, 8), { it.modelMaxRetries }, { l, v -> l.copy(modelMaxRetries = v) }),
)

private val TERMINAL_FILE_LIMIT_SPECS = listOf(
    NumericLimitSpec("terminal_default_timeout", "终端单次命令默认超时", "秒", AgentRuntimeLimits.MIN_TERMINAL_DEFAULT_TIMEOUT_S, AgentRuntimeLimits.MAX_TERMINAL_DEFAULT_TIMEOUT_S, false, listOf(15, 30, 60, 120, 300), { it.terminalDefaultTimeoutSeconds }, { l, v -> l.copy(terminalDefaultTimeoutSeconds = v) }),
    NumericLimitSpec("terminal_max_timeout", "终端命令最大超时上限", "秒", AgentRuntimeLimits.MIN_TERMINAL_MAX_TIMEOUT_S, AgentRuntimeLimits.MAX_TERMINAL_MAX_TIMEOUT_S, false, listOf(300, 600, 1_200, 1_800, 3_600), { it.terminalMaxTimeoutSeconds }, { l, v -> l.copy(terminalMaxTimeoutSeconds = v) }),
    NumericLimitSpec("file_read_max_kb", "单次文件读取上限", "KB", AgentRuntimeLimits.MIN_FILE_READ_KB, AgentRuntimeLimits.MAX_FILE_READ_KB, false, listOf(16, 32, 64, 128, 256, 512), { it.fileReadMaxKb }, { l, v -> l.copy(fileReadMaxKb = v) }),
    NumericLimitSpec("file_write_max_kb", "单次文件写入上限", "KB", AgentRuntimeLimits.MIN_FILE_WRITE_KB, AgentRuntimeLimits.MAX_FILE_WRITE_KB, false, listOf(256, 512, 1_024, 2_048, 4_096), { it.fileWriteMaxKb }, { l, v -> l.copy(fileWriteMaxKb = v) }),
    NumericLimitSpec("detached_daemon_max", "后台守护进程数量上限", "个", AgentRuntimeLimits.MIN_DAEMON_COUNT, AgentRuntimeLimits.MAX_DAEMON_COUNT, false, listOf(4, 8, 16, 24, 32), { it.detachedDaemonMaxCount }, { l, v -> l.copy(detachedDaemonMaxCount = v) }),
)

private val BROWSER_PLUGIN_LIMIT_SPECS = listOf(
    NumericLimitSpec("browser_max_tabs", "内置浏览器最大标签页数", "个", AgentRuntimeLimits.MIN_BROWSER_TABS, AgentRuntimeLimits.MAX_BROWSER_TABS, false, listOf(4, 8, 12, 16, 24), { it.browserMaxTabs }, { l, v -> l.copy(browserMaxTabs = v) }),
    NumericLimitSpec("browser_nav_timeout", "浏览器导航加载超时", "秒", AgentRuntimeLimits.MIN_BROWSER_NAV_TIMEOUT_S, AgentRuntimeLimits.MAX_BROWSER_NAV_TIMEOUT_S, false, listOf(15, 25, 45, 60, 120), { it.browserNavTimeoutSeconds }, { l, v -> l.copy(browserNavTimeoutSeconds = v) }),
    NumericLimitSpec("browser_download_max_mb", "浏览器单文件下载上限", "MB", AgentRuntimeLimits.MIN_BROWSER_DOWNLOAD_MB, AgentRuntimeLimits.MAX_BROWSER_DOWNLOAD_MB, false, listOf(32, 64, 128, 256, 512), { it.browserDownloadMaxMb }, { l, v -> l.copy(browserDownloadMaxMb = v) }),
    NumericLimitSpec("file_attachment_max_mb", "普通文件附件上限", "MB", AgentRuntimeLimits.MIN_FILE_ATTACHMENT_MB, AgentRuntimeLimits.MAX_FILE_ATTACHMENT_MB, false, listOf(64, 128, 256, 512, 1_024, 2_048), { it.fileAttachmentMaxMb }, { l, v -> l.copy(fileAttachmentMaxMb = v) }),
    NumericLimitSpec("image_single_max_mb", "单张图片传输上限", "MB", AgentRuntimeLimits.MIN_IMAGE_MB, AgentRuntimeLimits.MAX_IMAGE_MB, false, listOf(32, 64, 128, 256, 512), { it.imageSingleMaxMb }, { l, v -> l.copy(imageSingleMaxMb = v) }),
    NumericLimitSpec("image_total_max_mb", "单次图片合计传输上限", "MB", AgentRuntimeLimits.MIN_IMAGE_MB, AgentRuntimeLimits.MAX_IMAGE_MB, false, listOf(32, 64, 128, 256, 512), { it.imageTotalMaxMb }, { l, v -> l.copy(imageTotalMaxMb = maxOf(v, l.imageSingleMaxMb)) }),
    NumericLimitSpec("quickjs_memory_mb", "QuickJS 插件沙箱内存上限", "MB", AgentRuntimeLimits.MIN_QUICKJS_MEMORY_MB, AgentRuntimeLimits.MAX_QUICKJS_MEMORY_MB, false, listOf(32, 64, 128, 192, 256), { it.quickJsMaxMemoryMb }, { l, v -> l.copy(quickJsMaxMemoryMb = v) }),
    NumericLimitSpec("plugin_backend_timeout", "插件后端调用超时", "秒", AgentRuntimeLimits.MIN_PLUGIN_TIMEOUT_S, AgentRuntimeLimits.MAX_PLUGIN_TIMEOUT_S, false, listOf(15, 30, 60, 120, 300), { it.pluginBackendTimeoutSeconds }, { l, v -> l.copy(pluginBackendTimeoutSeconds = v) }),
)

private val AUTOMATION_MEETING_LIMIT_SPECS = listOf(
    NumericLimitSpec("automation_max_concurrent", "自动任务最大并发运行数", "个", 1, AgentRuntimeLimits.MAX_AUTOMATION_CONCURRENT, false, listOf(1, 2, 3, 5, 8), { it.automationMaxConcurrentRuns }, { l, v -> l.copy(automationMaxConcurrentRuns = v) }),
    NumericLimitSpec("automation_run_timeout", "自动任务单次运行超时", "分钟", AgentRuntimeLimits.MIN_AUTOMATION_TIMEOUT_MIN, AgentRuntimeLimits.MAX_AUTOMATION_TIMEOUT_MIN, false, listOf(5, 10, 20, 30, 60), { it.automationRunTimeoutMinutes }, { l, v -> l.copy(automationRunTimeoutMinutes = v) }),
    NumericLimitSpec("meeting_workflow_calls", "会议室工作流最大调用数", "次", AgentRuntimeLimits.MIN_MEETING_WORKFLOW_CALLS, AgentRuntimeLimits.MAX_MEETING_WORKFLOW_CALLS, false, listOf(32, 64, 96, 128, 256), { it.meetingWorkflowMaxCalls }, { l, v -> l.copy(meetingWorkflowMaxCalls = v) }),
    NumericLimitSpec("meeting_dynamic_recruits", "会议室单轮动态招募上限", "人", 1, AgentRuntimeLimits.MAX_MEETING_RECRUITS, false, listOf(1, 2, 3, 5, 8), { it.meetingMaxDynamicRecruits }, { l, v -> l.copy(meetingMaxDynamicRecruits = v) }),
)

@Composable
internal fun RuntimeLimitsSettingsScreen(
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val appContext = context.applicationContext
    LaunchedEffect(appContext) { AgentRuntimeLimitsStore.ensureInitialized(appContext) }
    val limits by AgentRuntimeLimitsStore.limits.collectAsStateWithLifecycle()
    val listState = rememberLazyListState()

    var editingSpec by remember { mutableStateOf<NumericLimitSpec?>(null) }
    var editingInput by remember { mutableStateOf("") }
    var editingUnlimited by remember { mutableStateOf(false) }
    var showResetConfirm by remember { mutableStateOf(false) }

    EntryBackHandler { onBack() }

    fun openEditor(spec: NumericLimitSpec) {
        val current = spec.getter(limits)
        editingSpec = spec
        editingUnlimited = spec.supportsUnlimited && current == 0
        editingInput = if (editingUnlimited) "" else current.toString()
    }

    MiuixScaffoldPage(
        title = "运行上限与资源配额",
        compactTitle = true,
        listState = listState,
        onBack = onBack,
        actions = {
            TextButton(
                text = "恢复默认",
                enabled = limits != AgentRuntimeLimits.DEFAULT,
                onClick = { showResetConfirm = true },
            )
        },
        modifier = modifier,
    ) {
        item(key = "group_main_goal") {
            NexoSettingsSectionTitle("主对话与目标预算")
            NexoSettingsGroup {
                SwitchPreference(
                    title = "启用主对话安全预算上限",
                    summary = if (limits.mainLimitEnabled) "已启用，超出上限时暂停并保留已执行工具结果" else "默认不限制主对话轮次与工具数",
                    checked = limits.mainLimitEnabled,
                    onCheckedChange = { checked ->
                        AgentRuntimeLimitsStore.update(appContext) { it.copy(mainLimitEnabled = checked) }
                    },
                )
                MAIN_LIMIT_SPECS.forEach { spec ->
                    NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
                    LimitItemRow(
                        spec = spec,
                        limits = limits,
                        onSelectValue = { value ->
                            AgentRuntimeLimitsStore.update(appContext) { spec.setter(it, value) }
                        },
                        onCustomClick = { openEditor(spec) },
                    )
                }
            }
        }

        item(key = "group_subagent") {
            LimitSectionCard(
                title = "子智能体配额",
                specs = SUBAGENT_LIMIT_SPECS,
                limits = limits,
                onSelectValue = { spec, value ->
                    AgentRuntimeLimitsStore.update(appContext) { spec.setter(it, value) }
                },
                onCustomClick = ::openEditor,
            )
        }

        item(key = "group_model") {
            LimitSectionCard(
                title = "模型与上下文压缩",
                specs = MODEL_LIMIT_SPECS,
                limits = limits,
                onSelectValue = { spec, value ->
                    AgentRuntimeLimitsStore.update(appContext) { spec.setter(it, value) }
                },
                onCustomClick = ::openEditor,
            )
        }

        item(key = "group_terminal_file") {
            LimitSectionCard(
                title = "终端与文件工具",
                specs = TERMINAL_FILE_LIMIT_SPECS,
                limits = limits,
                onSelectValue = { spec, value ->
                    AgentRuntimeLimitsStore.update(appContext) { spec.setter(it, value) }
                },
                onCustomClick = ::openEditor,
            )
        }

        item(key = "group_browser_plugin") {
            LimitSectionCard(
                title = "浏览器与插件",
                specs = BROWSER_PLUGIN_LIMIT_SPECS,
                limits = limits,
                onSelectValue = { spec, value ->
                    AgentRuntimeLimitsStore.update(appContext) { spec.setter(it, value) }
                },
                onCustomClick = ::openEditor,
            )
        }

        item(key = "group_automation_meeting") {
            LimitSectionCard(
                title = "自动任务与会议室",
                specs = AUTOMATION_MEETING_LIMIT_SPECS,
                limits = limits,
                onSelectValue = { spec, value ->
                    AgentRuntimeLimitsStore.update(appContext) { spec.setter(it, value) }
                },
                onCustomClick = ::openEditor,
            )
        }
    }

    val activeSpec = editingSpec
    if (activeSpec != null) {
        WindowDialog(
            show = true,
            title = activeSpec.title,
            summary = "允许范围：${activeSpec.min}–${activeSpec.max} ${activeSpec.unit}".trim(),
            onDismissRequest = { editingSpec = null },
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (activeSpec.supportsUnlimited) {
                    SwitchPreference(
                        title = "不限",
                        summary = "开启后不强制施加该项上限（保存为 0）",
                        checked = editingUnlimited,
                        onCheckedChange = { checked ->
                            editingUnlimited = checked
                            if (!checked && editingInput.isBlank()) {
                                val fallback = activeSpec.getter(AgentRuntimeLimits.DEFAULT)
                                editingInput = (if (fallback > 0) fallback else activeSpec.min).toString()
                            }
                        },
                    )
                }
                if (!editingUnlimited) {
                    TextField(
                        value = editingInput,
                        onValueChange = { editingInput = it.filter(Char::isDigit).take(7) },
                        label = "数值（${activeSpec.unit}）",
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                val parsed = editingInput.toIntOrNull()
                val valid = editingUnlimited || (parsed != null && parsed in activeSpec.min..activeSpec.max)
                Spacer(Modifier.height(2.dp))
                MiuixDialogActions(
                    confirmText = "保存",
                    cancelText = "取消",
                    confirmEnabled = valid,
                    onCancel = { editingSpec = null },
                    onConfirm = {
                        val finalValue = if (editingUnlimited) 0 else requireNotNull(parsed)
                        AgentRuntimeLimitsStore.update(appContext) { activeSpec.setter(it, finalValue) }
                        editingSpec = null
                    },
                )
            }
        }
    }

    WindowDialog(
        show = showResetConfirm,
        title = "恢复默认运行上限？",
        summary = "将全部运行预算、并发配额、超时与沙箱限制重置为系统推荐默认值。",
        onDismissRequest = { showResetConfirm = false },
    ) {
        MiuixDialogActions(
            confirmText = "恢复默认",
            cancelText = "取消",
            destructive = true,
            onCancel = { showResetConfirm = false },
            onConfirm = {
                AgentRuntimeLimitsStore.resetToDefaults(appContext)
                showResetConfirm = false
            },
        )
    }
}

@Composable
private fun LimitSectionCard(
    title: String,
    specs: List<NumericLimitSpec>,
    limits: AgentRuntimeLimits,
    onSelectValue: (NumericLimitSpec, Int) -> Unit,
    onCustomClick: (NumericLimitSpec) -> Unit,
) {
    NexoSettingsSectionTitle(title)
    NexoSettingsGroup {
        specs.forEachIndexed { index, spec ->
            if (index > 0) {
                NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
            }
            LimitItemRow(
                spec = spec,
                limits = limits,
                onSelectValue = { value -> onSelectValue(spec, value) },
                onCustomClick = { onCustomClick(spec) },
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LimitItemRow(
    spec: NumericLimitSpec,
    limits: AgentRuntimeLimits,
    onSelectValue: (Int) -> Unit,
    onCustomClick: () -> Unit,
) {
    val current = spec.getter(limits)
    val defaultValue = spec.getter(AgentRuntimeLimits.DEFAULT)
    val isModified = current != defaultValue
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onCustomClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = spec.title,
                style = MiuixTheme.textStyles.body1,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            NexoStatusPill(
                text = spec.formatter(current),
                tone = if (isModified) NexoStatusTone.Positive else NexoStatusTone.Neutral,
            )
        }
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            spec.presets.forEach { preset ->
                LimitPresetChip(
                    label = spec.formatter(preset),
                    selected = current == preset,
                    onClick = { onSelectValue(preset) },
                )
            }
            LimitPresetChip(
                label = "自定义",
                selected = current !in spec.presets,
                onClick = onCustomClick,
            )
        }
    }
}

@Composable
private fun LimitPresetChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val shape = RoundedCornerShape(10.dp)
    val bg = if (selected) colors.primary.copy(alpha = 0.14f) else colors.surfaceVariant.copy(alpha = 0.55f)
    val borderColor = if (selected) colors.primary.copy(alpha = 0.6f) else colors.outline.copy(alpha = 0.25f)
    val textColor = if (selected) colors.primary else colors.onSurfaceVariantSummary
    Text(
        text = label,
        style = MiuixTheme.textStyles.footnote2,
        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
        color = textColor,
        modifier = Modifier
            .clip(shape)
            .background(bg)
            .border(1.dp, borderColor, shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp),
    )
}
