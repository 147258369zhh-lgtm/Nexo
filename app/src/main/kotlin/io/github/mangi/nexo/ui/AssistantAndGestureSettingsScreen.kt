package io.github.mangi.nexo.ui

import android.app.role.RoleManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.FilterAlt
import androidx.compose.material.icons.rounded.Hearing
import androidx.compose.material.icons.rounded.Inventory
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.SettingsVoice
import androidx.compose.material.icons.rounded.SupportAgent
import androidx.compose.material.icons.rounded.SwipeUp
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.mangi.nexo.NexoApp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.device.NexoSoftReboot
import io.github.mangi.nexo.agent.device.NexoSoftRebootResult
import io.github.mangi.nexo.config.PowerAssistantTarget
import io.github.mangi.nexo.config.Prefs
import io.github.mangi.nexo.config.HookPreferences.putStringSync
import io.github.mangi.nexo.core.AuxiliaryHookSubsystemId
import io.github.mangi.nexo.core.AuxiliaryHookTelemetryStore
import io.github.mangi.nexo.core.HookSupport
import io.github.mangi.nexo.core.ModuleConfig
import io.github.mangi.nexo.systemizer.GoogleAppSystemizerInstaller
import io.github.mangi.nexo.systemizer.RootManager
import io.github.mangi.nexo.systemizer.SystemizerInstallResult
import io.github.mangi.nexo.ui.app.EnhancementSettingsHistory
import io.github.mangi.nexo.ui.app.SettingsRuntimeSnapshotStore
import io.github.mangi.nexo.ui.app.rememberDeviceCapabilities
import io.github.mangi.nexo.ui.components.MiuixDialogActions
import io.github.mangi.nexo.ui.components.MiuixScaffoldPage
import io.github.mangi.nexo.ui.components.NexoCompactAction
import io.github.mangi.nexo.ui.components.NexoIconTile
import io.github.mangi.nexo.ui.components.NexoIconTone
import io.github.mangi.nexo.ui.components.NexoSettingsArrowPreference as ArrowPreference
import io.github.mangi.nexo.ui.components.NexoSettingsDropdownPreference as OverlayDropdownPreference
import io.github.mangi.nexo.ui.components.NexoSettingsTabs
import io.github.mangi.nexo.ui.components.NexoStatusPill
import io.github.mangi.nexo.ui.components.NexoStatusTone
import io.github.mangi.nexo.ui.components.NexoWindowDialog as WindowDialog
import io.github.mangi.nexo.ui.navigation.AppRoute
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal enum class GoogleSystemizerStatus {
    CHECKING,
    NOT_INSTALLED,
    USER_APP,
    SYSTEMIZED,
}

internal fun googleSystemizerStatusText(status: GoogleSystemizerStatus, rootGranted: Boolean): String = when (status) {
    GoogleSystemizerStatus.CHECKING -> "检测中…"
    GoogleSystemizerStatus.NOT_INSTALLED -> "未安装 Google App"
    GoogleSystemizerStatus.SYSTEMIZED -> "已系统化 (priv-app)"
    GoogleSystemizerStatus.USER_APP -> if (rootGranted) "点击转为系统应用" else "需要 Root 授权"
}

internal fun googleSystemizerStatusPill(status: GoogleSystemizerStatus): Pair<String, NexoStatusTone> = when (status) {
    GoogleSystemizerStatus.CHECKING -> "检测中" to NexoStatusTone.Neutral
    GoogleSystemizerStatus.NOT_INSTALLED -> "未安装" to NexoStatusTone.Neutral
    GoogleSystemizerStatus.USER_APP -> "未系统化" to NexoStatusTone.Warning
    GoogleSystemizerStatus.SYSTEMIZED -> "已系统化" to NexoStatusTone.Positive
}

@Composable
internal fun DigitalAssistantSettingsScreen(onBack: () -> Unit, onNavigate: (AppRoute) -> Unit) =
    MiuixScaffoldPage(
        title = "系统助理与手势",
        onBack = onBack,
    ) {
        item(key = "assistant_and_gesture_embedded") {
            AssistantAndGestureEmbeddedContent(
                onNavigate = onNavigate,
                onOpenAccessTab = { onNavigate(AppRoute.SystemEnhance) },
            )
        }
    }

