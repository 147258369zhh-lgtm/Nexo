package io.github.mangi.nexo.ui.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AddTask
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Forum
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.ui.app.LocalAppearanceSettings
import io.github.mangi.nexo.ui.app.LocalNexoThemeTokens
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * Small-screen compact summary card for long meeting speeches and moderator summaries.
 * Displays role pill, length/code indicator, 1-line thesis + up to 2 takeaways by default,
 * with instant 120Hz tap-to-expand full markdown content and zero per-frame relayout jank.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MeetingCompactSpeechCard(
    digest: MeetingSpeechDigest?,
    roleBadge: String?,
    isSummary: Boolean,
    previewLines: Int?,
    rawContent: String,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    onExtractTask: (() -> Unit)? = null,
    expandedContent: @Composable () -> Unit,
    modifier: Modifier = Modifier,
) {
    val themeTokens = LocalNexoThemeTokens.current
    val colors = MiuixTheme.colorScheme
    val hasWallpaper = hasActiveChatWallpaper(LocalAppearanceSettings.current)
    val cardRadius = themeTokens.radius.md
    val cardShape = remember(cardRadius) { RoundedCornerShape(cardRadius) }
    val headerClipShape = remember(cardRadius) { RoundedCornerShape(themeTokens.radius.innerFor(cardRadius, 6.dp)) }
    val pillShape = remember { RoundedCornerShape(50) }
    val badgeLabel = roleBadge?.takeIf { it.isNotBlank() }
        ?: if (isSummary) "主持人 · 总结汇总" else "专家观点"
    val badgeAccent = if (isSummary) colors.primary else NexoIconTone.AUTOMATION.accent
    val isGlass = io.github.mangi.nexo.ui.app.LocalNexoDesignTokens.current.skin.isGlass
    val cardBackground = remember(colors.surfaceContainer, badgeAccent, isSummary, themeTokens.isDark) {
        if (isSummary) {
            lerp(colors.surfaceContainer, badgeAccent, if (themeTokens.isDark) 0.10f else 0.05f)
        } else {
            colors.surfaceContainer
        }
    }
    val cardBorderColor = if (isSummary) {
        badgeAccent.copy(alpha = if (themeTokens.isDark) 0.40f else 0.28f)
    } else {
        themeTokens.border.hairlineColor
    }
    val chevronRotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = tween(durationMillis = 160),
        label = "meeting_compact_chevron",
    )

    Column(
        modifier = modifier
            .fillMaxWidth()
            .testTag("meeting_compact_card")
            .then(
                if (isGlass) {
                    Modifier.nexoGlassSurface(
                        cornerRadius = cardRadius,
                        accent = badgeAccent,
                        elevated = isSummary,
                        selected = isSummary,
                        shadowElevation = if (isSummary) 3.dp else 1.5.dp,
                        refract = isSummary,
                    )
                } else {
                    Modifier
                        .clip(cardShape)
                        .background(cardBackground, cardShape)
                        .border(width = themeTokens.border.hairlineWidth, color = cardBorderColor, shape = cardShape)
                },
            )
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(headerClipShape)
                .clickable(role = Role.Button, onClick = onToggleExpanded),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .clip(pillShape)
                        .background(badgeAccent.copy(alpha = if (themeTokens.isDark) 0.22f else 0.11f))
                        .border(
                            width = themeTokens.border.hairlineWidth,
                            color = badgeAccent.copy(alpha = if (themeTokens.isDark) 0.36f else 0.24f),
                            shape = pillShape,
                        )
                        .padding(horizontal = 8.5.dp, vertical = 3.5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(
                        imageVector = if (isSummary) Icons.Rounded.AutoAwesome else Icons.Rounded.Forum,
                        contentDescription = null,
                        tint = badgeAccent,
                        modifier = Modifier.size(11.5.dp),
                    )
                    Text(
                        text = badgeLabel,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        letterSpacing = themeTokens.typography.labelLetterSpacing,
                        color = badgeAccent,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                digest?.let { info ->
                    val charCountLabel = remember(info.charCount) {
                        if (info.charCount >= 1000) {
                            "约 ${"%.1f".format(info.charCount / 1000f)}k 字"
                        } else {
                            "约 ${info.charCount} 字"
                        }
                    }
                    Row(
                        modifier = Modifier
                            .clip(pillShape)
                            .background(themeTokens.surface.nestedWell)
                            .border(
                                width = themeTokens.border.hairlineWidth,
                                color = themeTokens.border.hairlineColor,
                                shape = pillShape,
                            )
                            .padding(horizontal = 7.5.dp, vertical = 3.5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        if (info.hasCodeBlock) {
                            Icon(
                                imageVector = Icons.Rounded.Code,
                                contentDescription = null,
                                tint = colors.onSurfaceVariantSummary,
                                modifier = Modifier.size(11.dp),
                            )
                        }
                        Text(
                            text = charCountLabel,
                            fontSize = 11.sp,
                            color = colors.onSurfaceVariantSummary,
                            maxLines = 1,
                        )
                    }
                }
            }

            Row(
                modifier = Modifier
                    .testTag("meeting_compact_toggle")
                    .heightIn(min = 36.dp)
                    .clip(pillShape)
                    .background(colors.primary.copy(alpha = if (themeTokens.isDark) 0.22f else 0.12f))
                    .border(
                        width = 0.85.dp,
                        color = colors.primary.copy(alpha = if (themeTokens.isDark) 0.45f else 0.30f),
                        shape = pillShape,
                    )
                    .clickable(role = Role.Button, onClick = onToggleExpanded)
                    .padding(horizontal = 12.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = if (digest == null) {
                        stringResource(
                            if (expanded) R.string.conversation_message_collapse
                            else R.string.conversation_message_expand,
                        )
                    } else if (expanded) {
                        "收起"
                    } else {
                        "展开全文"
                    },
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Icon(
                    imageVector = Icons.Rounded.ExpandMore,
                    contentDescription = null,
                    tint = colors.primary,
                    modifier = Modifier
                        .size(16.dp)
                        .graphicsLayer { rotationZ = chevronRotation },
                )
            }
        }

        if (!expanded) {
            when {
                previewLines == 0 -> {
                    digest?.thesis?.takeIf { it.isNotBlank() }?.let { headline ->
                        Text(
                            text = headline,
                            style = MiuixTheme.textStyles.footnote1.copy(fontWeight = FontWeight.Medium),
                            color = colors.onSurfaceVariantSummary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.testTag("meeting_compact_thesis"),
                        )
                    }
                }
                digest != null -> {
                    val accentBarColor = badgeAccent.copy(alpha = 0.55f)
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(role = Role.Button, onClick = onToggleExpanded)
                            .then(
                                if (isSummary) {
                                    Modifier
                                        .drawBehind {
                                            val barW = 2.5.dp.toPx()
                                            val corner = barW / 2f
                                            drawRoundRect(
                                                color = accentBarColor,
                                                topLeft = Offset(0f, 1.dp.toPx()),
                                                size = Size(barW, (size.height - 2.dp.toPx()).coerceAtLeast(barW)),
                                                cornerRadius = CornerRadius(corner, corner),
                                            )
                                        }
                                        .padding(start = 12.dp)
                                } else {
                                    Modifier
                                },
                            ),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = digest.thesis,
                            style = MiuixTheme.textStyles.body1.copy(
                                fontWeight = FontWeight.SemiBold,
                                letterSpacing = themeTokens.typography.titleLetterSpacing,
                            ),
                            color = colors.onSurface,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.testTag("meeting_compact_thesis"),
                        )
                        digest.takeaways.forEach { bullet ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.Top,
                                horizontalArrangement = Arrangement.spacedBy(7.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .padding(top = 7.dp)
                                        .size(4.5.dp)
                                        .clip(CircleShape)
                                        .background(badgeAccent.copy(alpha = 0.72f)),
                                )
                                Text(
                                    text = bullet,
                                    style = MiuixTheme.textStyles.body2,
                                    color = colors.onSurfaceVariantSummary,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }
                }
                previewLines != null && previewLines > 0 -> {
                    Text(
                        text = rawContent,
                        style = MiuixTheme.textStyles.body1,
                        color = colors.onSurface,
                        maxLines = previewLines,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(role = Role.Button, onClick = onToggleExpanded),
                    )
                }
            }
        } else {
            NexoHairlineDivider(startInset = 0.dp, endInset = 0.dp)
            expandedContent()
        }

        val hasSummaryActions = isSummary && rawContent.isNotBlank() && onExtractTask != null
        if (hasSummaryActions || (expanded && digest != null)) {
            NexoHairlineDivider(startInset = 0.dp, endInset = 0.dp)
            FlowRow(
                modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (hasSummaryActions) {
                    onExtractTask?.let { extract ->
                        MeetingSummaryDockButton(
                            label = "提取为自动任务",
                            icon = Icons.Rounded.AddTask,
                            accent = NexoIconTone.AUTOMATION.accent,
                            primary = true,
                            onClick = extract,
                        )
                    }
                }
                if (expanded && digest != null) {
                    MeetingSummaryDockButton(
                        label = "收起全文",
                        icon = Icons.Rounded.ExpandLess,
                        accent = colors.onSurfaceVariantSummary,
                        primary = false,
                        onClick = onToggleExpanded,
                    )
                }
            }
        }
    }
}

@Composable
private fun MeetingSummaryDockButton(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    accent: androidx.compose.ui.graphics.Color,
    primary: Boolean,
    onClick: () -> Unit,
) {
    val themeTokens = LocalNexoThemeTokens.current
    val dark = themeTokens.isDark
    val pillShape = remember { RoundedCornerShape(12.dp) }
    val bg = when {
        primary -> accent.copy(alpha = if (dark) 0.22f else 0.12f)
        else -> themeTokens.surface.nestedWell
    }
    val borderColor = when {
        primary -> accent.copy(alpha = if (dark) 0.44f else 0.28f)
        else -> themeTokens.border.hairlineColor.copy(alpha = 0.9f)
    }
    Row(
        modifier = Modifier
            .heightIn(min = 36.dp)
            .clip(pillShape)
            .background(bg, pillShape)
            .border(width = 0.8.dp, color = borderColor, shape = pillShape)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = if (primary) accent else MiuixTheme.colorScheme.onSurfaceVariantSummary,
            modifier = Modifier.size(15.dp),
        )
        Text(
            text = label,
            fontSize = 12.5.sp,
            fontWeight = if (primary) FontWeight.SemiBold else FontWeight.Medium,
            color = if (primary) accent else MiuixTheme.colorScheme.onSurface,
            maxLines = 1,
        )
    }
}
