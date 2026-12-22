package io.github.mangi.nexo.ui

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.mangi.nexo.agent.accessibility.AccessibilityConnectionStatus
import io.github.mangi.nexo.agent.device.settingsRuntime
import io.github.mangi.nexo.agent.permission.AgentPermissionPolicy
import io.github.mangi.nexo.agent.terminal.DebianEnvironmentState
import io.github.mangi.nexo.agent.terminal.LinuxDistribution
import io.github.mangi.nexo.agent.terminal.LinuxEnvironmentSettingsRepository
import io.github.mangi.nexo.agent.terminal.LinuxExecutionBackend
import io.github.mangi.nexo.agent.terminal.UbuntuEnvironmentInstaller
import io.github.mangi.nexo.application.approval.PendingApprovalInboxService
import io.github.mangi.nexo.application.model.CatalogLoadState
import io.github.mangi.nexo.application.model.ModelCatalogSnapshot
import io.github.mangi.nexo.application.model.NexoModelCatalog
import io.github.mangi.nexo.BuildConfig
import io.github.mangi.nexo.data.model.TtsProvider
import io.github.mangi.nexo.data.repository.AgentMemoryRepository
import io.github.mangi.nexo.data.repository.AutoBackupSettings
import io.github.mangi.nexo.data.repository.AutoBackupStore
import io.github.mangi.nexo.fork.a2a.A2AInboundApprovalRepository
import io.github.mangi.nexo.fork.conversations.ConversationArchiveSettings
import io.github.mangi.nexo.fork.conversations.ConversationExtensionRepository
import io.github.mangi.nexo.R
import io.github.mangi.nexo.ui.app.LocalAppearanceSettings
import io.github.mangi.nexo.ui.app.rememberDeviceCapabilities
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.ui.settings.SettingsDestination
import io.github.zhh_lgtm.nexo.ui.settings.SettingsSummary
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

private val ubuntuStatusMemoryCache = ConcurrentHashMap<LinuxExecutionBackend, DebianEnvironmentState>()

/** Called by the lazy row, so inactive destinations never subscribe to their data sources. */
@Composable
internal fun settingsSummary(context: Context, destination: SettingsDestination): SettingsSummary = when (destination) {
    SettingsDestination.ModelProviders,
    SettingsDestination.LocalModels,
    SettingsDestination.CapabilitySettings -> SettingsSummary(catalogSummary(destination))
    SettingsDestination.Memory -> {
        val enabled by remember { AgentMemoryRepository.enabledFlow() }
            .collectAsStateWithLifecycle(initialValue = true)
        SettingsSummary(if (enabled) "已开启" else "已关闭")
    }
    SettingsDestination.Permissions -> securitySummary(context)
    SettingsDestination.LinuxEnvironment -> SettingsSummary(ubuntuSummary(context))
    SettingsDestination.SystemEnhance -> {
        val capabilities = rememberDeviceCapabilities()
        SettingsSummary(
            when {
                capabilities.root.isGranted -> "已就绪"
                capabilities.xposedConnected -> "框架已连"
                else -> null
            },
        )
    }
    SettingsDestination.AppearanceSettings ->
        SettingsSummary(if (LocalAppearanceSettings.current.skin.isGlass) "液态玻璃" else "经典")
    SettingsDestination.Workspace -> {
        val archive by remember(context) {
            flow { emitAll(ConversationExtensionRepository.observeArchiveSettings(context)) }.flowOn(Dispatchers.IO)
        }.collectAsStateWithLifecycle(initialValue = ConversationArchiveSettings())
        SettingsSummary(if (archive.enabled) "${archive.idleDays} 天归档" else null)
    }
    SettingsDestination.DataBackup -> {
        val backup by remember(context) {
            AutoBackupStore.observeSettings(context).flowOn(Dispatchers.IO)
        }.collectAsStateWithLifecycle(initialValue = AutoBackupSettings())
        SettingsSummary(if (backup.enabled) "每 ${backup.days} 天" else null)
    }
    SettingsDestination.About -> SettingsSummary("v${BuildConfig.VERSION_NAME}")
    else -> SettingsSummary()
}

