package io.github.mangi.nexo.application.model

import androidx.annotation.VisibleForTesting
import io.github.mangi.nexo.NexoApp
import io.github.mangi.nexo.agent.control.NexoSettingsControlPlane
import io.github.mangi.nexo.agent.model.NexoLocalEngines
import io.github.mangi.nexo.data.datastore.SettingsDataStore
import io.github.mangi.nexo.data.repository.LocalModelRepository
import io.github.mangi.nexo.data.repository.ModelRepository
import io.github.mangi.nexo.data.repository.ProviderConnectionHealthStore
import io.github.mangi.nexo.data.repository.ProviderCredentialRepository
import io.github.mangi.nexo.data.repository.ProviderRepository
import io.github.mangi.nexo.data.repository.RuntimeConfigRepository
import io.github.zhh_lgtm.nexo.application.api.SettingsActorKind

@Volatile
private var testOverride: ModelCatalogStore? = null

internal val NexoModelCatalog = ModelCatalogCoordinator(
    catalog = ProviderRepository,
    runtime = RuntimeConfigRepository,
    newRemoteModels = ModelRepository::newRemoteModels,
    writer = RepositoryCatalogWriter(
        providers = ProviderRepository,
        models = ModelRepository,
        runtime = RuntimeConfigRepository,
        service = { NexoApp.serviceInstance },
        applyLocal = { id, parameters ->
            NexoSettingsControlPlane.get(SettingsDataStore.applicationContext())
                .applyJson(id, parameters, SettingsActorKind.LOCAL_USER)
        },
    ),
    health = ProviderConnectionHealthStore,
    localModels = { LocalModelRepository.models },
    accountReady = { provider ->
        ProviderCredentialRepository.account(provider.id, provider.authMode)?.let { account ->
            !account.needsReauthentication && account.planEnabled
        } == true
    },
    primaryChanged = { change ->
        NexoLocalEngines.arbiter.onPrimaryModelChanged(
            isLocalBuiltIn = change.isLocalBuiltIn,
            providerId = change.current?.providerId,
        )
    },
    overrideStore = { testOverride },
)

@VisibleForTesting
internal fun ModelCatalogCoordinator.overrideForTesting(store: ModelCatalogStore) {
    testOverride = store
}

@VisibleForTesting
internal fun ModelCatalogCoordinator.resetForTesting() {
    testOverride = null
    close()
}
