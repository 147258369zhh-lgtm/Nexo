package io.github.mangi.nexo.application.model

import io.github.mangi.nexo.data.model.CustomProviderSetting
import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.ProviderAuthModes
import io.github.mangi.nexo.data.repository.RemoteModelCatalog
import io.github.mangi.nexo.data.repository.RemoteModelSyncResult
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class RemoteCatalogUpdateTest {
    private val provider = CustomProviderSetting("p", "Provider", "https://example.test/v1")
    private val model = Model("local", "wire", "Name")
    private val catalog = RemoteModelCatalog(listOf(model), provider, null)

    @Test fun unadoptedApiModelsRemainPending() = runBlocking {
        val update = prepareCatalogUpdate(catalog, { id, models ->
            assertEquals(provider.id, id)
            models
        }) { _, _ -> error("Must wait for confirmation") }
        assertSame(catalog, (update as RemoteModelImport).catalog)
        assertEquals(listOf(model), update.candidates)
    }

    @Test fun existingModelsDoNotAdoptNewIds() = runBlocking {
        val update = prepareCatalogUpdate(catalog, { _, _ -> emptyList() }) { current, ids ->
            assertSame(catalog, current)
            assertTrue(ids.isEmpty())
            RemoteModelSyncResult(applied = false)
        }
        assertFalse((update as RemoteCatalogUpdate.ExistingModels).result.applied)
    }

    @Test fun accountSyncUsesWireIdsAndOriginalCatalog() = runBlocking {
        val accountCatalog = RemoteModelCatalog(
            listOf(model), provider.copy(authMode = ProviderAuthModes.OPENAI_CHATGPT), null,
        )
        val update = prepareCatalogUpdate(accountCatalog, { _, _ -> error("No API key selection") }) { current, ids ->
            assertSame(accountCatalog, current)
            assertEquals(setOf("wire"), ids)
            RemoteModelSyncResult(applied = true)
        }
        assertTrue((update as RemoteCatalogUpdate.AccountSync).result.applied)
    }
}
