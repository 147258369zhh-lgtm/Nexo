package io.github.mangi.nexo.ui.screens.metrics

import io.github.zhh_lgtm.nexo.metrics.AgentMetricStatus
import io.github.zhh_lgtm.nexo.metrics.AgentMetricsActivity
import io.github.zhh_lgtm.nexo.metrics.AgentModelRequestStatistics
import io.github.zhh_lgtm.nexo.metrics.ModelRequestStatistics
import io.github.zhh_lgtm.nexo.metrics.AgentRunMetrics
import io.github.zhh_lgtm.nexo.metrics.MetricModel
import io.github.zhh_lgtm.nexo.metrics.MetricOverview
import io.github.zhh_lgtm.nexo.metrics.MetricRun
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.font.FontWeight
import io.github.mangi.nexo.R
import io.github.mangi.nexo.application.metrics.RunMetricsActions
import io.github.mangi.nexo.agent.runtime.*
import io.github.mangi.nexo.data.repository.ProviderRepository
import io.github.mangi.nexo.ui.components.*
import io.github.mangi.nexo.ui.metrics.FailureAttributionCard
import io.github.mangi.nexo.ui.metrics.ModelEfficiencyComparisonCard
import io.github.mangi.nexo.ui.metrics.aggregateFailureAttributions
import io.github.mangi.nexo.ui.metrics.aggregateModelEfficiency
import java.text.DateFormat
import java.text.NumberFormat
import java.time.LocalDate
import java.util.Date
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.*
import io.github.mangi.nexo.ui.components.NexoSettingsSmallTitle as SmallTitle
import io.github.mangi.nexo.ui.components.NexoIconButton as IconButton
import io.github.mangi.nexo.ui.components.NexoTextField as TextField
import io.github.mangi.nexo.ui.components.NexoSettingsArrowPreference as ArrowPreference
import top.yukonga.miuix.kmp.preference.*
import top.yukonga.miuix.kmp.theme.MiuixTheme
import io.github.mangi.nexo.ui.components.NexoWindowDialog as WindowDialog

