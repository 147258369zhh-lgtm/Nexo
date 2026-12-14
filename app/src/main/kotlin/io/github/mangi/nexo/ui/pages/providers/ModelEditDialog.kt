@file:android.annotation.SuppressLint("LocalContextGetResourceValueCall")

package io.github.mangi.nexo.ui.pages.providers

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.cloud.OnlineImageGeneration
import io.github.mangi.nexo.agent.model.ContextBudgetPolicy
import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.ModelReasoningCapabilities
import io.github.mangi.nexo.data.model.ModelToolMode
import io.github.mangi.nexo.data.model.ReasoningEffort
import io.github.mangi.nexo.data.model.catalogAcceptsChat
import io.github.mangi.nexo.data.model.isChatModel
import io.github.mangi.nexo.data.provider.GeminiModelCapabilities
import io.github.mangi.nexo.ui.app.LocalNexoThemeTokens
import io.github.mangi.nexo.ui.components.MiuixDialogActions
import io.github.mangi.nexo.ui.components.NexoChoiceChip
import io.github.mangi.nexo.ui.components.NexoSegmentedTabs
import io.github.mangi.nexo.ui.components.StatusError
import io.github.mangi.nexo.ui.model.formatCompactTokenCount
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import kotlin.math.roundToInt
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.scrollEndHaptic
import io.github.mangi.nexo.ui.components.NexoOverlayDialog as OverlayDialog
import io.github.mangi.nexo.ui.components.NexoTextField as TextField

private val editableReasoningEfforts = listOf(
    ReasoningEffort.OFF, ReasoningEffort.MINIMAL, ReasoningEffort.LOW,
    ReasoningEffort.MEDIUM, ReasoningEffort.HIGH, ReasoningEffort.XHIGH, ReasoningEffort.MAX,
)

/**
 * 常见上下文窗口档位。取十进制整数：标称 262,144、1,048,576 的模型按 256K、1M 填写只会略早压缩，
 * 不会越过真实上限。
 */
internal val contextWindowPresets = listOf(128_000, 200_000, 256_000, 512_000, 1_000_000, 2_000_000)
internal val localContextWindowPresets = listOf(8_192, 16_384, 32_768, 65_536, 131_072)

private val modelDialogBodyMaxHeight = 520.dp

internal fun Modifier.providerDialogScrollableBody(chromeHeight: Dp = 112.dp): Modifier = layout { measurable, constraints ->
    val fallbackMaxHeight = modelDialogBodyMaxHeight.roundToPx()
    val reservedHeight = chromeHeight.roundToPx()
    val maxHeight = if (constraints.hasBoundedHeight) {
        (constraints.maxHeight - reservedHeight).coerceAtLeast(1).coerceAtMost(fallbackMaxHeight)
    } else fallbackMaxHeight
    val placeable = measurable.measure(
        constraints.copy(minHeight = constraints.minHeight.coerceAtMost(maxHeight), maxHeight = maxHeight),
    )
    layout(placeable.width, placeable.height) { placeable.place(0, 0) }
}

internal fun contextWindowInputError(
    value: String,
    errorMessage: String = "Context window must be a positive integer",
): String? {
    val normalized = value.trim()
    return if (normalized.isEmpty() || normalized.toIntOrNull()?.let { it > 0 } == true) null else errorMessage
}

/**
 * Formats context window presets cleanly without decimals (e.g. `8192 -> "8K"`, `131072 -> "128K"`,
 * `1_000_000 -> "1M"`).
 */
internal fun formatContextPresetLabel(tokens: Int): String = when {
    tokens >= 1_000_000 -> {
        val millions = when {
            tokens % 1_000_000 == 0 -> tokens / 1_000_000
            tokens % 1_048_576 == 0 -> tokens / 1_048_576
            else -> (tokens / 1_000_000.0).roundToInt().coerceAtLeast(1)
        }
        "${millions}M"
    }
    tokens >= 1_000 -> {
        val thousands = when {
            tokens % 1_000 == 0 -> tokens / 1_000
            tokens % 1_024 == 0 -> tokens / 1_024
            else -> (tokens / 1_000.0).roundToInt().coerceAtLeast(1)
        }
        "${thousands}K"
    }
    else -> tokens.toString()
}

