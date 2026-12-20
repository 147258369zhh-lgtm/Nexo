package io.github.mangi.nexo.ui.screens.tasks

import io.github.zhh_lgtm.nexo.ui.foundation.NexoSingleLineText
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.nexo.fork.tasks.DigestDeliveryChannel
import io.github.mangi.nexo.fork.tasks.ProactiveGovernanceSettings
import io.github.mangi.nexo.ui.app.LocalAppearanceSettings
import io.github.mangi.nexo.ui.components.MiuixDialogActions
import io.github.mangi.nexo.ui.components.NexoChoiceChip
import io.github.mangi.nexo.ui.components.NexoCompactAction
import io.github.mangi.nexo.ui.components.NexoHapticEvent
import io.github.mangi.nexo.ui.components.NexoStatusPill
import io.github.mangi.nexo.ui.components.NexoStatusTone
import io.github.mangi.nexo.ui.components.NexoTextField
import io.github.mangi.nexo.ui.components.NexoWindowDialog
import io.github.mangi.nexo.ui.components.nexoControlSurface
import io.github.mangi.nexo.ui.components.nexoPressScale
import io.github.mangi.nexo.ui.components.performNexoHaptic
import java.util.Locale
import kotlin.math.abs
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

private val MorningDigestQuickPresets = listOf(7 to 0, 7 to 30, 8 to 0, 8 to 30, 9 to 0)
private val EveningDigestQuickPresets = listOf(20 to 30, 21 to 0, 21 to 30, 22 to 0, 22 to 30)

internal val DigestSuggestedTopics = listOf(
    "最新 AI 行业与模型动态",
    "黄金 / 关注资产价格走势",
    "关注开源项目更新",
)

private fun digestTimePeriodLabel(hour: Int): String = when (hour) {
    in 5..7 -> "清晨"
    in 8..11 -> "上午"
    in 12..13 -> "午间"
    in 14..17 -> "下午"
    in 18..21 -> "晚间"
    else -> "深夜"
}

/** Compact 24-hour dual-column time wheel picker dialog matching Automation Center's wheel style. */
@Composable
internal fun CompactDigestTimeWheelDialog(
    title: String,
    initialMinuteOfDay: Int,
    isMorning: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (Int) -> Unit,
) {
    val normalized = ((initialMinuteOfDay % 1440) + 1440) % 1440
    var hour by remember(initialMinuteOfDay) { mutableIntStateOf(normalized / 60) }
    var minute by remember(initialMinuteOfDay) { mutableIntStateOf(normalized % 60) }

    val colors = MiuixTheme.colorScheme
    val accent = colors.primary
    val appearance = LocalAppearanceSettings.current
    val view = LocalView.current
    val cornerScale = appearance.buttonCornerScale.coerceIn(0.4f, 1.6f)
    val presets = if (isMorning) MorningDigestQuickPresets else EveningDigestQuickPresets

    NexoWindowDialog(show = true, title = title, onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Icon(NexoIcons.Schedule, contentDescription = null, tint = accent, modifier = Modifier.size(16.dp))
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape((7f * cornerScale).dp))
                            .background(accent.copy(alpha = 0.14f))
                            .padding(horizontal = 7.dp, vertical = 2.dp),
                    ) {
                        Text(digestTimePeriodLabel(hour), style = MiuixTheme.textStyles.footnote2.copy(fontWeight = FontWeight.SemiBold), color = accent)
                    }
                }
                Text(
                    text = String.format(Locale.US, "%02d : %02d", hour, minute),
                    style = MiuixTheme.textStyles.title3.copy(fontWeight = FontWeight.Bold, fontSize = 19.sp),
                    color = accent,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                presets.forEach { (presetH, presetM) ->
                    val selected = hour == presetH && minute == presetM
                    val interaction = remember { MutableInteractionSource() }
                    val pressed by interaction.collectIsPressedAsState()
                    val label = String.format(Locale.US, "%02d:%02d", presetH, presetM)
                    Box(
                        modifier = Modifier
                            .nexoPressScale(interaction, enabled = true, pressedScale = 0.94f, label = "digest-preset-$label")
                            .nexoControlSurface(cornerRadius = (9f * cornerScale).dp, accent = accent, elevated = false, selected = selected, pressed = pressed, shadowElevation = 0.dp)
                            .clickable(interactionSource = interaction, indication = null) {
                                performNexoHaptic(view, appearance, NexoHapticEvent.SLIDER_STEP)
                                hour = presetH
                                minute = presetM
                            }
                            .padding(horizontal = 9.dp, vertical = 5.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        NexoSingleLineText(
                            text = label,
                            style = MiuixTheme.textStyles.footnote2.copy(fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium),
                            color = if (selected) accent else colors.onSurfaceVariantSummary,
                        )
                    }
                }
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(108.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(colors.onSurface.copy(alpha = 0.035f)),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp)
                        .height(34.dp)
                        .nexoControlSurface(cornerRadius = (10f * cornerScale).dp, accent = accent, elevated = false, selected = true, shadowElevation = 0.dp),
                )
                Row(modifier = Modifier.fillMaxSize().padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                    CompactDrumWheelColumn(
                        count = 24,
                        selectedValue = hour,
                        unitLabel = "时",
                        onValueSelected = { h ->
                            if (h != hour) {
                                performNexoHaptic(view, appearance, NexoHapticEvent.SLIDER_STEP)
                                hour = h
                            }
                        },
                        modifier = Modifier.weight(1f),
                    )
                    Text(":", style = MiuixTheme.textStyles.title4.copy(fontWeight = FontWeight.Bold), color = accent, modifier = Modifier.padding(horizontal = 4.dp))
                    CompactDrumWheelColumn(
                        count = 60,
                        selectedValue = minute,
                        unitLabel = "分",
                        onValueSelected = { m ->
                            if (m != minute) {
                                performNexoHaptic(view, appearance, NexoHapticEvent.SLIDER_STEP)
                                minute = m
                            }
                        },
                        modifier = Modifier.weight(1f),
                    )
                }
            }

            MiuixDialogActions(confirmText = "确定", cancelText = "取消", onCancel = onDismiss, onConfirm = { onConfirm(hour * 60 + minute) })
        }
    }
}

