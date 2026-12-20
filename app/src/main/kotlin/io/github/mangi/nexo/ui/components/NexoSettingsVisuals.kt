package io.github.mangi.nexo.ui.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.sp
import io.github.mangi.nexo.data.model.AppearanceDividerInset
import io.github.mangi.nexo.ui.app.LocalAppearanceSettings
import io.github.mangi.nexo.ui.app.LocalNexoDesignTokens
import io.github.mangi.nexo.ui.app.LocalNexoThemeTokens
import io.github.zhh_lgtm.nexo.ui.foundation.NexoTokenSwitch
import kotlin.math.abs
import kotlin.math.roundToInt
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.BasicComponentColors
import top.yukonga.miuix.kmp.basic.BasicComponentDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.CardColors
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.basic.DropdownArrowEndAction
import top.yukonga.miuix.kmp.basic.DropdownColors
import top.yukonga.miuix.kmp.basic.DropdownDefaults
import top.yukonga.miuix.kmp.basic.DropdownImpl
import top.yukonga.miuix.kmp.basic.DropdownItem
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.ListPopupColumn
import top.yukonga.miuix.kmp.basic.PopupPositionProvider
import top.yukonga.miuix.kmp.basic.SliderColors
import top.yukonga.miuix.kmp.basic.SliderDefaults
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.SmallTitleDefaults
import top.yukonga.miuix.kmp.basic.SwitchColors
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.PressFeedbackType
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.unit.dp

/** Entry-local styling: a retained chat entry must never inherit settings colors during back. */
internal val LocalNexoSettingsVisuals = staticCompositionLocalOf { false }
private val LocalSettingsCard = staticCompositionLocalOf { false }

@Composable
internal fun NexoSettingsTheme(content: @Composable () -> Unit) {
    val base = MiuixTheme.colorScheme
    val text = MiuixTheme.textStyles
    val themeTokens = LocalNexoThemeTokens.current
    val colors = remember(base, themeTokens) {
        val summaryColor = if (themeTokens.isDark) Color(0xFFA8B0BE) else Color(0xFF5B6270)
        val actionsColor = if (themeTokens.isDark) Color(0xFF9AA3B2) else Color(0xFF5A6373)
        // In Classic mode, surfaceContainerHigh drives the Settings search capsule: crisp white on #F5F6F8 (Light) / #1A1D24 on #0F1115 (Dark).
        val searchPillFill = if (!themeTokens.isGlass) themeTokens.surface.card else base.surfaceContainerHigh.compositeOver(themeTokens.canvasUnderlay)
        base.copy(
            surfaceContainerHigh = searchPillFill,
            onBackgroundVariant = summaryColor,
            onSurfaceVariantSummary = summaryColor,
            onSurfaceVariantActions = actionsColor,
            dividerLine = themeTokens.border.dividerColor,
            outline = themeTokens.border.hairlineColor,
        )
    }
    // 完整保留 AgentAppTheme 中已按用户 DIY 缩放的色板与字阶，保证设置页与全端零色差，并注入四角圆弧压感波纹
    val rowCornerDp = themeTokens.radius.innerFor(themeTokens.radius.card, 4.dp).value.coerceIn(10f, 20f)
    val settingsIndication = io.github.zhh_lgtm.nexo.ui.foundation.rememberNexoPressIndication(
        cornerRadiusDp = rowCornerDp, rowInsetHorizontalDp = 4f, rowInsetVerticalDp = 2f,
    )
    CompositionLocalProvider(LocalNexoSettingsVisuals provides true) {
        MiuixTheme(colors = colors, textStyles = text) {
            CompositionLocalProvider(LocalIndication provides settingsIndication, content = content)
        }
    }
}

@Composable
internal fun settingsCardColor(): Color {
    val themeTokens = LocalNexoThemeTokens.current
    return if (themeTokens.isGlass) Color.Transparent else themeTokens.surface.card
}

/**
 * Shared Settings card surface:
 * - Liquid Glass mode preserves translucent frosted/clear optical glass via [nexoGlassSurface].
 * - Classic mode renders pure crisp ColorOS cards (#FFFFFF Light / #1A1D24 Dark, 22dp continuous corners)
 *   with zero muddy grey border or shadow halo.
 */
