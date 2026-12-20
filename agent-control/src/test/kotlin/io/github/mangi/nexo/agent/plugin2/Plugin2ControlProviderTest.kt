package io.github.mangi.nexo.agent.plugin2

import io.github.mangi.nexo.agent.control.NexoControlDanger
import org.junit.Assert.*
import org.junit.Test

class Plugin2ControlProviderTest {
    @Test fun registeringControlsDoesNotStartRuntimeOrRelaxReloadConfirmation() {
        val provider = Plugin2ControlProvider(
            listPlugins = { error("list") },
            getPlugin = { _, _ -> error("get") },
            openPluginPage = { _, _, _ -> error("open") },
            executeTool = { _, _ -> error("execute") },
        )
        val controls = provider.capabilities().map { it.info }
        assertEquals(listOf("list", "get", "open", "permissions", "logs", "reload", "inspect", "audit"),
            controls.map { it.id.removePrefix("plugins.") })
        assertEquals("plugins.list", controls.single { it.canRead }.id)
        assertEquals("plugins.reload", controls.single { it.danger == NexoControlDanger.CONFIRM }.id)
        assertEquals(listOf("plugins.open", "plugins.inspect"),
            controls.filter { it.parameters.getJSONObject("properties").has("page_path") }.map { it.id })
    }
}
