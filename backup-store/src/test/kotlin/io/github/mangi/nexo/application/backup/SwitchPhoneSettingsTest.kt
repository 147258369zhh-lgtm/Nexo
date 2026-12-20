package io.github.mangi.nexo.application.backup

import android.app.Application
import android.content.Context
import io.github.mangi.nexo.data.datastore.SettingsStorage
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class SwitchPhoneSettingsTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val layout = SwitchPhoneLayout(SwitchPhoneArchive("approvals"), "media", "drafts") { it }
    private val settings = SwitchPhoneSettings(object : SettingsStorage() {}, "runtime", layout)

    @Test
    fun malformedRuntimeConfigurationRequiresPasswordAndCannotLeakToArchive() {
        val prefs = context.getSharedPreferences(layout.AGENT_PREFS_NAME, Context.MODE_PRIVATE)
        assertTrue(prefs.edit().putString("runtime", "{broken").commit())
        assertTrue(settings.hasCachedRuntimeApiKey(context))
        val copy = settings.dumpSharedPreferences(context, layout.AGENT_PREFS_NAME, scrubRuntimeApiKey = true)
        assertEquals("", copy.entries.getValue("runtime").stringValue)
        assertEquals("{broken", prefs.getString("runtime", null))
    }

    @Test
    fun scanningAndRedactionUseTheSameInjectedKeyWithoutChangingLivePreferences() {
        val prefs = context.getSharedPreferences(layout.AGENT_PREFS_NAME, Context.MODE_PRIVATE)
        val config = JSONObject().put("model", "test").put("apiKey", "sample").toString()
        assertTrue(prefs.edit().putString("runtime", config).commit())
        assertTrue(settings.hasCachedRuntimeApiKey(context))
        val copy = settings.dumpSharedPreferences(context, layout.AGENT_PREFS_NAME, scrubRuntimeApiKey = true)
        val restored = JSONObject(requireNotNull(copy.entries.getValue("runtime").stringValue))
        assertEquals("", restored.getString("apiKey"))
        assertEquals("test", restored.getString("model"))
        assertEquals(config, prefs.getString("runtime", null))
        assertTrue(prefs.edit().putString("runtime", restored.toString()).commit())
        assertFalse(settings.hasCachedRuntimeApiKey(context))
    }
}