@Composable
internal fun AgentMetricsScreen(onBack: () -> Unit, onOpenRun: (String) -> Unit, onOpenPrices: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var failed by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(true) }
    var reload by remember { mutableIntStateOf(0) }
    val snapshots by remember(context, reload) {
        RunMetricsActions.queries(context).overview().onEach { loading = false; failed = false }
            .catch { failed = true; loading = false }
    }.collectAsStateWithLifecycle(initialValue = emptyList())
    val timingSummaries by remember(context) { RunMetricsActions.queries(context).requestTimingSummaries().catch { emit(emptyList()) } }.collectAsStateWithLifecycle(initialValue = emptyList())
    val providerSettings by remember(context) { flow { emitAll(ProviderRepository.providersFlow()) }.catch { emit(emptyList()) } }.collectAsStateWithLifecycle(initialValue = emptyList())
    val providerNames = remember(providerSettings) { providerSettings.associate { it.id to it.name } }
    fun providerName(id: String) = metricProviderDisplayName(id, providerNames)
    var source by rememberSaveable { mutableStateOf<String?>(null) }
    var model by rememberSaveable { mutableStateOf<String?>(null) }
    var provider by rememberSaveable { mutableStateOf<String?>(null) }
    var status by rememberSaveable { mutableStateOf<String?>(null) }
    var period by rememberSaveable { mutableIntStateOf(4) }
    var customStartText by rememberSaveable { mutableStateOf("") }
    var customEndText by rememberSaveable { mutableStateOf("") }
    var selectedDay by rememberSaveable { mutableStateOf<String?>(null) }
    var selectedEndDay by rememberSaveable { mutableStateOf<String?>(null) }
    var selectedWindowStart by rememberSaveable { mutableStateOf<Long?>(null) }
    var selectedWindowEnd by rememberSaveable { mutableStateOf<Long?>(null) }
    var filtersOpen by remember { mutableStateOf(false) }
    var managementOpen by remember { mutableStateOf(false) }
    var confirmClear by remember { mutableStateOf(false) }
    var clearing by remember { mutableStateOf(false) }
    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
    var focusedHeatmapWindow by remember(period, source, model, provider, status) {
        mutableStateOf<Triple<Long, Long, String>?>(null)
    }
    var runsExpanded by rememberSaveable { mutableStateOf(true) }
    var runSearch by rememberSaveable { mutableStateOf("") }
    LaunchedEffect(selectedTab) { if (selectedTab !in 0..3) selectedTab = 0 }
    val costActivityListState = rememberLazyListState()
    val modelEffListState = rememberLazyListState()
    val taskRunListState = rememberLazyListState()
    val runDetailListState = rememberLazyListState()
    val dailyRollups by remember(context, reload) {
        RunMetricsActions.dailyRollups(context).catch { emit(emptyList()) }
    }.collectAsStateWithLifecycle(initialValue = emptyList())
    val allLabel = stringResource(R.string.metrics_filter_all)
    val statuses = listOf(AgentMetricStatus.RUNNING, AgentMetricStatus.SUCCEEDED, AgentMetricStatus.FAILED, AgentMetricStatus.CANCELLED, AgentMetricStatus.INTERRUPTED, AgentMetricStatus.LEGACY)
    val today = LocalDate.now()
    val customStart = remember(customStartText) { customStartText.takeIf(String::isNotBlank)?.let { runCatching { LocalDate.parse(it) }.getOrNull() } }
    val customEnd = remember(customEndText) { customEndText.takeIf(String::isNotBlank)?.let { runCatching { LocalDate.parse(it) }.getOrNull() } }
    val invalidCustom = period == 3 && ((customStartText.isNotBlank() && customStart == null) ||
        (customEndText.isNotBlank() && customEnd == null) || customStart != null && customEnd != null && customStart.isAfter(customEnd))
    val configuration = LocalConfiguration.current
    val resources = LocalResources.current
    val sourceLabels = remember(resources, configuration) { metricSourceResources.associateWith(resources::getString) }
    val filters = MetricScreenFilters(source, model, provider, status, period, today, customStart, customEnd, invalidCustom)
    val requestDurationByRun = remember(timingSummaries, provider, model) {
        buildMap<String, Long> {
            timingSummaries.forEach { summary ->
                if ((provider == null || summary.providerId == provider) &&
                    (model == null || "${summary.providerId}:${summary.modelId}" == model) &&
                    summary.durationSumMs > 0L
                ) {
                    put(summary.recordId, (get(summary.recordId) ?: 0L) + summary.durationSumMs)
                }
            }
        }
    }
    // Sorting records, grouping the per-model ledger and building charts must not stall a tap.
    val projected by produceState<Pair<MetricScreenFilters, MetricScreenData>?>(null,
        snapshots, filters, providerNames, sourceLabels, requestDurationByRun) {
        value = filters to withContext(Dispatchers.Default) {
            projectMetricScreen(snapshots, filters, providerNames, sourceLabels, requestDurationByRun)
        }
    }
    val projection = projected?.takeIf { it.first == filters }?.second
    val projectionReady = projection != null && !loading && !failed
    val data = projection ?: MetricScreenData.Empty
    val options = projected?.second ?: MetricScreenData.Empty
    val (sources, models, historicalProviders) = options
    val providers = remember(historicalProviders) { historicalProviders.distinct().sorted() }
    val (_, _, _, filtered, selectedModels, usages, approvalUsages,
        modelDistribution, sourceDistribution, timeline, modelsByRun, ids) = data
    val day = selectedDay?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
    val endDay = selectedEndDay?.let { runCatching { LocalDate.parse(it) }.getOrNull() } ?: day
    val windowStart = selectedWindowStart
    val windowEnd = selectedWindowEnd
    val shown = remember(filtered, windowStart, windowEnd, day, endDay) {
        if ((windowStart == null || windowEnd == null) && day == null) filtered
        else filtered.filter { run ->
            if (windowStart != null && windowEnd != null) metricRunStartedInWindow(run, windowStart, windowEnd)
            else day == null || AgentMetricsActivity.knownDate(run.startedAt)?.let {
                !it.isBefore(day) && (endDay == null || !it.isAfter(endDay))
            } == true
        }
    }
    LaunchedEffect(source, model, provider, status) { selectedDay = null; selectedEndDay = null; selectedWindowStart = null; selectedWindowEnd = null }
    val activeFilters = listOf(source, model, provider, status).count { it != null }
    val modelRequestStatistics = run {
        val samples by remember(context, reload) {
            RunMetricsActions.queries(context).modelRequestSamples().catch { emit(emptyList()) }
        }.collectAsStateWithLifecycle(initialValue = emptyList())
        val requestStats by produceState<Pair<MetricScreenFilters, List<ModelRequestStatistics>>?>(
            null, samples, filters, ids, projectionReady,
        ) {
            value = if (!projectionReady) null else filters to withContext(Dispatchers.Default) {
                AgentModelRequestStatistics.aggregate(samples.asSequence().filter {
                    it.recordId in ids && (provider == null || it.providerId == provider) &&
                        (model == null || "${it.providerId}:${it.modelId}" == model)
                })
            }
        }
        requestStats?.takeIf { projectionReady && it.first == filters }?.second.orEmpty()
    }

    val phaseStats = if (selectedTab == 2 && !invalidCustom) {
        val zone = java.time.ZoneId.systemDefault()
        val start = when (period) {
            0 -> today
            1 -> today.minusDays(6)
            2 -> today.minusDays(29)
            3 -> customStart
            else -> null
        }?.atStartOfDay(zone)?.toInstant()?.toEpochMilli() ?: 0L
        val end = (if (period == 3) customEnd else today)?.plusDays(1)?.atStartOfDay(zone)
            ?.toInstant()?.toEpochMilli() ?: Long.MAX_VALUE
        val phases by remember(context, start, end, reload) {
            RunMetricsActions.runtimePhases(context, start, end).catch { emit(emptyList()) }
        }.collectAsStateWithLifecycle(initialValue = emptyList())
        phases
    } else emptyList()

    val localSamples by remember(context, reload) {
        RunMetricsActions.localModelSamples(context, limit = 1000).catch { emit(emptyList()) }
    }.collectAsStateWithLifecycle(initialValue = emptyList())
    val liveLocalRuntime by RunMetricsActions.liveLocalRuntime().collectAsStateWithLifecycle()
    val filteredLocalSamples = remember(localSamples, ids, projectionReady) {
        if (!projectionReady) localSamples else localSamples.filter { it.runId in ids }
    }
    val failureAttributions = remember(modelRequestStatistics) {
        aggregateFailureAttributions(modelRequestStatistics)
    }
    val modelEfficiencyRows = remember(selectedModels, modelRequestStatistics) {
        aggregateModelEfficiency(selectedModels, modelRequestStatistics)
    }
    val exchangeRev by AgentCnyExchangeStore.revision.collectAsStateWithLifecycle()
    val precomputedCosts by produceState(
        initialValue = Triple(emptyMap<String, String>(), emptyMap<Int, Double>(), emptyList<ModelCostRankRow>()),
        filtered, modelsByRun, timeline, selectedModels, providerNames, exchangeRev,
    ) {
        value = withContext(Dispatchers.IO) {
            val appCtx = context.applicationContext
            val costLabels = hashMapOf<String, String>()
            val costNums = hashMapOf<String, Double>()
            for (run in filtered) {
                val runModels = modelsByRun[run.recordId].orEmpty()
                if (runModels.isEmpty()) continue
                val est = runCatching { AgentCnyExchangeStore.estimate(appCtx, runModels) }.getOrNull()
                if (est?.amount != null) {
                    costLabels[run.recordId] = cnyAmountText(est.amount!!) + if (est.complete) "" else " · 部分"
                    costNums[run.recordId] = est.amount!!.toDouble()
                }
            }
            val zone = java.time.ZoneId.systemDefault()
            val bucketCosts = hashMapOf<Int, Double>()
            timeline.buckets.forEachIndexed { idx, bucket ->
                val bStart = bucket.start.atZone(zone).toInstant().toEpochMilli()
                val bEnd = bucket.endExclusive.atZone(zone).toInstant().toEpochMilli()
                var sum = 0.0
                for (run in filtered) {
                    if (metricRunStartedInWindow(run, bStart, bEnd)) {
                        sum += costNums[run.recordId] ?: 0.0
                    }
                }
                if (sum > 0.0) bucketCosts[idx] = sum
            }
            val rank = computeModelCostRanking(appCtx, selectedModels, providerNames)
            Triple(costLabels, bucketCosts, rank)
        }
    }
    val runCostLabels = precomputedCosts.first
    val bucketCostCny = precomputedCosts.second
    val modelCostRanking = precomputedCosts.third
    val cacheSavingsCny by produceState(0.0, selectedModels, exchangeRev) {
        value = withContext(Dispatchers.IO) { estimateCacheSavingsCny(context.applicationContext, selectedModels) }
    }
    val todayFallbackCny = remember(filtered, runCostLabels, today) {
        var total = 0.0
        for (run in filtered) {
            val d = AgentMetricsActivity.knownDate(run.startedAt)
            if (d == today) {
                val models = modelsByRun[run.recordId].orEmpty()
                val est = runCatching { AgentCnyExchangeStore.estimate(context.applicationContext, models) }.getOrNull()
                total += est?.amount?.toDouble() ?: 0.0
            }
        }
        total
    }
    val monthFallbackCny = remember(filtered, runCostLabels, today) {
        val firstOfMonth = today.withDayOfMonth(1)
        var total = 0.0
        for (run in filtered) {
            val d = AgentMetricsActivity.knownDate(run.startedAt)
            if (d != null && !d.isBefore(firstOfMonth)) {
                val models = modelsByRun[run.recordId].orEmpty()
                val est = runCatching { AgentCnyExchangeStore.estimate(context.applicationContext, models) }.getOrNull()
                total += est?.amount?.toDouble() ?: 0.0
            }
        }
        total
    }
    val searchedShown = remember(shown, runSearch, providerNames) {
        val needle = runSearch.trim()
        if (needle.isEmpty()) shown
        else shown.filter { run ->
            run.modelName.contains(needle, ignoreCase = true) ||
                run.modelId.contains(needle, ignoreCase = true) ||
                (providerNames[run.providerId] ?: run.providerId).contains(needle, ignoreCase = true) ||
                run.source.contains(needle, ignoreCase = true) ||
                run.operation.contains(needle, ignoreCase = true)
        }
    }

    MiuixScaffoldPage(title = stringResource(R.string.route_agent_metrics), onBack = onBack,
        listState = when (selectedTab) {
            1 -> modelEffListState
            2 -> taskRunListState
            3 -> runDetailListState
            else -> costActivityListState
        },
        aboveContent = {
            NexoSegmentedTabs(
                tabs = listOf("费用活动", "模型效能", "工具运行", "运行明细"),
                selectedTabIndex = selectedTab.coerceIn(0, 3),
                onTabSelected = { selectedTab = it },
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
        },
        actions = {
            IconButton(onClick = { filtersOpen = true }) { Icon(Icons.Rounded.Tune, contentDescription = "筛选运行记录") }
            IconButton(onClick = { managementOpen = true }) { Icon(Icons.Rounded.Settings, contentDescription = "计价与统计管理") }
        },
        overlay = {
            WindowDialog(show = filtersOpen, title = "筛选", onDismissRequest = { filtersOpen = false }) {
                Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState())) {
                    val sourceLabels = listOf(allLabel) + sources.map { metricSourceLabel(it) }
                    val sourceIndex = sources.indexOf(source) + 1
                    DialogChoicePreference("来源", sourceLabels[sourceIndex], sourceLabels, sourceIndex) { source = sources.getOrNull(it - 1) }
                    val providerLabels = listOf(allLabel) + providers.map(::providerName)
                    val providerIndex = providers.indexOf(provider) + 1
                    DialogChoicePreference("服务商", providerLabels[providerIndex], providerLabels, providerIndex) {
                        provider = providers.getOrNull(it - 1)
                        model = null
                    }
                    val choices = models.filter { provider == null || it.providerId == provider }
                    val modelLabels = listOf(allLabel) + choices.map { it.name.ifBlank { it.modelId } }
                    val modelIndex = choices.indexOfFirst { "${it.providerId}:${it.modelId}" == model } + 1
                    DialogChoicePreference("模型", modelLabels[modelIndex], modelLabels, modelIndex) {
                        model = choices.getOrNull(it - 1)?.let { value -> "${value.providerId}:${value.modelId}" }
                    }
                    val statusLabels = listOf(allLabel) + statuses.map { metricStatusLabel(it) }
                    val statusIndex = statuses.indexOf(status) + 1
                    DialogChoicePreference("结果", statusLabels[statusIndex], statusLabels, statusIndex) {
                        status = statuses.getOrNull(it - 1)
                    }
                    if (period == 3) {
                        Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            NexoCompactAction("本月", onClick = {
                                customStartText = today.withDayOfMonth(1).toString()
                                customEndText = today.toString()
                            })
                            NexoCompactAction("上月", onClick = {
                                val prev = today.minusMonths(1)
                                customStartText = prev.withDayOfMonth(1).toString()
                                customEndText = prev.withDayOfMonth(prev.lengthOfMonth()).toString()
                            })
                            NexoCompactAction("近90天", onClick = {
                                customStartText = today.minusDays(89).toString()
                                customEndText = today.toString()
                            })
                        }
                        TextField(
                            value = customStartText,
                            onValueChange = { customStartText = it.take(10); selectedDay = null; selectedEndDay = null; selectedWindowStart = null; selectedWindowEnd = null },
                            label = "开始日期",
                            supportingText = "格式 YYYY-MM-DD",
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        TextField(
                            value = customEndText,
                            onValueChange = { customEndText = it.take(10); selectedDay = null; selectedEndDay = null; selectedWindowStart = null; selectedWindowEnd = null },
                            label = "结束日期",
                            supportingText = "格式 YYYY-MM-DD",
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        if ((customStartText.isNotBlank() && customStart == null) ||
                            (customEndText.isNotBlank() && customEnd == null) ||
                            (customStart != null && customEnd != null && customStart.isAfter(customEnd))
                        ) {
                            Text("请输入有效日期，并确保开始日期不晚于结束日期。", color = MiuixTheme.colorScheme.error,
                                style = MiuixTheme.textStyles.footnote1, modifier = Modifier.padding(horizontal = 4.dp))
                        }
                    }
                }
                MiuixDialogActions(confirmText = "完成", cancelText = "重置", onCancel = {
                    source = null; model = null; provider = null; status = null
                    period = 4; customStartText = ""; customEndText = ""; selectedDay = null; selectedEndDay = null; selectedWindowStart = null; selectedWindowEnd = null
                }, onConfirm = { filtersOpen = false })
            }
            WindowDialog(show = managementOpen, title = "计价与统计管理", onDismissRequest = { managementOpen = false }) {
                Column(
                    modifier = Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    NexoSettingsCard {
                        ArrowPreference(
                            title = "模型计价",
                            summary = "设置单价后用于新运行的费用估算",
                            startAction = { PreferenceIcon(Icons.Rounded.Payments) },
                            onClick = {
                                managementOpen = false
                                onOpenPrices()
                            },
                        )
                        AgentCnyRateControls()
                        AgentMetricsExportControls(remember(filtered) { filtered.map { it.recordId } }, enabled = projectionReady && !clearing)
                        ArrowPreference(
                            title = "清除已完成记录",
                            enabled = !clearing && data.hasCompleted,
                            onClick = {
                                managementOpen = false
                                confirmClear = true
                            },
                        )
                    }
                    Text(
                        stringResource(R.string.metrics_retention_note),
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 4.dp),
                        style = MiuixTheme.textStyles.footnote2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
                MiuixDialogActions(confirmText = "完成", onCancel = { managementOpen = false }, onConfirm = { managementOpen = false })
            }
            WindowDialog(show = confirmClear, title = "清除已完成记录", summary = stringResource(R.string.metrics_clear_note), onDismissRequest = { if (!clearing) confirmClear = false }) {
                MiuixDialogActions(confirmText = "清除", destructive = true, confirmEnabled = !clearing, cancelEnabled = !clearing, onCancel = { confirmClear = false }, onConfirm = {
                    clearing = true
                    scope.launch {
                        try { RunMetricsActions.clear(context); confirmClear = false }
                        catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { failed = true; confirmClear = false }
                        finally { clearing = false }
                    }
                })
            }
        }) {
        item("scope_and_range") {
            SmallTitle("全局统计 · 全部模型与任务")
            MetricsRangeSelector(period) { period = it; selectedDay = null; selectedEndDay = null; selectedWindowStart = null; selectedWindowEnd = null }
            if (period == 3) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        customStart?.toString() ?: "未设置开始日期",
                        Modifier.weight(1f), style = MiuixTheme.textStyles.footnote1,
                        color = if (customStartText.isNotBlank() && customStart == null) MiuixTheme.colorScheme.error
                        else MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                    Text(
                        customEnd?.toString() ?: "未设置结束日期",
                        Modifier.weight(1f), style = MiuixTheme.textStyles.footnote1,
                        color = if (customEndText.isNotBlank() && customEnd == null) MiuixTheme.colorScheme.error
                        else MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
            }
        }
        item("load_status") {
            if (loading || projection == null && !failed) BasicComponent(title = "正在加载运行记录")
            if (failed) ArrowPreference(title = "记录加载失败，点击重试", onClick = { loading = true; reload++ })
            if (activeFilters > 0) ArrowPreference(title = "已启用 $activeFilters 项筛选", onClick = { filtersOpen = true })
        }
        if (selectedTab == 0) {
            item("model_cost_hero") {
                AgentModelCostHeroCard(
                    records = filtered,
                    models = selectedModels,
                    metrics = usages,
                    costAvailable = projectionReady,
                )
            }
            item("budget_card") {
                AgentMetricsBudgetCard(
                    rollups = dailyRollups,
                    todayFallbackCny = todayFallbackCny,
                    monthFallbackCny = monthFallbackCny,
                    cacheSavingsCny = cacheSavingsCny,
                    onOpenPrices = onOpenPrices,
                )
            }
            item("upstream_balances") {
                UpstreamBalancesDeck(
                    providers = providerSettings,
                    onFilterProvider = { chosen ->
                        provider = chosen
                        model = null
                    },
                )
            }
            item("activity_heatmap") {
                SmallTitle("运行活动")
                AgentMetricsHeatmap(
                    timeline = timeline,
                    tokenMode = false,
                    bucketCostCny = bucketCostCny,
                    onFocusBucket = { start, end, label ->
                        focusedHeatmapWindow = Triple(start, end, label)
                    },
                    onClearFocus = {
                        focusedHeatmapWindow = null
                    },
                ) { start, end ->
                    selectedWindowStart = start
                    selectedWindowEnd = end
                    runsExpanded = true
                    selectedTab = 3
                }
            }
            item("token_trend") {
                SmallTitle("Token 趋势")
                val focused = focusedHeatmapWindow
                val trendTimeline = remember(timeline, filtered, modelsByRun, focused, requestDurationByRun) {
                    if (focused == null) {
                        timeline
                    } else {
                        val usagesByRun = modelsByRun.mapValues { (_, entries) -> entries.map { it.metrics } }
                        bucketSliceTimeline(
                            filtered,
                            usagesByRun,
                            focused.first,
                            focused.second,
                            requestDurationByRun = requestDurationByRun,
                            modelsByRun = modelsByRun,
                        )
                    }
                }
                AgentAdaptiveTrendCard(
                    timeline = trendTimeline,
                    tokenMode = true,
                    focusLabel = focused?.third,
                    onClearFocus = focused?.let { { focusedHeatmapWindow = null } },
                    onSelectWindow = { start, end ->
                        selectedWindowStart = start; selectedWindowEnd = end; runsExpanded = true; selectedTab = 3
                    },
                )
                Spacer(Modifier.height(6.dp))
                AgentTokenSpeedLineChartCard(
                    timeline = trendTimeline,
                    focusLabel = focused?.third,
                    onClearFocus = focused?.let { { focusedHeatmapWindow = null } },
                    onSelectWindow = { start, end ->
                        selectedWindowStart = start; selectedWindowEnd = end; runsExpanded = true; selectedTab = 3
                    },
                )
            }
            item("model_cost_breakdown") {
                ModelCostBreakdownCard(rows = modelCostRanking, onOpenPrices = onOpenPrices)
            }
        }
        if (selectedTab == 1) {
            if (modelEfficiencyRows.isNotEmpty()) {
                item("model_efficiency") {
                    ModelEfficiencyComparisonCard(
                        rows = modelEfficiencyRows,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    )
                }
            }
            item("model_distribution") {
                SmallTitle("模型分布与耗时")
                Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    AgentMetricDistributionCard("模型 Token 分布", modelDistribution)
                }
            }
            item("request_timing") {
                val timing = remember(timingSummaries, ids, provider, model) {
                    timingSummaries.filter { it.recordId in ids && (provider == null || it.providerId == provider) && (model == null || "${it.providerId}:${it.modelId}" == model) }
                }
                AgentRequestTimingCard(timing)
            }
            if (modelRequestStatistics.isNotEmpty()) {
                item("model_request_statistics_title") { SmallTitle("模型请求明细") }
                items(modelRequestStatistics, key = {
                    "model-request:${it.key.providerId.length}:${it.key.providerId}${it.key.modelId}"
                }) { stats ->
                    AgentModelRequestStatisticsCard(stats, providerName(stats.key.providerId))
                }
            }
            item("local_runtime_monitoring") {
                LocalModelHardwareMetricsCard(
                    samples = filteredLocalSamples,
                    liveRuntime = liveLocalRuntime,
                    title = "本地大模型性能与实时监测",
                    showSampleList = true,
                )
            }
        }
        if (selectedTab == 2) {
            item("task_run_summary") {
                AgentTaskRunSummaryDeck(
                    records = filtered,
                    metrics = usages,
                    approvalMetrics = approvalUsages,
                )
            }
            if (failureAttributions.isNotEmpty()) {
                item("failure_attribution") {
                    FailureAttributionCard(
                        items = failureAttributions,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    )
                }
            }
            if (phaseStats.isNotEmpty() && activeFilters == 0) item("phase_timing") {
                AgentRuntimePhaseCard(phaseStats)
            }
            item("source_distribution") {
                SmallTitle("来源分布")
                Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                    AgentMetricDistributionCard("来源 Token 分布", sourceDistribution)
                }
            }
        }
        if (selectedTab == 3) {
            val windowLabel = if (selectedWindowStart != null && selectedWindowEnd != null) {
                val format = java.time.format.DateTimeFormatter.ofPattern("M/d HH:mm")
                val zone = java.time.ZoneId.systemDefault()
                "${java.time.Instant.ofEpochMilli(selectedWindowStart!!).atZone(zone).format(format)} — ${java.time.Instant.ofEpochMilli(selectedWindowEnd!!).atZone(zone).format(format)}"
            } else day?.let { if (endDay == day) it.toString() else "$it — $endDay" }
            item("runs_search_header") {
                val succeededCount = searchedShown.count { it.status == AgentMetricStatus.SUCCEEDED }
                val failedCount = searchedShown.count { it.status == AgentMetricStatus.FAILED }
                NexoSettingsCard(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 6.dp),
                ) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = "运行明细 (${searchedShown.size})",
                                    style = MiuixTheme.textStyles.body1,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Text(
                                    text = (windowLabel?.let { "$it · " }.orEmpty()) + "成功 $succeededCount · 失败 $failedCount",
                                    style = MiuixTheme.textStyles.footnote2,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                )
                            }
                            if (windowLabel != null) {
                                NexoCompactAction(
                                    text = "全部日期",
                                    onClick = {
                                        selectedDay = null
                                        selectedEndDay = null
                                        selectedWindowStart = null
                                        selectedWindowEnd = null
                                    },
                                )
                            }
                        }
                        TextField(
                            value = runSearch,
                            onValueChange = { runSearch = it.take(64) },
                            label = "搜索模型、服务商或来源",
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
            if (searchedShown.isEmpty() && projectionReady) item("empty") {
                Text("暂无符合条件的记录", Modifier.padding(horizontal = 24.dp, vertical = 12.dp), style = MiuixTheme.textStyles.body2)
            }
            items(searchedShown, key = { it.recordId }) { record ->
                val runModels = modelsByRun[record.recordId].orEmpty()
                AgentRunMetricsCard(
                    record = record,
                    models = runModels,
                    providerName = runModels.firstOrNull()?.providerId?.let(::providerName).orEmpty(),
                    costLabel = runCostLabels[record.recordId] ?: if (runModels.isEmpty()) "费用未知" else "—",
                    onClick = { onOpenRun(record.recordId) },
                    modifier = Modifier.padding(horizontal = 16.dp).padding(bottom = 8.dp),
                )
            }
        }
    }
}

