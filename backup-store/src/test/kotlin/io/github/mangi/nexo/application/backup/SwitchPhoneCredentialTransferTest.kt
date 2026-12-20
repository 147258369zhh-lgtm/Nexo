package io.github.mangi.nexo.application.backup

import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class SwitchPhoneCredentialTransferTest {
    @Test fun stagedCiphertextWinsAndEmptyKeyIsIgnored() {
        val bundle = PortableSecretsBundle(
            providerApiKeys = mapOf("existing" to "old", "empty" to "", "new" to "fresh"),
            restoredProviderApiKeyCiphertexts = mapOf("existing" to "staged", "other" to "ready"),
        )
        val merged = bundle.providerCiphertextsForRestore { id, plain ->
            assertEquals("new", id)
            assertEquals("fresh", plain)
            "encrypted"
        }
        assertEquals(mapOf("existing" to "staged", "other" to "ready", "new" to "encrypted"), merged)
    }

    @Test fun inboundFollowsNamedSecretsAndBlankValuesAreSkipped() {
        val saved = mutableListOf<Pair<String, String>>()
        PortableSecretsBundle(
            a2aBearerTokens = mapOf("a" to "first", "b" to "  ", "a2a-inbound-v1" to "old"),
            a2aInboundToken = "last",
        ).restoreA2aSecrets { alias, value -> saved.add(alias to value) }
        assertEquals(listOf("a" to "first", "a2a-inbound-v1" to "old", "a2a-inbound-v1" to "last"), saved)
    }

    @Test fun optionalReadsOnlyIsolateOrdinaryExceptions() {
        val failure = IllegalStateException()
        assertSame(failure, captureOptional<String> { throw failure }.exceptionOrNull())
        assertThrows(CancellationException::class.java) { captureOptional<String> { throw CancellationException() } }
        assertThrows(AssertionError::class.java) { captureOptional<String> { throw AssertionError() } }
    }
}
