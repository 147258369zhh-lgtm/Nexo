package io.github.mangi.nexo.agent.model

import android.content.ComponentCallbacks2

object LocalModelMemoryTrimPolicy {
    @Suppress("DEPRECATION")
    fun isCritical(level: Int): Boolean =
        level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
            level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE

    @Suppress("DEPRECATION")
    fun isBackgroundTrim(level: Int): Boolean = level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND

    @Suppress("DEPRECATION")
    fun isUiHidden(level: Int): Boolean = level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN

    fun isBackgroundOrUiHidden(level: Int): Boolean = isUiHidden(level) || isBackgroundTrim(level)
}
