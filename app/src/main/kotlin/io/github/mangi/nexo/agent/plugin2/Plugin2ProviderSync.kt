package io.github.mangi.nexo.agent.plugin2

import android.content.Context
import io.github.mangi.nexo.data.repository.ProviderRepository

/** The app owns the model catalog. Plugin installation owns only the declared provider projection. */
internal fun Plugin2Store(
    context: Context,
    secretStore: Plugin2SecretStore = Plugin2SecretStore(context),
): Plugin2Store = Plugin2Store(context, providerSync::synchronize, secretStore)

private val providerSync = Plugin2ProviderSync(
    find = { ProviderRepository.providerById(it) },
    add = { ProviderRepository.addProvider(it) },
    update = { ProviderRepository.updateProvider(it) },
    remove = { ProviderRepository.deleteProvider(it) },
)
