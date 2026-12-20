package io.github.mangi.nexo.core

import java.security.GeneralSecurityException
import java.util.concurrent.CancellationException
import javax.crypto.KeyGenerator
import org.junit.Assert.*
import org.junit.Test

class TinkEnvelopeTest {
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    @Test fun freshKeysBindEachRecordToDomainSlotAndAdditionalData() {
        val vault = TinkEnvelope("first") { key }
        val binding = "binding".encodeToByteArray()
        val sealed = vault.seal("id", "test-record", binding)
        assertNotEquals(sealed, vault.seal("id", "test-record", binding))
        assertEquals("test-record", vault.open("id", sealed, binding))
        assertThrows(GeneralSecurityException::class.java) { vault.open("id", sealed) }
        assertThrows(GeneralSecurityException::class.java) { vault.open("id2", sealed, binding) }
        assertThrows(GeneralSecurityException::class.java) { TinkEnvelope("second") { key }.open("id", sealed, binding) }
    }

    @Test fun corruptWrappedKeyAndPayloadFailClosedWithoutKeyCreation() {
        val original = TinkEnvelope("first") { key }.sealRecord("one", ByteArray(42))
        val vault = TinkEnvelope("first") { create -> check(!create); key }
        for (position in listOf(TinkEnvelope.PREFIX.length + 5, original.lastIndex)) {
            val damaged = original.clone().apply { this[position] = (this[position].toInt() xor 1).toByte() }
            assertThrows(GeneralSecurityException::class.java) { vault.openRecord("one", damaged) }
        }
        assertThrows(CancellationException::class.java) {
            TinkEnvelope.migrateIfPossible { throw CancellationException() }
        }
    }
}
