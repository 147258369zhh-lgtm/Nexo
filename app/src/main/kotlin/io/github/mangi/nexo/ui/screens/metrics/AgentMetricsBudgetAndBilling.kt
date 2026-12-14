package io.github.mangi.nexo.ui.screens.metrics

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccountBalanceWallet
import androidx.compose.material.icons.rounded.Payments
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Savings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.agent.runtime.AgentCnyExchangeStore
import io.github.mangi.nexo.agent.runtime.AgentMetricDailyRollupEntity
import io.github.mangi.nexo.agent.runtime.AgentMetricsBudgetStore
import io.github.mangi.nexo.agent.runtime.MetricsBudgetSettings
import io.github.mangi.nexo.agent.runtime.UnifiedAccountQuotaRepository
import io.github.mangi.nexo.agent.runtime.UnifiedAccountQuotaRepository.toAccountQuotaSnapshot
import io.github.mangi.nexo.data.model.EmbeddedMagpieConnection
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.model.usesMagpieGateway
import io.github.mangi.nexo.agent.runtime.UpstreamAccountBillingClient
import io.github.mangi.nexo.ui.components.MiuixDialogActions
import io.github.mangi.nexo.ui.components.NexoCompactAction
import io.github.mangi.nexo.ui.components.NexoIconTile
import io.github.mangi.nexo.ui.components.NexoIconTone
import io.github.mangi.nexo.ui.components.NexoSettingsCard
import io.github.mangi.nexo.ui.components.NexoTextField
import io.github.mangi.nexo.ui.components.NexoWindowDialog
import io.github.zhh_lgtm.nexo.metrics.AgentTokenCostEstimator
import io.github.zhh_lgtm.nexo.metrics.MetricModel
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import java.math.BigDecimal
import java.math.RoundingMode
import java.text.DateFormat
import java.time.LocalDate
import java.util.Date
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal data class ModelCostRankRow(
    val providerId: String,
    val modelId: String,
    val displayName: String,
    val providerName: String,
    val cnyAmount: Double,
    val totalTokens: Long,
    val hasPrice: Boolean,
)

internal fun rollupCostCny(
    context: android.content.Context,
    rollups: List<AgentMetricDailyRollupEntity>,
): Double {
    var total = 0.0
    for (row in rollups) {
        if (row.estimatedCostMicros <= 0L) continue
        val native = row.estimatedCostMicros / 1_000_000.0
        val currency = row.currency.ifBlank { "USD" }
        val multiplier = if (currency.equals("CNY", ignoreCase = true)) {
            1.0
        } else {
            AgentCnyExchangeStore.current(context, currency)?.multiplier?.toDouble() ?: 7.2
        }
        total += native * multiplier
    }
    return total
}

internal fun computeModelCostRanking(
    context: android.content.Context,
    models: List<MetricModel>,
    providerNames: Map<String, String>,
): List<ModelCostRankRow> {
    return models
        .groupBy { it.providerId to it.modelId }
        .entries
        .map { (key, group) ->
            var sumCny = 0.0
            var anyPriced = false
            for (item in group) {
                val est = AgentTokenCostEstimator.estimate(item.metrics, item.price)
                if (est.amount != null && est.currency != null) {
                    anyPriced = true
                    val mult = if (est.currency.equals("CNY", ignoreCase = true)) {
                        1.0
                    } else {
                        AgentCnyExchangeStore.current(context, est.currency!!)?.multiplier?.toDouble() ?: 7.2
                    }
                    sumCny += est.amount!!.toDouble() * mult
                }
            }
            val first = group.first()
            ModelCostRankRow(
                providerId = key.first,
                modelId = key.second,
                displayName = first.name.ifBlank { key.second },
                providerName = providerNames[key.first] ?: key.first,
                cnyAmount = sumCny,
                totalTokens = group.sumOf { it.metrics.reportedTotalTokens() ?: 0L },
                hasPrice = anyPriced,
            )
        }
        .sortedWith(compareByDescending<ModelCostRankRow> { it.cnyAmount }.thenByDescending { it.totalTokens })
}

internal fun estimateCacheSavingsCny(
    context: android.content.Context,
    models: List<MetricModel>,
): Double {
    var savings = 0.0
    for (item in models) {
        val price = item.price ?: continue
        val readTokens = item.metrics.cacheReadTokens ?: item.metrics.cachedTokens ?: continue
        if (readTokens <= 0L) continue
        val inputRate = price.input.toDoubleOrNull() ?: continue
        val cacheRate = price.cacheRead?.toDoubleOrNull() ?: continue
        val diffPerMillion = (inputRate - cacheRate).coerceAtLeast(0.0)
        if (diffPerMillion <= 0.0) continue
        val savedNative = readTokens * diffPerMillion / 1_000_000.0
        val mult = if (price.currency.equals("CNY", ignoreCase = true)) {
            1.0
        } else {
            AgentCnyExchangeStore.current(context, price.currency)?.multiplier?.toDouble() ?: 7.2
        }
        savings += savedNative * mult
    }
    return savings
}

