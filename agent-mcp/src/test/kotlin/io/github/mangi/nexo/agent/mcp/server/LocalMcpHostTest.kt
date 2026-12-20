package io.github.mangi.nexo.agent.mcp.server

import android.app.Application
import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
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
    @Test fun rapidDisableQueuesStopAfterForegroundStart() {
        val app = RuntimeEnvironment.getApplication()
        val actions = mutableListOf<String?>()
        val context = object : ContextWrapper(app) {
            override fun startForegroundService(service: Intent): ComponentName {
                actions += service.action
                return ComponentName(this, LocalMcpService::class.java)
            }
            override fun startService(service: Intent): ComponentName {
                actions += service.action
                return ComponentName(this, LocalMcpService::class.java)
            }
            override fun stopService(service: Intent): Boolean = error("Stop must be queued")
        }
        val host = LocalMcpHost(LocalMcpService::class.java)
        host.setEnabled(context, true)
        host.setEnabled(context, false)
        assertEquals(listOf(LocalMcpService.START, LocalMcpService.STOP), actions)
    }

    @Test fun reenableBeforeQueuedStopKeepsTheLiveAddress() {
        val context = RuntimeEnvironment.getApplication()
        val host = LocalMcpHost(LocalMcpService::class.java)
        val address = "http://127.0.0.1:8791/mcp"
        host.setEnabled(context, true)
        host.listening(address)
        host.setEnabled(context, false)
        assertFalse(host.desiredEnabled)
        host.setEnabled(context, true)
        assertTrue(host.desiredEnabled)
        assertEquals(address, host.state.value.address)
        assertFalse(host.state.value.starting)
    }

    @Test fun rejectedBackgroundStopFallsBackBeforeReenable() {
        val app = RuntimeEnvironment.getApplication()
        val actions = mutableListOf<String>()
        val context = object : ContextWrapper(app) {
            override fun startForegroundService(service: Intent): ComponentName {
                actions += "start"
                return ComponentName(this, LocalMcpService::class.java)
            }
            override fun startService(service: Intent): ComponentName {
                actions += "rejected"
                throw IllegalStateException("background start prohibited")
            }
            override fun stopService(service: Intent): Boolean {
                actions += "stop"
                return true
            }
        }
        val host = LocalMcpHost(LocalMcpService::class.java)
        host.setEnabled(context, true)
        host.setEnabled(context, false)
        host.setEnabled(context, true)
        assertEquals(listOf("start", "rejected", "stop", "start"), actions)
        assertTrue(host.desiredEnabled)
    }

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
