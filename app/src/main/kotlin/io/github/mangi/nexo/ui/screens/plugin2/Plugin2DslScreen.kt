package io.github.mangi.nexo.ui.screens.plugin2

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import io.github.mangi.nexo.agent.plugin2.Plugin2RuntimeManager
import io.github.mangi.nexo.agent.plugin2.Plugin2ScreenEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

@Composable
internal fun Plugin2DslScreen(entry: Plugin2ScreenEntry, modifier: Modifier = Modifier) {
    val context = LocalContext.current.applicationContext
    val manager = remember(context) { Plugin2RuntimeManager.get(context) }
    val host = remember(manager, entry) {
        object : Plugin2DslHost {
            override suspend fun loadDocument(): JSONObject = withContext(Dispatchers.IO) {
                val screen = entry.screen
                val screenFile = screen.file
                if (screenFile != null) {
                    val file = entry.plugin.resolveInstallFile(screenFile)
                    JSONObject(file.readText(Charsets.UTF_8))
                } else {
                    manager.invokeHandler(entry.plugin.id, screen.handler!!, JSONObject())
                }
            }

            override suspend fun invokeHandler(handler: String, args: JSONObject): JSONObject =
                manager.invokeHandler(entry.plugin.id, handler, args)

            override suspend fun restoreDefault() {
                manager.store.setEnabled(entry.plugin.id, false)
            }
        }
    }
    Plugin2DslPage(pluginName = entry.plugin.manifest.name.resolve(), host = host, modifier = modifier)
}
