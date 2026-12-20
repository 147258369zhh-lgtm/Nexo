package io.github.mangi.nexo.storage

import androidx.room.support.getSupportWrapper
import android.app.Application
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.Executors
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class MigratedPreferencesTest {
    @Test fun migrationPreservesValuesAndDoesNotReplayLegacyFile() {
        val context = RuntimeEnvironment.getApplication()
        val name = "migration-test"
        val legacy = context.getSharedPreferences(name, 0)
        legacy.edit().clear().putString("preferences", "[{\"revoked\":true}]")
            .putBoolean("learning_enabled", false).putInt("validity_days", 30)
            .putStringSet("other", setOf("a", "b")).putLong("long", 42L)
            .putFloat("float", 1.5f).commit()
        val migrated = MigratedPreferences.open(context, name)
        assertEquals(legacy.all, migrated.all)
        migrated.edit().remove("preferences").putInt("validity_days", 7).commit()
        legacy.edit().putInt("validity_days", 30).commit()
        NexoCoreDatabase.closeForTests()
        val reopened = MigratedPreferences.open(context, name)
        assertFalse(reopened.contains("preferences"))
        assertEquals(7, reopened.getInt("validity_days", 0))
        assertEquals(setOf("a", "b"), reopened.getStringSet("other", null))
        assertEquals(42L, reopened.getLong("long", 0L))
        assertEquals(1.5f, reopened.getFloat("float", 0f), 0f)
    }
    @Test fun realNamespacesPreserveTypesAndReopen() {
        val context = RuntimeEnvironment.getApplication()
        val fixtures = mapOf(
            "nexo_execution_approval_v1" to mapOf("preferences" to "[]", "learning_enabled" to false, "validity_days" to 30),
            "nexo_semantic_archive_cache_v1" to mapOf("conversation-1" to "{\"category\":\"work\"}"),
            "provider_connection_health" to mapOf("health.provider" to "{\"state\":\"HEALTHY\"}"),
        )
        val db = NexoCoreDatabase.get(context)
        onWorker {
            fixtures.keys.forEach { name ->
                db.legacyPreferenceDao().clear(name)
                db.legacyPreferenceDao().remove("__preference_migrations__", name)
            }
        }
        fixtures.forEach { (name, values) ->
            val editor = context.getSharedPreferences(name, 0).edit().clear()
            values.forEach { (key, value) ->
                when (value) {
                    is String -> editor.putString(key, value)
                    is Boolean -> editor.putBoolean(key, value)
                    is Int -> editor.putInt(key, value)
                }
            }
            assertTrue(editor.commit())
        }
        MigratedPreferences.migrateAll(context)
        fixtures.forEach { (name, values) -> assertEquals(values, MigratedPreferences.open(context, name).all) }
        NexoCoreDatabase.closeForTests()
        fixtures.forEach { (name, values) -> assertEquals(values, MigratedPreferences.open(context, name).all) }
    }

    @Test fun failedCommitRollsBackDatabaseAndSnapshot() {
        val context = RuntimeEnvironment.getApplication()
        val name = "rollback-test"
        val prefs = MigratedPreferences.open(context, name)
        prefs.edit().clear().putString("existing", "before").commit()
        val db = NexoCoreDatabase.get(context)
        onWorker {
            db.getSupportWrapper().execSQL(
                "CREATE TRIGGER fail_preference_test BEFORE INSERT ON migrated_preferences " +
                    "WHEN NEW.namespace = 'rollback-test' AND NEW.`key` = 'fail' " +
                    "BEGIN SELECT RAISE(ABORT, 'test failure'); END",
            )
        }
        try {
            try {
                prefs.edit().putString("existing", "after").putString("fail", "value").commit()
                fail("Expected the database write to fail")
            } catch (expected: android.database.SQLException) {
                assertTrue(expected.message.orEmpty().contains("test failure"))
            }
            assertEquals("before", prefs.getString("existing", null))
            assertFalse(prefs.contains("fail"))
        } finally {
            onWorker { db.getSupportWrapper().execSQL("DROP TRIGGER fail_preference_test") }
        }
        NexoCoreDatabase.closeForTests()
        val reopened = MigratedPreferences.open(context, name)
        assertEquals("before", reopened.getString("existing", null))
        assertFalse(reopened.contains("fail"))
    }

    private fun <T> onWorker(block: () -> T): T {
        val executor = Executors.newSingleThreadExecutor()
        return try {
            executor.submit<T> { block() }.get()
        } finally {
            executor.shutdown()
        }
    }

}
