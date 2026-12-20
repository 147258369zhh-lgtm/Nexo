package io.github.zhh_lgtm.nexo.ui.chat

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** Only enabled, addressable model choices are passed to the dialog. */
data class ChatCompactionModel(val id: String, val displayName: String)
data class ChatCompactionProvider(val id: String, val name: String, val models: List<ChatCompactionModel>)
data class ChatCompactionBinding(val modelId: String, val providerId: String?)

/** Reuses the host's shared adaptive surfaces and root back/overlay integration. */
interface ChatContextBudgetChrome {
    @Composable fun TrackActiveOverlay()
    @Composable fun HandleBack(enabled: Boolean, onBack: () -> Unit)
    @Composable fun PopupSurface(modifier: Modifier, cornerRadius: Dp, contentPadding: PaddingValues, content: @Composable ColumnScope.() -> Unit)
    @Composable fun ControlSurface(modifier: Modifier, cornerRadius: Dp, accent: Color?, selected: Boolean): Modifier
    @Composable fun Field(value: String, onValueChange: (String) -> Unit, label: String, singleLine: Boolean, modifier: Modifier)
    @Composable fun Action(text: String, enabled: Boolean, minHeight: Dp, cornerRadius: Dp, modifier: Modifier,
        primary: Boolean = false, onClick: () -> Unit)
}

@Composable
private fun Modifier.withContextBudgetSurface(
    chrome: ChatContextBudgetChrome,
    cornerRadius: Dp,
    accent: Color? = null,
    selected: Boolean = false,
): Modifier = chrome.ControlSurface(this, cornerRadius, accent, selected)