internal data class MetricScreenFilters(
    val source: String?, val model: String?, val provider: String?, val status: String?,
    val period: Int, val today: LocalDate, val customStart: LocalDate? = null, val customEnd: LocalDate? = null,
    val invalidCustom: Boolean = false,
)

internal data class MetricScreenData(
    val sources: List<String>,
    val models: List<MetricModel>,
    val providers: List<String>,
    val filtered: List<MetricRun>,
    val selectedModels: List<MetricModel>,
    val usages: List<AgentRunMetrics>,
    val approvalUsages: List<AgentRunMetrics>?,
    val modelDistribution: List<MetricDistribution>,
    val sourceDistribution: List<MetricDistribution>,
    val timeline: MetricTimeline,
    val modelsByRun: Map<String, List<MetricModel>>,
    val ids: Set<String>,
    val hasCompleted: Boolean,
) {
    companion object {
        val Empty = MetricScreenData(emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(),
            null, emptyList(), emptyList(), MetricTimeline("按天", emptyList()), emptyMap(), emptySet(), false)
    }
}

internal fun projectMetricScreen(
    snapshots: List<MetricOverview>,
    filters: MetricScreenFilters,
    providerNames: Map<String, String> = emptyMap(),
    sourceLabels: Map<Int, String> = emptyMap(),
    requestDurationByRun: Map<String, Long> = emptyMap(),
): MetricScreenData {
    val (source, model, provider, status, period, today, customStart, customEnd, invalidCustom) = filters
    val records = snapshots.map { it.run }
    val modelRecords = snapshots.flatMap(::metricScopedModels)
    val sources = records.map { it.source }.distinct().sorted()
    val models = modelRecords.distinctBy { "${it.providerId}:${it.modelId}" }
    val providers = modelRecords.map { it.providerId }.filter { it.isNotBlank() }.distinct().sorted()
    val matchingModels = modelRecords.filter { (provider == null || provider == it.providerId) && (model == null || model == "${it.providerId}:${it.modelId}") }
    val matchingIds = matchingModels.map { it.recordId }.toSet()
    val matchingRecords = records.filter { (source == null || source == it.source) &&
        (model == null && provider == null || it.recordId in matchingIds) &&
        (status == null || status == it.status) }
    val dates = matchingRecords.associate { it.recordId to AgentMetricsActivity.knownDate(it.startedAt) }
    val dated = dates.values.filterNotNull()
    val actualStart = dated.minOrNull()
    val actualEnd = dated.maxOrNull()
    val anchor = today
    val requestedStart = when(period) { 0 -> anchor; 1 -> anchor.minusDays(6); 2 -> anchor.minusDays(29); 3 -> customStart; else -> null }
    val requestedEnd = if(period == 3) customEnd else if(period == 4) null else today
    val rangeStart = listOfNotNull(requestedStart, actualStart).maxOrNull()
    val rangeEnd = listOfNotNull(requestedEnd, actualEnd).minOrNull()
    val filtered = matchingRecords.filter { run ->
        val date = dates[run.recordId]
        !invalidCustom && if(date == null) period == 4 else
            (rangeStart == null || !date.isBefore(rangeStart)) && (rangeEnd == null || !date.isAfter(rangeEnd))
    }
    val ids = filtered.map { it.recordId }.toSet()
    val selectedModels = matchingModels.filter { it.recordId in ids }
    val modelsByRun = selectedModels.groupBy { it.recordId }
    val metricsByRun = modelsByRun.mapValues { (_, entries) -> entries.map { it.metrics } }
    val usages = filtered.flatMap { metricsByRun[it.recordId] ?: listOf(it.metrics) }
    // Root approval phases are repeated on parent model snapshots: count the root once, then its child scopes.
    val approvalUsages = if (provider != null || model != null) null else filtered.map { it.metrics } +
        snapshots.filter { it.run.recordId in ids }.flatMap { overview -> overview.children.map { it.metrics } }
    val modelDistribution = selectedModels.groupBy { Triple(it.providerId, it.modelId, it.name) }.map { (key, values) ->
        MetricDistribution(key.third.ifBlank { key.second }, metricKnownSum(values.map { it.metrics }) { it.reportedTotalTokens() },
            "${(providerNames[key.first] ?: key.first)} · ${values.sumOf { it.metrics.requestAttempts }} 请求", values.any { !it.metrics.usageComplete })
    }
    val sourceDistribution = filtered.groupBy { it.source }.map { (source, runs) ->
        val samples = runs.flatMap { metricsByRun[it.recordId] ?: listOf(it.metrics) }
        MetricDistribution(sourceLabels[metricSourceResource(source)].orEmpty(), metricKnownSum(samples) { it.reportedTotalTokens() },
            "${runs.size} 次运行 · ${samples.sumOf { it.requestAttempts }} 请求", samples.any { !it.usageComplete })
    }
    val timeline = adaptiveMetricTimeline(
        filtered,
        metricsByRun,
        requestDurationByRun = requestDurationByRun,
        modelsByRun = modelsByRun,
    )
    return MetricScreenData(sources, models, providers, filtered, selectedModels, usages, approvalUsages,
        modelDistribution, sourceDistribution, timeline, modelsByRun, ids, records.any { it.status != AgentMetricStatus.RUNNING })
}