@Composable
private fun CompactDrumWheelColumn(
    count: Int,
    selectedValue: Int,
    unitLabel: String,
    onValueSelected: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MiuixTheme.colorScheme
    val accent = colors.primary
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = selectedValue.coerceIn(0, count - 1))

    LaunchedEffect(selectedValue) {
        if (!listState.isScrollInProgress && listState.firstVisibleItemIndex != selectedValue) {
            listState.animateScrollToItem(selectedValue.coerceIn(0, count - 1))
        }
    }

    LaunchedEffect(listState) {
        snapshotFlow { Triple(listState.isScrollInProgress, listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset) }
            .distinctUntilChanged()
            .filter { !it.first }
            .collect { (_, index, offset) ->
                val targetIndex = (if (offset > 18) index + 1 else index).coerceIn(0, count - 1)
                if (offset != 0 && listState.firstVisibleItemIndex != targetIndex) listState.animateScrollToItem(targetIndex)
                if (targetIndex != selectedValue) onValueSelected(targetIndex)
            }
    }

    val centerIndex by remember {
        derivedStateOf {
            (if (listState.firstVisibleItemScrollOffset > 18) listState.firstVisibleItemIndex + 1 else listState.firstVisibleItemIndex).coerceIn(0, count - 1)
        }
    }

    LazyColumn(
        state = listState,
        modifier = modifier.fillMaxHeight(),
        contentPadding = PaddingValues(vertical = 36.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        items(count, key = { it }) { value ->
            val distance = abs(value - centerIndex)
            val isCenter = distance == 0
            val scale = when (distance) { 0 -> 1.05f; 1 -> 0.86f; else -> 0.72f }
            val alpha = when (distance) { 0 -> 1f; 1 -> 0.50f; else -> 0.22f }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(36.dp)
                    .graphicsLayer { scaleX = scale; scaleY = scale; this.alpha = alpha }
                    .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {
                        onValueSelected(value)
                        scope.launch { listState.animateScrollToItem(value) }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = String.format(Locale.US, "%02d", value),
                        style = MiuixTheme.textStyles.body1.copy(fontSize = if (isCenter) 16.sp else 14.sp, fontWeight = if (isCenter) FontWeight.Bold else FontWeight.Medium),
                        color = if (isCenter) accent else colors.onSurface,
                    )
                    Text(
                        text = unitLabel,
                        style = MiuixTheme.textStyles.footnote2.copy(fontSize = 10.sp, fontWeight = if (isCenter) FontWeight.SemiBold else FontWeight.Normal),
                        color = if (isCenter) accent.copy(alpha = 0.85f) else colors.onSurfaceVariantSummary,
                    )
                }
            }
        }
    }
}

