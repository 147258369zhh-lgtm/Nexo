package io.github.mangi.nexo.agent.plugin2

import android.content.Context
import android.content.res.Configuration
import io.github.mangi.nexo.data.model.AppearanceThemeMode
import io.github.mangi.nexo.data.repository.AppearanceSettingsRepository
import io.github.zhh_lgtm.nexo.kernel.api.PluginThemeTokens

internal data class BlockedExternalResourceNotice(
    val host: String,
    val reasonCode: String,
    val count: Int = 1,
)

internal val Plugin2PageInspector = Plugin2PageInspection(
    sources = { Plugin2RuntimeManager.get(it) },
    resolveInspectThemeTokens = ::resolveInspectThemeTokens,
)

private fun resolveInspectThemeTokens(appContext: Context): PluginThemeTokens {
    val snapshot = AppearanceSettingsRepository.startupSnapshot()
    val systemDark = (appContext.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
        Configuration.UI_MODE_NIGHT_YES
    val isDark = when (snapshot?.themeMode) {
        AppearanceThemeMode.DARK -> true
        AppearanceThemeMode.LIGHT -> false
        else -> systemDark
    }
    return if (snapshot?.skin?.isGlass == true) {
        PluginThemeTokens.defaultLiquidGlass(isDark = isDark)
    } else {
        PluginThemeTokens.defaultClassic(isDark = isDark)
    }
}