internal fun metricDateInPeriod(
    date: LocalDate?,
    period: Int,
    customStart: LocalDate?,
    customEnd: LocalDate?,
    today: LocalDate,
): Boolean {
    // A run with an unknown start date cannot be proven to fall in a bounded window; it stays
    // visible only under the unfiltered period.
    if (date == null) return period == 4
    val start = when (period) {
        0 -> today
        1 -> today.minusDays(6)
        2 -> today.minusDays(29)
        3 -> customStart
        else -> null
    }
    val end = if (period == 3) customEnd else today
    return (start == null || !date.isBefore(start)) && (end == null || !date.isAfter(end))
}

internal fun metricWindowDays(
    period: Int,
    earliestDay: LocalDate?,
    today: LocalDate,
    customStart: LocalDate?,
    customEnd: LocalDate?,
): Int = when (period) {
    0 -> 1
    1 -> 7
    2 -> 30
    3 -> {
        val start = customStart ?: earliestDay
        val end = customEnd ?: today
        start?.let { (end.toEpochDay() - it.toEpochDay() + 1).toInt().coerceAtLeast(1) } ?: 1
    }
    else -> earliestDay?.let { (today.toEpochDay() - it.toEpochDay() + 1).toInt().coerceAtLeast(1) } ?: 1
}

