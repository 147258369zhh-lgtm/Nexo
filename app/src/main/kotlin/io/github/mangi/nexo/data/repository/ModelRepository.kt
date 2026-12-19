package io.github.mangi.nexo.data.repository

internal object ModelRepository : ProviderModelStore(
    providers = ProviderRepository,
    currentAccount = ProviderCredentialRepository::isCurrent,
)