@Composable
internal fun SearchGestureSettingsScreen(onBack: () -> Unit, onNavigate: (AppRoute) -> Unit) {
    val context = LocalContext.current
    val appContext = context.applicationContext
    val coroutineScope = rememberCoroutineScope()
    val prefs = NexoApp.settingsPreferences.collectAsStateWithLifecycle().value
    LaunchedEffect(appContext) {
        (appContext as? NexoApp)?.prepareSettingsPreferences()
    }
    MiuixScaffoldPage(
        title = stringResource(R.string.settings_search_gestures_title),
        onBack = onBack,
    ) {
        item(key = "search_gestures") {
            SettingsSectionHeader(stringResource(R.string.settings_search_gestures_title))
            SettingsGroupCard {
                SwitchPref(
                    scope = coroutineScope,
                    context = context,
                    prefs = prefs,
                    title = stringResource(R.string.ui_long_press_on_the_gesture_bar_triggers_a_circle_to_s_b80117),
                    key = Prefs.Keys.GESTURE_BAR_CIRCLE_TO_SEARCH,
                    icon = Icons.Rounded.SwipeUp,
                    iconTint = SettingsIconColors.Blue,
                )
                SwitchPref(
                    scope = coroutineScope,
                    context = context,
                    prefs = prefs,
                    title = stringResource(R.string.ui_long_press_with_two_fingers_to_trigger_a_circle_sear_ab597a),
                    key = Prefs.Keys.DOUBLE_FINGER_CIRCLE_TO_SEARCH,
                    icon = Icons.Rounded.TouchApp,
                    iconTint = SettingsIconColors.Blue,
                )
            }
            if (prefs == null) {
                SettingsGroupCard {
                    ArrowPreference(
                        title = stringResource(R.string.capability_enhancements),
                        summary = stringResource(R.string.settings_framework_required),
                        onClick = { onNavigate(AppRoute.SystemEnhance) },
                    )
                }
            }
        }
    }
}