@Composable
internal fun AgentMetricsBudgetCard(
    rollups: List<AgentMetricDailyRollupEntity>,
    todayFallbackCny: Double,
    monthFallbackCny: Double,
    cacheSavingsCny: Double,
    onOpenPrices: () -> Unit,
) {
    val context = LocalContext.current.applicationContext
    val colors = MiuixTheme.colorScheme
    var budget by remember(context) { mutableStateOf(AgentMetricsBudgetStore.read(context)) }
    var editing by remember { mutableStateOf(false) }
    var dailyDraft by remember { mutableStateOf("") }
    var monthlyDraft by remember { mutableStateOf("") }

    val todayEpoch = remember { LocalDate.now().toEpochDay() }
    val monthStartEpoch = remember { LocalDate.now().withDayOfMonth(1).toEpochDay() }
    val todayRollupCny = remember(rollups, todayEpoch) {
        rollupCostCny(context, rollups.filter { it.dayEpoch == todayEpoch })
    }
    val monthRollupCny = remember(rollups, monthStartEpoch) {
        rollupCostCny(context, rollups.filter { it.dayEpoch >= monthStartEpoch })
    }
    val todayCny = maxOf(todayRollupCny, todayFallbackCny)
    val monthCny = maxOf(monthRollupCny, monthFallbackCny)

    NexoSettingsCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                NexoIconTile(
                    icon = Icons.Rounded.Savings,
                    tone = NexoIconTone.MODEL,
                    accentColor = Color(0xFF2AA978),
                    size = 28.dp,
                    glyphSize = 16.dp,
                )
                Column(Modifier.weight(1f)) {
                    Text("预算监控与缓存省钱", style = MiuixTheme.textStyles.body1, fontWeight = FontWeight.SemiBold)
                }
                NexoCompactAction("设预算", onClick = {
                    dailyDraft = budget.dailyLimitCny?.toString().orEmpty()
                    monthlyDraft = budget.monthlyLimitCny?.toString().orEmpty()
                    editing = true
                })
            }

            BudgetProgressRow(
                label = "今日消费",
                spentCny = todayCny,
                limitCny = budget.dailyLimitCny,
                warnPercent = budget.warnPercent,
            )
            BudgetProgressRow(
                label = "本月累计",
                spentCny = monthCny,
                limitCny = budget.monthlyLimitCny,
                warnPercent = budget.warnPercent,
            )

            NexoHairlineDivider(startInset = 0.dp, endInset = 0.dp)
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    if (cacheSavingsCny > 0.0) {
                        "当前筛选缓存已省 ${cnyAmountText(BigDecimal.valueOf(cacheSavingsCny))}"
                    } else {
                        "配置模型单价 / 免费 / 分时规则以精确追踪花费"
                    },
                    style = MiuixTheme.textStyles.footnote2,
                    color = if (cacheSavingsCny > 0.0) Color(0xFF2AA978) else colors.onSurfaceVariantSummary,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                NexoCompactAction("模型计价", onClick = onOpenPrices)
            }
        }
    }

    NexoWindowDialog(show = editing, title = "设置费用预算（人民币）", onDismissRequest = { editing = false }) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            NexoTextField(
                value = dailyDraft,
                onValueChange = { dailyDraft = it.take(12) },
                label = "每日预算上限（元，留空不限）",
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                modifier = Modifier.fillMaxWidth(),
            )
            NexoTextField(
                value = monthlyDraft,
                onValueChange = { monthlyDraft = it.take(12) },
                label = "每月预算上限（元，留空不限）",
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                modifier = Modifier.fillMaxWidth(),
            )
            MiuixDialogActions(
                confirmText = "保存",
                cancelText = "取消",
                onCancel = { editing = false },
                onConfirm = {
                    val next = MetricsBudgetSettings(
                        dailyLimitCny = dailyDraft.trim().toDoubleOrNull()?.takeIf { it > 0.0 },
                        monthlyLimitCny = monthlyDraft.trim().toDoubleOrNull()?.takeIf { it > 0.0 },
                        warnPercent = budget.warnPercent,
                    )
                    AgentMetricsBudgetStore.save(context, next)
                    budget = next
                    editing = false
                },
            )
        }
    }
}

