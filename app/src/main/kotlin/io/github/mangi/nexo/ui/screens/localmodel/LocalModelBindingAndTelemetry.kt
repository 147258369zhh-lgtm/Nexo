@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package io.github.mangi.nexo.ui.screens.localmodel

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.device.LocalNetworkPermission
import io.github.mangi.nexo.application.localmodel.LocalModelCatalogService
import io.github.mangi.nexo.application.localmodel.LocalServicePresets
import io.github.mangi.nexo.application.localmodel.chooseLocalServerModelId
import io.github.mangi.nexo.data.repository.LocalDevicePerformanceSnapshot
import io.github.mangi.nexo.data.repository.LocalModelDownloadStage
import io.github.mangi.nexo.data.repository.LocalModelDownloadState
import io.github.mangi.nexo.data.repository.LocalModelPerformanceMonitor
import io.github.mangi.nexo.data.repository.LocalModelRecord
import io.github.mangi.nexo.data.repository.LocalModelRuntimeState
import io.github.mangi.nexo.data.repository.LocalPerformanceWarning
import io.github.mangi.nexo.data.repository.endpointRequiresLocalNetworkPermission
import io.github.mangi.nexo.ui.components.MiuixScaffoldPage
import io.github.mangi.nexo.ui.components.NexoCompactAction
import io.github.mangi.nexo.ui.components.NexoSettingsArrowPreference as ArrowPreference
import io.github.mangi.nexo.ui.components.NexoSettingsCard as Card
import io.github.mangi.nexo.ui.components.NexoSettingsSwitchPreference as SwitchPreference
import io.github.mangi.nexo.ui.components.NexoTextButton as TextButton
import io.github.mangi.nexo.ui.components.NexoTextField as TextField
import io.github.mangi.nexo.ui.components.StatusSuccess
import io.github.mangi.nexo.ui.pages.providers.ProviderSection
import io.github.mangi.nexo.ui.pages.providers.TagChip
import io.github.mangi.nexo.ui.pages.providers.TagChipTone
import java.text.DecimalFormat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun LocalModelBindingScreen(
    record: LocalModelRecord,
    snapshot: LocalDevicePerformanceSnapshot,
    saving: Boolean,
    autoAttaching: Boolean,
    serverError: String?,
    onBack: () -> Unit,
    onAutoAttach: () -> Unit,
    onConfirm: (endpoint: String, serverModelId: String, contextWindow: Int, tools: Boolean, vision: Boolean) -> Unit,
) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val performance = LocalModelPerformanceMonitor.recommend(snapshot, record)
    var endpoint by rememberSaveable(record.id) { mutableStateOf(record.serviceEndpoint) }
    var serverModelId by rememberSaveable(record.id) { mutableStateOf(record.serverModelId) }
    var contextWindow by rememberSaveable(record.id) {
        mutableStateOf(
            if (record.boundModelSelectionId != null) record.contextWindow.toString()
            else performance.contextWindow.toString(),
        )
    }
    var contextWindowInitialized by rememberSaveable(record.id) {
        mutableStateOf(record.boundModelSelectionId != null || snapshot.measured)
    }
    LaunchedEffect(record.id, snapshot.measured, performance.contextWindow) {
        if (!contextWindowInitialized && snapshot.measured) {
            contextWindow = performance.contextWindow.toString()
            contextWindowInitialized = true
        }
    }
    var supportsTools by rememberSaveable(record.id) { mutableStateOf(record.supportsTools) }
    var supportsVision by rememberSaveable(record.id) { mutableStateOf(record.supportsVision) }
    var formError by rememberSaveable(record.id) { mutableStateOf<String?>(null) }
    var probing by rememberSaveable(record.id) { mutableStateOf(false) }
    var probeMessage by rememberSaveable(record.id) { mutableStateOf<String?>(null) }
    var probeFailed by rememberSaveable(record.id) { mutableStateOf(false) }
    var discoveredModelIds by remember(record.id) { mutableStateOf(emptyList<String>()) }
    var localNetworkAccess by rememberSaveable(record.id) {
        mutableStateOf(LocalNetworkPermission.accessState(context))
    }
    val localNetworkPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {
        localNetworkAccess = LocalNetworkPermission.accessState(context)
        probeFailed = !it
        probeMessage = if (it) null else context.getString(R.string.local_models_local_network_required)
    }
    MiuixScaffoldPage(
        title = stringResource(R.string.local_models_bind_title),
        onBack = onBack,
    ) {
        item(key = "bind_summary") {
            Card(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        record.displayName,
                        style = MiuixTheme.textStyles.headline2,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        stringResource(R.string.local_models_bind_summary),
                        style = MiuixTheme.textStyles.body2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        TagChip(snapshot.socLabel, TagChipTone.Emphasized)
                        TagChip(
                            stringResource(
                                R.string.local_models_device_recommendation_value,
                                formatCompactLocalContext(performance.contextWindow),
                                performance.threads,
                            ),
                        )
                    }
                    performance.warnings.forEach { warning ->
                        Text(
                            performanceWarningText(warning),
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.error,
                        )
                    }
                    TextButton(
                        text = if (autoAttaching) stringResource(R.string.local_models_attaching)
                        else stringResource(R.string.local_models_bind_auto),
                        enabled = !autoAttaching && !saving,
                        colors = ButtonDefaults.textButtonColorsPrimary(),
                        modifier = Modifier.fillMaxWidth(),
                        onClick = onAutoAttach,
                    )
                    TextButton(
                        text = stringResource(R.string.local_models_apply_device_profile),
                        onClick = {
                            contextWindow = performance.contextWindow.toString()
                            contextWindowInitialized = true
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
        item(key = "service_fields") {
            ProviderSection(title = stringResource(R.string.local_models_bind_service_section)) {
                Text(
                    stringResource(R.string.local_models_service_presets),
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                )
                FlowRow(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    LocalServicePresets.forEach { (label, value) ->
                        TextButton(
                            text = label,
                            onClick = {
                                endpoint = value
                                formError = null
                            },
                        )
                    }
                }
                TextField(
                    value = endpoint,
                    onValueChange = {
                        endpoint = it.take(2_000)
                        formError = null
                    },
                    label = stringResource(R.string.local_models_service_endpoint),
                    supportingText = stringResource(R.string.local_models_service_endpoint_hint),
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp).fillMaxWidth(),
                    singleLine = true,
                )
                if (endpointRequiresLocalNetworkPermission(endpoint) &&
                    localNetworkAccess == LocalNetworkPermission.AccessState.DENIED
                ) {
                    Text(
                        stringResource(R.string.local_models_local_network_required),
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.error,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    )
                    TextButton(
                        text = stringResource(R.string.local_models_grant_local_network),
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                        onClick = {
                            localNetworkPermissionLauncher.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
                        },
                    )
                }
                TextButton(
                    text = if (probing) stringResource(R.string.local_models_probe_probing)
                    else stringResource(R.string.local_models_probe_action),
                    enabled = !probing && (
                        !endpointRequiresLocalNetworkPermission(endpoint) ||
                            localNetworkAccess != LocalNetworkPermission.AccessState.DENIED
                        ),
                    colors = ButtonDefaults.textButtonColorsPrimary(),
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp),
                    onClick = {
                        val normalized = runCatching {
                            LocalModelCatalogService.validateServiceEndpoint(endpoint)
                        }.getOrElse { failure ->
                            probeFailed = true
                            probeMessage = failure.message
                            return@TextButton
                        }
                        endpoint = normalized
                        probing = true
                        probeFailed = false
                        probeMessage = null
                        scope.launch {
                            try {
                                val discovery = LocalModelPerformanceMonitor.discoverModels(normalized)
                                discoveredModelIds = discovery.modelIds
                                if (discovery.modelIds.isNotEmpty()) {
                                    serverModelId = chooseLocalServerModelId(discovery.modelIds, record.displayName)
                                    probeMessage = context.getString(
                                        R.string.local_models_probe_success,
                                        discovery.modelIds.size,
                                        discovery.latencyMs,
                                    )
                                } else {
                                    probeFailed = true
                                    probeMessage = context.getString(R.string.local_models_probe_empty)
                                }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (failure: Exception) {
                                discoveredModelIds = emptyList()
                                probeFailed = true
                                probeMessage = context.getString(
                                    R.string.local_models_probe_failed,
                                    failure.message ?: failure.javaClass.simpleName,
                                )
                            } finally {
                                probing = false
                            }
                        }
                    },
                )
                probeMessage?.let { message ->
                    Text(
                        text = message,
                        style = MiuixTheme.textStyles.footnote1,
                        color = if (probeFailed) MiuixTheme.colorScheme.error else MiuixTheme.colorScheme.primary,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    )
                }
                if (discoveredModelIds.isNotEmpty()) {
                    FlowRow(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        discoveredModelIds.forEach { modelId ->
                            val selected = serverModelId == modelId
                            NexoCompactAction(
                                text = modelId,
                                selected = selected,
                                icon = if (selected) Icons.Rounded.Check else null,
                                onClick = {
                                    serverModelId = modelId
                                    formError = null
                                },
                            )
                        }
                    }
                }
                TextField(
                    value = serverModelId,
                    onValueChange = {
                        serverModelId = it.take(240)
                        formError = null
                    },
                    label = stringResource(R.string.local_models_server_model_id),
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp).fillMaxWidth(),
                    singleLine = true,
                )
                TextField(
                    value = contextWindow,
                    onValueChange = {
                        contextWindow = it.filter(Char::isDigit).take(7)
                        contextWindowInitialized = true
                        formError = null
                    },
                    label = stringResource(R.string.local_models_context_window),
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp).fillMaxWidth(),
                    singleLine = true,
                )
            }
        }
        item(key = "capabilities") {
            ProviderSection(title = stringResource(R.string.local_models_capabilities_title)) {
                SwitchPreference(
                    title = stringResource(R.string.local_models_tools),
                    summary = stringResource(R.string.local_models_tools_summary),
                    checked = supportsTools,
                    onCheckedChange = { supportsTools = it },
                )
                SwitchPreference(
                    title = stringResource(R.string.local_models_vision),
                    summary = stringResource(R.string.local_models_vision_summary),
                    checked = supportsVision,
                    onCheckedChange = { supportsVision = it },
                )
            }
        }
        item(key = "bind_error") {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                (formError ?: serverError)?.let { error ->
                    Text(
                        text = error,
                        style = MiuixTheme.textStyles.body2,
                        color = MiuixTheme.colorScheme.error,
                    )
                }
            }
        }
        item(key = "bind_action") {
            TextButton(
                text = if (saving) stringResource(R.string.local_models_bind_saving)
                else stringResource(R.string.local_models_bind_action_short),
                enabled = !saving,
                colors = ButtonDefaults.textButtonColorsPrimary(),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                onClick = {
                    val length = contextWindow.toIntOrNull()
                    formError = runCatching {
                        LocalModelCatalogService.validateServiceEndpoint(endpoint)
                        require(serverModelId.isNotBlank()) {
                            context.getString(R.string.local_models_model_id_required)
                        }
                        require(serverModelId.length <= 240) {
                            context.getString(R.string.local_models_model_id_too_long)
                        }
                        require(length != null && length in 1_024..1_048_576) {
                            context.getString(R.string.local_models_context_invalid)
                        }
                    }.exceptionOrNull()?.message
                    if (formError == null) {
                        onConfirm(endpoint, serverModelId, requireNotNull(length), supportsTools, supportsVision)
                    }
                },
            )
        }
        item(key = "bind_bottom_space") { Spacer(Modifier.height(18.dp)) }
    }
}

