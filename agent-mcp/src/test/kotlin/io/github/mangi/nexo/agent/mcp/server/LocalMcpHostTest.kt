package io.github.mangi.nexo.agent.mcp.server

import android.app.Application
import java.io.File
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class LocalMcpHostTest {
    @Test fun legacyNoteSettingIsIgnoredWhileOtherSettingsSurvive() {
        val app = RuntimeEnvironment.getApplication()
        val file = File(app.noBackupFilesDir, "local-mcp-settings.v1")
        file.writeText("""{"device":true,"notes":true,"alias":"fixture"}""")
        val host = LocalMcpHost(LocalMcpService::class.java)
        host.load(app)
        assertTrue(host.settings.value.device)
        assertEquals("fixture", host.settings.value.tlsAlias)
        host.configure(app) { it }
        val persisted = JSONObject(file.readText())
        assertFalse(persisted.has("notes"))
        assertTrue(persisted.getBoolean("device"))
        assertEquals("fixture", persisted.getString("alias"))
    }
}
