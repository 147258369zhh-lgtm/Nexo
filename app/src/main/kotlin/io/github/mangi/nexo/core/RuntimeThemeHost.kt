package io.github.mangi.nexo.core

import androidx.compose.runtime.Composable
import io.github.mangi.nexo.data.model.AppearanceSettings

/** The application supplies presentation; runtime services do not import UI implementations. */
internal object RuntimeThemeHost {
    @Volatile
    private var renderer: @Composable (AppearanceSettings, @Composable () -> Unit) -> Unit = { _, content -> content() }

    @Volatile
    var notifyUser: (String, Boolean) -> Unit = { _, _ ->
        android.util.Log.w("RuntimeThemeHost", "Notice unavailable before host initialization")
    }

    @Volatile
    var notifyOverlay: (String) -> Unit = { notifyUser(it, false) }

    fun install(theme: @Composable (AppearanceSettings, @Composable () -> Unit) -> Unit) {
        renderer = theme
    }

    @Composable
    fun Content(appearance: AppearanceSettings, content: @Composable () -> Unit) {
        renderer(appearance, content)
    }
}
