package io.github.mangi.nexo.data.repository

import android.app.Application
import android.content.Context
import io.github.mangi.nexo.data.db.CredentialVaultEntity
import io.github.mangi.nexo.storage.DatabaseRegistry
import io.github.mangi.nexo.storage.NexoCoreDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class CredentialVaultHostTest {
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        DatabaseRegistry.deleteAllForTests(context)
    }

    @After
    fun tearDown() {
        DatabaseRegistry.deleteAllForTests(context)
    }

    @Test
    fun metadataCountUsesCurrentDatabaseAfterReopening() = runBlocking(Dispatchers.IO) {
        val vault = CredentialVaultRepository(context) { error("Metadata must not require a key") }
        assertEquals(0, vault.count())
        NexoCoreDatabase.get(context).credentialVaultDao().upsert(
            CredentialVaultEntity(
                id = "test", label = "example", kind = "WEB_SESSION", host = "example.invalid",
                originUrl = "", username = "", encryptedPayload = "", cookieCount = 0, notes = "",
                createdAt = 1L, updatedAt = 1L, lastUsedAt = 0L,
            ),
        )
        NexoCoreDatabase.closeForTests()
        assertEquals(1, vault.count())
    }
}
