package io.github.mangi.nexo.agent.browser

import java.io.File
import java.security.SecureRandom
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BrowserProfileVaultTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private class DeterministicKeyProvider(seedByte: Byte = 0x42) : BrowserVaultKeyProvider {
        private val key: SecretKey = SecretKeySpec(ByteArray(32) { (seedByte.toInt() + it).toByte() }, "AES")
        override fun getOrCreateKey(): SecretKey = key
    }

    private class InMemoryCookieAdapter : BrowserCookieStoreAdapter {
        val store = LinkedHashMap<String, MutableList<BrowserCookieEntry>>()
        var clearCalls = 0
        var flushCalls = 0

        override fun getCookiesForDomain(domain: String): List<BrowserCookieEntry> =
            store[domain]?.toList().orEmpty()

        override fun setCookiesForDomain(domain: String, cookies: List<BrowserCookieEntry>) {
            store[domain] = cookies.toMutableList()
        }

        override fun clearAllCookies() {
            clearCalls++
            store.clear()
        }

        override fun flush() {
            flushCalls++
        }
    }

    @Test fun legacyCookieEncryptionIsUpgradedOnceAndCannotBeMovedBetweenAliases() {
        val dir = tempFolder.newFolder("legacy")
        val keys = DeterministicKeyProvider()
        val vault = BrowserProfileVault(dir, keys, InMemoryCookieAdapter())
        val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, keys.getOrCreateKey())
        val body = """{"domains":["example.org"],"cookies":[{"domain":"example.org","name":"sid","value":"fixture"}]}"""
        val legacy = byteArrayOf(1) + cipher.iv + cipher.doFinal(body.encodeToByteArray())
        val file = vault.profileFile("work")
        file.writeBytes(legacy)
        val wrong = BrowserProfileVault(dir, DeterministicKeyProvider(12), InMemoryCookieAdapter())
        assertThrows(BrowserSessionFailure::class.java) { wrong.switchProfile("work") }
        assertTrue(legacy.contentEquals(file.readBytes()))
        assertEquals(1, vault.switchProfile("work").cookieCount)
        val upgraded = file.readBytes()
        assertTrue(io.github.mangi.nexo.core.TinkEnvelope.isRecord(upgraded))
        vault.switchProfile("work")
        assertTrue(upgraded.contentEquals(file.readBytes()))
        vault.profileFile("other").writeBytes(upgraded)
        assertThrows(BrowserSessionFailure::class.java) { vault.switchProfile("other") }
    }

    @Test
    fun aesGcmEncryptedRoundTripNeverWritesPlaintextCookiesToDisk() {
        val vaultDir = File(tempFolder.root, "profiles")
        val cookies = InMemoryCookieAdapter()
        val secretVal = "super_secret_session_token_987654321"
        cookies.setCookiesForDomain(
            "github.com",
            listOf(BrowserCookieEntry("github.com", "user_session", secretVal, "/", secure = true, httpOnly = true)),
        )
        val vault = BrowserProfileVault(
            vaultDir = vaultDir,
            keyProvider = DeterministicKeyProvider(),
            cookieAdapter = cookies,
            secureRandom = SecureRandom(),
        )

        val meta = vault.saveProfile("work", listOf("github.com"))
        assertEquals("work", meta.name)
        assertEquals(1, meta.cookieCount)
        assertEquals(listOf("github.com"), meta.domains)

        // Verify ciphertext on disk does NOT contain plaintext cookie secret or cookie name.
        val encFile = vault.profileFile("work")
        assertTrue(encFile.isFile)
        val rawEncString = encFile.readBytes().toString(Charsets.ISO_8859_1)
        assertFalse("Encrypted profile must not contain plaintext cookie value", rawEncString.contains(secretVal))
        assertFalse("Encrypted profile must not contain plaintext cookie name", rawEncString.contains("user_session"))

        // Verify metadata index never stores raw cookie values.
        val metaText = File(vaultDir, "profiles_meta.json").readText(Charsets.UTF_8)
        assertFalse("Profile metadata must never leak cookie value", metaText.contains(secretVal))

        // Clear live cookies and restore via switchProfile -> secret roundtrips intact.
        cookies.clearAllCookies()
        assertTrue(cookies.getCookiesForDomain("github.com").isEmpty())

        val restored = vault.switchProfile("work")
        assertEquals("work", restored.name)
        assertEquals(1, restored.cookieCount)
        assertEquals(secretVal, cookies.getCookiesForDomain("github.com").single().value)
        assertTrue(cookies.flushCalls >= 1)
    }

    @Test
    fun profileSwitchIsolatesWorkAndPersonalSessionsAndDeleteCleansUp() {
        val vaultDir = File(tempFolder.root, "profiles_iso")
        val cookies = InMemoryCookieAdapter()
        val vault = BrowserProfileVault(
            vaultDir = vaultDir,
            keyProvider = DeterministicKeyProvider(),
            cookieAdapter = cookies,
        )

        // Save work profile.
        cookies.setCookiesForDomain("app.example.com", listOf(BrowserCookieEntry("app.example.com", "acct", "work-acct-1")))
        vault.saveProfile("work", listOf("app.example.com"))

        // Save personal profile with distinct cookie.
        cookies.clearAllCookies()
        cookies.setCookiesForDomain("app.example.com", listOf(BrowserCookieEntry("app.example.com", "acct", "personal-acct-2")))
        vault.saveProfile("personal", listOf("app.example.com"))

        assertEquals("personal", vault.activeProfileName())
        assertEquals(2, vault.listProfiles().size)

        // Switch back to work -> personal cookie wiped, work cookie restored.
        vault.switchProfile("work")
        assertEquals("work", vault.activeProfileName())
        assertEquals("work-acct-1", cookies.getCookiesForDomain("app.example.com").single().value)

        // Switch to personal -> work cookie wiped, personal cookie restored.
        vault.switchProfile("personal")
        assertEquals("personal", vault.activeProfileName())
        assertEquals("personal-acct-2", cookies.getCookiesForDomain("app.example.com").single().value)

        // Delete active profile -> resets active to default and deletes encrypted file.
        assertTrue(vault.deleteProfile("personal"))
        assertFalse(vault.profileFile("personal").exists())
        assertEquals("default", vault.activeProfileName())
        assertEquals(1, vault.listProfiles().size)
    }

    @Test
    fun rejectsInvalidProfileNamesAndForbiddenPluginLoginDomain() {
        val vault = BrowserProfileVault(
            vaultDir = File(tempFolder.root, "profiles_invalid"),
            keyProvider = DeterministicKeyProvider(),
            cookieAdapter = InMemoryCookieAdapter(),
        )
        val badNames = listOf("", "Work", "../etc", "a b", "bad/name", "a".repeat(33))
        badNames.forEach { bad ->
            val err = assertThrows(BrowserSessionFailure::class.java) {
                vault.saveProfile(bad, listOf("example.com"))
            }
            assertEquals("INVALID_ARGUMENT", err.code)
        }

        val forbidden = assertThrows(BrowserSessionFailure::class.java) {
            vault.saveProfile("work", listOf("auth.plugin.nexo.local"))
        }
        assertEquals("DOMAIN_FORBIDDEN", forbidden.code)
    }
}
