package io.github.mangi.nexo.agent.plugin2

import io.github.mangi.nexo.core.TinkEnvelope
import io.github.mangi.nexo.core.TinkAliasStore

import android.app.Application
import android.content.Context
import java.io.File
import java.io.IOException
import java.security.KeyStoreException
import javax.crypto.KeyGenerator
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class Plugin2SecretStoreTest {
    private val app: Context get() = RuntimeEnvironment.getApplication()
    private val prefs get() = app.getSharedPreferences("nexo_plugin2_secrets", Context.MODE_PRIVATE)
    private val key = KeyGenerator.getInstance("AES").generateKey()

    @Before
    fun reset() {
        assertTrue(prefs.edit().clear().commit())
    }

    @Test fun legacyMigrationVerifiesStagedReadBeforeRetiringTheOldSlot() {
        val domain = "nexo_plugin2_secrets"
        val alias = "demo::legacy"
        assertTrue(prefs.edit().putString(alias, "legacy").commit())
        val failing = TinkAliasStore(app, domain, TinkEnvelope(domain) { create ->
            if (create) key else error("verification unavailable")
        }) { _, old -> old }
        assertEquals("legacy", failing.load(alias))
        assertEquals("legacy", prefs.getString(alias, null))
        val ready = Plugin2SecretStore(app) { key }
        assertEquals("legacy", ready.get("demo", "legacy"))
        val migrated = prefs.getString(alias, null)!!
        assertTrue(migrated.startsWith(TinkEnvelope.PREFIX))
        assertEquals("legacy", ready.get("demo", "legacy"))
        assertEquals(migrated, prefs.getString(alias, null))
        assertTrue(prefs.edit().putString("demo::other", migrated).commit())
        assertNull(ready.getOrNull("demo", "other"))
    }

    @Test
    fun missingBridgeValueCannotDeleteExistingSecret() = runBlocking {
        val manager = Plugin2RuntimeManager.get(app)
        val dir = File(app.cacheDir, "demo-secret-fixture")
        dir.mkdirs()
        Plugin2Scaffold.create(dir, "dev.secret_fixture", "密钥测试", "mini-app")
        val record = manager.store.recordPrivilegedApproval(manager.store.installFromDirectory(dir, "dev"), true)
        val ready = Plugin2SecretStore(app) { key }
        assertTrue(ready.set(record.id, "password", "original"))
        val response = manager.invokeHostBridge(
            record.id, "secrets.set", JSONObject().put("key", "password"), expectedRecord = record,
        )
        assertFalse(response.getBoolean("ok"))
        assertEquals("PLUGIN2_SECRET_VALUE_REQUIRED", response.getString("error"))
        assertEquals("original", ready.get(record.id, "password"))
    }

    @Test
    fun failedEncryptionLeavesHistoricalValuesReadableWithoutCreatingNewPlaintext() {
        prefs.edit().putString("demo::key", "b64_v1:b2xk").putString("demo::other", "legacy").commit()
        val locked = Plugin2SecretStore(app) { throw KeyStoreException("locked") }
        val before = prefs.all
        assertFalse(locked.set("demo", "key", "changed"))
        assertFalse(locked.set("demo", "new", "changed"))
        assertEquals(before, prefs.all)
        assertEquals("old", locked.get("demo", "key"))
        assertEquals("legacy", locked.get("demo", "other"))
        val ready = Plugin2SecretStore(app) { key }
        assertTrue(ready.set("demo", "key", "changed"))
        assertTrue(prefs.getString("demo::key", null)!!.startsWith(io.github.mangi.nexo.core.TinkEnvelope.PREFIX))
        assertEquals("changed", ready.get("demo", "key"))
    }

    @Test
    fun lockedKeyCannotOverwriteClearOrExportUnreadableCiphertext() {
        val ready = Plugin2SecretStore(app) { key }
        assertTrue(ready.set("demo", "key", "original"))
        val before = prefs.all
        val locked = Plugin2SecretStore(app) { create ->
            check(!create)
            throw KeyStoreException("locked")
        }
        assertNull(locked.getOrNull("demo", "key"))
        assertFalse(locked.set("demo", "key", ""))
        assertFalse(locked.set("demo", "key", "replacement"))
        assertThrows(IOException::class.java) { locked.snapshotForBackup() }
        assertEquals(before, prefs.all)
        assertEquals("original", ready.get("demo", "key"))
    }

    @Test
    fun secondEncryptionFailureDuringReplacementLeavesAllPreviousValuesUnchanged() {
        val ready = Plugin2SecretStore(app) { key }
        assertTrue(ready.set("demo", "key", "original"))
        val before = prefs.all
        val incoming = linkedMapOf("new::first" to "one", "new::second" to "two")
        var creates = 0
        val failing = Plugin2SecretStore(app) { create ->
            if (create && ++creates == 2) throw KeyStoreException("locked")
            key
        }
        assertThrows(IOException::class.java) { failing.replaceFromBackup(incoming) }
        assertEquals(2, creates)
        assertEquals(before, prefs.all)
        ready.replaceFromBackup(incoming)
        assertEquals(incoming, ready.snapshotForBackup())
        assertTrue(prefs.all.values.all { (it as String).startsWith(io.github.mangi.nexo.core.TinkEnvelope.PREFIX) })
    }
}