@Composable
internal fun Modifier.nexoSettingsSurfaceFill(
    cornerRadius: Dp = LocalNexoThemeTokens.current.radius.card,
): Modifier {
    val themeTokens = LocalNexoThemeTokens.current
    if (themeTokens.isGlass) {
        return nexoGlassSurface(
            cornerRadius = cornerRadius,
            shadowElevation = themeTokens.elevation.cardShadow,
            scaleCorner = false,
            canvasUnderlay = themeTokens.canvasUnderlay,
        )
    }
    val appearance = LocalAppearanceSettings.current
    val tokens = LocalNexoDesignTokens.current
    val opacityMul = appearance.glassOpacityMultiplier
    val classicAlpha = if (opacityMul >= 0.99f) 1f else opacityMul.coerceIn(0.20f, 1f)
    val fillColor = when {
        themeTokens.isDark && appearance.pureBlackEnabled -> Color(0xFF14161D).copy(alpha = classicAlpha)
        else -> themeTokens.surface.card.copy(alpha = classicAlpha)
    }
    val safeRadius = cornerRadius.coerceAtLeast(4.dp)
    val shape = remember(safeRadius) { smoothShape(safeRadius) }
    val showExplicitBorder = tokens.borderIntensity > 1.05f
    val borderColor = if (showExplicitBorder) themeTokens.border.hairlineColor else Color.Transparent
    return this
        .clip(shape)
        .background(fillColor.compositeOver(themeTokens.canvasUnderlay), shape)
        .then(
            if (showExplicitBorder && borderColor.alpha > 0.004f) {
                Modifier.border(themeTokens.border.hairlineWidth, borderColor, shape)
            } else {
                Modifier
            },
        )
}

@Composable
internal fun Modifier.nexoSettingsCardSurface(): Modifier {
    val themeTokens = LocalNexoThemeTokens.current
    return if (themeTokens.isGlass) {
        nexoGlassSurface(
            cornerRadius = themeTokens.radius.card,
            shadowElevation = themeTokens.elevation.cardShadow,
            scaleCorner = false,
        )
    } else {
        this
    }
}

internal fun resolveSettingsDividerStartInset(
    insetMode: AppearanceDividerInset,
    hasIcon: Boolean,
    iconSizeDp: Float,
): Dp {
    if (insetMode == AppearanceDividerInset.FULL_BLEED || !hasIcon) return 16.dp
    val iconSlotDp = maxOf(26.dp, iconSizeDp.coerceIn(18f, 30f).dp + 2.dp)
    return 16.dp + iconSlotDp + 14.dp
}

/** Row position is read only by drawing, so dividers do not add a composition per frame. */
@Composable
private fun Modifier.settingsRowDivider(hasIcon: Boolean): Modifier {
    if (!LocalNexoSettingsVisuals.current || !LocalSettingsCard.current) return this
    val appearance = LocalAppearanceSettings.current
    val insetMode = appearance.dividerInsetMode
    if (insetMode == AppearanceDividerInset.HIDDEN) return this
    val themeTokens = LocalNexoThemeTokens.current
    val lineColor = themeTokens.border.dividerColor
    if (lineColor.alpha <= 0.002f) return this
    val thicknessDp = themeTokens.border.dividerThickness
    val hasPreviousRow = remember { mutableStateOf(false) }
    val startInset = resolveSettingsDividerStartInset(insetMode, hasIcon, appearance.iconSizeDp)
    val dividerMod = remember(hasPreviousRow, startInset, thicknessDp, lineColor) {
        Modifier
            .onPlaced { hasPreviousRow.value = it.positionInParent().y > 0.5f }
            .drawWithCache {
                val startOffset = Offset(startInset.toPx(), 0f)
                val endOffset = Offset((size.width - 16.dp.toPx()).coerceAtLeast(0f), 0f)
                val strokePx = thicknessDp.toPx()
                onDrawBehind {
                    if (hasPreviousRow.value) {
                        drawLine(
                            color = lineColor,
                            start = startOffset,
                            end = endOffset,
                            strokeWidth = strokePx,
                        )
                    }
                }
            }
    }
    return this.then(dividerMod)
}

@Composable
internal fun NexoSettingsCard(
    modifier: Modifier = Modifier,
    cornerRadius: Dp = CardDefaults.CornerRadius,
    insideMargin: PaddingValues = CardDefaults.InsideMargin,
    colors: CardColors = CardDefaults.defaultColors(),
    content: @Composable ColumnScope.() -> Unit,
) {
    val settings = LocalNexoSettingsVisuals.current
    val tokens = LocalNexoDesignTokens.current
    val themeTokens = LocalNexoThemeTokens.current
    val resolvedRadius = if (settings || themeTokens.isGlass) {
        themeTokens.radius.card
    } else {
        cornerRadius.scaledNexoCorner(tokens.cornerRadiusScale)
    }
    val cardModifier = modifier.nexoSettingsSurfaceFill(cornerRadius = resolvedRadius)
    val cardColors = colors.copy(
        color = Color.Transparent,
        contentColor = MiuixTheme.colorScheme.onSurface,
    )
    CompositionLocalProvider(LocalSettingsCard provides settings) {
        Card(cardModifier, resolvedRadius, insideMargin, cardColors, content)
    }
}