@Composable
private fun MetricsRangeSelector(selected: Int, onSelected: (Int) -> Unit) {
    val colors = MiuixTheme.colorScheme
    NexoSettingsCard(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp)
            ,
        colors = CardDefaults.defaultColors(colors.surfaceContainer, colors.onSurface),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("统计周期", Modifier.weight(1f), style = MiuixTheme.textStyles.body2, fontWeight = FontWeight.SemiBold)
                Text(
                    when (selected) { 0 -> "今天"; 1 -> "最近 7 天"; 2 -> "最近 30 天"; 3 -> "自定义范围"; else -> "全部留存记录" },
                    style = MiuixTheme.textStyles.footnote2,
                    color = colors.onSurfaceVariantSummary,
                )
            }
            NexoSegmentedTabs(
                tabs = listOf("今天", "7 天", "30 天", "自定义", "全部"),
                selectedTabIndex = selected,
                onTabSelected = onSelected,
            )
        }
    }
}

@Composable internal fun metricNumber(value: Long?): String = value?.let { NumberFormat.getIntegerInstance().format(it) } ?: stringResource(R.string.metrics_unknown)
private val metricSourceResources = intArrayOf(R.string.metrics_source_chat, R.string.metrics_source_meeting,
    R.string.metrics_source_voice, R.string.metrics_source_schedule, R.string.metrics_source_legacy, R.string.metrics_source_external)

