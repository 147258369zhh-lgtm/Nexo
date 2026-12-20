package io.github.mangi.nexo.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.nexo.data.model.AppearanceSettings
import io.github.mangi.nexo.data.model.AppearanceSkin
import io.github.mangi.nexo.data.model.AppearanceThemeMode
import io.github.mangi.nexo.data.repository.AppearanceSettingsRepository
import io.github.mangi.nexo.ui.app.LocalAppearanceLivePreviewSetter
import io.github.mangi.nexo.ui.app.LocalAppearanceSettings
import io.github.mangi.nexo.ui.app.LocalNexoThemeTokens
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import io.github.zhh_lgtm.nexo.ui.foundation.canonicalAppearanceSkin
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * Compact Apple-grade inline theme skin (Classic / Liquid Glass) and light/dark mode selector.
 * Mounted inside SettingsScreen under `section_general` without touching SettingsScreen storage wiring.
 */
@Composable
fun ThemeSkinSelectorCard(
    onOpenFullAppearance: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val appearance = LocalAppearanceSettings.current
    val previewSetter = LocalAppearanceLivePreviewSetter.current
    val view = LocalView.current
    ThemeSkinSelectorCard(
        appearance = appearance,
        onSelectSkin = { targetSkin ->
            if (canonicalAppearanceSkin(appearance.skin) != targetSkin) {
                performNexoHaptic(view, appearance, NexoHapticEvent.SWITCH)
                val next = appearance.copy(skin = targetSkin)
                previewSetter?.invoke(next)
                AppearanceSettingsRepository.saveAppearanceChange { it.copy(skin = targetSkin) }
            }
        },
        onSelectThemeMode = { targetMode ->
            if (appearance.themeMode != targetMode) {
                performNexoHaptic(view, appearance, NexoHapticEvent.TAP)
                val next = appearance.copy(themeMode = targetMode)
                previewSetter?.invoke(next)
                AppearanceSettingsRepository.saveAppearanceChange { it.copy(themeMode = targetMode) }
            }
        },
        onOpenFullAppearance = onOpenFullAppearance,
        modifier = modifier,
    )
}

