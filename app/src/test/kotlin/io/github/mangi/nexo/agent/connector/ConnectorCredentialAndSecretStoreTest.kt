package io.github.mangi.nexo.agent.connector

import android.app.Application
import io.github.mangi.nexo.data.repository.NexoPortableSecrets
import io.github.mangi.nexo.fork.a2a.A2ASecretStore
import io.github.zhh_lgtm.nexo.kernel.api.AliasCredentialStore
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class ConnectorCredentialAndSecretStoreTest {
    @Test fun legacyConnectorAliasMigrationReencryptsAndRetainsOldValueOnFailure() {
        val app = RuntimeEnvironment.getApplication()
        val values = mutableMapOf("connector_fixture" to "connector_fixture:original")
        var failSave = true
        val secrets = object : AliasCredentialStore {
            override fun load(alias: String?): String? = alias?.let(values::get)?.let {
                check(it.startsWith("$alias:"))
                it.substringAfter(':')
            }
            override fun saveReplacing(alias: String, secret: String, retiredAlias: String?): String {
                check(!failSave) { "save failed" }
                values[alias] = "$alias:$secret"
                retiredAlias?.let(values::remove)
                return alias
            }
            override fun deleteAliases(vararg aliases: String) { aliases.forEach(values::remove) }
            override fun encryptedSnapshot(alias: String): String? = values[alias]
            override fun restoreEncryptedSnapshot(alias: String, value: String?) {
                if (value == null) values.remove(alias) else values[alias] = value
            }
        }
        val store = ConnectorConfigStore(app, secrets)
        val config = store.save(SavedConnectorConfig("fixture", "Fixture", "rest", "https://example.com"))
        assertThrows(IllegalStateException::class.java) { store.tokenOrThrow(config) }
        assertEquals("connector_fixture:original", values["connector_fixture"])
        failSave = false
        assertEquals("original", store.tokenOrThrow(config))
        assertNull(values["connector_fixture"])
        assertEquals("original", store.tokenOrThrow(config))
    }

    @Test fun connectionIdentityChangesClearOldSecretsAndCookieRefreshKeepsTheSameEpoch() {
        val app = RuntimeEnvironment.getApplication()
        val key = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
        val store = ConnectorConfigStore(app, A2ASecretStore(app) { key })
        val first = store.save(SavedConnectorConfig("", "Fixture", "rest", "https://example.com"), "private-key")
        assertEquals(1L, first.credentialRevision)
        store.updateToken(first.id, "refreshed-cookie", identityChanged = false, expectedRevision = 1)
        assertEquals(1L, store.load().single().credentialRevision)
        assertEquals("refreshed-cookie", store.tokenOrThrow(first))
        assertTrue(NexoPortableSecrets(connectorCredentials = store.exportCredentials()).hasCredentials())
        val moved = store.save(first.copy(endpoint = "https://other.example.com"))
        assertNull(store.tokenOrThrow(moved)); assertEquals(2L, moved.credentialRevision)
        assertThrows(IllegalArgumentException::class.java) { store.updateToken(moved.id, "stale-cookie", false, expectedRevision = 1) }
        val prefs = app.getSharedPreferences("nexo_a2a_secrets", 0).all.toString()
        assertFalse(prefs.contains("private-key")); assertFalse(prefs.contains("refreshed-cookie"))
    }

    @Test fun readingAnUnrecoverableSecretNeverCreatesAReplacementKey() {
        val app = RuntimeEnvironment.getApplication()
        val key = SecretKeySpec(ByteArray(32) { (it + 1).toByte() }, "AES")
        A2ASecretStore(app) { key }.save("fixture", "original")
        var creating = false
        val broken = A2ASecretStore(app) { create -> creating = create; error("key unavailable") }
        assertTrue(runCatching { broken.load("fixture") }.isFailure)
        assertFalse(creating)
        assertEquals("original", A2ASecretStore(app) { key }.load("fixture"))
    }

    @Test fun loadSkipsUnsupportedRetiredProtocolsWithoutCrashingAndKeepsValidConnectors() {
        val app = RuntimeEnvironment.getApplication()
        val key = SecretKeySpec(ByteArray(32) { (it + 2).toByte() }, "AES")
        val prefs = app.getSharedPreferences("nexo_connector_configs", 0)
        val raw = org.json.JSONArray()
            .put(
                org.json.JSONObject()
                    .put("id", "retired-dsh-1")
                    .put("name", "Retired Host")
                    .put("protocol", "dsh")
                    .put("endpoint", "https://retired.example.invalid"),
            )
            .put(
                org.json.JSONObject()
                    .put("id", "valid-rest-1")
                    .put("name", "Valid REST")
                    .put("protocol", "rest")
                    .put("endpoint", "https://api.example.com"),
            )
            .toString()
        prefs.edit().putString("connections", raw).commit()
        val store = ConnectorConfigStore(app, A2ASecretStore(app) { key })
        val loaded = store.load()
        assertEquals(1, loaded.size)
        assertEquals("valid-rest-1", loaded.single().id)
        assertEquals("rest", loaded.single().protocol)
        assertEquals("https://api.example.com", loaded.single().endpoint)
    }

    @Test fun unknownProtocolsRemainInStorageAndKeepTheirIdsAndCredentialsReserved() {
        val app = RuntimeEnvironment.getApplication()
        val secrets = A2ASecretStore(app) { SecretKeySpec(ByteArray(32) { it.toByte() }, "AES") }
        val prefs = app.getSharedPreferences("nexo_connector_configs", 0)
        val store = ConnectorConfigStore(app, secrets)
        val retired = org.json.JSONObject().put("id", "甲").put("protocol", "retired")
            .put("futureParameters", org.json.JSONObject().put("value", 42))
        check(prefs.edit().putString("connections", org.json.JSONArray().put(retired).toString()).commit())
        val draft = SavedConnectorConfig("乙", "Active", "rest", "https://example.com")
        assertThrows(IllegalArgumentException::class.java) { store.save(draft.copy(id = "甲"), "unrelated") }
        val active = store.save(draft)
        secrets.save("connector__", "legacy")
        assertThrows(IllegalStateException::class.java) { store.tokenOrThrow(active) }
        store.updateToken(active.id, "mine")
        store.remove("甲")
        assertEquals("mine", store.tokenOrThrow(store.load().single()))
        store.remove(active.id)
        assertTrue(store.load().isEmpty())
        val remaining = org.json.JSONArray(checkNotNull(prefs.getString("connections", null)))
        assertEquals(1, remaining.length())
        assertEquals("甲", remaining.getJSONObject(0).getString("id"))
        assertEquals(42, remaining.getJSONObject(0).getJSONObject("futureParameters").getInt("value"))
        assertEquals("legacy", secrets.load("connector__"))
    }

    @Test fun malformedSwitchOrRevisionCannotEnableOrOverwriteAStoredConnector() {
        val app = RuntimeEnvironment.getApplication()
        val store = connectorConfigStore(app)
        val prefs = app.getSharedPreferences("nexo_connector_configs", 0)
        val original = store.save(SavedConnectorConfig("good", "Good", "rest", "https://example.com", enabled = false))
        val raw = checkNotNull(prefs.getString("connections", null))
        for ((key, invalid) in listOf("enabled" to "true", "enabled" to org.json.JSONObject.NULL,
            "credentialRevision" to 0.1, "configurationRevision" to "1", "vaultEntryId" to false)) {
            val array = org.json.JSONArray(raw)
            array.getJSONObject(0).put(key, invalid)
            check(prefs.edit().putString("connections", array.toString()).commit())
            assertTrue(runCatching { store.load() }.isFailure)
            assertTrue(runCatching { store.save(original) }.isFailure)
            assertEquals(array.toString(), prefs.getString("connections", null))
        }
    }

    @Test fun aRevisionOverflowCannotChangeOrRemoveTheCurrentSecret() {
        val app = RuntimeEnvironment.getApplication()
        val store = ConnectorConfigStore(app, A2ASecretStore(app) { SecretKeySpec(ByteArray(32) { it.toByte() }, "AES") })
        val original = store.save(SavedConnectorConfig("old", "Old", "rest", "https://example.com"), "original")
        val prefs = app.getSharedPreferences("nexo_connector_configs", 0)
        val records = org.json.JSONArray(checkNotNull(prefs.getString("connections", null)))
        records.getJSONObject(0).put("credentialRevision", Long.MAX_VALUE)
        check(prefs.edit().putString("connections", records.toString()).commit())
        assertThrows(ArithmeticException::class.java) { store.updateToken(original.id, "new") }
        assertEquals("original", store.tokenOrThrow(store.load().single()))
        assertEquals(records.toString(), prefs.getString("connections", null))
    }

    @Test fun anOldEditCannotRecreateARemovedConnectorOrRestoreItsSecret() {
        val app = RuntimeEnvironment.getApplication()
        val store = ConnectorConfigStore(app, A2ASecretStore(app) { SecretKeySpec(ByteArray(32) { it.toByte() }, "AES") })
        val first = store.save(SavedConnectorConfig("stale", "Stale", "rest", "https://example.com"), "old")
        store.remove(first.id)
        assertThrows(IllegalArgumentException::class.java) { store.save(first, "stale") }
        assertTrue(store.load().isEmpty())
    }
}
