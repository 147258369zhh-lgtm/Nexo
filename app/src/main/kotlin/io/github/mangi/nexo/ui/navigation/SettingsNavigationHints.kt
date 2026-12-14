package io.github.mangi.nexo.ui.navigation

import java.util.concurrent.atomic.AtomicReference

/**
 * Process-local tab target handoff for singleton [AppRoute] destinations so callers can
 * direct Settings and Search clicks to an exact sub-tab without breaking `data object` routes.
 */
internal object SettingsNavigationHints {
    const val PERMISSIONS_TAB_SYSTEM = 0
    const val PERMISSIONS_TAB_APPROVAL = 1
    const val PERMISSIONS_TAB_TOOLS = 2

    const val APPEARANCE_TAB_COLOR_MATERIAL = 0
    const val APPEARANCE_TAB_LIST_ICONS = 1
    const val APPEARANCE_TAB_CONTROLS_POPUP = 2
    const val APPEARANCE_TAB_FONT_MOTION = 3

    private val pendingPermissionsTab = AtomicReference<Int?>(null)
    private val pendingAppearanceTab = AtomicReference<Int?>(null)

    fun requestPermissionsTab(tab: Int) {
        pendingPermissionsTab.set(tab.coerceIn(PERMISSIONS_TAB_SYSTEM, PERMISSIONS_TAB_TOOLS))
    }

    fun consumePermissionsTab(): Int? = pendingPermissionsTab.getAndSet(null)

    fun requestAppearanceTab(tab: Int) {
        pendingAppearanceTab.set(tab.coerceIn(APPEARANCE_TAB_COLOR_MATERIAL, APPEARANCE_TAB_FONT_MOTION))
    }

    fun consumeAppearanceTab(): Int? = pendingAppearanceTab.getAndSet(null)

    internal fun clearForTests() {
        pendingPermissionsTab.set(null)
        pendingAppearanceTab.set(null)
    }
}