@Composable
internal fun AssistantAndGestureEmbeddedContent(
    onNavigate: (AppRoute) -> Unit,
    onOpenAccessTab: () -> Unit,
) {
    val context = LocalContext.current
    val appContext = context.applicationContext
    val coroutineScope = rememberCoroutineScope()
    val capabilities = rememberDeviceCapabilities()
    val rootGranted = capabilities.root.isGranted
    val assistantActive = remember {
        SettingsRuntimeSnapshotStore.state.map { it.assistantActive }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = SettingsRuntimeSnapshotStore.state.value.assistantActive).value
    val enhancementHistory = remember(appContext) { EnhancementSettingsHistory(context) }
    var hasUsedSystemizer by remember { mutableStateOf(enhancementHistory.hasUsedSystemizer) }
    var systemizerStatus by remember { mutableStateOf(GoogleSystemizerStatus.CHECKING) }
    var showSystemizerDialog by remember { mutableStateOf(false) }
    var installingSystemizer by remember { mutableStateOf(false) }
    var showSystemizerRebootDialog by remember { mutableStateOf(false) }
    var systemizerRebootManager by remember { mutableStateOf<RootManager?>(null) }
    var requestingSoftReboot by remember { mutableStateOf(false) }
    var savingPowerTarget by remember { mutableStateOf(false) }
    var resettingBreaker by remember { mutableStateOf(false) }
    var breakerFeedback by remember { mutableStateOf<String?>(null) }

    val openAssistantSettings: () -> Unit = {
        val roleOpened = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                val roles = context.getSystemService(RoleManager::class.java)
                if (roles != null && roles.isRoleAvailable(RoleManager.ROLE_ASSISTANT) &&
                    !roles.isRoleHeld(RoleManager.ROLE_ASSISTANT)
                ) {
                    context.startActivity(roles.createRequestRoleIntent(RoleManager.ROLE_ASSISTANT))
                    true
                } else false
            }.getOrDefault(false)
        } else false
        val opened = roleOpened || listOf(
            Settings.ACTION_VOICE_INPUT_SETTINGS,
            Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS,
            Settings.ACTION_SETTINGS,
        ).any { action -> runCatching { context.startActivity(Intent(action)); true }.getOrDefault(false) }
        if (!opened) {
            Toast.makeText(context, context.getString(R.string.settings_open_assistant_failed), Toast.LENGTH_SHORT).show()
        }
    }

    val prefs = NexoApp.settingsPreferences.collectAsStateWithLifecycle().value
    val auxTelemetry by AuxiliaryHookTelemetryStore.telemetryBySubsystem.collectAsStateWithLifecycle()

    LaunchedEffect(appContext) {
        (appContext as? NexoApp)?.prepareSettingsPreferences()
        withContext(Dispatchers.IO) {
            AuxiliaryHookTelemetryStore.ensureLoaded(appContext)
            val installed = HookSupport.isPackageInstalled(appContext, ModuleConfig.GOOGLE_PACKAGE)
            systemizerStatus = when {
                !installed -> GoogleSystemizerStatus.NOT_INSTALLED
                GoogleAppSystemizerInstaller(appContext).isGoogleAppSystemPrivApp() -> GoogleSystemizerStatus.SYSTEMIZED
                else -> GoogleSystemizerStatus.USER_APP
            }
        }
    }

    val trippedSubsystems = remember(auxTelemetry, prefs) {
        AuxiliaryHookSubsystemId.entries.filter { subsystem ->
            val currentGen = Prefs.auxiliaryHookResetGeneration(prefs, subsystem.wireId)
            AuxiliaryHookTelemetryStore.isCircuitOpen(auxTelemetry[subsystem], currentGen)
        }
    }

    fun resetTrippedSubsystem(subsystem: AuxiliaryHookSubsystemId) {
        if (resettingBreaker) return
        val remotePrefs = prefs ?: run {
            breakerFeedback = "LSPosed 服务未连接，请切换到「系统访问」检查框架状态"
            return
        }
        resettingBreaker = true
        breakerFeedback = null
        coroutineScope.launch {
            val nextGen = withContext(Dispatchers.IO) {
                Prefs.incrementAuxiliaryHookResetGeneration(remotePrefs, subsystem.wireId)?.also { gen ->
                    AuxiliaryHookTelemetryStore.clearCircuitLocally(appContext, subsystem, gen)
                }
            }
            resettingBreaker = false
            breakerFeedback = if (nextGen != null) {
                "已重置「${subsystem.titleZh}」熔断器（代数 #$nextGen），无需重启即可恢复"
            } else {
                "重置「${subsystem.titleZh}」熔断失败，请检查 LSPosed 远程配置"
            }
        }
    }

    var powerAssistantTarget by remember(prefs) {
        mutableStateOf(prefs?.let(Prefs::powerAssistantTarget) ?: enhancementHistory.powerTarget())
    }
    DisposableEffect(prefs) {
        val targetPrefs = prefs ?: return@DisposableEffect onDispose {}
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { changedPrefs, key ->
            if (key == Prefs.Keys.POWER_KEY_ASSISTANT_TARGET || key == Prefs.Keys.POWER_KEY_TAKEOVER) {
                powerAssistantTarget = Prefs.powerAssistantTarget(changedPrefs)
            }
        }
        targetPrefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { targetPrefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val powerAssistantTargets = PowerAssistantTarget.entries
    val powerAssistantItems = remember(powerAssistantTargets, context) {
        powerAssistantTargets.map { target -> target.displayName(context) }
    }

    Column(Modifier.fillMaxWidth()) {
        if (trippedSubsystems.isNotEmpty() || !breakerFeedback.isNullOrBlank()) {
            AssistantHookBreakerAlertCard(
                trippedSubsystems = trippedSubsystems,
                telemetry = auxTelemetry,
                remoteWritable = prefs != null,
                resetting = resettingBreaker,
                feedback = breakerFeedback,
                onReset = ::resetTrippedSubsystem,
                onOpenEnhance = onOpenAccessTab,
            )
        }

        SettingsSectionHeader(stringResource(R.string.settings_assistant_default))
        SettingsGroupCard {
            ArrowPreference(
                title = stringResource(R.string.ui_nexo_system_assistant_003e9b),
                summary = if (assistantActive) "已设为默认" else "前往系统设置开启",
                startAction = { SettingsIcon(icon = Icons.Rounded.SupportAgent, tint = SettingsIconColors.Green) },
                onClick = openAssistantSettings,
            )
            OverlayDropdownPreference(
                title = stringResource(R.string.ui_long_press_the_power_button_1958d0),
                items = powerAssistantItems,
                selectedIndex = powerAssistantTargets.indexOf(powerAssistantTarget),
                onSelectedIndexChange = { index ->
                    val target = powerAssistantTargets.getOrNull(index) ?: return@OverlayDropdownPreference
                    val targetPrefs = prefs ?: return@OverlayDropdownPreference
                    if (savingPowerTarget) return@OverlayDropdownPreference
                    savingPowerTarget = true
                    coroutineScope.launch {
                        try {
                            if (withContext(Dispatchers.IO) {
                                    putStringSync(targetPrefs, Prefs.Keys.POWER_KEY_ASSISTANT_TARGET, target.persistedValue)
                                }
                            ) {
                                powerAssistantTarget = target
                                enhancementHistory.recordCommittedTarget(target)
                            } else {
                                Toast.makeText(appContext, context.getString(R.string.settings_write_failed), Toast.LENGTH_SHORT).show()
                            }
                        } finally {
                            savingPowerTarget = false
                        }
                    }
                },
                startAction = { SettingsIcon(icon = Icons.Rounded.PowerSettingsNew, tint = SettingsIconColors.Yellow, enabled = prefs != null) },
                enabled = prefs != null && !savingPowerTarget,
            )
            SwitchPref(
                scope = coroutineScope,
                context = context,
                prefs = prefs,
                title = stringResource(R.string.ui_automatically_set_default_assistant_f86963),
                key = Prefs.Keys.ASSISTANT_AUTO_CONFIG,
                icon = Icons.Rounded.Settings,
                iconTint = SettingsIconColors.Green,
            )
        }

        SettingsSectionHeader(stringResource(R.string.settings_assistant_takeover))
        SettingsGroupCard {
            SwitchPref(
                scope = coroutineScope,
                context = context,
                prefs = prefs,
                title = stringResource(R.string.ui_enable_vendor_assistant_custom_models_c8e465),
                key = Prefs.Keys.AGENT_CUSTOM_MODEL,
                icon = Icons.Rounded.Cloud,
                iconTint = SettingsIconColors.Blue,
            )
            SwitchPref(
                scope = coroutineScope,
                context = context,
                prefs = prefs,
                title = stringResource(R.string.ui_only_take_over_with_agent_prefix_d17556),
                key = Prefs.Keys.AGENT_REQUIRE_PREFIX,
                icon = Icons.Rounded.FilterAlt,
                iconTint = SettingsIconColors.Blue,
            )
        }

        SettingsSectionHeader(stringResource(R.string.settings_assistant_voice))
        SettingsGroupCard {
            SwitchPref(
                scope = coroutineScope,
                context = context,
                prefs = prefs,
                title = stringResource(R.string.ui_maintain_hey_google_detection_after_screen_rest_9d6877),
                key = Prefs.Keys.HOTWORD_SELF_HEAL,
                icon = Icons.Rounded.Hearing,
                iconTint = SettingsIconColors.Green,
            )
            SwitchPref(
                scope = coroutineScope,
                context = context,
                prefs = prefs,
                title = stringResource(R.string.ui_lock_screen_evokes_automatic_voice_input_1cde18),
                key = Prefs.Keys.LOCKSCREEN_VOICE_COMMAND,
                icon = Icons.Rounded.Lock,
                iconTint = SettingsIconColors.Blue,
            )
            SwitchPref(
                scope = coroutineScope,
                context = context,
                prefs = prefs,
                title = stringResource(R.string.ui_bright_screen_evokes_automatic_voice_input_4358fe),
                key = Prefs.Keys.SCREEN_ON_VOICE_COMMAND,
                icon = Icons.Rounded.SettingsVoice,
                iconTint = SettingsIconColors.Green,
            )
            val (pillLabel, pillTone) = googleSystemizerStatusPill(systemizerStatus)
            if (rootGranted || hasUsedSystemizer || systemizerStatus == GoogleSystemizerStatus.SYSTEMIZED) {
                ArrowPreference(
                    title = stringResource(R.string.ui_convert_google_apps_to_system_apps_0f6d89),
                    startAction = { SettingsIcon(icon = Icons.Rounded.Inventory, tint = SettingsIconColors.Orange, enabled = !installingSystemizer) },
                    summary = googleSystemizerStatusText(systemizerStatus, rootGranted),
                    endActions = { NexoStatusPill(text = pillLabel, tone = pillTone) },
                    enabled = !installingSystemizer && systemizerStatus != GoogleSystemizerStatus.NOT_INSTALLED,
                    holdDownState = showSystemizerDialog,
                    onClick = {
                        if (systemizerStatus == GoogleSystemizerStatus.SYSTEMIZED) {
                            Toast.makeText(appContext, R.string.systemizer_already_system, Toast.LENGTH_SHORT).show()
                        } else if (!rootGranted) {
                            onOpenAccessTab()
                        } else if (!installingSystemizer) {
                            showSystemizerDialog = true
                        }
                    },
                )
            }
        }

        SettingsSectionHeader(stringResource(R.string.settings_search_gestures_title))
        SettingsGroupCard {
            SwitchPref(
                scope = coroutineScope,
                context = context,
                prefs = prefs,
                title = stringResource(R.string.ui_long_press_on_the_gesture_bar_triggers_a_circle_to_s_b80117),
                key = Prefs.Keys.GESTURE_BAR_CIRCLE_TO_SEARCH,
                icon = Icons.Rounded.SwipeUp,
                iconTint = SettingsIconColors.Blue,
            )
            SwitchPref(
                scope = coroutineScope,
                context = context,
                prefs = prefs,
                title = stringResource(R.string.ui_long_press_with_two_fingers_to_trigger_a_circle_sear_ab597a),
                key = Prefs.Keys.DOUBLE_FINGER_CIRCLE_TO_SEARCH,
                icon = Icons.Rounded.TouchApp,
                iconTint = SettingsIconColors.Blue,
            )
        }

        if (prefs == null) {
            SettingsGroupCard {
                ArrowPreference(
                    title = "LSPosed 框架未连接",
                    summary = "部分系统接管与手势项需先启用 LSPosed 模块，点击前往检查",
                    onClick = onOpenAccessTab,
                )
            }
        }
    }

    SystemizerConfirmDialog(
        show = showSystemizerDialog,
        installing = installingSystemizer,
        onDismissRequest = { if (!installingSystemizer) showSystemizerDialog = false },
        onConfirm = {
            if (installingSystemizer) return@SystemizerConfirmDialog
            if (!rootGranted) {
                showSystemizerDialog = false
                onOpenAccessTab()
                return@SystemizerConfirmDialog
            }
            enhancementHistory.recordSystemizerUse()
            hasUsedSystemizer = true
            showSystemizerDialog = false
            installingSystemizer = true
            coroutineScope.launch {
                val result = withContext(Dispatchers.IO) { GoogleAppSystemizerInstaller(appContext).install() }
                installingSystemizer = false
                when (result) {
                    is SystemizerInstallResult.InstalledRebootRequired -> {
                        systemizerRebootManager = result.rootManager
                        showSystemizerRebootDialog = true
                    }
                    SystemizerInstallResult.AlreadySystemized -> {
                        systemizerStatus = GoogleSystemizerStatus.SYSTEMIZED
                        Toast.makeText(appContext, result.toToastMessage(context), Toast.LENGTH_LONG).show()
                    }
                    else -> Toast.makeText(appContext, result.toToastMessage(context), Toast.LENGTH_LONG).show()
                }
            }
        },
    )

    WindowDialog(
        show = showSystemizerRebootDialog,
        title = "模块已安装，重启后生效",
        summary = buildString {
            append("已通过 ")
            append(
                when (systemizerRebootManager) {
                    RootManager.KERNEL_SU -> "KernelSU"
                    RootManager.MAGISK -> "Magisk"
                    else -> "Root 模块"
                },
            )
            append(" 写入，软重启或完整重启后生效。")
        },
        onDismissRequest = { if (!requestingSoftReboot) showSystemizerRebootDialog = false },
    ) {
        MiuixDialogActions(
            confirmText = if (requestingSoftReboot) "正在请求软重启…" else "立即软重启",
            cancelText = "稍后重启",
            destructive = true,
            confirmEnabled = !requestingSoftReboot,
            cancelEnabled = !requestingSoftReboot,
            onCancel = { showSystemizerRebootDialog = false },
            onConfirm = {
                if (requestingSoftReboot) return@MiuixDialogActions
                requestingSoftReboot = true
                coroutineScope.launch {
                    try {
                        val message = when (NexoSoftReboot.request(appContext)) {
                            NexoSoftRebootResult.REQUESTED -> R.string.nexo_soft_reboot_requested
                            NexoSoftRebootResult.ROOT_REQUIRED -> R.string.nexo_soft_reboot_root_required
                            NexoSoftRebootResult.UNSUPPORTED -> R.string.nexo_soft_reboot_unsupported
                            NexoSoftRebootResult.BUSY -> R.string.nexo_soft_reboot_busy
                            NexoSoftRebootResult.UNCONFIRMED -> R.string.nexo_soft_reboot_unconfirmed
                        }
                        showSystemizerRebootDialog = false
                        Toast.makeText(appContext, message, Toast.LENGTH_LONG).show()
                    } finally {
                        requestingSoftReboot = false
                    }
                }
            },
        )
    }
}

@Composable
private fun AssistantHookBreakerAlertCard(
    trippedSubsystems: List<AuxiliaryHookSubsystemId>,
    telemetry: Map<AuxiliaryHookSubsystemId, io.github.mangi.nexo.core.AuxiliaryHookBreakerTelemetry>,
    remoteWritable: Boolean,
    resetting: Boolean,
    feedback: String?,
    onReset: (AuxiliaryHookSubsystemId) -> Unit,
    onOpenEnhance: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    SettingsSectionHeader("Hook 熔断状态")
    SettingsGroupCard {
        Column(Modifier.fillMaxWidth()) {
            if (trippedSubsystems.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    NexoIconTile(Icons.Rounded.WarningAmber, tone = NexoIconTone.RISK, size = 34.dp, glyphSize = 18.dp)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = "${trippedSubsystems.size} 项 Hook 已熔断",
                            style = MiuixTheme.textStyles.body2,
                            fontWeight = FontWeight.SemiBold,
                            color = colors.error,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = "已自动直通 · 点右侧重置",
                            style = MiuixTheme.textStyles.footnote2,
                            color = colors.onSurfaceVariantSummary,
                        )
                    }
                }
                trippedSubsystems.forEach { subsystem ->
                    val err = telemetry[subsystem]?.lastErrorType.orEmpty().ifBlank { "HookError" }
                    NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = subsystem.titleZh,
                                style = MiuixTheme.textStyles.body2,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = "${subsystem.scopeLabel} · 最近异常：$err",
                                style = MiuixTheme.textStyles.footnote2,
                                color = colors.error,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (remoteWritable) {
                            NexoCompactAction(
                                text = if (resetting) "重置中…" else "重置熔断",
                                enabled = !resetting,
                                onClick = { onReset(subsystem) },
                            )
                        } else {
                            NexoCompactAction(
                                text = "前往增强",
                                onClick = onOpenEnhance,
                            )
                        }
                    }
                }
            }
            feedback?.takeIf(String::isNotBlank)?.let { msg ->
                if (trippedSubsystems.isNotEmpty()) {
                    NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
                }
                Text(
                    text = msg,
                    style = MiuixTheme.textStyles.footnote2,
                    color = colors.primary,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                )
            }
        }
    }
}

