package io.github.mangi.nexo.application.localmodel

import io.github.mangi.nexo.NexoApp
import io.github.mangi.nexo.agent.model.LocalModelRuntimeStateHost
import io.github.mangi.nexo.data.repository.LocalModelPerformanceMonitor
import io.github.mangi.nexo.data.repository.LocalModelRepository
import io.github.mangi.nexo.data.repository.RuntimeConfigRepository

internal val LocalModelCatalogService = LocalModelCatalogActions(
    store = LocalModelRepository,
    runtime = LocalModelRuntimeStateHost.runtime,
    discover = { LocalModelPerformanceMonitor.discoverModels(it) },
    syncPreferences = { RuntimeConfigRepository.syncToRemotePreferences(NexoApp.serviceInstance) },
)
