package io.github.mangi.nexo.agent.plugin2

import android.app.Application
import io.github.mangi.nexo.ui.screens.capability.InventoryInputs
import io.github.mangi.nexo.ui.screens.capability.InventoryOwner
import io.github.mangi.nexo.ui.screens.capability.InventoryStatus
import io.github.mangi.nexo.ui.screens.capability.inventoryEntries
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class PluginInventorySnapshotTest {
    private val app get() = RuntimeEnvironment.getApplication()

    @Test fun missingStoreIsEmptyAndReadsDoNotInitializeIt() {
        assertTrue(Plugin2Store.inventorySnapshot(app).records.isEmpty())
        assertFalse(File(app.filesDir, "plugin2").exists())
    }

    @Test fun malformedRegistryIsUnavailable() {
        val registry = File(app.filesDir, "plugin2/registry.json")
        registry.parentFile!!.mkdirs()
        registry.writeText("""{"plugins":[{}]}""")
        assertTrue(runCatching { Plugin2Store.inventorySnapshot(app) }.isFailure)
    }

    @Test fun safeModeAndCircuitBreakerSurviveAutomaticDisable() = runBlocking {
        val id = "fixture.shared"
        val dir = File(app.cacheDir, "fixture-dev")
        Plugin2Scaffold.create(dir, id, "Fixture", "style-mod")
        val store = Plugin2Store(app)
        val record = store.recordPrivilegedApproval(store.installFromDirectory(dir), granted = true)
        fun entries() = inventoryEntries(InventoryInputs(plugin2 = Plugin2Store.inventorySnapshot(app)), 1L)
        assertEquals(InventoryStatus.ENABLED, entries().single { it.owner == InventoryOwner.PLUGIN2 }.status)
        store.setSafeMode(true)
        assertEquals(InventoryStatus.BLOCKED, entries().single { it.owner == InventoryOwner.PLUGIN2 }.status)
        store.setSafeMode(false)
        repeat(3) { store.recordFailure(record, "fixture failure") }
        val rows = entries()
        assertEquals(1, rows.map { it.key }.distinct().size)
        assertEquals(InventoryStatus.BLOCKED, rows.single { it.owner == InventoryOwner.PLUGIN2 }.status)
    }
}
