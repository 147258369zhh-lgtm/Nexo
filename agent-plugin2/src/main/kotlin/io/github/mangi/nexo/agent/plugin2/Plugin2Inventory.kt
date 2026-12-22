package io.github.mangi.nexo.agent.plugin2

import android.content.Context

data class Plugin2InventorySnapshot(val records: List<Plugin2Record>, val safeMode: Boolean)

data class Plugin2SlotEntry(
    val plugin: Plugin2Record,
    val entry: Plugin2UiEntryRef,
)

data class Plugin2CommandEntry(
    val plugin: Plugin2Record,
    val command: Plugin2CommandRef,
)

data class Plugin2ScreenEntry(
    val plugin: Plugin2Record,
    val screen: Plugin2ScreenRef,
)

data class Plugin2SettingsTakeover(
    val appContext: Context,
    private val slotEntries: Map<String, List<Plugin2SlotEntry>>,
    val safeMode: Boolean,
    val records: List<Plugin2Record>,
    private val commands: List<Plugin2CommandEntry>,
    private val screens: Map<String, Plugin2ScreenEntry>,
    private val style: Plugin2StyleTokens?,
) {
    val activeStyleTokens get() = style.takeUnless { safeMode }
    val activeCommands get() = if (safeMode) emptyList() else commands
    fun activeScreen(target: String) = screens[target].takeUnless { safeMode }

    val entry: Plugin2ScreenEntry? get() = activeScreen(Plugin2ScreenTargets.SETTINGS)

    fun activeSlots(slot: String): List<Plugin2SlotEntry> = if (safeMode) emptyList() else slotEntries[slot].orEmpty()

    fun withSafeMode(enabled: Boolean) = copy(safeMode = enabled)
}
