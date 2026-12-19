package io.github.mangi.nexo.data.repository

import android.app.Application
import io.github.mangi.nexo.data.datastore.SettingsStorage
import io.github.mangi.nexo.data.model.CloudToolsCredentials
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ServiceConnectionsStoreTest {
    @Test fun competingEditsToSameCredentialPublishOnlyOneRevision() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val settings = object : SettingsStorage() {}
        var raw: String? = null
        val cloud = CloudToolsStore(
            settings, { emptyList() }, { _, _ -> raw }, { _, _, value -> raw = value }, ::IllegalStateException,
        )
        val store = ServiceConnectionsStore(
            SpeechConfigurationStore(settings) { error("unexpected speech control") },
            WebToolsStore(settings) { emptyList() },
            cloud,
        )
        cloud.saveCredentials(context, CloudToolsCredentials(bailianApiKey = "preserve"))
        val connection = ServiceConnection.CLOUD_DEEPSEEK
        val expected = store.values(context, connection)
        val results = listOf("one", "two").map { value ->
            async { runCatching { store.save(context, connection, listOf(" $value "), expected) } }
        }.awaitAll()
        assertEquals(1, results.count { it.isSuccess })
        assertTrue(results.single { it.isFailure }.exceptionOrNull() is IllegalStateException)
        assertTrue(store.values(context, connection).single() in setOf("one", "two"))
        assertEquals("preserve", cloud.credentials(context).bailianApiKey)
        assertEquals(1L, store.changes.value)
        assertEquals(2L, cloud.cacheGeneration())
    }
}
