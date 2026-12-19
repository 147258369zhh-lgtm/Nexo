package io.github.mangi.nexo.application.backup

import android.app.Application
import io.github.mangi.nexo.data.repository.NexoBackupException
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class LogicalPreferencesTest {
    @Test fun corruptTypesAndMissingValuesCannotClearExistingPreferences() {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("testPrefs", 0)
        assertTrue(prefs.edit().putString("existing", "keep").commit())
        for (value in listOf(
            LogicalPrefValue("unknown", stringValue = "bad"),
            LogicalPrefValue("boolean"),
            LogicalPrefValue("string", intValue = 0),
            LogicalPrefValue("int", intValue = 3, longValue = 3L),
            LogicalPrefValue("float", floatValue = Float.NaN),
            LogicalPrefValue("string_set"),
        )) {
            val snapshot = LogicalPrefsSnapshot("testPrefs", mapOf("new" to value))
            assertThrows(NexoBackupException::class.java) { LogicalPreferences.restoreSharedPreferences(context, snapshot) }
            assertEquals(mapOf("existing" to "keep"), prefs.all)
        }
    }

    @Test fun roundTripAllowsEverySupportedTypeAndIntentionalEmptyReplacement() {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("testPrefs", 0)
        assertTrue(prefs.edit().clear().putString("text", "").putBoolean("flag", false).putInt("number", 0)
            .putLong("long", Long.MAX_VALUE).putFloat("float", 1.25f).putStringSet("set", emptySet()).commit())
        val original = prefs.all
        val snapshot = LogicalPreferences.dumpSharedPreferences(context, "testPrefs")
        assertTrue(prefs.edit().clear().commit())
        LogicalPreferences.restoreSharedPreferences(context, snapshot)
        assertEquals(original, prefs.all)
        LogicalPreferences.restoreSharedPreferences(context, LogicalPrefsSnapshot("testPrefs"))
        assertTrue(prefs.all.isEmpty())
    }
}