@Composable
private fun catalogSummary(destination: SettingsDestination): String? {
    val loading = stringResource(R.string.settings_provider_loading)
    val failed = stringResource(R.string.settings_provider_load_failed)
    val unset = stringResource(R.string.settings_not_configured)
    val project = remember(destination, loading, failed, unset) {
        { snapshot: ModelCatalogSnapshot ->
            when (destination) {
                SettingsDestination.ModelProviders -> when (snapshot.loadState) {
                    CatalogLoadState.LOADING -> loading
                    CatalogLoadState.FAILED -> failed
                    CatalogLoadState.LOADED -> snapshot.primaryChat?.provider?.name
                        ?: if (snapshot.providers.isNotEmpty()) "${snapshot.providers.size} 服务商" else unset
                }
                SettingsDestination.LocalModels -> if (snapshot.localModels.isNotEmpty()) "已就绪" else "未配置"
                SettingsDestination.CapabilitySettings -> with(snapshot.speechSettings) {
                    when {
                        duplexConversation -> "双工开"
                        recognitionEnabled || tts != TtsProvider.NONE -> "已配置"
                        else -> null
                    }
                }
                else -> null
            }
        }
    }
    val label by remember(project) {
        NexoModelCatalog.snapshot.map { project(it) }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = remember(project) { project(NexoModelCatalog.snapshot.value) })
    return label
}

@Composable
private fun securitySummary(context: Context): SettingsSummary {
    val accessibility by remember { settingsRuntime.state.map { it.accessibilityHealth.status }.distinctUntilChanged() }
        .collectAsStateWithLifecycle(initialValue = settingsRuntime.state.value.accessibilityHealth.status)
    val capabilities = rememberDeviceCapabilities()
    val mode by remember { AgentPermissionPolicy.modeFlow() }
        .collectAsStateWithLifecycle(initialValue = AgentPermissionMode.SMART_APPROVAL)
    val pending by remember(context) {
        flow { emitAll(PendingApprovalInboxService.observePending(context)) }
            .map { it.size }.distinctUntilChanged().flowOn(Dispatchers.IO)
    }.collectAsStateWithLifecycle(initialValue = 0)
    val a2aPending by remember(context) {
        flow { emitAll(A2AInboundApprovalRepository(context).observe()) }
            .catch { emit(emptyList()) }.map { it.size }.distinctUntilChanged().flowOn(Dispatchers.IO)
    }.collectAsStateWithLifecycle(initialValue = 0)
    val modeLabel = when (mode) {
        AgentPermissionMode.FULL_ACCESS -> "完全访问"
        AgentPermissionMode.SMART_APPROVAL -> "智能审批"
        AgentPermissionMode.MANUAL_APPROVAL -> "手动审批"
    }
    val channel = when {
        capabilities.root.isGranted -> "Root"
        accessibility == AccessibilityConnectionStatus.CONNECTED -> "无障碍"
        else -> "待授权"
    }
    return SettingsSummary("$modeLabel · $channel", pending + a2aPending)
}

@Composable
private fun ubuntuSummary(context: Context): String {
    val backend by remember(context) {
        LinuxEnvironmentSettingsRepository.backendFlow(context, LinuxDistribution.UBUNTU).flowOn(Dispatchers.IO)
    }.collectAsStateWithLifecycle(initialValue = null)
    val cached = backend?.let { ubuntuStatusMemoryCache[it] } ?: DebianEnvironmentState.NOT_INSTALLED
    val state by produceState(initialValue = cached, context, backend) {
        val current = backend ?: return@produceState
        val resolved = withContext(Dispatchers.IO) {
            runCatching { UbuntuEnvironmentInstaller(context, backend = current).status().state }
                .getOrDefault(DebianEnvironmentState.NOT_INSTALLED)
        }
        ubuntuStatusMemoryCache[current] = resolved
        value = resolved
    }
    return when (state) {
        DebianEnvironmentState.READY -> "Ubuntu"
        DebianEnvironmentState.BASE_READY -> "底座就绪"
        DebianEnvironmentState.NOT_INSTALLED -> "未安装"
    }
}
