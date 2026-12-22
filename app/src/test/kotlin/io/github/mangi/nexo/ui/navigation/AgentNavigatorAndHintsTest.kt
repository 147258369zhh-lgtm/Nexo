package io.github.mangi.nexo.ui.navigation

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import top.yukonga.miuix.kmp.nav.core.navBackStackOf

class AgentNavigatorAndHintsTest {

    @After
    fun tearDown() {
        SettingsNavigationHints.clearForTests()
    }

    @Test
    fun pushExistingRoutePopsBackToItInsteadOfSilentDeadClick() {
        val backStack = navBackStackOf(AppRoute.Home)
        val navigator = AgentNavigator(backStack)

        navigator.push(AppRoute.Terminal)
        navigator.push(AppRoute.LinuxEnvironment)
        assertEquals(
            listOf(AppRoute.Home, AppRoute.Terminal, AppRoute.LinuxEnvironment),
            backStack.toList(),
        )

        // Pushing Terminal while already in the back stack must return cleanly to Terminal.
        navigator.push(AppRoute.Terminal)
        assertEquals(listOf(AppRoute.Home, AppRoute.Terminal), backStack.toList())
        assertEquals(AppRoute.Terminal, navigator.current())

        // Re-pushing LinuxEnvironment afterwards works cleanly again.
        navigator.push(AppRoute.LinuxEnvironment)
        assertEquals(
            listOf(AppRoute.Home, AppRoute.Terminal, AppRoute.LinuxEnvironment),
            backStack.toList(),
        )
    }

    @Test
    fun pushLocalModelsFromSpeechSynthesisUnwindsCleanly() {
        val backStack = navBackStackOf(AppRoute.Home)
        val navigator = AgentNavigator(backStack)

        navigator.push(AppRoute.Settings)
        navigator.push(AppRoute.LocalModels)
        navigator.push(AppRoute.SpeechSynthesis)
        navigator.push(AppRoute.LocalModels)

        assertEquals(
            listOf(AppRoute.Home, AppRoute.Settings, AppRoute.LocalModels),
            backStack.toList(),
        )
    }

    @Test
    fun pushCurrentTopRouteIsNoOpAndPushHomeUnwindsToRoot() {
        val backStack = navBackStackOf(AppRoute.Home)
        val navigator = AgentNavigator(backStack)

        navigator.push(AppRoute.Tools)
        navigator.push(AppRoute.Tools)
        assertEquals(listOf(AppRoute.Home, AppRoute.Tools), backStack.toList())

        navigator.push(AppRoute.About)
        navigator.push(AppRoute.Home)
        assertEquals(listOf(AppRoute.Home), backStack.toList())
    }

    @Test
    fun settingsNavigationHintsAreConsumeOnceAndClamped() {
        assertNull(SettingsNavigationHints.consumePermissionsTab())
        SettingsNavigationHints.requestPermissionsTab(SettingsNavigationHints.PERMISSIONS_TAB_APPROVAL)
        assertEquals(SettingsNavigationHints.PERMISSIONS_TAB_APPROVAL, SettingsNavigationHints.consumePermissionsTab())
        assertNull(SettingsNavigationHints.consumePermissionsTab())

        SettingsNavigationHints.requestPermissionsTab(99)
        assertEquals(SettingsNavigationHints.PERMISSIONS_TAB_TOOLS, SettingsNavigationHints.consumePermissionsTab())

        SettingsNavigationHints.requestAppearanceTab(SettingsNavigationHints.APPEARANCE_TAB_FONT_MOTION)
        assertEquals(SettingsNavigationHints.APPEARANCE_TAB_FONT_MOTION, SettingsNavigationHints.consumeAppearanceTab())
        assertNull(SettingsNavigationHints.consumeAppearanceTab())

        SettingsNavigationHints.requestAppearanceTab(-5)
        assertEquals(SettingsNavigationHints.APPEARANCE_TAB_COLOR_MATERIAL, SettingsNavigationHints.consumeAppearanceTab())
    }
}