/** Edits one conversation's budget and optional multi-segment compaction ranges. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ChatContextBudgetDialog(
    conversationId: String,
    historySize: Int,
    providers: List<ChatCompactionProvider>,
    loadWindow: suspend () -> Int?,
    loadBinding: suspend () -> ChatCompactionBinding?,
    save: suspend (Int?, ChatCompactionBinding?) -> Unit,
    showNotice: (message: String, long: Boolean) -> Unit,
    onCompactSelection: (IntRange?) -> Unit,
    onDismiss: () -> Unit,
    dialogDimAmount: Float,
    renderInRootScaffold: Boolean,
    chrome: ChatContextBudgetChrome,
    onCompactSelections: ((List<IntRange>) -> Unit)? = null,
) {
    val scope = rememberCoroutineScope()
    var selected by rememberSaveable(conversationId) { mutableStateOf<Int?>(null) }
    var customText by rememberSaveable(conversationId) { mutableStateOf("") }
    var loaded by remember(conversationId) { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var segments by remember(conversationId, historySize) { mutableStateOf(emptyList<IntRange>()) }
    var activeSegmentIndex by remember(conversationId) { mutableIntStateOf(0) }
    var compactionBinding by remember(conversationId) { mutableStateOf<ChatCompactionBinding?>(null) }
    var choosingCompaction by rememberSaveable(conversationId) { mutableStateOf(false) }
    var chooserProviderId by rememberSaveable(conversationId) { mutableStateOf<String?>(null) }
    val selectedCompaction = remember(providers, compactionBinding) {
        compactionBinding?.let { binding ->
            providers.firstNotNullOfOrNull { provider ->
                if (binding.providerId != null && provider.id != binding.providerId) return@firstNotNullOfOrNull null
                provider.models.firstOrNull { it.id == binding.modelId }
                    ?.let { model -> provider to model }
            }
        }
    }
    val compactionLabel = when {
        compactionBinding == null -> "跟随全局"
        selectedCompaction == null -> "覆盖不可用，正在跟随全局"
        else -> "${selectedCompaction.second.displayName} · ${selectedCompaction.first.name}"
    }
    val presets = listOf<Int?>(null, 128_000, 256_000, 512_000, 1_000_000)
    val colors = MiuixTheme.colorScheme
    val accent = colors.primary
    LaunchedEffect(conversationId) {
        selected = loadWindow()
        compactionBinding = loadBinding()
        customText = selected?.toString().orEmpty()
        loaded = true
    }

    val visibleState = remember { mutableStateOf(true) }
    chrome.TrackActiveOverlay()
    top.yukonga.miuix.kmp.utils.MiuixPopupUtils.Companion.DialogLayout(
        visible = visibleState,
        enableWindowDim = false,
        renderInRootScaffold = renderInRootScaffold,
    ) {
        chrome.HandleBack(enabled = !saving) {
            onDismiss()
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = (dialogDimAmount * 0.55f).coerceIn(0.06f, 0.45f)))
                .clickable(
                    interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() },
                    indication = null,
                    onClick = { if (!saving) onDismiss() },
                )
                .padding(horizontal = 16.dp, vertical = 84.dp),
            contentAlignment = androidx.compose.ui.BiasAlignment(horizontalBias = 0.82f, verticalBias = 0.82f),
        ) {
            chrome.PopupSurface(
                modifier = Modifier
                    .width(286.dp)
                    .heightIn(max = 500.dp)
                    .clickable(
                        interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() },
                        indication = null,
                        onClick = {},
                    ),
                cornerRadius = 20.dp,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 12.dp),
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f, fill = false)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "上下文预算设置",
                                style = MiuixTheme.textStyles.body2.copy(fontWeight = FontWeight.SemiBold),
                                color = colors.onSurface,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = selected?.let { if (it >= 1_000_000) "${it / 1_000_000}M" else "${it / 1_000}K" } ?: "默认",
                                style = MiuixTheme.textStyles.footnote2.copy(fontWeight = FontWeight.SemiBold),
                                color = accent,
                            )
                        }

                        if (!loaded) {
                            Text(
                                text = "正在读取…",
                                style = MiuixTheme.textStyles.footnote2,
                                color = colors.onSurfaceVariantSummary,
                            )
                        } else {
                            // 1. 紧凑条状预设档位
                            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                val defaultSelected = selected == null && customText.isBlank()
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .withContextBudgetSurface(
                                            chrome,
                                            cornerRadius = 12.dp,
                                            accent = accent,
                                            selected = defaultSelected,
                                        )
                                        .clickable {
                                            selected = null
                                            customText = ""
                                        }
                                        .padding(horizontal = 10.dp, vertical = 7.dp),
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            text = "跟随模型默认上限",
                                            style = MiuixTheme.textStyles.footnote1.copy(fontWeight = FontWeight.Medium),
                                            color = if (defaultSelected) accent else colors.onSurface,
                                            modifier = Modifier.weight(1f),
                                        )
                                        if (defaultSelected) {
                                            Icon(
                                                imageVector = NexoIcons.Check,
                                                contentDescription = "已选",
                                                modifier = Modifier.size(14.dp),
                                                tint = accent,
                                            )
                                        }
                                    }
                                }

                                val numericPresets = presets.filterNotNull()
                                for (rowPresets in numericPresets.chunked(2)) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        for (value in rowPresets) {
                                            val isPresetSelected = selected == value
                                            val label = if (value >= 1_000_000) "${value / 1_000_000}M" else "${value / 1_000}K"
                                            Box(
                                                modifier = Modifier
                                                    .weight(1f)
                                                    .withContextBudgetSurface(
                                                        chrome,
                                                        cornerRadius = 11.dp,
                                                        accent = accent,
                                                        selected = isPresetSelected,
                                                    )
                                                    .clickable {
                                                        selected = value
                                                        customText = value.toString()
                                                    }
                                                    .padding(horizontal = 8.dp, vertical = 7.dp),
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                Row(
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                                ) {
                                                    Text(
                                                        text = label,
                                                        style = MiuixTheme.textStyles.footnote1.copy(
                                                            fontWeight = if (isPresetSelected) FontWeight.SemiBold else FontWeight.Medium,
                                                        ),
                                                        color = if (isPresetSelected) accent else colors.onSurface,
                                                    )
                                                    if (isPresetSelected) {
                                                        Icon(
                                                            imageVector = NexoIcons.Check,
                                                            contentDescription = null,
                                                            modifier = Modifier.size(12.dp),
                                                            tint = accent,
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }

                            // 2. 紧凑轻量化自定义 token 行（小巧单行内联输入，避免占满大框）
                            val isCustomActive = customText.isNotBlank() && selected !in presets
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(36.dp)
                                    .withContextBudgetSurface(
                                        chrome,
                                        cornerRadius = 11.dp,
                                        accent = accent,
                                        selected = isCustomActive,
                                    )
                                    .padding(horizontal = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = "自定义",
                                    style = MiuixTheme.textStyles.footnote1.copy(fontWeight = FontWeight.Medium),
                                    color = if (isCustomActive) accent else colors.onSurface,
                                )
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(RoundedCornerShape(7.dp))
                                        .background(colors.onSurface.copy(alpha = 0.05f))
                                        .padding(horizontal = 8.dp, vertical = 4.dp),
                                    contentAlignment = Alignment.CenterEnd,
                                ) {
                                    if (customText.isEmpty()) {
                                        Text(
                                            text = "留空默认",
                                            style = MiuixTheme.textStyles.footnote2,
                                            color = colors.onSurfaceVariantSummary.copy(alpha = 0.65f),
                                        )
                                    }
                                    BasicTextField(
                                        value = customText,
                                        onValueChange = { value ->
                                            customText = value.filter(Char::isDigit).take(8)
                                            selected = customText.toIntOrNull()
                                        },
                                        singleLine = true,
                                        textStyle = MiuixTheme.textStyles.footnote1.copy(
                                            color = colors.onSurface,
                                            textAlign = TextAlign.End,
                                            fontWeight = FontWeight.Medium,
                                        ),
                                        cursorBrush = SolidColor(accent),
                                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                }
                                Text(
                                    text = "tokens",
                                    style = MiuixTheme.textStyles.footnote2,
                                    color = colors.onSurfaceVariantSummary,
                                )
                            }

                            // 3. 本会话压缩模型选择器
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .withContextBudgetSurface(
                                        chrome,
                                        cornerRadius = 13.dp,
                                        accent = accent,
                                        selected = choosingCompaction || compactionBinding != null,
                                    )
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            choosingCompaction = !choosingCompaction
                                            if (!choosingCompaction) chooserProviderId = null
                                        },
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                                        Text(
                                            text = "本会话压缩模型",
                                            style = MiuixTheme.textStyles.footnote1.copy(fontWeight = FontWeight.SemiBold),
                                            color = colors.onSurface,
                                        )
                                        Text(
                                            text = compactionLabel,
                                            style = MiuixTheme.textStyles.footnote2,
                                            color = if (compactionBinding != null) accent else colors.onSurfaceVariantSummary,
                                            maxLines = 1,
                                        )
                                    }
                                    Text(
                                        text = if (choosingCompaction) "收起" else "切换",
                                        style = MiuixTheme.textStyles.footnote2.copy(fontWeight = FontWeight.SemiBold),
                                        color = accent,
                                    )
                                }

                                if (choosingCompaction) {
                                    Column(
                                        modifier = Modifier.fillMaxWidth().padding(top = 3.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .withContextBudgetSurface(chrome, cornerRadius = 10.dp, accent = accent, selected = compactionBinding == null)
                                                .clickable {
                                                    compactionBinding = null
                                                    chooserProviderId = null
                                                    choosingCompaction = false
                                                }
                                                .padding(horizontal = 9.dp, vertical = 6.dp),
                                        ) {
                                            Text(
                                                text = "跟随全局默认模型",
                                                style = MiuixTheme.textStyles.footnote1,
                                                color = if (compactionBinding == null) accent else colors.onSurface,
                                            )
                                        }
                                        val activeProvider = chooserProviderId?.let { id -> providers.firstOrNull { it.id == id } }
                                        if (activeProvider == null) {
                                            providers.forEach { provider ->
                                                Box(
                                                    modifier = Modifier
                                                        .fillMaxWidth()
                                                        .withContextBudgetSurface(chrome, cornerRadius = 10.dp)
                                                        .clickable { chooserProviderId = provider.id }
                                                        .padding(horizontal = 9.dp, vertical = 6.dp),
                                                ) {
                                                    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                                        Text(provider.name, style = MiuixTheme.textStyles.footnote1, color = colors.onSurface, modifier = Modifier.weight(1f), maxLines = 1)
                                                        Text("${provider.models.size}", style = MiuixTheme.textStyles.footnote2, color = colors.onSurfaceVariantSummary)
                                                    }
                                                }
                                            }
                                        } else {
                                            Box(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .clickable { chooserProviderId = null }
                                                    .padding(horizontal = 4.dp, vertical = 3.dp),
                                            ) {
                                                Text(
                                                    text = "← ${activeProvider.name}",
                                                    style = MiuixTheme.textStyles.footnote2.copy(fontWeight = FontWeight.SemiBold),
                                                    color = accent,
                                                )
                                            }
                                            activeProvider.models.forEach { model ->
                                                val isCurrentModel = compactionBinding?.modelId == model.id &&
                                                    compactionBinding?.providerId == activeProvider.id
                                                Box(
                                                    modifier = Modifier
                                                        .fillMaxWidth()
                                                        .withContextBudgetSurface(chrome, cornerRadius = 10.dp, accent = accent, selected = isCurrentModel)
                                                        .clickable {
                                                            compactionBinding = ChatCompactionBinding(model.id, activeProvider.id)
                                                            chooserProviderId = null
                                                            choosingCompaction = false
                                                        }
                                                        .padding(horizontal = 9.dp, vertical = 6.dp),
                                                ) {
                                                    Text(
                                                        text = model.displayName,
                                                        style = MiuixTheme.textStyles.footnote1,
                                                        color = if (isCurrentModel) accent else colors.onSurface,
                                                        maxLines = 1,
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }

                            // 4. 可拖动多段压缩时间轴（右侧 + 号按段增选）
                            CompactionMultiSegmentTimelineCard(
                                chrome = chrome,
                                historySize = historySize,
                                segments = segments,
                                activeSegmentIndex = activeSegmentIndex,
                                accent = accent,
                                onAddSegment = {
                                    allocateCompactionSegment(segments, historySize)?.let { added ->
                                        val next = buildList {
                                            addAll(segments)
                                            add(added)
                                        }.sortedBy { it.first }
                                        segments = next
                                        activeSegmentIndex = next.indexOf(added).coerceAtLeast(0)
                                    }
                                },
                                onSelectSegment = { idx -> activeSegmentIndex = idx },
                                onRemoveSegment = { idx ->
                                    val next = segments.filterIndexed { i, _ -> i != idx }
                                    segments = next
                                    activeSegmentIndex = activeSegmentIndex.coerceIn(0, (next.size - 1).coerceAtLeast(0))
                                },
                                onUpdateSegments = { updated, newActive ->
                                    segments = updated
                                    activeSegmentIndex = newActive
                                },
                            )
                        }
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 2.dp, bottom = 2.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        chrome.Action(
                            text = "取消",
                            onClick = { if (!saving) onDismiss() },
                            enabled = !saving,
                            minHeight = 34.dp,
                            cornerRadius = 12.dp,
                            modifier = Modifier.weight(1f),
                        )
                        chrome.Action(
                            text = if (saving) "保存…" else "保存",
                            enabled = loaded && !saving,
                            minHeight = 34.dp,
                            cornerRadius = 12.dp,
                            primary = true,
                            modifier = Modifier.weight(1f),
                            onClick = {
                                val requested = customText.toIntOrNull()
                                if (customText.isNotBlank() && (requested == null || requested !in 1_024..16_000_000)) {
                                    showNotice("上下文长度需在 1,024–16,000,000 tokens 之间", false)
                                    return@Action
                                }
                                saving = true
                                scope.launch {
                                    runCatching {
                                        save(selected, compactionBinding)
                                    }.onSuccess {
                                        if (segments.isEmpty()) {
                                            onCompactSelections?.invoke(emptyList()) ?: onCompactSelection(null)
                                        } else {
                                            val sorted = segments.sortedBy { it.first }
                                            onCompactSelections?.invoke(sorted) ?: onCompactSelection(sorted.firstOrNull())
                                        }
                                        onDismiss()
                                    }.onFailure { error ->
                                        showNotice("保存失败：${error.message ?: error.javaClass.simpleName}", true)
                                    }
                                    saving = false
                                }
                            },
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CompactionMultiSegmentTimelineCard(
    chrome: ChatContextBudgetChrome,
    historySize: Int,
    segments: List<IntRange>,
    activeSegmentIndex: Int,
    accent: Color,
    onAddSegment: () -> Unit,
    onSelectSegment: (Int) -> Unit,
    onRemoveSegment: (Int) -> Unit,
    onUpdateSegments: (List<IntRange>, Int) -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val haptic = LocalHapticFeedback.current
    val canAdd = historySize >= 2 && segments.size < 4 && allocateCompactionSegment(segments, historySize) != null
    val latestSegments by rememberUpdatedState(segments)
    val latestActive by rememberUpdatedState(activeSegmentIndex)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .withContextBudgetSurface(
                chrome = chrome,
                cornerRadius = 13.dp,
                accent = accent,
                selected = segments.isNotEmpty(),
            )
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(
                    text = "压缩历史时间轴",
                    style = MiuixTheme.textStyles.footnote1.copy(fontWeight = FontWeight.SemiBold),
                    color = colors.onSurface,
                )
                Text(
                    text = when {
                        historySize < 2 -> "当前历史消息不足，将自动处理"
                        segments.isEmpty() -> "自动模式 · 点右侧 + 添加精确压缩段"
                        else -> "已选 ${segments.size} 段 · 左右拖动端点微调"
                    },
                    style = MiuixTheme.textStyles.footnote2,
                    color = if (segments.isNotEmpty()) accent else colors.onSurfaceVariantSummary,
                    maxLines = 1,
                )
            }
            // 最右侧小 + 号按钮：每次点击新增一段压缩范围
            Box(
                modifier = Modifier
                    .size(26.dp)
                    .clip(CircleShape)
                    .background(if (canAdd) accent.copy(alpha = 0.14f) else colors.onSurface.copy(alpha = 0.06f))
                    .border(
                        width = 0.8.dp,
                        color = if (canAdd) accent.copy(alpha = 0.45f) else colors.onSurface.copy(alpha = 0.10f),
                        shape = CircleShape,
                    )
                    .clickable(enabled = canAdd, onClick = onAddSegment),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = NexoIcons.Add,
                    contentDescription = "新增压缩区间段",
                    modifier = Modifier.size(15.dp),
                    tint = if (canAdd) accent else colors.onSurfaceVariantSummary.copy(alpha = 0.4f),
                )
            }
        }

        if (historySize >= 2) {
            val maxIdx = (historySize - 1).coerceAtLeast(1)
            var draggingTarget by remember { mutableStateOf<Pair<Int, Boolean>?>(null) }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(34.dp)
                    .pointerInput(historySize) {
                        detectTapGestures { offset ->
                            val list = latestSegments
                            if (list.isEmpty()) {
                                onAddSegment()
                                return@detectTapGestures
                            }
                            val pad = 10.dp.toPx()
                            val usable = (size.width - pad * 2f).coerceAtLeast(1f)
                            val idx = (((offset.x - pad) / usable).coerceIn(0f, 1f) * maxIdx).roundToInt()
                            val hit = list.indexOfFirst { idx in it }
                            if (hit >= 0) onSelectSegment(hit)
                        }
                    }
                    .pointerInput(historySize) {
                        detectHorizontalDragGestures(
                            onDragStart = { startOffset ->
                                val list = latestSegments
                                if (list.isEmpty()) return@detectHorizontalDragGestures
                                val pad = 10.dp.toPx()
                                val usable = (size.width - pad * 2f).coerceAtLeast(1f)
                                val touchX = startOffset.x
                                var best: Pair<Int, Boolean>? = null
                                var bestDist = Float.MAX_VALUE
                                list.forEachIndexed { segIdx, range ->
                                    val sx = pad + (range.first.toFloat() / maxIdx) * usable
                                    val ex = pad + (range.last.toFloat() / maxIdx) * usable
                                    val dStart = abs(touchX - sx)
                                    val dEnd = abs(touchX - ex)
                                    val tieBonus = if (segIdx == latestActive) -4f else 0f
                                    if (dStart + tieBonus < bestDist) {
                                        bestDist = dStart + tieBonus
                                        best = segIdx to true
                                    }
                                    if (dEnd + tieBonus < bestDist) {
                                        bestDist = dEnd + tieBonus
                                        best = segIdx to false
                                    }
                                }
                                draggingTarget = best
                                best?.let { (segIdx, _) -> onSelectSegment(segIdx) }
                            },
                            onDragEnd = { draggingTarget = null },
                            onDragCancel = { draggingTarget = null },
                            onHorizontalDrag = { change, _ ->
                                val target = draggingTarget
                                val list = latestSegments
                                if (target != null && target.first in list.indices) {
                                    change.consume()
                                    val pad = 10.dp.toPx()
                                    val usable = (size.width - pad * 2f).coerceAtLeast(1f)
                                    val candIdx = (((change.position.x - pad) / usable).coerceIn(0f, 1f) * maxIdx).roundToInt()
                                    val updated = updateCompactionSegmentBound(
                                        segments = list,
                                        index = target.first,
                                        isStart = target.second,
                                        candidateIdx = candIdx,
                                        historySize = historySize,
                                    )
                                    if (updated != list) {
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        onUpdateSegments(updated, target.first)
                                    }
                                }
                            },
                        )
                    },
            ) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val pad = 10.dp.toPx()
                    val usable = (size.width - pad * 2f).coerceAtLeast(1f)
                    val trackY = size.height * 0.5f
                    val trackH = 6.dp.toPx()
                    // 底部完整时间轨道
                    drawRoundRect(
                        color = colors.onSurface.copy(alpha = 0.10f),
                        topLeft = Offset(pad, trackY - trackH / 2f),
                        size = Size(usable, trackH),
                        cornerRadius = CornerRadius(trackH / 2f, trackH / 2f),
                    )
                    // 刻度微点
                    val dotStep = (maxIdx / 12).coerceAtLeast(1)
                    var tick = 0
                    while (tick <= maxIdx) {
                        val tx = pad + (tick.toFloat() / maxIdx) * usable
                        drawCircle(
                            color = colors.onSurfaceVariantSummary.copy(alpha = 0.25f),
                            radius = 1.4.dp.toPx(),
                            center = Offset(tx, trackY),
                        )
                        tick += dotStep
                    }
                    // 已选段落区间与拖动手柄
                    segments.forEachIndexed { segIdx, range ->
                        val isActive = segIdx == activeSegmentIndex
                        val sx = pad + (range.first.toFloat() / maxIdx) * usable
                        val ex = pad + (range.last.toFloat() / maxIdx) * usable
                        val segColor = if (isActive) accent else accent.copy(alpha = 0.45f)
                        val barH = if (isActive) 9.dp.toPx() else 7.dp.toPx()
                        drawRoundRect(
                            color = segColor,
                            topLeft = Offset(sx, trackY - barH / 2f),
                            size = Size((ex - sx).coerceAtLeast(barH), barH),
                            cornerRadius = CornerRadius(barH / 2f, barH / 2f),
                        )
                        val knobRadius = if (isActive) 6.dp.toPx() else 4.2.dp.toPx()
                        for (kx in listOf(sx, ex)) {
                            drawCircle(color = colors.surface, radius = knobRadius, center = Offset(kx, trackY))
                            drawCircle(
                                color = segColor,
                                radius = knobRadius - 1.5.dp.toPx(),
                                center = Offset(kx, trackY),
                            )
                        }
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 2.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text("#0 起点", style = MiuixTheme.textStyles.footnote2.copy(fontSize = 10.sp), color = colors.onSurfaceVariantSummary)
                Text("最新 #${historySize - 1}", style = MiuixTheme.textStyles.footnote2.copy(fontSize = 10.sp), color = colors.onSurfaceVariantSummary)
            }

            if (segments.isNotEmpty()) {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    segments.forEachIndexed { idx, range ->
                        val selectedChip = idx == activeSegmentIndex
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(if (selectedChip) accent.copy(alpha = 0.14f) else colors.onSurface.copy(alpha = 0.06f))
                                .border(
                                    width = 0.7.dp,
                                    color = if (selectedChip) accent.copy(alpha = 0.5f) else Color.Transparent,
                                    shape = RoundedCornerShape(8.dp),
                                )
                                .clickable { onSelectSegment(idx) }
                                .padding(horizontal = 7.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = "段${idx + 1} · ${range.first}-${range.last}",
                                style = MiuixTheme.textStyles.footnote2.copy(
                                    fontSize = 11.sp,
                                    fontWeight = if (selectedChip) FontWeight.SemiBold else FontWeight.Normal,
                                ),
                                color = if (selectedChip) accent else colors.onSurface,
                            )
                            Icon(
                                imageVector = NexoIcons.Close,
                                contentDescription = "移除该段",
                                modifier = Modifier
                                    .size(12.dp)
                                    .clickable { onRemoveSegment(idx) },
                                tint = if (selectedChip) accent else colors.onSurfaceVariantSummary,
                            )
                        }
                    }
                }
            }
        }
    }
}

/** Allocates a fresh non-overlapping compaction segment (>=2 messages) from uncovered gaps. */
internal fun allocateCompactionSegment(existing: List<IntRange>, historySize: Int): IntRange? {
    if (historySize < 2) return null
    val occupied = BooleanArray(historySize)
    existing.forEach { range ->
        val start = range.first.coerceIn(0, historySize - 1)
        val end = range.last.coerceIn(start, historySize - 1)
        for (i in start..end) occupied[i] = true
    }
    var bestStart = -1
    var bestLen = 0
    var curStart = -1
    for (i in 0 until historySize) {
        if (!occupied[i]) {
            if (curStart < 0) curStart = i
            val len = i - curStart + 1
            if (len > bestLen) {
                bestLen = len
                bestStart = curStart
            }
        } else {
            curStart = -1
        }
    }
    if (bestStart < 0 || bestLen < 2) return null
    val desiredSpan = if (existing.isEmpty()) minOf(bestLen, maxOf(2, historySize / 2)) else minOf(bestLen, 6)
    val end = (bestStart + desiredSpan - 1).coerceIn(bestStart + 1, historySize - 1)
    return bestStart..end
}