@Composable
internal fun LocalDevicePerformanceEffects(
    context: Context,
    onChanged: (LocalDevicePerformanceSnapshot) -> Unit,
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val latestOnChanged by rememberUpdatedState(onChanged)
    LaunchedEffect(context, lifecycleOwner) {
        val requests = Channel<Unit>(Channel.CONFLATED)
        fun refresh() { requests.trySend(Unit) }
        val power = withContext(Dispatchers.IO) { context.getSystemService(PowerManager::class.java) }
        val thermalListener = PowerManager.OnThermalStatusChangedListener { refresh() }
        val powerSaveReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                refresh()
            }
        }
        val lifecycleObserver = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refresh()
        }
        lifecycleOwner.lifecycle.addObserver(lifecycleObserver)
        var thermalRegistered = false
        var receiverRegistered = false
        try {
            withContext(Dispatchers.IO) {
                power.addThermalStatusListener(ContextCompat.getMainExecutor(context), thermalListener)
                thermalRegistered = true
                ContextCompat.registerReceiver(
                    context,
                    powerSaveReceiver,
                    IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED),
                    ContextCompat.RECEIVER_NOT_EXPORTED,
                )
                receiverRegistered = true
            }
            refresh()
            for (request in requests) {
                if (lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                    try {
                        latestOnChanged(LocalModelPerformanceMonitor.captureDeferred(context))
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // 保留上一次有效采样，等待下次状态事件重试
                    }
                }
            }
        } finally {
            requests.close()
            lifecycleOwner.lifecycle.removeObserver(lifecycleObserver)
            withContext(NonCancellable + Dispatchers.IO) {
                if (receiverRegistered) runCatching { context.unregisterReceiver(powerSaveReceiver) }
                if (thermalRegistered) runCatching { power.removeThermalStatusListener(thermalListener) }
            }
        }
    }
}