@Composable
private fun BudgetProgressRow(
    label: String,
    spentCny: Double,
    limitCny: Double?,
    warnPercent: Int,
) {
    val colors = MiuixTheme.colorScheme
    val spentText = cnyAmountText(BigDecimal.valueOf(spentCny.coerceAtLeast(0.0)))
    val ratio = if (limitCny != null && limitCny > 0.0) (spentCny / limitCny).toFloat() else null
    val barColor = when {
        ratio == null -> colors.primary
        ratio >= 1.0f -> colors.error
        ratio >= warnPercent / 100f -> Color(0xFFF0A23A)
        else -> Color(0xFF2AA978)
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text(label, style = MiuixTheme.textStyles.footnote1, color = colors.onSurfaceVariantSummary)
            Text(
                if (limitCny != null) {
                    val pct = ((ratio ?: 0f) * 100).toInt()
                    "$spentText / ¥${BigDecimal.valueOf(limitCny).setScale(0, RoundingMode.HALF_UP)} ($pct%)"
                } else {
                    "$spentText · 未设上限"
                },
                style = MiuixTheme.textStyles.footnote1.copy(fontFeatureSettings = "tnum"),
                fontWeight = FontWeight.SemiBold,
                color = if (ratio != null && ratio >= warnPercent / 100f) barColor else colors.onSurface,
            )
        }
        if (ratio != null) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(6.dp)
                    .clip(RoundedCornerShape(4.dp))
                    .background(colors.surfaceContainerHigh),
            ) {
                Box(
                    Modifier
                        .fillMaxWidth(ratio.coerceIn(0.02f, 1f))
                        .height(6.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(barColor),
                )
            }
        }
    }
}

