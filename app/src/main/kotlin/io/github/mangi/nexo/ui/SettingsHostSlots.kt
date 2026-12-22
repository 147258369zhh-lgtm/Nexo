package io.github.mangi.nexo.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.data.model.AppearanceDividerInset
import io.github.mangi.nexo.ui.app.LocalAppearanceSettings
import io.github.mangi.nexo.ui.components.MiuixScaffoldPage
import io.github.mangi.nexo.ui.components.NexoIconTile
import io.github.mangi.nexo.ui.components.NexoIconTone
import io.github.mangi.nexo.ui.components.NexoInputField
import io.github.mangi.nexo.ui.components.NexoSettingsArrowPreference
import io.github.mangi.nexo.ui.components.NexoSettingsGroup
import io.github.mangi.nexo.ui.components.NexoSettingsSectionTitle
import io.github.mangi.nexo.ui.components.NexoStatusPill
import io.github.mangi.nexo.ui.components.NexoStatusTone
import io.github.mangi.nexo.ui.components.StatusWarning
import io.github.mangi.nexo.ui.components.nexoSettingsSurfaceFill
import io.github.mangi.nexo.ui.components.resolveSettingsDividerStartInset
import io.github.mangi.nexo.ui.navigation.EntryBackHandler
import io.github.zhh_lgtm.nexo.ui.settings.SettingsSlots
import io.github.zhh_lgtm.nexo.ui.settings.SettingsTint

internal object SettingsHostSlots : SettingsSlots {
    @Composable
    override fun BackHandler(enabled: Boolean, onBack: () -> Unit) = EntryBackHandler(enabled, onBack)

    @Composable
    override fun Page(
        state: LazyListState,
        onBack: () -> Unit,
        search: @Composable () -> Unit,
        background: @Composable (Dp) -> Unit,
        content: LazyListScope.() -> Unit,
    ) = MiuixScaffoldPage(
        title = stringResource(R.string.ui_set_up_7debf9),
        onBack = onBack,
        listState = state,
        aboveContent = search,
        listBackground = background,
        content = content,
    )

    @Composable
    override fun Input(
        query: String,
        onQueryChange: (String) -> Unit,
        onSearch: () -> Unit,
        modifier: Modifier,
        label: String,
        leadingIcon: @Composable () -> Unit,
        trailingIcon: (@Composable () -> Unit)?,
    ) = NexoInputField(
        query = query,
        onQueryChange = onQueryChange,
        onSearch = { onSearch() },
        expanded = false,
        onExpandedChange = {},
        modifier = modifier,
        label = label,
        leadingIcon = leadingIcon,
        trailingIcon = trailingIcon,
    )

    @Composable
    override fun Header(title: String) = SettingsSectionHeader(title)

    @Composable
    override fun Surface() = Box(Modifier.nexoSettingsSurfaceFill())

    @Composable
    override fun DividerInset(hasIcon: Boolean): Dp? {
        val appearance = LocalAppearanceSettings.current
        if (appearance.dividerInsetMode == AppearanceDividerInset.HIDDEN) return null
        return resolveSettingsDividerStartInset(appearance.dividerInsetMode, hasIcon, appearance.iconSizeDp)
    }

    @Composable
    override fun Tile(icon: ImageVector, tint: SettingsTint) = SettingsIcon(
        icon,
        when (tint) {
            SettingsTint.Blue -> SettingsIconColors.Blue
            SettingsTint.Orange -> SettingsIconColors.Orange
            SettingsTint.Green -> SettingsIconColors.Green
            SettingsTint.Yellow -> SettingsIconColors.Yellow
        },
    )

    @Composable
    override fun Badge(text: String, warning: Boolean, modifier: Modifier) = NexoStatusPill(
        text, modifier, if (warning) NexoStatusTone.Warning else NexoStatusTone.Neutral,
    )

    @Composable
    override fun Arrow(
        title: String,
        summary: String?,
        startAction: (@Composable () -> Unit)?,
        endActions: (@Composable RowScope.() -> Unit)?,
        onClick: () -> Unit,
    ) = NexoSettingsArrowPreference(
        title = title,
        summary = summary,
        startAction = startAction,
        endActions = endActions,
        onClick = onClick,
    )
}

internal object SettingsIconColors {
    val Blue = NexoIconTone.MODEL.accent
    val Green = NexoIconTone.SYSTEM.accent
    val Orange = NexoIconTone.MEMORY.accent
    val Yellow = StatusWarning
    val Automation = NexoIconTone.AUTOMATION.accent
    val Tool = NexoIconTone.TOOL.accent
    val Data = NexoIconTone.DATA.accent
    val System = NexoIconTone.SYSTEM.accent
}

@Composable
internal fun SettingsGroupCard(content: @Composable () -> Unit) = NexoSettingsGroup(content = content)

@Composable
internal fun SettingsIcon(icon: ImageVector, tint: Color, enabled: Boolean = true) {
    NexoIconTile(icon = icon, modifier = Modifier.padding(end = 4.dp), accentColor = tint, enabled = enabled)
}

@Composable
internal fun SettingsSectionHeader(title: String) = NexoSettingsSectionTitle(title)
