package io.github.mangi.nexo.ui.app

import androidx.compose.runtime.Composable
import io.github.mangi.nexo.ui.navigation.AppRoute
import io.github.zhh_lgtm.nexo.ui.foundation.NexoPageMotionScope
import top.yukonga.miuix.kmp.nav.core.LocalNavTransitionScope
import top.yukonga.miuix.kmp.nav.core.NavEntryBuilder
import top.yukonga.miuix.kmp.nav.transition.NavSwipeDirection
import top.yukonga.miuix.kmp.nav.transition.NavTransition

/** Read the entry locals inside Miuix's content callback, after it installs the route owner. */
internal inline fun <reified T : AppRoute> NavEntryBuilder.nexoPageEntry(
    swipeDismiss: NavSwipeDirection? = null,
    transition: NavTransition? = null,
    crossinline content: @Composable (T) -> Unit,
) {
    entry<T>(swipeDismiss = swipeDismiss, transition = transition) { route ->
        NexoPageMotionScope(transitioning = LocalNavTransitionScope.current?.isRunning == true) {
            content(route)
        }
    }
}
