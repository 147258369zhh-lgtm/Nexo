package io.github.mangi.nexo.data.repository

import java.util.Base64
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderApiKeyCipherTest {
    private fun key(): SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    @Test fun versionOneKeysRequireTheOriginalProviderBeforeRewrapping() {
        val secretKey = key()
        val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, secretKey)
        cipher.updateAAD("nexo-provider-api-key-v1\u0000fixture".encodeToByteArray())
        val legacy = ProviderApiKeyCipher.LEGACY_PREFIX + java.util.Base64.getEncoder()
            .encodeToString(cipher.iv + cipher.doFinal("密钥".encodeToByteArray()))
        val vault = ProviderApiKeyCipher { secretKey }
        assertUnavailable { vault.decrypt("another", legacy) }
        val clear = vault.decrypt("fixture", legacy)
        assertEquals("密钥", clear)
        assertEquals(clear, vault.decrypt("fixture", vault.encrypt("fixture", clear)))
    }

    @Test fun cancellationIsNotReportedAsKeyLoss() {
        val cancelled = java.util.concurrent.CancellationException("stopped")
        val cipher = ProviderApiKeyCipher { throw cancelled }
        assertEquals(cancelled, runCatching { cipher.encrypt("fixture", "secret") }.exceptionOrNull())
    }

    @Test fun emptyKeysNeverTouchKeystore() {
        val cipher = ProviderApiKeyCipher { error("Must not access key for an empty value") }
        assertEquals("", cipher.encrypt("provider", ""))
        assertEquals("", cipher.decrypt("provider", ""))
    }

    @Test fun roundTripPreservesExactUtf8AndUsesFreshRandomizedCiphertext() {
        val secretKey = key()
        val createRequests = mutableListOf<Boolean>()
        val cipher = ProviderApiKeyCipher { create -> createRequests += create; secretKey }
        val plaintext = " fixture-密钥=a=b== "
        val first = cipher.encrypt("provider", plaintext)
        val second = cipher.encrypt("provider", plaintext)
        assertTrue(first.startsWith(ProviderApiKeyCipher.PREFIX))
        assertFalse(first.contains(plaintext))
        assertNotEquals(first, second)
        assertEquals(plaintext, cipher.decrypt("provider", first))
        assertEquals(listOf(true, true, false), createRequests)
    }

    @Test fun providerIdIsAuthenticatedAndWrongIdCannotDecrypt() {
        val secretKey = key()
        val cipher = ProviderApiKeyCipher { secretKey }
        val ciphertext = cipher.encrypt("provider-one", "fixture-private-key")
        assertUnavailable { cipher.decrypt("provider-two", ciphertext) }
        assertEquals("fixture-private-key", cipher.decrypt("provider-one", ciphertext))
    }

    @Test fun tamperedIvCiphertextAndAuthenticationTagAreRejected() {
        val secretKey = key()
        val cipher = ProviderApiKeyCipher { secretKey }
        val ciphertext = cipher.encrypt("provider", "fixture-private-key")
        val payload = Base64.getDecoder().decode(ciphertext.substring(ProviderApiKeyCipher.PREFIX.length))
        for (offset in listOf(0, 12, payload.lastIndex)) {
            val changed = payload.clone()
            changed[offset] = (changed[offset].toInt() xor 1).toByte()
            val changedValue = ProviderApiKeyCipher.PREFIX + Base64.getEncoder().encodeToString(changed)
            assertUnavailable { cipher.decrypt("provider", changedValue) }
        }
    }

    @Test fun unavailableKeyOnReadNeverRequestsReplacementAndDoesNotExposeCause() {
        val secretKey = key()
        val encrypted = ProviderApiKeyCipher { secretKey }.encrypt("provider", "fixture-private-key")
        val requests = mutableListOf<Boolean>()
        val cipher = ProviderApiKeyCipher { create ->
            requests += create
            error("fixture-private-key supplied to failing backend")
        }
        assertUnavailable { cipher.decrypt("provider", encrypted) }
        assertEquals(listOf(false), requests)
    }

    @Test fun anotherDevicesKeyCannotDecrypt() {
        val firstKey = key()
        val otherKey = key()
        val encrypted = ProviderApiKeyCipher { firstKey }.encrypt("provider", "fixture-private-key")
        assertUnavailable { ProviderApiKeyCipher { otherKey }.decrypt("provider", encrypted) }
    }

    @Test fun malformedAndUnknownVersionValuesCannotBecomePlaintextFallback() {
        val secretKey = key()
        val cipher = ProviderApiKeyCipher { secretKey }
        for (raw in listOf(
            "fixture-private-key", "nexo:provider-api-key:v2:AAAA", ProviderApiKeyCipher.PREFIX + "not!base64",
            ProviderApiKeyCipher.PREFIX + Base64.getEncoder().encodeToString(ByteArray(28)),
        )) assertUnavailable { cipher.decrypt("provider", raw) }
    }

    @Test fun oversizedInputInvalidIdentityAndEncryptFailureAreSanitized() {
        val secretKey = key()
        val cipher = ProviderApiKeyCipher { secretKey }
        assertUnavailable { cipher.encrypt("provider", "a".repeat(65_537)) }
        assertUnavailable { cipher.encrypt("provider", "密".repeat(32_768)) }
        assertUnavailable { cipher.encrypt("", "fixture-private-key") }
        assertUnavailable { cipher.encrypt("provider\u0000other", "fixture-private-key") }
        assertUnavailable {
            ProviderApiKeyCipher { error("fixture-private-key supplied to failing backend") }
                .encrypt("provider", "fixture-private-key")
        }
    }

    private fun assertUnavailable(block: () -> Unit) {
        val failure = assertThrows(ProviderApiKeyUnavailable::class.java, block)
        assertEquals("PROVIDER_API_KEY_UNAVAILABLE", failure.code)
        assertFalse(failure.message.orEmpty().contains("fixture-private-key"))
        assertNull(failure.cause)
    }
}
