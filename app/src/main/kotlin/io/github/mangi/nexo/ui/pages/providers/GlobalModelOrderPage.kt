package io.github.mangi.nexo.ui.pages.providers

import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.ModelCandidateBinding
import io.github.mangi.nexo.data.model.ModelCandidateSettings
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.model.isChatModel
import io.github.mangi.nexo.data.model.isMagpieModelCompatible
import io.github.mangi.nexo.ui.app.LocalNexoThemeTokens
import io.github.mangi.nexo.ui.components.MiuixScaffoldPage
import io.github.mangi.nexo.ui.components.ModelBrandMark
import io.github.mangi.nexo.ui.components.NexoCompactAction
import io.github.mangi.nexo.ui.components.StatusError
import io.github.zhh_lgtm.nexo.metrics.AgentCandidateReliability
import io.github.zhh_lgtm.nexo.metrics.AgentCandidateReliabilityStats
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import kotlin.math.roundToInt
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.squircle.squircleSurface
import top.yukonga.miuix.kmp.theme.MiuixTheme
import io.github.mangi.nexo.ui.components.NexoSettingsCard as Card
import io.github.mangi.nexo.ui.components.NexoSettingsSmallTitle as SmallTitle

internal data class CandidateModelRowUi(
    val binding: ModelCandidateBinding,
    val provider: ProviderSetting?,
    val model: Model?,
    val details: String,
    val stats: AgentCandidateReliabilityStats? = null,
) {
    val isStale: Boolean get() = provider == null || model == null
}

internal fun resolveUsableFallbackProviders(
    providers: List<ProviderSetting>,
    credentialReady: Map<String, Boolean>,
): List<FallbackProviderChoice> = providers
    .filter { provider ->
        provider.isEnabled && credentialReady[provider.id] == true
    }
    .mapNotNull { provider ->
        provider.models
            .filter { it.isEnabled && provider.isMagpieModelCompatible(it) }
            .sortedBy(Model::sortOrder)
            .takeIf(List<Model>::isNotEmpty)
            ?.let { FallbackProviderChoice(provider, it) }
    }

internal fun resolveCandidatePickerProviders(
    usableProviders: List<FallbackProviderChoice>,
    existingCandidates: List<ModelCandidateBinding>,
): List<FallbackProviderChoice> = usableProviders.mapNotNull { choice ->
    val selectedModelIds = existingCandidates
        .filter { it.providerId == choice.provider.id }
        .mapTo(mutableSetOf()) { it.modelId }
    choice.models
        .filter { it.isChatModel() && it.id !in selectedModelIds }
        .takeIf(List<Model>::isNotEmpty)
        ?.let { FallbackProviderChoice(choice.provider, it) }
}

