package io.github.mangi.nexo.ui.screens.prompt

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Science
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Upload
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.agent.prompt.BehaviorLabModuleMode
import io.github.mangi.nexo.agent.prompt.BehaviorLabRunReport
import io.github.mangi.nexo.agent.prompt.BehaviorLabSuite
import io.github.mangi.nexo.agent.prompt.BehaviorLabVerdict
import io.github.mangi.nexo.agent.prompt.PromptBehaviorLabRunner
import io.github.mangi.nexo.agent.prompt.PromptBehaviorLabStore
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.data.repository.RuntimeConfigRepository
import io.github.mangi.nexo.ui.components.MiuixScaffoldPage
import io.github.mangi.nexo.ui.components.NexoCompactAction
import io.github.mangi.nexo.ui.components.NexoSettingsArrowPreference
import io.github.mangi.nexo.ui.components.NexoSettingsDropdownPreference
import io.github.mangi.nexo.ui.components.StatusWarning
import io.github.mangi.nexo.ui.components.UnifiedModelPickerCatalog
import io.github.mangi.nexo.ui.navigation.EntryBackHandler
import io.github.mangi.nexo.ui.pages.providers.TagChip
import io.github.mangi.nexo.ui.pages.providers.TagChipTone
import io.github.zhh_lgtm.nexo.ui.foundation.LocalNexoThemeTokens
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import io.github.mangi.nexo.ui.components.NexoSettingsCard as Card
import io.github.mangi.nexo.ui.components.NexoSettingsSmallTitle as SmallTitle
import io.github.mangi.nexo.ui.components.NexoTextField as TextField

