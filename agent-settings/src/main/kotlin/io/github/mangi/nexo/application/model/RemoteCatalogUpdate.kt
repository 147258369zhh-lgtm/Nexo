package io.github.mangi.nexo.application.model

import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.ProviderAuthModes
import io.github.mangi.nexo.data.repository.RemoteModelCatalog
import io.github.mangi.nexo.data.repository.RemoteModelSyncResult

sealed interface RemoteCatalogUpdate {
    data class AccountSync(val result: RemoteModelSyncResult) : RemoteCatalogUpdate
    data class ExistingModels(val result: RemoteModelSyncResult) : RemoteCatalogUpdate
}

data class RemoteModelImport(
    val catalog: RemoteModelCatalog,
    val candidates: List<Model>,
) : RemoteCatalogUpdate

/** Subscription catalogs are authoritative. API key connections require explicit adoption of new IDs. */
internal suspend fun prepareCatalogUpdate(
    catalog: RemoteModelCatalog,
    newModels: suspend (String, List<Model>) -> List<Model>,
    sync: suspend (RemoteModelCatalog, Set<String>) -> RemoteModelSyncResult,
): RemoteCatalogUpdate {
    val provider = catalog.connection
    if (ProviderAuthModes.isOAuth(provider.authMode)) {
        val ids = catalog.models.mapTo(mutableSetOf()) { it.modelId }
        return RemoteCatalogUpdate.AccountSync(sync(catalog, ids))
    }
    val candidates = newModels(provider.id, catalog.models)
    return if (candidates.isNotEmpty()) RemoteModelImport(catalog, candidates)
    else RemoteCatalogUpdate.ExistingModels(sync(catalog, emptySet()))
}