@Composable
internal fun NexoSettingsCard(
    modifier: Modifier = Modifier,
    cornerRadius: Dp = CardDefaults.CornerRadius,
    insideMargin: PaddingValues = CardDefaults.InsideMargin,
    colors: CardColors = CardDefaults.defaultColors(),
    pressFeedbackType: PressFeedbackType = PressFeedbackType.None,
    showIndication: Boolean = false,
    holdDownState: Boolean = false,
    onClick: (() -> Unit)? = null,
    onLongPress: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val settings = LocalNexoSettingsVisuals.current
    val tokens = LocalNexoDesignTokens.current
    val themeTokens = LocalNexoThemeTokens.current
    val resolvedRadius = if (settings || themeTokens.isGlass) {
        themeTokens.radius.card
    } else {
        cornerRadius.scaledNexoCorner(tokens.cornerRadiusScale)
    }
    val cardModifier = modifier
        .then(if (onClick != null) Modifier.nexoTactileBounce(pressedScale = 0.968f, label = "settings-card") else Modifier)
        .nexoSettingsSurfaceFill(cornerRadius = resolvedRadius)
    val cardColors = colors.copy(
        color = Color.Transparent,
        contentColor = MiuixTheme.colorScheme.onSurface,
    )
    CompositionLocalProvider(LocalSettingsCard provides settings) {
        Card(modifier = cardModifier, cornerRadius = resolvedRadius,
            insideMargin = insideMargin, colors = cardColors, pressFeedbackType = pressFeedbackType,
            showIndication = showIndication, holdDownState = holdDownState,
            onClick = onClick, onLongPress = onLongPress, content = content)
    }
}

private val NexoSettingsRowPadding = PaddingValues(horizontal = 16.dp, vertical = 13.dp)

@Composable
private fun rememberSettingsRowShape() = LocalNexoThemeTokens.current.radius.let { r ->
    remember(r.card) { smoothShape(r.innerFor(r.card, 4.dp)) }
}