@Composable
internal fun UpstreamBalancesDeck(
    providers: List<ProviderSetting>,
    onFilterProvider: (String) -> Unit,
) {
    val context = LocalContext.current
    val supported = remember(providers, context) {
        providers.filter { UpstreamAccountBillingClient.supportsBalanceQuery(it, context) }
    }
    val hasGateway = remember(providers) {
        providers.any { it.usesMagpieGateway || it.id == EmbeddedMagpieConnection.GATEWAY_PROVIDER_ID }
    }
    val providerSnapshots by UnifiedAccountQuotaRepository.providerSnapshots.collectAsStateWithLifecycle()
    val magpieCards by UnifiedAccountQuotaRepository.magpieCards.collectAsStateWithLifecycle()
    val refreshing by UnifiedAccountQuotaRepository.isRefreshing.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val colors = MiuixTheme.colorScheme

    LaunchedEffect(providers) {
        if (supported.isNotEmpty() || hasGateway) {
            UnifiedAccountQuotaRepository.refreshAll(context, providers, force = false)
        }
    }

    if (supported.isEmpty() && !hasGateway && magpieCards.isEmpty()) return

    NexoSettingsCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                NexoIconTile(
                    icon = Icons.Rounded.AccountBalanceWallet,
                    tone = NexoIconTone.MODEL,
                    accentColor = Color(0xFF4C7CF3),
                    size = 28.dp,
                    glyphSize = 16.dp,
                )
                Column(Modifier.weight(1f)) {
                    Text("上游余额与账号池额度", style = MiuixTheme.textStyles.body1, fontWeight = FontWeight.SemiBold)
                }
                NexoCompactAction(
                    text = if (refreshing) "查询中…" else "刷新全部",
                    enabled = !refreshing,
                    onClick = {
                        scope.launch {
                            UnifiedAccountQuotaRepository.refreshAll(context, providers, force = true)
                        }
                    },
                )
            }

            supported.forEachIndexed { idx, provider ->
                if (idx > 0) NexoHairlineDivider(startInset = 0.dp, endInset = 0.dp)
                val snap = providerSnapshots[provider.id]
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .clickable { onFilterProvider(provider.id) }
                        .padding(vertical = 6.dp, horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            provider.name.ifBlank { provider.id },
                            style = MiuixTheme.textStyles.body2,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val detail = when {
                            snap == null -> null
                            snap.hasData -> listOfNotNull(
                                snap.secondaryLabel,
                                snap.source.takeIf { it.isNotBlank() },
                                DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(snap.fetchedAtMs)),
                            ).joinToString(" · ").takeIf { it.isNotBlank() }
                            else -> snap.error ?: snap.source
                        }
                        if (!detail.isNullOrBlank()) {
                            Text(
                                detail,
                                style = MiuixTheme.textStyles.footnote2,
                                color = colors.onSurfaceVariantSummary,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    Text(
                        snap?.primaryLabel ?: "—",
                        style = MiuixTheme.textStyles.body1.copy(fontFeatureSettings = "tnum"),
                        fontWeight = FontWeight.SemiBold,
                        color = if (snap?.hasData == true) colors.primary else colors.onSurfaceVariantSummary,
                    )
                }
            }

            if (magpieCards.isNotEmpty()) {
                if (supported.isNotEmpty()) NexoHairlineDivider(startInset = 0.dp, endInset = 0.dp)
                Text(
                    "账号网关（喜鹊多账号池）",
                    style = MiuixTheme.textStyles.footnote1,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.onSurfaceVariantSummary,
                )
                magpieCards.forEachIndexed { idx, card ->
                    if (idx > 0) NexoHairlineDivider(startInset = 0.dp, endInset = 0.dp)
                    val snap = remember(card) { card.toAccountQuotaSnapshot() }
                    val title = listOfNotNull(
                        snap.providerName,
                        snap.accountLabel,
                    ).joinToString(" · ")
                    val barRatio = snap.usedPercent?.let { (it / 100f).coerceIn(0f, 1f) }
                    val valueColor = when {
                        snap.lowWarning -> Color(0xFFF0A23A)
                        snap.hasData -> colors.primary
                        else -> colors.onSurfaceVariantSummary
                    }
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .clickable { onFilterProvider(EmbeddedMagpieConnection.GATEWAY_PROVIDER_ID) }
                            .padding(vertical = 6.dp, horizontal = 4.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    title,
                                    style = MiuixTheme.textStyles.body2,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                val sub = listOfNotNull(
                                    snap.secondaryLabel,
                                    snap.error,
                                ).joinToString(" · ").takeIf { it.isNotBlank() }
                                if (sub != null) {
                                    Text(
                                        sub,
                                        style = MiuixTheme.textStyles.footnote2,
                                        color = if (snap.lowWarning) Color(0xFFF0A23A) else colors.onSurfaceVariantSummary,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            Text(
                                snap.primaryLabel ?: "—",
                                style = MiuixTheme.textStyles.body2.copy(fontFeatureSettings = "tnum"),
                                fontWeight = FontWeight.SemiBold,
                                color = valueColor,
                            )
                        }
                        if (barRatio != null) {
                            val barColor = when {
                                barRatio >= 0.9f -> colors.error
                                barRatio >= 0.75f -> Color(0xFFF0A23A)
                                else -> Color(0xFF2AA978)
                            }
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .height(4.dp)
                                    .clip(RoundedCornerShape(3.dp))
                                    .background(colors.surfaceContainerHigh),
                            ) {
                                Box(
                                    Modifier
                                        .fillMaxWidth(barRatio.coerceAtLeast(0.02f))
                                        .height(4.dp)
                                        .clip(RoundedCornerShape(3.dp))
                                        .background(barColor),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun ModelCostBreakdownCard(
    rows: List<ModelCostRankRow>,
    onOpenPrices: () -> Unit,
) {
    if (rows.isEmpty()) return
    val colors = MiuixTheme.colorScheme
    val totalCny = rows.sumOf { it.cnyAmount }
    val palette = listOf(
        Color(0xFF4C7CF3), Color(0xFF2AA978), Color(0xFFF0A23A),
        Color(0xFF9A6BE8), Color(0xFF2AA6B8), Color(0xFFE05A67),
    )

    NexoSettingsCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.Payments, contentDescription = null, tint = colors.primary, modifier = Modifier.size(18.dp))
                Spacer(Modifier.size(8.dp))
                Text("模型费用与用量拆解", style = MiuixTheme.textStyles.body1, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                if (rows.any { !it.hasPrice }) {
                    NexoCompactAction("补齐单价", onClick = onOpenPrices)
                }
            }
            rows.take(8).forEachIndexed { idx, row ->
                val accent = palette[idx % palette.size]
                val share = if (totalCny > 0.0) (row.cnyAmount / totalCny).toFloat().coerceIn(0f, 1f) else 0f
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Box(Modifier.size(7.dp).background(accent, CircleShape))
                        Text(
                            row.displayName,
                            style = MiuixTheme.textStyles.footnote1,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            if (row.hasPrice) cnyAmountText(BigDecimal.valueOf(row.cnyAmount)) else "未定价",
                            style = MiuixTheme.textStyles.footnote1.copy(fontFeatureSettings = "tnum"),
                            fontWeight = FontWeight.SemiBold,
                            color = if (row.hasPrice) colors.onSurface else colors.onSurfaceVariantSummary,
                        )
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(
                            "${row.providerName} · ${compactMetric(row.totalTokens)} Token",
                            style = MiuixTheme.textStyles.footnote2.copy(fontFeatureSettings = "tnum"),
                            color = colors.onSurfaceVariantSummary,
                        )
                        if (totalCny > 0.0 && row.hasPrice) {
                            Text(
                                "%.1f%%".format(share * 100f),
                                style = MiuixTheme.textStyles.footnote2.copy(fontFeatureSettings = "tnum"),
                                color = colors.onSurfaceVariantSummary,
                            )
                        }
                    }
                    if (totalCny > 0.0 && share > 0f) {
                        Box(Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(3.dp)).background(colors.surfaceContainerHigh)) {
                            Box(Modifier.fillMaxWidth(share.coerceAtLeast(0.03f)).height(4.dp).clip(RoundedCornerShape(3.dp)).background(accent))
                        }
                    }
                }
            }
        }
    }
}
