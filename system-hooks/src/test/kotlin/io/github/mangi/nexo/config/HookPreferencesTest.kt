package io.github.mangi.nexo.config

import android.app.Application
import android.content.Context
import android.os.Process
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class HookPreferencesTest {
    @Test
    fun reselectingAssistantCreatesANewRequestForCurrentUser() {
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("selection", Context.MODE_PRIVATE)
        val key = Prefs.Keys.POWER_KEY_ASSISTANT_TARGET
        val target = PowerAssistantTarget.NEXO.persistedValue
        fun select(): String {
            assertTrue(HookPreferences.putStringSync(prefs, key, target))
            assertEquals(target, prefs.getString(key, null))
            val request = requireNotNull(prefs.getString("assistant_selection_request", null))
            assertEquals(Process.myUserHandle().hashCode().toString(), request.substringBefore(':'))
            return request
        }
        val first = select()
        assertTrue(HookPreferences.putBooleanSync(prefs, Prefs.Keys.ASSISTANT_AUTO_CONFIG, true))
        assertTrue(prefs.getBoolean(Prefs.Keys.ASSISTANT_AUTO_CONFIG, false))
        assertEquals(first, prefs.getString("assistant_selection_request", null))
        assertNotEquals(first, select())
    }
}