@Composable
internal fun NexoSettingsSmallTitle(
    text: String,
    modifier: Modifier = Modifier,
    textColor: Color = Color.Unspecified,
    insideMargin: PaddingValues = SmallTitleDefaults.InsideMargin,
) {
    val themeTokens = LocalNexoThemeTokens.current
    val spacingScale = LocalAppearanceSettings.current.cardSpacingScale.coerceIn(0.6f, 1.5f)
    val resolvedColor = when {
        textColor != Color.Unspecified -> textColor
        LocalNexoSettingsVisuals.current -> if (themeTokens.isDark) Color(0xFF8C93A3) else Color(0xFF767B86)
        else -> MiuixTheme.colorScheme.onBackgroundVariant
    }
    val effectiveMargin = when {
        LocalNexoSettingsVisuals.current -> PaddingValues(
            start = 28.dp,
            top = (18f * spacingScale).dp,
            end = 20.dp,
            bottom = (8f * spacingScale).dp,
        )
        insideMargin == SmallTitleDefaults.InsideMargin -> PaddingValues(
            start = 24.dp,
            top = (16f * spacingScale).dp,
            end = 20.dp,
            bottom = (6f * spacingScale).dp,
        )
        else -> insideMargin
    }
    if (LocalNexoSettingsVisuals.current) {
        Text(
            text = text,
            modifier = modifier.padding(effectiveMargin),
            style = MiuixTheme.textStyles.subtitle.copy(
                fontSize = 13.sp,
                lineHeight = 18.sp,
                fontWeight = FontWeight.Medium,
            ),
            color = resolvedColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    } else {
        SmallTitle(text, modifier, resolvedColor, effectiveMargin)
    }
}

internal data class ArrowPreferenceTextSlots(
    val belowSummary: String?,
    val inlineTrailingValue: String?,
)

internal fun resolveArrowPreferenceTextSlots(
    inSettings: Boolean,
    summary: String?,
    trailingValue: String?,
    hasEndActions: Boolean,
): ArrowPreferenceTextSlots {
    val explicitTrailing = trailingValue?.trim()?.takeIf { it.isNotEmpty() }
    if (explicitTrailing != null) {
        return ArrowPreferenceTextSlots(
            belowSummary = summary?.takeIf { it.isNotBlank() },
            inlineTrailingValue = explicitTrailing,
        )
    }
    val cleanSummary = summary?.takeIf { it.isNotBlank() }
    val promoteToTrailing = inSettings &&
        cleanSummary != null &&
        !hasEndActions &&
        cleanSummary.length <= 16 &&
        !cleanSummary.contains('\n')
    return if (promoteToTrailing) {
        ArrowPreferenceTextSlots(
            belowSummary = null,
            inlineTrailingValue = cleanSummary,
        )
    } else {
        ArrowPreferenceTextSlots(
            belowSummary = cleanSummary,
            inlineTrailingValue = null,
        )
    }
}

@Composable
internal fun NexoSettingsArrowPreference(
    title: String,
    modifier: Modifier = Modifier,
    titleColor: BasicComponentColors = BasicComponentDefaults.titleColor(),
    summary: String? = null,
    summaryColor: BasicComponentColors = BasicComponentDefaults.summaryColor(),
    startAction: @Composable (() -> Unit)? = null,
    endActions: (@Composable RowScope.() -> Unit)? = null,
    bottomAction: (@Composable () -> Unit)? = null,
    insideMargin: PaddingValues = NexoSettingsRowPadding,
    onClick: (() -> Unit)? = null,
    holdDownState: Boolean = false,
    enabled: Boolean = true,
    trailingValue: String? = null,
) {
    val appearance = LocalAppearanceSettings.current
    val themeTokens = LocalNexoThemeTokens.current
    val inSettings = LocalNexoSettingsVisuals.current
    val rowVerticalPaddingDp = appearance.rowVerticalPaddingDp.coerceIn(8f, 20f)
    val resolvedPadding = remember(insideMargin, rowVerticalPaddingDp) {
        if (insideMargin == NexoSettingsRowPadding) {
            PaddingValues(horizontal = 16.dp, vertical = rowVerticalPaddingDp.dp)
        } else {
            insideMargin
        }
    }
    val slots = resolveArrowPreferenceTextSlots(
        inSettings = inSettings,
        summary = summary,
        trailingValue = trailingValue,
        hasEndActions = endActions != null,
    )
    val trailingColor = when {
        !enabled -> MiuixTheme.colorScheme.disabledOnSecondaryVariant
        themeTokens.isDark -> Color(0xFF8E95A4)
        else -> Color(0xFF8A8F99)
    }
    val chevronTint = when {
        !enabled -> MiuixTheme.colorScheme.disabledOnSecondaryVariant
        themeTokens.isDark -> Color(0xFF5A6170)
        else -> Color(0xFFB4B8C2)
    }
    BasicComponent(
        modifier = modifier
            .defaultMinSize(minHeight = NexoUiMetrics.rowMinHeight)
            .settingsRowDivider(startAction != null)
            .nexoTactileBounce(enabled = enabled && onClick != null, pressedScale = 0.968f, label = "arrow:$title")
            .clip(rememberSettingsRowShape()),
        insideMargin = resolvedPadding,
        title = title,
        titleColor = titleColor,
        summary = slots.belowSummary,
        summaryColor = summaryColor,
        startAction = startAction,
        endActions = {
            if (endActions != null) {
                Row(
                    modifier = Modifier
                        .padding(end = if (slots.inlineTrailingValue != null) 6.dp else 4.dp)
                        .align(Alignment.CenterVertically)
                        .weight(1f, fill = false),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    endActions()
                }
            }
            if (slots.inlineTrailingValue != null) {
                Text(
                    text = slots.inlineTrailingValue,
                    modifier = Modifier
                        .padding(start = 8.dp, end = 4.dp)
                        .align(Alignment.CenterVertically)
                        .widthIn(max = 148.dp),
                    fontSize = 14.sp,
                    lineHeight = 19.sp,
                    color = trailingColor,
                    textAlign = TextAlign.End,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Icon(
                imageVector = NexoIcons.MirroredKeyboardArrowRight,
                contentDescription = null,
                tint = chevronTint,
                modifier = Modifier
                    .size(18.dp)
                    .align(Alignment.CenterVertically),
            )
        },
        bottomAction = bottomAction,
        onClick = onClick,
        holdDownState = holdDownState,
        enabled = enabled,
    )
}

/** Shared surfaces also host callers which do not use a Card composable. */
@Composable
internal fun NexoSettingsCardContent(content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalSettingsCard provides LocalNexoSettingsVisuals.current, content = content)
}

@Composable
internal fun NexoSettingsSwitchPreference(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    title: String,
    modifier: Modifier = Modifier,
    titleColor: BasicComponentColors = BasicComponentDefaults.titleColor(),
    summary: String? = null,
    summaryColor: BasicComponentColors = BasicComponentDefaults.summaryColor(),
    startAction: @Composable (() -> Unit)? = null,
    endActions: @Composable RowScope.() -> Unit = {},
    bottomAction: (@Composable () -> Unit)? = null,
    switchColors: SwitchColors = nexoGlassSwitchColors(),
    insideMargin: PaddingValues = NexoSettingsRowPadding,
    holdDownState: Boolean = false,
    enabled: Boolean = true,
) {
    val appearance = LocalAppearanceSettings.current
    val view = LocalView.current
    val rowVerticalPaddingDp = appearance.rowVerticalPaddingDp.coerceIn(8f, 20f)
    val resolvedPadding = remember(insideMargin, rowVerticalPaddingDp) {
        if (insideMargin == NexoSettingsRowPadding) {
            PaddingValues(horizontal = 16.dp, vertical = rowVerticalPaddingDp.dp)
        } else {
            insideMargin
        }
    }
    BasicComponent(
        modifier = modifier
            .defaultMinSize(minHeight = NexoUiMetrics.rowMinHeight)
            .settingsRowDivider(startAction != null)
            .nexoTactileBounce(enabled = enabled, pressedScale = 0.968f, label = "switch:$title")
            .clip(rememberSettingsRowShape()),
        insideMargin = resolvedPadding,
        title = title,
        titleColor = titleColor,
        summary = summary,
        summaryColor = summaryColor,
        startAction = startAction,
        endActions = {
            endActions()
            NexoTokenSwitch(
                checked = checked,
                onCheckedChange = { next ->
                    performNexoHaptic(view, appearance, NexoHapticEvent.SWITCH)
                    onCheckedChange(next)
                },
                enabled = enabled,
                colors = switchColors,
                modifier = Modifier.align(Alignment.CenterVertically),
            )
        },
        bottomAction = bottomAction,
        onClick = {
            if (enabled) {
                performNexoHaptic(view, appearance, NexoHapticEvent.SWITCH)
                onCheckedChange(!checked)
            }
        },
        holdDownState = holdDownState,
        enabled = enabled,
    )
}

@Composable
internal fun NexoSettingsDropdownPreference(
    items: List<String>,
    selectedIndex: Int,
    title: String,
    modifier: Modifier = Modifier,
    titleColor: BasicComponentColors = BasicComponentDefaults.titleColor(),
    summary: String? = null,
    summaryColor: BasicComponentColors = BasicComponentDefaults.summaryColor(),
    dropdownColors: DropdownColors = nexoGlassDropdownColors(),
    startAction: @Composable (() -> Unit)? = null,
    bottomAction: (@Composable () -> Unit)? = null,
    insideMargin: PaddingValues = NexoSettingsRowPadding,
    maxHeight: Dp? = null,
    enabled: Boolean = true,
    showValue: Boolean = true,
    renderInRootScaffold: Boolean = true,
    onExpandedChange: ((Boolean) -> Unit)? = null,
    onSelectedIndexChange: ((Int) -> Unit)? = null,
) {
    val interactionSource = remember { MutableInteractionSource() }
    var isDropdownExpanded by remember { mutableStateOf(false) }
    var isHoldDown by remember { mutableStateOf(false) }
    val hapticFeedback = LocalHapticFeedback.current
    val currentOnExpandedChange by rememberUpdatedState(onExpandedChange)
    val currentOnSelectedIndexChange by rememberUpdatedState(onSelectedIndexChange)
    val itemsNotEmpty = items.isNotEmpty()
    val actualEnabled = enabled && itemsNotEmpty
    val actionColor = if (actualEnabled) {
        MiuixTheme.colorScheme.onSurfaceVariantActions
    } else {
        MiuixTheme.colorScheme.disabledOnSecondaryVariant
    }
    val setExpanded: (Boolean) -> Unit = { next ->
        if (isDropdownExpanded != next) {
            isDropdownExpanded = next
            currentOnExpandedChange?.invoke(next)
        }
    }
    val appearance = LocalAppearanceSettings.current
    val rowVerticalPaddingDp = appearance.rowVerticalPaddingDp.coerceIn(8f, 20f)
    val resolvedPadding = remember(insideMargin, rowVerticalPaddingDp) {
        if (insideMargin == NexoSettingsRowPadding) {
            PaddingValues(horizontal = 16.dp, vertical = rowVerticalPaddingDp.dp)
        } else {
            insideMargin
        }
    }
    val hostAvailable = LocalNexoOverlayHostAvailable.current
    val resolvedRenderInRoot = if (LocalNexoInDialogWindow.current) false else renderInRootScaffold

    BasicComponent(
        modifier = modifier
            .defaultMinSize(minHeight = NexoUiMetrics.rowMinHeight)
            .settingsRowDivider(startAction != null)
            .nexoPressScale(interactionSource = interactionSource, enabled = actualEnabled, pressedScale = 0.968f, label = "dropdown:$title")
            .clip(rememberSettingsRowShape()),
        interactionSource = interactionSource,
        insideMargin = resolvedPadding,
        title = title,
        titleColor = titleColor,
        summary = summary,
        summaryColor = summaryColor,
        startAction = startAction,
        endActions = {
            if (showValue && itemsNotEmpty) {
                val text = items.getOrNull(selectedIndex)
                if (!text.isNullOrEmpty()) {
                    Text(
                        text = text,
                        modifier = Modifier
                            .padding(end = 8.dp)
                            .align(Alignment.CenterVertically)
                            .weight(1f, fill = false),
                        fontSize = MiuixTheme.textStyles.body2.fontSize,
                        color = actionColor,
                        textAlign = TextAlign.End,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            DropdownArrowEndAction(actionColor = actionColor)
            if (itemsNotEmpty && (isDropdownExpanded || isHoldDown)) {
                Box(modifier = Modifier.align(Alignment.CenterVertically)) {
                    val popupContent: @Composable () -> Unit = {
                        ListPopupColumn {
                            items.forEachIndexed { index, option ->
                                DropdownImpl(
                                    item = DropdownItem(text = option, selected = index == selectedIndex),
                                    optionSize = items.size,
                                    isSelected = index == selectedIndex,
                                    index = index,
                                    dropdownColors = dropdownColors,
                                    onSelectedIndexChange = { picked ->
                                        hapticFeedback.performHapticFeedback(HapticFeedbackType.Confirm)
                                        currentOnSelectedIndexChange?.invoke(picked)
                                        setExpanded(false)
                                    },
                                )
                            }
                        }
                    }
                    if (hostAvailable) {
                        NexoOverlayListPopup(
                            show = isDropdownExpanded,
                            alignment = PopupPositionProvider.Align.End,
                            enableWindowDim = false,
                            onDismissRequest = { setExpanded(false) },
                            onDismissFinished = { isHoldDown = false },
                            maxHeight = maxHeight,
                            renderInRootScaffold = resolvedRenderInRoot,
                            content = popupContent,
                        )
                    } else {
                        NexoWindowListPopup(
                            show = isDropdownExpanded,
                            alignment = PopupPositionProvider.Align.End,
                            enableWindowDim = false,
                            onDismissRequest = { setExpanded(false) },
                            onDismissFinished = { isHoldDown = false },
                            maxHeight = maxHeight,
                            content = popupContent,
                        )
                    }
                }
            }
        },
        bottomAction = bottomAction,
        onClick = {
            if (actualEnabled) {
                val next = !isDropdownExpanded
                setExpanded(next)
                if (next) {
                    isHoldDown = true
                    hapticFeedback.performHapticFeedback(HapticFeedbackType.ContextClick)
                }
            }
        },
        role = Role.DropdownList,
        holdDownState = isHoldDown,
        enabled = actualEnabled,
    )
}

@Suppress("UNUSED_PARAMETER")
@Composable
internal fun NexoSettingsSliderPreference(
    title: String,
    value: Float,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    titleColor: BasicComponentColors = BasicComponentDefaults.titleColor(),
    summary: String? = null,
    summaryColor: BasicComponentColors = BasicComponentDefaults.summaryColor(),
    valueRange: ClosedFloatingPointRange<Float> = 0f..1f,
    steps: Int = 0,
    onValueChangeFinished: (() -> Unit)? = null,
    valueText: String? = null,
    sliderColors: SliderColors = nexoGlassSliderColors(),
    showKeyPoints: Boolean = false,
    keyPoints: List<Float>? = null,
    magnetThreshold: Float = 0.02f,
    hapticEffect: SliderDefaults.SliderHapticEffect = SliderDefaults.SliderHapticEffect.None,
    insideMargin: PaddingValues = NexoSettingsRowPadding,
    onClick: (() -> Unit)? = null,
    holdDownState: Boolean = false,
    enabled: Boolean = true,
) {
    val appearance = LocalAppearanceSettings.current
    val colors = MiuixTheme.colorScheme
    val dark = colors.surface.luminance() < 0.42f
    val view = LocalView.current
    val currentAppearance by rememberUpdatedState(appearance)
    val currentOnValueChange by rememberUpdatedState(onValueChange)
    val currentOnValueChangeFinished by rememberUpdatedState(onValueChangeFinished)
    val minVal = valueRange.start
    val maxVal = valueRange.endInclusive
    val span = (maxVal - minVal).takeIf { it > 0.00001f } ?: 1f
    val coercedValue = value.coerceIn(minVal, maxVal)
    val fraction = ((coercedValue - minVal) / span).coerceIn(0f, 1f)

    val isDraggingState = remember { mutableStateOf(false) }
    var lastHapticBucket by remember { mutableIntStateOf((fraction * 20f).roundToInt()) }
    val thumbScaleState = animateFloatAsState(
        targetValue = if (isDraggingState.value) 1.15f else 1f,
        label = "slider-thumb-scale",
    )
    val fractionState = rememberUpdatedState(fraction)

    val trackHeightDp = appearance.sliderTrackHeightDp.coerceIn(3f, 14f).dp
    val thumbSizeDp = appearance.sliderThumbSizeDp.coerceIn(14f, 26f).dp
    val vPad = (appearance.rowVerticalPaddingDp.coerceIn(8f, 20f) * 0.85f).dp

    fun resolveValueFromFraction(rawFraction: Float): Float {
        val clamped = rawFraction.coerceIn(0f, 1f)
        var candidate = minVal + clamped * span
        if (!keyPoints.isNullOrEmpty()) {
            val magnetSpan = span * magnetThreshold.coerceIn(0.005f, 0.08f)
            val nearest = keyPoints.minByOrNull { abs(it - candidate) }
            if (nearest != null && abs(nearest - candidate) <= magnetSpan) {
                candidate = nearest
            }
        }
        if (steps > 0) {
            val stepCount = steps + 1
            val stepIndex = (((candidate - minVal) / span) * stepCount).roundToInt().coerceIn(0, stepCount)
            candidate = minVal + (stepIndex.toFloat() / stepCount.toFloat()) * span
        }
        return candidate.coerceIn(minVal, maxVal)
    }

    val primary = colors.primary
    val primaryTop = remember(primary) { lerp(primary, Color.White, 0.18f) }
    val inactiveTrackColor = if (dark) Color.White.copy(alpha = 0.14f) else Color(0xFF64748B).copy(alpha = 0.16f)
    val activeTrackAlpha = if (enabled) 1f else 0.42f

    Column(
        modifier = modifier
            .fillMaxWidth()
            .settingsRowDivider(false)
            .padding(horizontal = 16.dp, vertical = vPad)
            .semantics {
                progressBarRangeInfo = ProgressBarRangeInfo(coercedValue, valueRange, steps)
                if (enabled) {
                    setProgress { target ->
                        val next = target.coerceIn(minVal, maxVal)
                        currentOnValueChange(next)
                        currentOnValueChangeFinished?.invoke()
                        true
                    }
                }
            },
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .then(
                    if (onClick != null && enabled) {
                        Modifier.clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = nexoRippleIndication(),
                            onClick = onClick,
                        )
                    } else {
                        Modifier
                    },
                ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = title,
                    style = MiuixTheme.textStyles.main,
                    color = if (enabled) colors.onSurface else colors.disabledOnSecondaryVariant,
                )
                if (!summary.isNullOrBlank()) {
                    Text(
                        text = summary,
                        style = MiuixTheme.textStyles.footnote1,
                        color = colors.onSurfaceVariantSummary,
                    )
                }
            }
            if (!valueText.isNullOrBlank()) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(primary.copy(alpha = if (dark) 0.16f else 0.10f))
                        .padding(horizontal = 8.dp, vertical = 3.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = valueText,
                        style = MiuixTheme.textStyles.footnote1.copy(
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 12.sp,
                        ),
                        color = if (enabled) primary else colors.disabledOnSecondaryVariant,
                    )
                }
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(maxOf(28.dp, thumbSizeDp + 8.dp))
                .pointerInput(enabled, minVal, maxVal, steps, keyPoints, magnetThreshold) {
                    if (!enabled) return@pointerInput
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        isDraggingState.value = true
                        val thumbRadiusPx = (thumbSizeDp.toPx() * 0.5f).coerceAtLeast(1f)
                        val usableWidth = (size.width - thumbRadiusPx * 2f).coerceAtLeast(1f)

                        fun updateAtX(x: Float) {
                            val rawFrac = ((x - thumbRadiusPx) / usableWidth).coerceIn(0f, 1f)
                            val nextVal = resolveValueFromFraction(rawFrac)
                            val nextBucket = (((nextVal - minVal) / span) * 20f).roundToInt()
                            if (nextBucket != lastHapticBucket) {
                                lastHapticBucket = nextBucket
                                performNexoHaptic(view, currentAppearance, NexoHapticEvent.SLIDER_STEP)
                            }
                            currentOnValueChange(nextVal)
                        }

                        updateAtX(down.position.x)
                        try {
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                if (!change.pressed) {
                                    change.consume()
                                    break
                                }
                                val dx = abs(change.position.x - down.position.x)
                                val dy = abs(change.position.y - down.position.y)
                                if (dx > 2f || dx >= dy) {
                                    change.consume()
                                    updateAtX(change.position.x)
                                }
                            }
                        } finally {
                            isDraggingState.value = false
                            currentOnValueChangeFinished?.invoke()
                        }
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            val activeTrackStartColor = primaryTop.copy(alpha = activeTrackAlpha)
            val activeTrackEndColor = primary.copy(alpha = activeTrackAlpha)
            val keyPointInactiveColor = colors.onSurfaceVariantActions.copy(alpha = 0.38f)
            val trackDrawMod = remember(
                trackHeightDp, thumbSizeDp, activeTrackStartColor, activeTrackEndColor,
                inactiveTrackColor, keyPointInactiveColor, showKeyPoints, keyPoints,
                minVal, span, dark, primary, enabled, isDraggingState, thumbScaleState, fractionState,
            ) {
                Modifier.drawWithCache {
                    val trackH = trackHeightDp.toPx().coerceIn(3.dp.toPx(), size.height * 0.65f)
                    val baseThumbR = (thumbSizeDp.toPx() * 0.5f).coerceAtLeast(trackH * 0.6f)
                    val startX = baseThumbR
                    val endX = (size.width - baseThumbR).coerceAtLeast(startX + 1f)
                    val usableW = endX - startX
                    val cy = size.height * 0.5f
                    val trackCorner = CornerRadius(trackH * 0.5f)
                    val activeTrackBrush = Brush.horizontalGradient(
                        colors = listOf(activeTrackStartColor, activeTrackEndColor),
                        startX = startX,
                        endX = endX,
                    )
                    val dotR = (trackH * 0.24f).coerceIn(1.2.dp.toPx(), 2.6.dp.toPx())
                    val shadowExpandPx = 1.2.dp.toPx()
                    val shadowOffsetY = 1.dp.toPx()
                    val minInnerDotR = 2.dp.toPx()
                    val dragStroke = Stroke(width = 1.8.dp.toPx())
                    val idleStroke = Stroke(width = 1.3.dp.toPx())
                    onDrawBehind {
                        val dragging = isDraggingState.value
                        val currentFraction = fractionState.value
                        val thumbR = (baseThumbR * thumbScaleState.value).coerceAtLeast(trackH * 0.6f)
                        val activeX = startX + usableW * currentFraction

                        drawRoundRect(
                            color = inactiveTrackColor,
                            topLeft = Offset(startX, cy - trackH * 0.5f),
                            size = Size(usableW, trackH),
                            cornerRadius = trackCorner,
                        )

                        val activeW = (activeX - startX).coerceAtLeast(trackH * 0.5f)
                        if (currentFraction > 0.002f) {
                            drawRoundRect(
                                brush = activeTrackBrush,
                                topLeft = Offset(startX, cy - trackH * 0.5f),
                                size = Size(activeW, trackH),
                                cornerRadius = trackCorner,
                            )
                        }

                        if (showKeyPoints && !keyPoints.isNullOrEmpty()) {
                            keyPoints.forEach { kp ->
                                val kpFrac = ((kp - minVal) / span).coerceIn(0f, 1f)
                                val kpX = startX + usableW * kpFrac
                                val covered = kpFrac <= currentFraction
                                drawCircle(
                                    color = if (covered) Color.White.copy(alpha = 0.78f) else keyPointInactiveColor,
                                    radius = dotR,
                                    center = Offset(kpX, cy),
                                )
                            }
                        }

                        val thumbCenter = Offset(activeX, cy)
                        drawCircle(
                            color = Color.Black.copy(alpha = if (dark) 0.36f else 0.14f),
                            radius = thumbR + shadowExpandPx,
                            center = Offset(thumbCenter.x, thumbCenter.y + shadowOffsetY),
                        )
                        drawCircle(
                            color = Color.White.copy(alpha = if (enabled) 1f else 0.65f),
                            radius = thumbR,
                            center = thumbCenter,
                        )
                        drawCircle(
                            color = primary.copy(alpha = if (enabled) (if (dragging) 0.95f else 0.72f) else 0.30f),
                            radius = thumbR,
                            center = thumbCenter,
                            style = if (dragging) dragStroke else idleStroke,
                        )
                        drawCircle(
                            color = primary.copy(alpha = if (enabled) 0.88f else 0.35f),
                            radius = (thumbR * 0.32f).coerceAtLeast(minInnerDotR),
                            center = thumbCenter,
                        )
                    }
                }
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(maxOf(26.dp, thumbSizeDp + 6.dp))
                    .then(trackDrawMod),
            )
        }
    }
}
