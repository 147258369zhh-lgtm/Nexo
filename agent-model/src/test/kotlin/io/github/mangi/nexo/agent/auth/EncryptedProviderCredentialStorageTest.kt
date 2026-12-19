package io.github.mangi.nexo.agent.auth

import io.github.mangi.nexo.data.model.ProviderAuthModes
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], shadows = [CredentialPublishShadow::class])
class EncryptedProviderCredentialStorageTest {
    @Test fun failedPublishIsReportedAndThePreviousCredentialRemainsReadable() {
        val key = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
        val storage = EncryptedProviderCredentialStorage(RuntimeEnvironment.getApplication()) { key }
        val original = ProviderCredential(ProviderAuthModes.OPENAI_CHATGPT, CodexOAuth.CLIENT_ID, accessToken = "fixture")
        val id = "failed-publication"
        try {
            storage.write(id, original)
            CredentialPublishShadow.dropPublication.set(true)
            val failure = assertThrows(io.github.mangi.nexo.data.model.ProviderAuthException::class.java) {
                storage.write(id, original.copy(accessToken = "replacement"))
            }
            assertEquals("credential_storage_failed", failure.code)
            assertEquals(original, storage.read(id))
        } finally {
            CredentialPublishShadow.dropPublication.remove()
            storage.delete(id)
        }
    }

    @Test fun loginAndBackupDoNotInterleaveAtomicFileOperations() {
        val app = RuntimeEnvironment.getApplication()
        val key = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val reading = CountDownLatch(1)
        val writer = EncryptedProviderCredentialStorage(app) {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            key
        }
        val backup = EncryptedProviderCredentialStorage(app) { key }
        val id = "concurrent-fixture"
        val updated = ProviderCredential(ProviderAuthModes.OPENAI_CHATGPT, CodexOAuth.CLIENT_ID, accessToken = "rotated")
        val pool = Executors.newFixedThreadPool(2)
        try {
            backup.write(id, updated.copy(accessToken = "original"))
            val save = pool.submit { writer.write(id, updated) }
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            val read = pool.submit<ProviderCredential?> { reading.countDown(); backup.read(id) }
            assertTrue(reading.await(3, TimeUnit.SECONDS))
            assertThrows(java.util.concurrent.TimeoutException::class.java) { read.get(150, TimeUnit.MILLISECONDS) }
            release.countDown()
            save.get(3, TimeUnit.SECONDS)
            assertEquals(updated, read.get(3, TimeUnit.SECONDS))
        } finally {
            release.countDown()
            pool.shutdownNow()
            backup.delete(id)
        }
    }
}

/** Match Android's replace-on-rename on Windows, and exercise AtomicFile's logged-only failure. */
@org.robolectric.annotation.Implements(android.util.AtomicFile::class)
class CredentialPublishShadow {
    companion object {
        val dropPublication = ThreadLocal<Boolean>()

        @JvmStatic
        @org.robolectric.annotation.Implementation
        fun rename(source: java.io.File, destination: java.io.File) {
            if (dropPublication.get() == true && source.name.endsWith(".new")) return
            java.nio.file.Files.move(
                source.toPath(), destination.toPath(),
                java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
            )
        }
    }
}