internal fun modelContextWindowSummary(model: Model): String {
    val override = model.contextWindowOverride?.takeIf { it > 0 }
    val upstream = model.upstreamContextWindow
    return when {
        override != null && upstream != null ->
            "全局生效 ${formatContextPresetLabel(override)} · 自动识别 ${formatCompactTokenCount(upstream)}"
        override != null ->
            "全局生效 ${formatContextPresetLabel(override)}"
        upstream != null ->
            "自动识别 ${formatCompactTokenCount(upstream)}"
        model.catalogAcceptsChat() ->
            "默认兜底 ${formatContextPresetLabel(ContextBudgetPolicy.UNKNOWN_WINDOW_FALLBACK_TOKENS)}"
        else -> "无自动对话预算"
    }
}

@Composable
internal fun ModelEditDialog(
    nativeGemini: Boolean,
    openAiImages: Boolean,
    localService: Boolean,
    model: Model,
    isNew: Boolean,
    isSaving: Boolean,
    error: String?,
    onDismiss: () -> Unit,
    onSubmit: (Model) -> Unit,
    onDelete: (() -> Unit)?,
) {
    val context = LocalContext.current
    var selectedTab by rememberSaveable(model.id, isNew) { mutableIntStateOf(0) }
    val configurationScrollState = rememberScrollState()
    val capabilitiesScrollState = rememberScrollState()
    var displayName by remember(model.id, isNew) { mutableStateOf(model.displayName) }
    var modelId by remember(model.id, isNew) { mutableStateOf(model.modelId) }
    var contextWindowOverrideText by remember(model.id, isNew) {
        mutableStateOf(model.contextWindowOverride?.toString().orEmpty())
    }
    var reasoningOverrideActive by remember(model.id, isNew) {
        mutableStateOf(
            model.reasoningOverride != null || model.reasoningCapabilitiesOverride != null,
        )
    }
    var reasoningEnabled by remember(model.id, isNew) {
        mutableStateOf(model.supportsReasoning)
    }
    var toolsSupported by remember(model.id, isNew) { mutableStateOf(model.toolCall) }
    var visionSupported by remember(model.id, isNew) { mutableStateOf(model.attachment) }
    var structuredOutputSupported by remember(model.id, isNew) { mutableStateOf(model.structuredOutput) }
    var imageOutput by remember(model.id, isNew) {
        mutableStateOf(model.outputModalities.any { it.equals(Model.IMAGE_MODALITY, ignoreCase = true) })
    }
    var imageEditing by remember(model.id, isNew) {
        mutableStateOf(OnlineImageGeneration.supportsOpenAiEdit(model))
    }
    var textOutput by remember(model.id, isNew) { mutableStateOf(model.isChatModel()) }
    var selectedReasoningEfforts by remember(model.id, isNew) {
        mutableStateOf(
            model.effectiveReasoningCapabilities
                ?.selectableEfforts
                ?.toSet()
                .orEmpty() + ReasoningEffort.DEFAULT,
        )
    }
    val contextError = contextWindowInputError(contextWindowOverrideText)
    val contextValue = contextWindowOverrideText.trim().toIntOrNull()
    val draftOutputModalities = if (!imageOutput && model.outputModalities.none { it.equals(Model.IMAGE_MODALITY, true) }) {
        model.outputModalities
    } else imageOutputModalities(model.outputModalities, imageOutput, textOutput)
    val draft = model.copy(
        modelId = modelId.trim(),
        contextWindowOverride = contextValue,
        outputModalities = draftOutputModalities,
        toolCall = toolsSupported,
        attachment = visionSupported,
        structuredOutput = structuredOutputSupported,
        tryUnknownCapabilities = model.tryUnknownCapabilities || isNew,
    )
    val geminiCapabilities = if (nativeGemini) GeminiModelCapabilities.requestReasoningCapabilities(modelId) else null
    val availableContextPresets = if (localService) localContextWindowPresets else contextWindowPresets

    fun resetAutomaticReasoning() {
        reasoningOverrideActive = false
        reasoningEnabled = model.reasoning == true
        selectedReasoningEfforts = model.reasoningCapabilities
            ?.selectableEfforts
            ?.toSet()
            .orEmpty() + ReasoningEffort.DEFAULT
    }

    fun updated(): Model = model.copy(
        displayName = displayName.trim(),
        modelId = modelId.trim(),
        contextWindowOverride = contextValue,
        reasoningOverride = reasoningEnabled.takeIf { reasoningOverrideActive && geminiCapabilities == null },
        reasoningCapabilitiesOverride = if (reasoningOverrideActive && reasoningEnabled && geminiCapabilities == null) {
            val canDisable = ReasoningEffort.OFF in selectedReasoningEfforts
            (model.effectiveReasoningCapabilities ?: ModelReasoningCapabilities()).copy(
                supportedEfforts = editableReasoningEfforts.filter { effort ->
                    effort != ReasoningEffort.OFF && effort in selectedReasoningEfforts
                },
                defaultEffort = model.effectiveReasoningCapabilities
                    ?.defaultEffort
                    ?.takeIf { it in selectedReasoningEfforts },
                defaultEnabled = true,
                mandatory = !canDisable,
                canDisable = canDisable,
            )
        } else {
            null
        },
        toolCall = toolsSupported,
        attachment = visionSupported,
        structuredOutput = structuredOutputSupported,
        supportsImageEditing = if (openAiImages) imageOutput && imageEditing else model.supportsImageEditing,
        outputModalities = draftOutputModalities,
    )

    OverlayDialog(
        show = true,
        title = null,
        onDismissRequest = { if (!isSaving) onDismiss() },
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = if (isNew) context.getString(R.string.page_add_model_532a64)
                    else context.getString(R.string.page_edit_model_29e31e),
                    style = MiuixTheme.textStyles.title4,
                    fontWeight = FontWeight.SemiBold,
                    color = MiuixTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                onDelete?.let { delete ->
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .clickable(enabled = !isSaving, onClick = delete)
                            .padding(horizontal = 8.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.DeleteOutline,
                            contentDescription = stringResource(R.string.ui_delete_model_cf24da),
                            tint = MiuixTheme.colorScheme.error,
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            text = stringResource(R.string.ui_delete_3755f5),
                            style = MiuixTheme.textStyles.footnote1,
                            fontWeight = FontWeight.Medium,
                            color = MiuixTheme.colorScheme.error,
                        )
                    }
                }
            }

            NexoSegmentedTabs(
                tabs = listOf(
                    stringResource(R.string.page_configuration_d7d7ce),
                    stringResource(R.string.settings_tab_capabilities),
                ),
                selectedTabIndex = selectedTab,
                onTabSelected = { selectedTab = it },
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(modifier = Modifier.height(12.dp))

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .providerDialogScrollableBody(chromeHeight = 168.dp)
                    .scrollEndHaptic()
                    .verticalScroll(if (selectedTab == 0) configurationScrollState else capabilitiesScrollState),
            ) {
                if (selectedTab == 0) {
                    TextField(
                        value = displayName,
                        onValueChange = { displayName = it },
                        label = stringResource(R.string.ui_display_name_ed16be),
                        singleLine = true,
                        enabled = !isSaving,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(10.dp))
                    TextField(
                        value = modelId,
                        onValueChange = { modelId = it },
                        label = "Model ID",
                        singleLine = true,
                        enabled = !isSaving,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, imeAction = ImeAction.Next),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(10.dp))
                    TextField(
                        value = contextWindowOverrideText,
                        onValueChange = { contextWindowOverrideText = it },
                        label = "上下文长度",
                        supportingText = "单位 Token，留空自动匹配",
                        singleLine = true,
                        enabled = !isSaving,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.padding(top = 10.dp),
                    ) {
                        availableContextPresets.forEach { preset ->
                            NexoChoiceChip(
                                text = formatContextPresetLabel(preset),
                                selected = contextValue == preset,
                                onClick = { contextWindowOverrideText = preset.toString() },
                                enabled = !isSaving,
                            )
                        }
                    }
                    Text(
                        text = if (contextError != null) stringResource(R.string.provider_context_window_invalid)
                        else modelContextWindowSummary(draft),
                        style = MiuixTheme.textStyles.footnote2,
                        color = if (contextError != null) StatusError else MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(start = 4.dp, top = 8.dp),
                    )
                } else {
                    val themeTokens = LocalNexoThemeTokens.current
                    val groupShape = RoundedCornerShape(16.dp)
                    val thinkingChecked = geminiCapabilities != null || reasoningEnabled
                    val thinkingStatus = when {
                        geminiCapabilities != null && geminiCapabilities.mandatory -> "强制"
                        geminiCapabilities != null -> "默认"
                        reasoningOverrideActive -> "手动"
                        else -> null
                    }
                    val toolBadge = when (draft.toolMode) {
                        ModelToolMode.AUTO_TRY -> "自动"
                        else -> null
                    }
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(groupShape)
                            .background(MiuixTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.52f), groupShape)
                            .border(0.5.dp, themeTokens.border.hairlineColor, groupShape),
                    ) {
                        CapabilitySwitchRow(
                            title = "思考推理",
                            badge = thinkingStatus,
                            checked = thinkingChecked,
                            enabled = !isSaving && geminiCapabilities == null,
                            onCheckedChange = { enabled ->
                                reasoningOverrideActive = true
                                reasoningEnabled = enabled
                            },
                        )
                        if (thinkingChecked) {
                            val efforts = geminiCapabilities?.supportedEfforts ?: editableReasoningEfforts
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 14.dp, end = 14.dp, bottom = 12.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        text = "思考档位",
                                        style = MiuixTheme.textStyles.footnote2,
                                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                    )
                                    if (reasoningOverrideActive && geminiCapabilities == null) {
                                        Text(
                                            text = "恢复自动",
                                            style = MiuixTheme.textStyles.footnote2,
                                            fontWeight = FontWeight.Medium,
                                            color = MiuixTheme.colorScheme.primary,
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(8.dp))
                                                .clickable(enabled = !isSaving, onClick = ::resetAutomaticReasoning)
                                                .padding(horizontal = 6.dp, vertical = 2.dp),
                                        )
                                    }
                                }
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    efforts.forEach { effort ->
                                        val checked = geminiCapabilities != null || effort in selectedReasoningEfforts
                                        CompactEffortChip(
                                            label = effortShortLabel(effort),
                                            selected = checked,
                                            enabled = !isSaving && geminiCapabilities == null,
                                            onClick = {
                                                reasoningOverrideActive = true
                                                selectedReasoningEfforts = if (checked) selectedReasoningEfforts - effort
                                                else selectedReasoningEfforts + effort
                                            },
                                        )
                                    }
                                }
                            }
                        }
                        NexoHairlineDivider(startInset = 14.dp, endInset = 14.dp)
                        CapabilitySwitchRow("工具调用", draft.supportsTools, !isSaving, { toolsSupported = it }, badge = toolBadge)
                        NexoHairlineDivider(startInset = 14.dp, endInset = 14.dp)
                        CapabilitySwitchRow(
                            title = "图片输入",
                            checked = draft.supportsVision,
                            enabled = !isSaving,
                            onCheckedChange = { visionSupported = it },
                            badge = if (visionSupported == null && draft.supportsVision) "自动" else null,
                        )
                        NexoHairlineDivider(startInset = 14.dp, endInset = 14.dp)
                        CapabilitySwitchRow(
                            title = "结构化输出",
                            checked = structuredOutputSupported ?: draft.tryUnknownCapabilities,
                            enabled = !isSaving,
                            onCheckedChange = { structuredOutputSupported = it },
                        )
                        NexoHairlineDivider(startInset = 14.dp, endInset = 14.dp)
                        CapabilitySwitchRow("图片输出", imageOutput, !isSaving, { imageOutput = it })
                        if (imageOutput && openAiImages) {
                            NexoHairlineDivider(startInset = 14.dp, endInset = 14.dp)
                            CapabilitySwitchRow("图片编辑", imageEditing, !isSaving, { imageEditing = it })
                        }
                        if (imageOutput) {
                            NexoHairlineDivider(startInset = 14.dp, endInset = 14.dp)
                            CapabilitySwitchRow("文本输出", textOutput, !isSaving, { textOutput = it })
                        }
                    }
                }
                error?.let { message ->
                    Text(message, style = MiuixTheme.textStyles.footnote2, color = StatusError, modifier = Modifier.padding(top = 8.dp))
                }
            }
            MiuixDialogActions(
                confirmText = if (isSaving) context.getString(R.string.page_saving_d70d42) else context.getString(R.string.page_save_fadf24),
                confirmEnabled = !isSaving && displayName.isNotBlank() && modelId.isNotBlank() && contextError == null,
                cancelEnabled = !isSaving,
                onCancel = onDismiss,
                onConfirm = { onSubmit(updated()) },
                modifier = Modifier.padding(top = 14.dp),
            )
        }
    }
}

