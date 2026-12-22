package io.github.mangi.nexo.ui.screens.plugin2

import android.content.Context
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.statusBars
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.LaunchedEffect
import io.github.mangi.nexo.agent.plugin2.Plugin2SettingsTakeover
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.mangi.nexo.agent.plugin2.Plugin2Store
import io.github.mangi.nexo.agent.plugin2.Plugin2StyleTokens
import io.github.mangi.nexo.agent.plugin2.PluginThemeCssInjector
import io.github.mangi.nexo.ui.app.LocalNexoThemeTokens
import io.github.mangi.nexo.ui.navigation.AppRoute
import io.github.zhh_lgtm.nexo.kernel.api.PluginThemeTokens
import kotlin.math.roundToInt

internal val LocalPlugin2UiSnapshot = compositionLocalOf<Plugin2SettingsTakeover?> { null }
internal val LocalPlugin2UiStyle = compositionLocalOf<Plugin2StyleTokens?> { null }
internal val LocalPlugin2Navigator = staticCompositionLocalOf<((AppRoute) -> Unit)?> { null }

/**
 * Thread-safe live theme holder read by WebView callbacks (`shouldInterceptRequest` on IO thread,
 * `onPageCommitVisible` / `onPageFinished` / `ui.getContext` on main/bridge threads) so live
 * skin, dark-mode, and safe-area changes never serve stale tokens captured in `AndroidView(factory = ...)`.
 */
internal class LivePluginThemeState(
    initialTokens: PluginThemeTokens,
    initialRootCss: String,
    initialSafeTopPx: Int = 0,
    initialSafeBottomPx: Int = 0,
    initialAccentHex: String? = null,
) {
    @Volatile
    var tokens: PluginThemeTokens = initialTokens

    @Volatile
    var rootCss: String = initialRootCss

    @Volatile
    var safeTopPx: Int = initialSafeTopPx

    @Volatile
    var safeBottomPx: Int = initialSafeBottomPx

    @Volatile
    var accentHex: String? = initialAccentHex

    fun liveUpdateScript(): String = PluginThemeCssInjector.liveUpdateScript(
        tokens = tokens,
        safeTopPx = safeTopPx,
        safeBottomPx = safeBottomPx,
        accentHex = accentHex,
    )
}

@Composable
internal fun rememberPluginThemeTokens(): PluginThemeTokens {
    val themeTokens = LocalNexoThemeTokens.current
    return remember(themeTokens) { themeTokens.toPluginThemeTokens() }
}

@Composable
internal fun rememberLivePluginThemeState(
    isImmersive: Boolean = false,
    accentHex: String? = null,
): LivePluginThemeState {
    val tokens = rememberPluginThemeTokens()
    val density = LocalDensity.current
    val statusBarDp = with(density) { WindowInsets.statusBars.getTop(density).toDp().value.roundToInt() }
    val navBarDp = with(density) { WindowInsets.navigationBars.getBottom(density).toDp().value.roundToInt() }
    // Immersive pages reserve clearance for the top-right capsule pill; standard pages sit below SmallTopAppBar.
    val safeTopPx = if (isImmersive) maxOf(48, statusBarDp.coerceAtMost(56)) else 0
    val safeBottomPx = if (isImmersive) navBarDp.coerceIn(0, 48) else 0
    val rootCss = remember(tokens, safeTopPx, safeBottomPx, accentHex) {
        PluginThemeCssInjector.renderRootCss(
            tokens = tokens,
            safeTopPx = safeTopPx,
            safeBottomPx = safeBottomPx,
            accentHex = accentHex,
        )
    }
    val holder = remember { LivePluginThemeState(tokens, rootCss, safeTopPx, safeBottomPx, accentHex) }
    holder.tokens = tokens
    holder.rootCss = rootCss
    holder.safeTopPx = safeTopPx
    holder.safeBottomPx = safeBottomPx
    holder.accentHex = accentHex
    return holder
}

@Composable
internal fun ProvidePlugin2UiStyle(
    content: @Composable () -> Unit,
) {
    val context: Context = LocalContext.current.applicationContext
    LaunchedEffect(context) { Plugin2Store.awaitSettingsTakeover(context) }
    val inventory by remember { Plugin2Store.settingsTakeoverFlow() }.collectAsStateWithLifecycle()
    val current = inventory?.takeIf { it.appContext === context }
    CompositionLocalProvider(
        LocalPlugin2UiSnapshot provides current,
        LocalPlugin2UiStyle provides current?.activeStyleTokens,
        content = content,
    )
}