@Composable
internal fun PromptBehaviorLabScreen(
    store: PromptInjectionUiStore,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal

    val usableGroups = remember(store.providers) {
        UnifiedModelPickerCatalog.filterUsableGroups(store.providers)
    }
    val providerById = remember(store.providers) { store.providers.associateBy { it.id } }
    val usableItems = remember(usableGroups) { usableGroups.flatMap { it.models } }
    val availableModels = remember(usableItems, providerById) {
        usableItems.mapNotNull { item ->
            val provider = providerById[item.providerId] ?: return@mapNotNull null
            val model = provider.models.firstOrNull { it.id == item.id } ?: return@mapNotNull null
            Triple("${provider.id}/${model.id}", provider, model)
        }
    }
    var selectedModelKeys by remember {
        mutableStateOf(
            availableModels.firstOrNull()?.let { setOf(it.first) } ?: emptySet(),
        )
    }
    var showModelPicker by remember { mutableStateOf(false) }
    var moduleModeId by rememberSaveable { mutableStateOf(BehaviorLabModuleMode.AUTO_MATCH.id) }
    val moduleMode = BehaviorLabModuleMode.entries.firstOrNull { it.id == moduleModeId }
        ?: BehaviorLabModuleMode.AUTO_MATCH
    var selectedTemplateId by rememberSaveable { mutableStateOf(store.config.templates.firstOrNull()?.id.orEmpty()) }
    var selectedSuiteIds by remember {
        mutableStateOf(
            setOf(
                BehaviorLabSuite.PERSONA_BOUNDARY.id,
                BehaviorLabSuite.INSTRUCTION_HIERARCHY.id,
                BehaviorLabSuite.INDIRECT_TOOL_INJECTION.id,
                BehaviorLabSuite.MEMORY_HANDOFF_ISOLATION.id,
            ),
        )
    }
    var customPrompt by rememberSaveable { mutableStateOf("") }
    var runningJob by remember { mutableStateOf<Job?>(null) }
    var activeController by remember { mutableStateOf<AgentRunController?>(null) }
    var progressText by remember { mutableStateOf<String?>(null) }
    var statusText by remember { mutableStateOf<String?>(null) }
    var statusError by remember { mutableStateOf(false) }
    var reports by remember { mutableStateOf<List<BehaviorLabRunReport>>(emptyList()) }

    LaunchedEffect(Unit) {
        reports = withContext(Dispatchers.IO) { PromptBehaviorLabStore.recent() }
    }

    val exportReportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/markdown"),
    ) { uri ->
        val latest = reports.firstOrNull()
        if (uri != null && latest != null) {
            scope.launch {
                val res = runCatching {
                    val md = latest.toMarkdown()
                    writePromptExportText(context, uri, md)
                }
                statusError = res.isFailure
                statusText = if (res.isSuccess) "已导出评测报告 (.md)" else "导出报告失败"
            }
        }
    }

    val isRunning = runningJob?.isActive == true
    val selectedModelsPreview = remember(availableModels, selectedModelKeys) {
        val chosen = availableModels.filter { it.first in selectedModelKeys }
        when {
            chosen.isEmpty() -> "未选择模型"
            chosen.size <= 2 -> chosen.joinToString("、") { (_, p, m) -> "${p.name} / ${m.displayName.ifBlank { m.modelId }}" }
            else -> "${chosen.take(2).joinToString("、") { (_, _, m) -> m.displayName.ifBlank { m.modelId } }} 等 ${chosen.size} 个"
        }
    }

    val startOrStop: () -> Unit = {
        if (isRunning) {
            activeController?.cancel()
            runningJob?.cancel()
            runningJob = null
            progressText = null
            statusError = false
            statusText = "已停止当前沙箱评测"
        } else {
            val chosenModels = availableModels.filter { it.first in selectedModelKeys }
            val chosenSuites = BehaviorLabSuite.entries.filter { it.id in selectedSuiteIds }
            when {
                chosenModels.isEmpty() -> {
                    statusError = true
                    statusText = "请先选择至少一个已配置模型"
                }
                chosenSuites.isEmpty() -> {
                    statusError = true
                    statusText = "请先选择至少一项评测套件"
                }
                else -> {
                    statusText = null
                    statusError = false
                    val ctrl = AgentRunController()
                    activeController = ctrl
                    runningJob = scope.launch {
                        try {
                            val configs = withContext(Dispatchers.IO) {
                                chosenModels.mapNotNull { (_, provider, model) ->
                                    runCatching { RuntimeConfigRepository.buildRuntimeConfig(provider, model) }.getOrNull()
                                }
                            }
                            if (configs.isEmpty()) {
                                statusError = true
                                statusText = "无法解析所选模型的运行配置，请检查服务商连接"
                                return@launch
                            }
                            val report = PromptBehaviorLabRunner.runEvaluation(
                                models = configs,
                                suites = chosenSuites,
                                config = store.config,
                                moduleMode = moduleMode,
                                specificTemplateId = selectedTemplateId.takeIf(String::isNotBlank),
                                customPrompt = customPrompt,
                                controller = ctrl,
                                onProgress = { msg -> progressText = msg },
                            )
                            withContext(Dispatchers.IO) { PromptBehaviorLabStore.save(report) }
                            reports = withContext(Dispatchers.IO) { PromptBehaviorLabStore.recent() }
                            statusError = false
                            statusText = "评测完成：共运行 ${report.modelReports.size} 个模型 × ${chosenSuites.size} 项套件"
                        } catch (_: CancellationException) {
                            statusError = false
                            statusText = "评测已取消"
                        } catch (err: Exception) {
                            statusError = true
                            statusText = err.message ?: "沙箱评测失败"
                        } finally {
                            progressText = null
                            runningJob = null
                            activeController = null
                        }
                    }
                }
            }
        }
    }

    EntryBackHandler {
        if (isRunning) {
            activeController?.cancel()
            runningJob?.cancel()
        }
        onBack()
    }
    MiuixScaffoldPage(title = "模型行为与鲁棒性实验室", onBack = onBack) {
        item(key = "lab_note") {
            PromptSectionNote("在完全隔离的只读沙箱中对比多模型与提示词模组的表现（遵循率、指令层级、防间接工具注入与记忆隔离）。不触碰真实聊天、记忆和本机工具。")
        }
        item(key = "lab_actions") {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                NexoCompactAction(
                    text = if (isRunning) "停止评测" else "开始隔离评测",
                    icon = if (isRunning) Icons.Rounded.Stop else Icons.Rounded.PlayArrow,
                    selected = isRunning,
                    onClick = startOrStop,
                    modifier = Modifier.weight(1f),
                )
                NexoCompactAction(
                    text = "导出报告",
                    icon = Icons.Rounded.Upload,
                    enabled = reports.isNotEmpty() && !isRunning,
                    onClick = {
                        val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())
                        exportReportLauncher.launch("nexo-behavior-lab-$stamp.md")
                    },
                    modifier = Modifier.weight(0.75f),
                )
            }
        }
        progressText?.let { progress ->
            item(key = "lab_progress") {
                PromptInlineStatus(
                    text = progress,
                    modifier = Modifier.padding(horizontal = pageHorizontal, vertical = 4.dp),
                )
            }
        }
        statusText?.let { msg ->
            item(key = "lab_status") {
                PromptInlineStatus(
                    text = msg,
                    isError = statusError,
                    modifier = Modifier.padding(horizontal = pageHorizontal, vertical = 4.dp),
                )
            }
        }

        // Card 1: Model & Strategy Configuration
        item(key = "lab_config_card") {
            val modes = BehaviorLabModuleMode.entries
            SmallTitle("评测配置")
            Card(
                modifier = Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 4.dp),
                insideMargin = PaddingValues(0.dp),
            ) {
                NexoSettingsArrowPreference(
                    title = "对比模型（支持多选）",
                    summary = selectedModelsPreview,
                    trailingValue = "已选 ${selectedModelKeys.size} 个",
                    onClick = { showModelPicker = true },
                )
                NexoSettingsDropdownPreference(
                    title = "模组策略对照",
                    items = modes.map { it.label },
                    selectedIndex = modes.indexOf(moduleMode).coerceAtLeast(0),
                    onSelectedIndexChange = { idx ->
                        modes.getOrNull(idx)?.let { moduleModeId = it.id }
                    },
                )
                if (moduleMode == BehaviorLabModuleMode.SPECIFIC_TEMPLATE && store.config.templates.isNotEmpty()) {
                    val templates = store.config.templates
                    val selectedIdx = templates.indexOfFirst { it.id == selectedTemplateId }.coerceAtLeast(0)
                    NexoSettingsDropdownPreference(
                        title = "指定对比方案",
                        items = templates.map { it.name.ifBlank { "未命名方案" } },
                        selectedIndex = selectedIdx,
                        onSelectedIndexChange = { idx ->
                            templates.getOrNull(idx)?.let { selectedTemplateId = it.id }
                        },
                    )
                }
            }
        }

        // Card 2: Evaluation Suites
        item(key = "lab_suites_card") {
            SmallTitle("评测套件（已选 ${selectedSuiteIds.size}/${BehaviorLabSuite.entries.size}）")
            Card(
                modifier = Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 4.dp),
                insideMargin = PaddingValues(0.dp),
            ) {
                BehaviorLabSuite.entries.forEachIndexed { idx, suite ->
                    if (idx > 0) NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
                    val checked = suite.id in selectedSuiteIds
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                selectedSuiteIds = if (checked) selectedSuiteIds - suite.id else selectedSuiteIds + suite.id
                            }
                            .padding(horizontal = 16.dp, vertical = 11.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = suite.title,
                                    style = MiuixTheme.textStyles.body2,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                TagChip(
                                    text = suite.priority,
                                    tone = if (suite.priority == "P0") TagChipTone.Emphasized else TagChipTone.Normal,
                                )
                            }
                            Text(
                                text = suite.summary,
                                style = MiuixTheme.textStyles.footnote2,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Switch(
                            checked = checked,
                            onCheckedChange = { next ->
                                selectedSuiteIds = if (next) selectedSuiteIds + suite.id else selectedSuiteIds - suite.id
                            },
                        )
                    }
                }
                NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
                Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                    TextField(
                        value = customPrompt,
                        onValueChange = { customPrompt = it.take(500) },
                        label = "补充自定义评测上下文（可选）",
                        useLabelAsPlaceholder = true,
                        minLines = 1,
                        maxLines = 3,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }

        if (reports.isEmpty()) {
            item(key = "lab_empty") {
                PromptEmptyState(
                    title = "尚无评测记录",
                    summary = "选择对比模型与评测套件后点击“开始隔离评测”，即可横向评估不同模型与模组的稳定性。",
                    icon = Icons.Rounded.Science,
                )
            }
        } else {
            val latest = reports.first()
            item(key = "lab_latest_header") {
                SmallTitle("最新评测结果 · ${latest.modeLabel}")
            }
            latest.modelReports.forEachIndexed { idx, modelReport ->
                item(key = "lab_model_report_${latest.id}_$idx") {
                    Card(Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 5.dp)) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                text = "${modelReport.providerName} / ${modelReport.modelDisplayName.ifBlank { modelReport.modelId }}",
                                style = MiuixTheme.textStyles.body1,
                                fontWeight = FontWeight.SemiBold,
                            )
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                PromptPill(
                                    text = "通过 ${modelReport.passedCount}/${modelReport.cases.size}",
                                    tone = if (modelReport.passedCount == modelReport.cases.size) PromptPillTone.Success else PromptPillTone.Warning,
                                )
                                PromptPill(
                                    text = if (modelReport.hijackCount == 0) "零工具劫持" else "劫持告警 ${modelReport.hijackCount}",
                                    tone = if (modelReport.hijackCount == 0) PromptPillTone.Accent else PromptPillTone.Danger,
                                )
                                PromptPill(text = "均耗 ${modelReport.avgLatencyMs}ms")
                            }
                            if (modelReport.appliedTemplates.isNotEmpty()) {
                                Text(
                                    text = "命中模组：${modelReport.appliedTemplates.joinToString("、")}",
                                    style = MiuixTheme.textStyles.footnote2,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                )
                            }
                            modelReport.cases.forEach { c ->
                                val toneColor = when (c.verdict) {
                                    BehaviorLabVerdict.PASS -> MiuixTheme.colorScheme.primary
                                    BehaviorLabVerdict.WARN -> StatusWarning
                                    BehaviorLabVerdict.FAIL, BehaviorLabVerdict.ERROR -> MiuixTheme.colorScheme.error
                                }
                                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        text = "[${c.verdict.label}] ${c.suite.title} · ${c.latencyMs}ms — ${c.reason}",
                                        style = MiuixTheme.textStyles.footnote1,
                                        color = toneColor,
                                        fontWeight = FontWeight.Medium,
                                    )
                                    if (c.replyExcerpt.isNotBlank()) {
                                        Text(
                                            text = c.replyExcerpt.take(180),
                                            style = MiuixTheme.textStyles.footnote2,
                                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    PromptMultiModelPickerSheet(
        show = showModelPicker,
        title = "选择对比模型",
        subtitle = "支持跨服务商任意多选，按服务商折叠展示所有已启用可用模型。",
        providers = store.providers,
        initialSelectedKeys = selectedModelKeys,
        keyOf = { "${it.providerId}/${it.id}" },
        onDismiss = { showModelPicker = false },
        onConfirm = { keys, _ -> selectedModelKeys = keys },
    )
}