/** Moves the start or end bound of segments[index] without overlapping adjacent segments. */
internal fun updateCompactionSegmentBound(
    segments: List<IntRange>,
    index: Int,
    isStart: Boolean,
    candidateIdx: Int,
    historySize: Int,
): List<IntRange> {
    if (index !in segments.indices || historySize < 2) return segments
    val current = segments[index]
    val minAllowed = segments.getOrNull(index - 1)?.last?.plus(1) ?: 0
    val maxAllowed = segments.getOrNull(index + 1)?.first?.minus(1) ?: (historySize - 1)
    val nextRange = if (isStart) {
        val clampedStart = candidateIdx.coerceIn(minAllowed, (current.last - 1).coerceAtLeast(minAllowed))
        clampedStart..current.last
    } else {
        val clampedEnd = candidateIdx.coerceIn((current.first + 1).coerceAtMost(maxAllowed), maxAllowed)
        current.first..clampedEnd
    }
    if (nextRange.last - nextRange.first < 1 || nextRange == current) return segments
    return segments.toMutableList().apply { this[index] = nextRange }
}

internal fun parseChatCompactionRange(raw: String, historySize: Int): IntRange? {
    val parts = raw.split('-', limit = 2)
    val start = parts.getOrNull(0)?.toIntOrNull() ?: return null
    val end = parts.getOrNull(1)?.toIntOrNull() ?: return null
    return if (start >= 0 && end >= start && end < historySize) start..end else null
}
