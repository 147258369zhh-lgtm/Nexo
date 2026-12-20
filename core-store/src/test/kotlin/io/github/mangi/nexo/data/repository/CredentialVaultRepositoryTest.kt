package io.github.mangi.nexo.data.repository

import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import io.github.mangi.nexo.data.db.CredentialVaultDao
import io.github.mangi.nexo.data.db.CredentialVaultEntity
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@Database(entities = [CredentialVaultEntity::class], version = 1, exportSchema = false)
internal abstract class VaultTestDatabase : RoomDatabase() {
    abstract fun vault(): CredentialVaultDao
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class CredentialVaultRepositoryTest {
    @org.junit.Before fun loadAndroidPublicSuffixList() {
        okhttp3.OkHttp.initialize(RuntimeEnvironment.getApplication())
    }

    private val key = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
    private val draft = CredentialVaultDraft(
        label = "fixture", kind = CredentialVaultKind.WEB_SESSION, hostOrUrl = "example.com",
        originUrl = "https://example.com/login?code=sensitive#access_token=token",
        payload = CredentialVaultPayload(cookies = "sid=secret"),
    )

    private fun withVault(body: (CredentialVaultDao, CredentialVaultRepository) -> Unit) = runBlocking(Dispatchers.IO) {
        val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), VaultTestDatabase::class.java).build()
        try {
            body(db.vault(), CredentialVaultRepository({ db.vault() }) { key })
        } finally {
            db.close()
        }
    }

    @Test fun legacyRowRetriesAfterWriteFailureAndDoesNotOverwriteNewerCredentials() = withVault { dao, vault ->
        val id = vault.upsert(draft).id
        val row = requireNotNull(dao.findById(id))
        val clear = CredentialVaultCipher { key }.decrypt(id, row.host, row.encryptedPayload)
        val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, key)
        cipher.updateAAD("nexo-credential-vault-v1\u0000$id\u0000${row.host}".encodeToByteArray())
        val legacy = CredentialVaultCipher.LEGACY_PREFIX +
            java.util.Base64.getEncoder().encodeToString(cipher.iv + cipher.doFinal(clear.encodeToByteArray()))
        dao.upsert(row.copy(encryptedPayload = legacy))
        val readOnly = CredentialVaultRepository({ dao }) { create ->
            if (create) error("hardware busy")
            key
        }
        assertEquals("sid=secret", readOnly.resolveRequestHeadersForUrl("https://example.com")["Cookie"])
        assertEquals(legacy, dao.findById(id)?.encryptedPayload)
        assertEquals("sid=secret", vault.resolveRequestHeadersForUrl("https://example.com")["Cookie"])
        val upgraded = requireNotNull(dao.findById(id)).encryptedPayload
        assertTrue(upgraded.startsWith("nexo:vault:v2:"))
        assertEquals(0, dao.migratePayload(id, legacy, row.encryptedPayload))
        assertEquals("sid=secret", vault.resolveRequestHeadersForUrl("https://example.com")["Cookie"])
        assertEquals(upgraded, dao.findById(id)?.encryptedPayload)
    }

    @Test fun originMetadataNeverIncludesLoginSecretsAndCannotCrossSites() = withVault { dao, vault ->
        val entry = vault.upsert(draft)
        val stored = requireNotNull(dao.findById(entry.id))
        assertEquals("https://example.com/login", stored.originUrl)
        assertFalse(stored.encryptedPayload.contains("secret"))
        assertFalse(draft.payload.toString().contains("secret"))
        assertFalse(draft.toString().contains("sensitive"))
        dao.upsert(stored.copy(originUrl = draft.originUrl))
        assertEquals(stored.originUrl, vault.findById(entry.id)?.originUrl)
        assertTrue(runCatching { vault.upsert(draft.copy(originUrl = "https://other.org/login")) }.isFailure)
        assertTrue(runCatching {
            vault.upsert(draft.copy(id = entry.id, hostOrUrl = "other.org", originUrl = "https://other.org"))
        }.isFailure)
        assertEquals(1, vault.count())
        assertEquals("sid=secret", vault.resolveRequestHeadersForUrl("https://api.example.com/me")["Cookie"])
        assertTrue(vault.resolveRequestHeadersForUrl("https://evil-example.com").isEmpty())
    }

    @Test fun saveWebSessionEncryptsSecretsAndSanitizesOriginMetadata() = withVault { dao, vault ->
        val cookies = "sid=web-secret"
        val storage = mapOf("access_token" to "storage-secret")
        val entry = vault.saveWebSession(
            entryId = "web-session",
            label = " Example login ",
            host = "example.com",
            originUrl = "https://example.com/login?code=private#token=private",
            cookies = cookies,
            storageTokens = storage,
        )

        val stored = requireNotNull(dao.findById(entry.id))
        assertEquals("https://example.com/login", entry.originUrl)
        assertEquals(entry.originUrl, stored.originUrl)
        assertFalse(stored.encryptedPayload.contains("web-secret"))
        assertFalse(stored.encryptedPayload.contains("storage-secret"))
        assertEquals(cookies, vault.readPayload(entry.id)?.cookies)
        assertEquals(storage, vault.readPayload(entry.id)?.storageTokens)
    }

    @Test fun saveWebSessionRejectsEmptyCredentialsAndCrossDomainOrigins() = withVault { _, vault ->
        assertTrue(runCatching {
            vault.saveWebSession("empty", "Example", "example.com", "https://example.com/login", "", emptyMap())
        }.isFailure)
        assertTrue(runCatching {
            vault.saveWebSession(
                "cross-domain", "Example", "example.com", "https://other.org/login", "sid=secret", emptyMap(),
            )
        }.isFailure)
        assertEquals(0, vault.count())
    }

    @Test fun tenantSuffixesMalformedAuthoritiesAndDifferentIpAddressesAreNeverShared() {
        assertFalse(CredentialVaultRepository.hostMatches("co.uk", "bank.co.uk"))
        assertFalse(CredentialVaultRepository.hostMatches("github.io", "any.github.io"))
        assertFalse(CredentialVaultRepository.hostMatches("::1", "::2"))
        assertFalse(CredentialVaultRepository.hostMatches("example.com", "https://other.org@example.com"))
        assertFalse(CredentialVaultRepository.hostMatches("https", "https://:443"))
        assertTrue(CredentialVaultRepository.hostMatches("::1", "http://[::1]:8800"))
        assertTrue(CredentialVaultRepository.hostMatches("example.com", "wss://api.example.com:443/stream"))
    }

    @Test fun interruptedSaveCannotOverwriteNewerMetadataOrResurrectADeletedRow() = withVault { dao, vault ->
        val entry = vault.upsert(draft)
        val old = requireNotNull(dao.findById(entry.id))
        assertEquals(1, dao.markUsedIfCurrent(entry.id, entry.host, old.encryptedPayload, 123L))
        vault.upsert(draft.copy(id = entry.id, payload = CredentialVaultPayload(cookies = "sid=new")))
        assertTrue(runCatching { dao.saveIfUnchanged(old, old.encryptedPayload) }.isFailure)
        assertEquals(0, dao.markUsedIfCurrent(entry.id, entry.host, old.encryptedPayload, 456L))
        assertEquals(123L, vault.findById(entry.id)?.lastUsedAt)
        assertEquals("sid=new", vault.readPayload(entry.id)?.cookies)
        assertTrue(vault.delete(entry.id))
        assertTrue(runCatching { dao.saveIfUnchanged(old, old.encryptedPayload) }.isFailure)
        assertNull(vault.findById(entry.id))
    }

    @Test fun pinnedRevisionSurvivesUsageButRejectsReplacementBeforeDecryption() = withVault { dao, vault ->
        val entry = vault.upsert(draft)
        val revision = requireNotNull(vault.revision(entry.id))
        assertEquals("sid=secret", vault.resolveRequestHeadersForUrl(draft.hostOrUrl, entry.id, revision)["Cookie"])
        assertEquals(revision, vault.revision(entry.id))
        vault.upsert(draft.copy(id = entry.id, payload = CredentialVaultPayload(cookies = "sid=changed")))
        val reader = CredentialVaultRepository({ dao }) { throw AssertionError("must not decrypt replacement") }
        assertTrue(reader.resolveRequestHeadersForUrl(draft.hostOrUrl, entry.id, revision).isEmpty())
    }

    @Test fun deletionDuringDecryptionCannotReturnAnOldSession() = withVault { dao, vault ->
        val entry = vault.upsert(draft)
        val reader = CredentialVaultRepository({ dao }) { create ->
            if (!create) vault.delete(entry.id)
            key
        }
        assertTrue(reader.resolveRequestHeadersForUrl("https://example.com", entry.id).isEmpty())
        assertNull(vault.findById(entry.id))
    }

    @Test fun metadataInspectionMustNotAbsorbCancellation() = withVault { dao, vault ->
        val entry = vault.upsert(draft)
        val expected = java.util.concurrent.CancellationException("cancel")
        val reader = CredentialVaultRepository({ dao }) { throw expected }
        assertSame(expected, runCatching { reader.inspectMetadata(entry.id) }.exceptionOrNull())
    }
}