internal fun runtimeStateLabel(state: LocalModelRuntimeState): Int = when (state) {
    LocalModelRuntimeState.STOPPED -> R.string.local_models_runtime_state_stopped
    LocalModelRuntimeState.STARTING -> R.string.local_models_runtime_state_starting
    LocalModelRuntimeState.READY -> R.string.local_models_runtime_state_ready
    LocalModelRuntimeState.GENERATING -> R.string.local_models_runtime_state_generating
    LocalModelRuntimeState.FAILED -> R.string.local_models_runtime_state_failed
}

@Composable
internal fun performanceWarningText(warning: LocalPerformanceWarning): String = when (warning) {
    LocalPerformanceWarning.LOW_AVAILABLE_MEMORY -> stringResource(R.string.local_models_warning_memory)
    LocalPerformanceWarning.LOW_STORAGE -> stringResource(R.string.local_models_warning_storage)
    LocalPerformanceWarning.THERMAL_PRESSURE -> stringResource(R.string.local_models_warning_thermal)
    LocalPerformanceWarning.POWER_SAVING -> stringResource(R.string.local_models_warning_power_saving)
}

@Composable
internal fun LocalRuntimeSignal(state: LocalModelRuntimeState) {
    val color = when (state) {
        LocalModelRuntimeState.READY,
        LocalModelRuntimeState.GENERATING,
        -> StatusSuccess

        LocalModelRuntimeState.STARTING -> StatusSuccess.copy(alpha = 0.55f)
        LocalModelRuntimeState.FAILED -> MiuixTheme.colorScheme.error
        LocalModelRuntimeState.STOPPED -> MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.72f)
    }
    Box(
        modifier = Modifier
            .size(12.dp)
            .background(color.copy(alpha = 0.16f), CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.size(6.dp).background(color, CircleShape))
    }
}

@Composable
internal fun downloadTitle(state: LocalModelDownloadState): String = when (state.stage) {
    LocalModelDownloadStage.VERIFYING -> stringResource(R.string.local_models_download_verifying)
    LocalModelDownloadStage.COMPLETED -> stringResource(R.string.local_models_download_complete)
    LocalModelDownloadStage.FAILED -> stringResource(R.string.local_models_download_failed, state.message.orEmpty())
    LocalModelDownloadStage.CANCELLED -> stringResource(R.string.local_models_download_cancelled)
    else -> stringResource(R.string.local_models_download_active, state.displayName)
}

internal fun formatLocalModelBytes(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    val units = arrayOf("B", "KB", "MB", "GB", "TB")
    var value = bytes.toDouble()
    var unit = 0
    while (value >= 1024.0 && unit < units.lastIndex) {
        value /= 1024.0
        unit++
    }
    return DecimalFormat(if (value >= 100 || unit == 0) "0" else "0.0").format(value) + " " + units[unit]
}

internal fun formatCompactLocalContext(tokens: Int): String = when {
    tokens >= 1_000_000 -> "${tokens / 1_000_000}M"
    tokens >= 1_000 -> "${tokens / 1_000}K"
    else -> tokens.toString()
}
