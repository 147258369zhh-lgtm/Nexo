package io.github.mangi.nexo.ui.app

import androidx.compose.runtime.Composable
import androidx.compose.ui.text.font.FontFamily
import io.github.mangi.nexo.data.model.AppearanceFontFamily
import io.github.mangi.nexo.data.model.AppearanceSettings
import io.github.mangi.nexo.ui.components.NexoCleanSquareSans
import io.github.mangi.nexo.ui.components.NexoDengXianSc
import io.github.mangi.nexo.ui.components.NexoGeometricSans
import io.github.mangi.nexo.ui.components.NexoHarmonySansSc
import io.github.mangi.nexo.ui.components.NexoMonospace
import io.github.mangi.nexo.ui.components.NexoNotoSansSc
import io.github.mangi.nexo.ui.components.NexoOppoSans
import io.github.mangi.nexo.ui.screens.plugin2.ProvidePlugin2UiStyle
import io.github.zhh_lgtm.nexo.ui.foundation.NexoTheme

@Composable
fun AgentAppTheme(
    appearance: AppearanceSettings,
    applyInterfaceScale: Boolean,
    onResolvedDarkModeChange: (Boolean) -> Unit = {},
    content: @Composable () -> Unit,
) {
    NexoTheme(
        appearance = appearance,
        applyInterfaceScale = applyInterfaceScale,
        resolveFontFamily = ::fontFamilyForAppearance,
        onResolvedDarkModeChange = onResolvedDarkModeChange,
    ) {
        androidx.compose.foundation.layout.Box {
            ProvidePlugin2UiStyle(content)
            io.github.zhh_lgtm.nexo.ui.foundation.NexoNoticeHost()
        }
    }
}

internal fun fontFamilyForAppearance(preset: AppearanceFontFamily): FontFamily =
    when (preset) {
        AppearanceFontFamily.OPPO_SANS, AppearanceFontFamily.SANS_CLEAN_SQUARE -> NexoOppoSans
        AppearanceFontFamily.HARMONYOS_SANS, AppearanceFontFamily.SANS_GEOMETRIC_STD -> NexoHarmonySansSc
        AppearanceFontFamily.SYSTEM -> FontFamily.Default
        AppearanceFontFamily.NOTO_SANS_SC -> NexoNotoSansSc
        AppearanceFontFamily.DENGXIAN -> NexoDengXianSc
        AppearanceFontFamily.MONOSPACE -> NexoMonospace
    }