/** Pure stateless overload for direct Compose / Robolectric testing and previews. */
@Composable
fun ThemeSkinSelectorCard(
    appearance: AppearanceSettings,
    onSelectSkin: (AppearanceSkin) -> Unit,
    onSelectThemeMode: (AppearanceThemeMode) -> Unit,
    onOpenFullAppearance: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val themeTokens = LocalNexoThemeTokens.current
    val colors = MiuixTheme.colorScheme
    val activeSkin = canonicalAppearanceSkin(appearance.skin)
    val outerRadius = themeTokens.radius.card
    val tileRadius = themeTokens.radius.innerFor(outerRadius, 8.dp)

    Column(
        modifier = modifier
            .fillMaxWidth()
            .testTag("theme_skin_selector_card")
            .nexoSettingsSurfaceFill(cornerRadius = outerRadius)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            NexoIconTile(
                icon = NexoIcons.Palette,
                tone = NexoIconTone.MEMORY,
                size = 24.dp,
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "外观与材质",
                    style = MiuixTheme.textStyles.title4.copy(
                        fontWeight = FontWeight.SemiBold,
                        letterSpacing = themeTokens.typography.titleLetterSpacing,
                    ),
                    color = colors.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = if (activeSkin == AppearanceSkin.LIQUID_GLASS) {
                        "液态玻璃 · 通透高光质感"
                    } else {
                        "经典纯白 · 清爽极简层次"
                    },
                    style = MiuixTheme.textStyles.footnote1,
                    color = colors.onSurfaceVariantSummary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .background(themeTokens.surface.nestedWell)
                    .border(
                        width = themeTokens.border.hairlineWidth,
                        color = themeTokens.border.hairlineColor,
                        shape = RoundedCornerShape(50),
                    )
                    .clickable(role = Role.Button, onClick = onOpenFullAppearance)
                    .padding(horizontal = 10.dp, vertical = 5.dp)
                    .testTag("theme_skin_open_full"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = "高级定制",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    color = colors.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Icon(
                    imageVector = NexoIcons.MirroredKeyboardArrowRight,
                    contentDescription = null,
                    tint = colors.primary,
                    modifier = Modifier.size(14.dp),
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            SkinPreviewTile(
                title = "经典",
                subtitle = "纯净极简",
                selected = activeSkin == AppearanceSkin.CLASSIC,
                isGlassPreview = false,
                isDark = themeTokens.isDark,
                cornerRadius = tileRadius,
                onClick = { onSelectSkin(AppearanceSkin.CLASSIC) },
                modifier = Modifier
                    .weight(1f)
                    .testTag("theme_skin_classic"),
            )
            SkinPreviewTile(
                title = "液态玻璃",
                subtitle = "通透折光",
                selected = activeSkin == AppearanceSkin.LIQUID_GLASS,
                isGlassPreview = true,
                isDark = themeTokens.isDark,
                cornerRadius = tileRadius,
                onClick = { onSelectSkin(AppearanceSkin.LIQUID_GLASS) },
                modifier = Modifier
                    .weight(1f)
                    .testTag("theme_skin_liquid_glass"),
            )
        }

        NexoHairlineDivider(startInset = 2.dp, endInset = 2.dp)

        ThemeModeSegmentStrip(
            selectedMode = appearance.themeMode,
            onSelectMode = onSelectThemeMode,
            innerRadius = themeTokens.radius.innerFor(tileRadius, 2.dp),
        )
    }
}

@Composable
private fun SkinPreviewTile(
    title: String,
    subtitle: String,
    selected: Boolean,
    isGlassPreview: Boolean,
    isDark: Boolean,
    cornerRadius: androidx.compose.ui.unit.Dp,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalNexoThemeTokens.current
    val colors = MiuixTheme.colorScheme
    val shape = RoundedCornerShape(cornerRadius)
    val borderColor by animateColorAsState(
        targetValue = if (selected) colors.primary else tokens.border.hairlineColor,
        animationSpec = NexoMotion.standard(),
        label = "skin-tile-border",
    )
    val borderWidth = if (selected) 1.5.dp else tokens.border.hairlineWidth
    val swatchBrush = when {
        isGlassPreview && isDark -> Brush.linearGradient(
            listOf(Color(0xFF1A2540), Color(0xFF131926), Color(0xFF22304C)),
        )
        isGlassPreview -> Brush.linearGradient(
            listOf(Color(0xFFE7F0FF), Color(0xFFF6F9FF), Color(0xFFEDE8FF)),
        )
        isDark -> Brush.linearGradient(listOf(Color(0xFF0F1115), Color(0xFF1A1D24)))
        else -> Brush.linearGradient(listOf(Color(0xFFF5F6F8), Color(0xFFFFFFFF)))
    }

    Column(
        modifier = modifier
            .nexoTactileBounce(pressedScale = 0.968f, label = "skin-tile-$title")
            .clip(shape)
            .background(tokens.surface.nestedWell)
            .border(borderWidth, borderColor, shape)
            .semantics { this.selected = selected }
            .clickable(role = Role.RadioButton, onClick = onClick)
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(44.dp)
                .clip(RoundedCornerShape(tokens.radius.innerFor(cornerRadius, 4.dp)))
                .background(swatchBrush)
                .border(
                    width = 0.5.dp,
                    color = if (isGlassPreview) {
                        Color.White.copy(alpha = if (isDark) 0.28f else 0.85f)
                    } else {
                        tokens.border.hairlineColor
                    },
                    shape = RoundedCornerShape(tokens.radius.innerFor(cornerRadius, 4.dp)),
                )
                .padding(horizontal = 8.dp, vertical = 7.dp),
        ) {
            Box(
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .fillMaxWidth(0.68f)
                    .height(14.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(
                        if (isGlassPreview) {
                            Color.White.copy(alpha = if (isDark) 0.16f else 0.62f)
                        } else if (isDark) {
                            Color(0xFF282D3B)
                        } else {
                            Color.White
                        },
                    ),
            )
            Icon(
                imageVector = if (isGlassPreview) NexoIcons.AutoAwesome else NexoIcons.Layers,
                contentDescription = null,
                tint = if (selected) colors.primary else colors.onSurfaceVariantSummary,
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .size(16.dp),
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = subtitle,
                    fontSize = 11.5.sp,
                    color = colors.onSurfaceVariantSummary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (selected) {
                Spacer(Modifier.width(4.dp))
                Box(
                    modifier = Modifier
                        .size(18.dp)
                        .clip(CircleShape)
                        .background(colors.primary),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = NexoIcons.Check,
                        contentDescription = null,
                        tint = tokens.onAccent,
                        modifier = Modifier.size(12.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun ThemeModeSegmentStrip(
    selectedMode: AppearanceThemeMode,
    onSelectMode: (AppearanceThemeMode) -> Unit,
    innerRadius: androidx.compose.ui.unit.Dp,
) {
    val tokens = LocalNexoThemeTokens.current
    val colors = MiuixTheme.colorScheme
    val outerShape = RoundedCornerShape(innerRadius)
    val pillShape = RoundedCornerShape(tokens.radius.innerFor(innerRadius, 3.dp))
    val modes = listOf(
        Triple(AppearanceThemeMode.SYSTEM, "跟随系统", "theme_mode_system"),
        Triple(AppearanceThemeMode.LIGHT, "浅色", "theme_mode_light"),
        Triple(AppearanceThemeMode.DARK, "深色", "theme_mode_dark"),
    )

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(outerShape)
            .background(tokens.surface.nestedWell)
            .border(tokens.border.hairlineWidth, tokens.border.hairlineColor, outerShape)
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        modes.forEach { (mode, label, tag) ->
            val isSelected = selectedMode == mode
            val bgColor by animateColorAsState(
                targetValue = if (isSelected) tokens.surface.control else Color.Transparent,
                animationSpec = NexoMotion.standard(),
                label = "theme-mode-bg-$tag",
            )
            val textColor by animateColorAsState(
                targetValue = if (isSelected) colors.onSurface else colors.onSurfaceVariantSummary,
                animationSpec = NexoMotion.standard(),
                label = "theme-mode-fg-$tag",
            )
            Box(
                modifier = Modifier
                    .weight(1f)
                    .testTag(tag)
                    .clip(pillShape)
                    .background(bgColor)
                    .then(
                        if (isSelected) {
                            Modifier.border(tokens.border.hairlineWidth, tokens.border.hairlineColor, pillShape)
                        } else {
                            Modifier
                        },
                    )
                    .semantics { selected = isSelected }
                    .clickable(role = Role.RadioButton) { onSelectMode(mode) }
                    .padding(vertical = 7.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = label,
                    fontSize = 12.5.sp,
                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                    color = textColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