/** Delivery channel selector dialog for Morning & Evening Digest. */
@Composable
internal fun DigestDeliveryChannelDialog(
    selected: DigestDeliveryChannel,
    onDismiss: () -> Unit,
    onSelect: (DigestDeliveryChannel) -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val accent = colors.primary
    val cornerScale = LocalAppearanceSettings.current.buttonCornerScale.coerceIn(0.4f, 1.6f)

    NexoWindowDialog(show = true, title = "晨晚报推送方式", onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(DigestDeliveryChannel.NOTIFICATION_ONLY, DigestDeliveryChannel.CARD_ONLY).forEach { channel ->
                val isSelected = channel == if (selected.sendsNotification) DigestDeliveryChannel.NOTIFICATION_ONLY else DigestDeliveryChannel.CARD_ONLY
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .nexoControlSurface(cornerRadius = (12f * cornerScale).dp, accent = accent, elevated = false, selected = isSelected, shadowElevation = 0.dp)
                        .clickable { onSelect(channel) }
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                text = channel.label,
                                style = MiuixTheme.textStyles.body2.copy(fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium),
                                color = if (isSelected) accent else colors.onSurface,
                            )
                            if (channel == DigestDeliveryChannel.NOTIFICATION_ONLY) {
                                NexoStatusPill(text = "默认", tone = NexoStatusTone.Positive)
                            }
                        }
                        Text(channel.summary, style = MiuixTheme.textStyles.footnote2, color = colors.onSurfaceVariantSummary, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                    if (isSelected) Icon(NexoIcons.Check, contentDescription = null, tint = accent, modifier = Modifier.size(18.dp))
                }
            }
            MiuixDialogActions(confirmText = "完成", cancelText = "取消", onCancel = onDismiss, onConfirm = onDismiss)
        }
    }
}

/** Custom subscribed topics editor dialog for Morning & Evening Digest. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DigestCustomTopicsDialog(
    topics: List<String>,
    onAddTopic: (String) -> Unit,
    onRemoveTopic: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val accent = colors.primary
    var draft by remember { mutableStateOf("") }
    val atCapacity = topics.size >= ProactiveGovernanceSettings.MAX_CUSTOM_DIGEST_TOPICS

    NexoWindowDialog(show = true, title = "自定义关注主题", onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                text = "晨晚报生成时会自动检索你订阅的主题动态（离线时优雅降级，不阻塞本地简报）。已订阅 ${topics.size}/${ProactiveGovernanceSettings.MAX_CUSTOM_DIGEST_TOPICS}",
                style = MiuixTheme.textStyles.footnote1,
                color = colors.onSurfaceVariantSummary,
            )

            if (topics.isNotEmpty()) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    topics.forEach { topic ->
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .background(accent.copy(alpha = 0.12f))
                                .clickable { onRemoveTopic(topic) }
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            NexoSingleLineText(topic, style = MiuixTheme.textStyles.footnote1.copy(fontWeight = FontWeight.Medium), color = accent)
                            Icon(NexoIcons.Close, contentDescription = "移除主题", tint = accent, modifier = Modifier.size(14.dp))
                        }
                    }
                }
            }

            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                NexoTextField(
                    value = draft,
                    onValueChange = { draft = it.take(ProactiveGovernanceSettings.MAX_CUSTOM_DIGEST_TOPIC_CHARS) },
                    label = "输入任意关注主题，如 AI 新闻、汇率…",
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                NexoCompactAction(
                    text = "添加",
                    icon = NexoIcons.Add,
                    selected = draft.isNotBlank() && !atCapacity,
                    enabled = draft.isNotBlank() && !atCapacity,
                    onClick = {
                        val clean = ProactiveGovernanceSettings.sanitizeCustomTopic(draft)
                        if (clean.isNotEmpty()) {
                            onAddTopic(clean)
                            draft = ""
                        }
                    },
                )
            }

            Text("推荐订阅（点击快速添加）", style = MiuixTheme.textStyles.footnote2.copy(fontWeight = FontWeight.Medium), color = colors.onSurfaceVariantSummary)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                DigestSuggestedTopics.forEach { suggestion ->
                    val alreadyAdded = topics.any { it.equals(suggestion, ignoreCase = true) }
                    NexoChoiceChip(
                        text = if (alreadyAdded) "✓ $suggestion" else "+ $suggestion",
                        selected = alreadyAdded,
                        onClick = { if (alreadyAdded) onRemoveTopic(suggestion) else if (!atCapacity) onAddTopic(suggestion) },
                    )
                }
            }

            MiuixDialogActions(confirmText = "完成", cancelText = "关闭", onCancel = onDismiss, onConfirm = onDismiss)
        }
    }
}
