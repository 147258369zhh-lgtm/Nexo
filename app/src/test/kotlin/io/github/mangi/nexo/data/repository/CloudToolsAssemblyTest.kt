package io.github.mangi.nexo.data.repository

import android.app.Application
import io.github.mangi.nexo.data.datastore.SettingsDataStore
import io.github.mangi.nexo.data.model.CloudToolsCredentials
import io.github.mangi.nexo.data.model.CloudToolsSettings
import io.github.mangi.nexo.data.model.VideoModelBinding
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
class CloudToolsAssemblyTest {
    @Test fun legacyProfileAndGenerationAdvanceOnlyAfterSuccessfulWrites() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        var data: String? = null
        var reject = false
        val store = CloudToolsStore(
            SettingsDataStore, { emptyList() },
            readToken = { _, id -> assertEquals("nexo-cloud-tools-v1", id); data },
            writeToken = { _, id, value ->
                assertEquals("nexo-cloud-tools-v1", id)
                check(!reject)
                data = value
            },
            unreadable = ::McpCredentialsUnavailable,
        )
        assertEquals(CloudToolsCredentials(), store.credentials(context))
        val value = CloudToolsCredentials(baiduApiKey = "test", baiduSecretKey = "test-secret")
        store.saveCredentials(context, value)
        assertEquals(value, store.credentials(context))
        assertEquals(1L, store.cacheGeneration())
        var published = 0
        store.saveDraft(context, CloudToolsSettings(), false, null, { error("unexpected read") },
            { error("unexpected conflict") }, { published++ })
        val conflict = runCatching {
            store.saveDraft(context, CloudToolsSettings(), false, CloudToolsCredentials(),
                { CloudToolsCredentials() }, { "stale" }, { published++ })
        }.exceptionOrNull()
        assertEquals("stale", conflict?.message)
        assertEquals(0, published)
        assertEquals(value, store.credentials(context))
        reject = true
        assertTrue(runCatching { store.saveCredentials(context, CloudToolsCredentials()) }.isFailure)
        assertEquals(value, store.credentials(context))
        assertTrue(runCatching { store.setDefaultVideoModel(false, VideoModelBinding("missing", "missing")) }.isFailure)
        reject = false
        val changed = value.copy(baiduApiKey = "changed")
        val partial = runCatching {
            // An uninitialized isolated storage fails after the credential write.
            val isolated = CloudToolsStore(
                object : io.github.mangi.nexo.data.datastore.SettingsStorage() {}, { emptyList() },
                { _, _ -> data }, { _, _, v -> data = v }, ::McpCredentialsUnavailable,
            )
            isolated.saveDraft(context, CloudToolsSettings(), true, changed, { value }, { "stale" }, { published++ })
        }
        assertTrue(partial.isFailure)
        assertEquals(changed, store.credentials(context))
        assertEquals(1, published)
        data = "{invalid"
        assertTrue(runCatching { store.credentials(context) }.exceptionOrNull() is McpCredentialsUnavailable)
        assertEquals(1L, store.cacheGeneration())
    }
}
