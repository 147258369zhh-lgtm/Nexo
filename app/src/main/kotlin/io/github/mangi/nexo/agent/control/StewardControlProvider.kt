package io.github.mangi.nexo.agent.control

import io.github.mangi.nexo.storage.NexoMetricsDatabase
import io.github.mangi.nexo.agent.accessibility.AgentAccessibilityBridge
import io.github.mangi.nexo.agent.device.RootAccess
import io.github.mangi.nexo.agent.device.wirelessadb.WirelessAdbRuntime
import io.github.mangi.nexo.agent.runtime.AgentTokenPriceStore
import io.github.mangi.nexo.agent.runtime.CustomPriceScheduleStore
import io.github.mangi.nexo.agent.terminal.TerminalRuntime
import io.github.mangi.nexo.data.datastore.SettingsDataStore
import io.github.mangi.nexo.data.repository.ModelRepository
import io.github.mangi.nexo.data.repository.ProviderCredentialRepository
import io.github.mangi.nexo.data.repository.LocalModelRepository
import io.github.mangi.nexo.data.repository.ProviderConnectionProbe
import io.github.mangi.nexo.data.repository.ProviderRepository
import io.github.mangi.nexo.data.repository.RuntimeConfigRepository
import io.github.mangi.nexo.data.repository.connectionHealthFailure

internal val StewardControlProvider = StewardControls(
    registry = { NexoAppControlRegistry },
    providerStore = ProviderRepository,
    models = ModelRepository,
    probe = ProviderConnectionProbe,
    activate = {
        probeAndActivateModelRegistration(
            ProviderRepository, ModelRepository, SettingsDataStore,
            ProviderCredentialRepository::binding, ProviderCredentialRepository::isCurrent,
            NexoControlPolicyAdapter::effectiveMode, ::connectionHealthFailure,
        ) { context, provider, model -> ProviderConnectionProbe.test(context, provider, model).map { it.message } }
    },
    runtime = RuntimeConfigRepository,
    localModelCount = { LocalModelRepository.recordsForAbility().size },
    metricCount = { NexoMetricsDatabase.get(it).dao().records().size },
    hasExecutable = { TerminalRuntime.nativeExecutable(it) != null },
    wirelessStatus = { context ->
        val snapshot = WirelessAdbRuntime.connectionSnapshot(context)
        StewardControls.WirelessStatus(snapshot.paired, snapshot.connected)
    },
    rootGranted = { RootAccess.isGranted },
    accessibilityAvailable = { AgentAccessibilityBridge.isAvailable(it) },
    schedules = CustomPriceScheduleStore,
    prices = ::AgentTokenPriceStore,
)