@Composable
private fun SystemizerConfirmDialog(
    show: Boolean,
    installing: Boolean,
    onDismissRequest: () -> Unit,
    onConfirm: () -> Unit,
) {
    WindowDialog(
        show = show,
        title = stringResource(R.string.ui_convert_google_apps_to_system_apps_0f6d89),
        summary = stringResource(R.string.ui_system_applications_have_voice_wake_up_permissions_f_0190f2),
        onDismissRequest = onDismissRequest,
    ) {
        MiuixDialogActions(
            confirmText = if (installing) {
                stringResource(R.string.status_processing)
            } else {
                stringResource(R.string.action_confirm)
            },
            cancelEnabled = !installing,
            confirmEnabled = !installing,
            onCancel = onDismissRequest,
            onConfirm = onConfirm,
        )
    }
}

private fun PowerAssistantTarget.displayName(context: Context): String =
    when (this) {
        PowerAssistantTarget.OEM -> context.getString(R.string.power_assistant_system_default)
        PowerAssistantTarget.GEMINI -> "Gemini"
        PowerAssistantTarget.NEXO -> "Nexo"
    }

private fun SystemizerInstallResult.toToastMessage(context: Context): String =
    when (this) {
        SystemizerInstallResult.AlreadySystemized -> context.getString(R.string.systemizer_already_system)
        SystemizerInstallResult.GoogleAppMissing -> context.getString(R.string.systemizer_google_missing)
        SystemizerInstallResult.UnsupportedRootManager -> context.getString(R.string.systemizer_root_manager_missing)
        SystemizerInstallResult.KernelSuMetamoduleMissing -> context.getString(R.string.systemizer_metamodule_missing)
        is SystemizerInstallResult.RootPermissionUnavailable -> when (rootManager) {
            RootManager.KERNEL_SU -> context.getString(R.string.systemizer_grant_kernelsu)
            RootManager.MAGISK -> context.getString(R.string.systemizer_grant_magisk)
            RootManager.UNSUPPORTED -> context.getString(R.string.systemizer_root_denied)
        }
        is SystemizerInstallResult.InstalledRebootRequired -> context.getString(R.string.systemizer_installed)
        is SystemizerInstallResult.Failed -> commandOutput
            .lineSequence()
            .map { it.trim() }
            .lastOrNull { it.isNotEmpty() }
            ?.let { "$message：$it" }
            ?: message
    }