@Composable
private fun CapabilitySwitchRow(
    title: String,
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    badge: String? = null,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clickable(enabled = enabled) { onCheckedChange(!checked) }
            .padding(horizontal = 14.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = title,
                style = MiuixTheme.textStyles.body1.copy(fontSize = 15.sp, lineHeight = 20.sp),
                fontWeight = FontWeight.Medium,
                color = MiuixTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!badge.isNullOrBlank()) {
                Text(
                    text = badge,
                    style = MiuixTheme.textStyles.footnote2.copy(fontSize = 11.sp, lineHeight = 14.sp),
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(MiuixTheme.colorScheme.surfaceContainer)
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                )
            }
        }
        Spacer(Modifier.width(12.dp))
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            enabled = enabled,
        )
    }
}

@Composable
private fun CompactEffortChip(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val scheme = MiuixTheme.colorScheme
    val shape = RoundedCornerShape(10.dp)
    val bg = if (selected) scheme.primary.copy(alpha = 0.14f) else scheme.surfaceContainer
    val border = if (selected) scheme.primary.copy(alpha = 0.45f) else Color.Transparent
    val fg = if (selected) scheme.primary else scheme.onSurfaceVariantSummary
    Box(
        modifier = Modifier
            .height(30.dp)
            .clip(shape)
            .background(bg, shape)
            .border(0.75.dp, border, shape)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 11.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MiuixTheme.textStyles.footnote1.copy(fontSize = 12.sp, lineHeight = 16.sp),
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            color = if (enabled) fg else fg.copy(alpha = 0.5f),
            maxLines = 1,
        )
    }
}

private fun effortShortLabel(effort: ReasoningEffort): String = when (effort) {
    ReasoningEffort.OFF -> "关闭"
    ReasoningEffort.DEFAULT -> "自动"
    ReasoningEffort.MINIMAL -> "极低"
    ReasoningEffort.LOW -> "低"
    ReasoningEffort.MEDIUM -> "中"
    ReasoningEffort.HIGH -> "高"
    ReasoningEffort.XHIGH -> "极高"
    ReasoningEffort.MAX -> "最高"
}