@Composable
internal fun GlobalModelOrderPage(
    candidateSettings: ModelCandidateSettings,
    providers: List<ProviderSetting>,
    candidateRows: List<CandidateModelRowUi>,
    canAdd: Boolean,
    remainingAddableCount: Int = 0,
    savingOrder: Boolean,
    onAddClick: () -> Unit,
    onSaveOrder: (List<ModelCandidateBinding>) -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current.applicationContext
    val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
    val staleCount = remember(candidateRows) { candidateRows.count(CandidateModelRowUi::isStale) }

    MiuixScaffoldPage(title = "模型备用池", onBack = onBack) {
        item(key = "order_header") {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = pageHorizontal)
                    .padding(top = 8.dp, bottom = 6.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                val hintLine = buildString {
                    append("首位为主力首选；会话子智能体、会议室新建子智能体与故障切换均优先从此备用池选模")
                    if (candidateRows.size >= ModelCandidateSettings.MAX_CANDIDATES) {
                        append("（已达上限 ${ModelCandidateSettings.MAX_CANDIDATES} 个）")
                    } else if (remainingAddableCount > 0) {
                        append("（还可添加 $remainingAddableCount 个可用模型）")
                    }
                }
                Text(
                    text = hintLine,
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    NexoCompactAction(
                        text = if (remainingAddableCount > 0 && canAdd) "添加模型 ($remainingAddableCount)" else "添加模型",
                        icon = Icons.Rounded.Add,
                        enabled = !savingOrder,
                        onClick = onAddClick,
                        modifier = Modifier.weight(1f),
                    )
                    if (staleCount > 0) {
                        DestructiveCompactAction(
                            text = "清理失效项 ($staleCount)",
                            icon = Icons.Rounded.DeleteOutline,
                            enabled = !savingOrder,
                            onClick = {
                                val cleaned = pruneUnavailableAndStaleCandidates(
                                    candidates = candidateSettings.candidates,
                                    providers = providers,
                                )
                                onSaveOrder(cleaned)
                                Toast.makeText(context, "已清理 $staleCount 个失效项", Toast.LENGTH_SHORT).show()
                            },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }

        item(key = "order_title") {
            SmallTitle(text = "模型备用池（${candidateRows.size}/${ModelCandidateSettings.MAX_CANDIDATES}）")
        }

        item(key = "order_card") {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = pageHorizontal)
                    .padding(bottom = 16.dp),
            ) {
                if (candidateRows.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 28.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "暂无排序模型",
                            style = MiuixTheme.textStyles.body2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                } else {
                    candidateRows.forEachIndexed { index, row ->
                        if (index > 0) {
                            NexoHairlineDivider(startInset = 62.dp, endInset = 16.dp)
                        }
                        fun move(offset: Int) {
                            val updated = candidateSettings.candidates.toMutableList()
                            val targetIndex = index + offset
                            if (index in updated.indices && targetIndex in updated.indices) {
                                updated.add(targetIndex, updated.removeAt(index))
                                onSaveOrder(updated)
                            }
                        }
                        val canRemove = !savingOrder && (candidateRows.size > 1 || row.isStale)
                        CandidateModelRow(
                            row = row,
                            position = index + 1,
                            onMoveUp = if (index > 0 && !savingOrder) ({ move(-1) }) else null,
                            onMoveDown = if (index < candidateRows.lastIndex && !savingOrder) ({ move(1) }) else null,
                            onRemove = if (canRemove) {
                                { onSaveOrder(candidateSettings.candidates.filterNot { it == row.binding }) }
                            } else null,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CandidateModelRow(
    row: CandidateModelRowUi,
    position: Int,
    onMoveUp: (() -> Unit)?,
    onMoveDown: (() -> Unit)?,
    onRemove: (() -> Unit)?,
) {
    val reliability = row.stats?.reliabilitySummary()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 62.dp)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            modifier = Modifier
                .size(34.dp)
                .squircleSurface(MiuixTheme.colorScheme.secondaryContainer, 10.dp),
            contentAlignment = Alignment.Center,
        ) {
            ModelBrandMark(
                modelId = row.model?.id ?: row.binding.modelId,
                sourceType = row.provider?.sourceType,
                size = 20.dp,
            )
        }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = "$position. ${row.model?.displayName ?: row.binding.modelId}",
                style = MiuixTheme.textStyles.body1.copy(fontSize = 15.sp, lineHeight = 20.sp),
                fontWeight = FontWeight.SemiBold,
                color = if (row.isStale) StatusError else MiuixTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val secondaryLine = if (row.isStale) {
                "模型已移除 · 可清理"
            } else {
                val showUpstream = row.provider?.let {
                    it.id == io.github.mangi.nexo.data.model.EmbeddedMagpieConnection.GATEWAY_PROVIDER_ID ||
                        !row.model?.upstreamProviderName.isNullOrBlank()
                } == true
                val upstreamLabel = if (showUpstream) row.model?.upstreamDisplayLabel() else null
                listOfNotNull(
                    row.provider?.name?.takeIf(String::isNotBlank),
                    upstreamLabel,
                    row.details.takeIf(String::isNotBlank),
                ).joinToString(" · ")
            }
            if (secondaryLine.isNotBlank()) {
                Text(
                    text = secondaryLine,
                    style = MiuixTheme.textStyles.footnote2,
                    color = if (row.isStale) StatusError.copy(alpha = 0.85f)
                    else MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (!reliability.isNullOrBlank()) {
                Text(
                    text = reliability,
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            ModelOrderIcon(Icons.Rounded.ArrowUpward, "向前移动", onMoveUp)
            ModelOrderIcon(Icons.Rounded.ArrowDownward, "向后移动", onMoveDown)
            ModelOrderIcon(
                icon = Icons.Rounded.DeleteOutline,
                description = "从模型顺序移除",
                click = onRemove,
                destructive = row.isStale,
            )
        }
    }
}

@Composable
private fun ModelOrderIcon(
    icon: ImageVector,
    description: String,
    click: (() -> Unit)?,
    destructive: Boolean = false,
) {
    val baseTint = if (destructive) MiuixTheme.colorScheme.error else MiuixTheme.colorScheme.onSurfaceVariantSummary
    Icon(
        imageVector = icon,
        contentDescription = description,
        modifier = Modifier
            .size(32.dp)
            .clickable(enabled = click != null) { click?.invoke() }
            .padding(6.dp),
        tint = baseTint.copy(alpha = if (click != null) 1f else 0.30f),
    )
}

internal fun candidateContextWindowInputError(value: String): String? {
    val normalized = value.trim()
    if (normalized.isEmpty()) return null
    val parsed = normalized.toIntOrNull()
    return if (parsed != null && parsed in 1..ModelCandidateBinding.MAX_CONTEXT_WINDOW) {
        null
    } else {
        "最低上下文窗口必须是 1 到 10,000,000 之间的整数"
    }
}

internal fun AgentCandidateReliabilityStats.reliabilitySummary(): String? {
    if (sampleCount == 0) return null
    val details = buildList {
        add("30 天 $sampleCount 次")
        successRate?.let { add("成功率 ${(it * 100).roundToInt()}%") }
        medianTotalMs?.let { add("中位 ${it.latencyLabel()}") }
        priceCoverage?.let { coverage ->
            val priced = "价格覆盖 ${(coverage * 100).roundToInt()}%"
            if (costs.isEmpty()) add(priced) else add(
                "$priced · " + costs.joinToString(" + ") { cost ->
                    "${cost.amount.stripTrailingZeros().toPlainString()} ${cost.currency}"
                },
            )
        }
    }
    val prefix = if (dataSufficient) ""
    else "样本不足（$sampleCount/${AgentCandidateReliability.MINIMUM_SAMPLES}）· "
    return prefix + details.joinToString(" · ")
}

private fun Long.latencyLabel(): String =
    if (this < 1_000) "${this}ms" else "${(this / 100.0).roundToInt() / 10.0}s"
