package io.github.mangi.nexo.data.repository

import io.github.libxposed.service.XposedService
import io.github.mangi.nexo.agent.control.NexoSettingsControlPlane
import io.github.mangi.nexo.agent.subagent.SubagentProfileCatalog
import io.github.mangi.nexo.config.HookPreferences
import io.github.mangi.nexo.config.Prefs
import io.github.mangi.nexo.data.datastore.SettingsDataStore
import io.github.zhh_lgtm.nexo.application.api.SettingsActorKind

internal val RuntimeConfigRepository = RuntimeModelConfiguration<XposedService>(
    catalog = ProviderRepository,
    applyLocal = { id, parameters ->
        NexoSettingsControlPlane.get(SettingsDataStore.applicationContext())
            .applyJson(id, parameters, SettingsActorKind.LOCAL_USER)
    },
    useBuiltinDefaults = { SubagentProfileCatalog.get(it)?.builtin != false },
    remotePreferences = HookPreferences::remotePreferencesForUi,
    snapshotKey = Prefs.Keys.AGENT_RUNTIME_CONFIG_JSON,
    compactionEnabled = { Prefs.isEnabled(Prefs.Keys.AGENT_AUTO_COMPACTION_ENABLED) },
    subagentsEnabled = { Prefs.isEnabled(Prefs.Keys.AGENT_SUBAGENT_ENABLED) },
    oauthReady = { provider ->
        runCatching {
            ProviderCredentialRepository.account(provider.id, provider.authMode)
                ?.let { !it.needsReauthentication && it.planEnabled } == true
        }.getOrDefault(false)
    },
)