@Composable internal fun metricSourceLabel(source: String): String = when (source.trim().lowercase()) {
    "utility" -> "后台辅助"
    "a2a", "a2a_inbound", "a2a_outbound" -> "A2A 协作"
    "direct_media", "media" -> "直接媒体生成"
    "memory_extraction", "memory" -> "记忆自动提取"
    "skill_evolution", "skill" -> "技能演化"
    "notepad_organize", "notebook" -> "记事本整理"
    "proactive", "proactive_digest" -> "主动助手"
    "plugin", "plugin2" -> "插件运行"
    "subagent" -> "子智能体"
    "goal", "goal_mode" -> "目标模式"
    "plan", "plan_mode" -> "计划模式"
    else -> stringResource(metricSourceResource(source))
}

private fun metricSourceResource(source: String): Int = when (source) {
    AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE -> R.string.metrics_source_chat
    AgentRuntimeWire.MEETING_HANDOFF_SOURCE -> R.string.metrics_source_meeting
    AgentRuntimeWire.NEXO_VOICE_HANDOFF_SOURCE -> R.string.metrics_source_voice
    "scheduled_task" -> R.string.metrics_source_schedule
    "legacy" -> R.string.metrics_source_legacy
    else -> R.string.metrics_source_external
}
@Composable internal fun metricStatusLabel(status: String): String = stringResource(when (status) {
    AgentMetricStatus.RUNNING -> R.string.metrics_status_running
    AgentMetricStatus.SUCCEEDED -> R.string.metrics_status_succeeded
    AgentMetricStatus.FAILED -> R.string.metrics_status_failed
    AgentMetricStatus.CANCELLED -> R.string.metrics_status_cancelled
    AgentMetricStatus.INTERRUPTED -> R.string.metrics_status_interrupted
    else -> R.string.metrics_status_legacy
})






