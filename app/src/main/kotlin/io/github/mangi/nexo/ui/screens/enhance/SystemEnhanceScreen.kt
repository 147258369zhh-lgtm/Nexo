package io.github.mangi.nexo.ui.screens.enhance

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AdminPanelSettings
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.VerifiedUser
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.libxposed.service.XposedService
import io.github.mangi.nexo.NexoApp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.device.NexoSoftReboot
import io.github.mangi.nexo.agent.device.NexoSoftRebootResult
import io.github.mangi.nexo.config.HookPreferences
import io.github.mangi.nexo.hook.HookModuleControlStore
import io.github.mangi.nexo.core.AuxiliaryHookTelemetryStore
import io.github.mangi.nexo.core.HookTelemetryStore
import io.github.mangi.nexo.ui.AssistantAndGestureEmbeddedContent
import io.github.mangi.nexo.ui.app.LocalNexoThemeTokens
import io.github.mangi.nexo.ui.app.description
import io.github.mangi.nexo.ui.app.rememberDeviceCapabilities
import io.github.mangi.nexo.ui.components.MiuixDialogActions
import io.github.mangi.nexo.ui.components.MiuixScaffoldPage
import io.github.mangi.nexo.ui.components.NexoIconTile
import io.github.mangi.nexo.ui.components.NexoIconTone
import io.github.mangi.nexo.ui.components.NexoSettingsArrowPreference as ArrowPreference
import io.github.mangi.nexo.ui.components.NexoSettingsCard as Card
import io.github.mangi.nexo.ui.components.NexoSettingsSectionTitle
import io.github.mangi.nexo.ui.components.NexoSettingsTabs
import io.github.mangi.nexo.ui.components.NexoStatusPill
import io.github.mangi.nexo.ui.components.NexoStatusTone
import io.github.mangi.nexo.ui.components.NexoTextButton as TextButton
import io.github.mangi.nexo.ui.components.NexoWindowDialog as WindowDialog
import io.github.mangi.nexo.ui.components.smoothShape
import io.github.mangi.nexo.ui.model.AgentSystemEnhanceAction
import io.github.mangi.nexo.ui.navigation.AppRoute
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
fun SystemEnhanceScreen(
    onAction: (AgentSystemEnhanceAction) -> Unit,
    modifier: Modifier = Modifier,
    initialTab: Int = 0,
    onNavigate: (AppRoute) -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
    val capabilities = rememberDeviceCapabilities()
    val canRequestRoot = capabilities.root.suPresent && !capabilities.root.isGranted
    var category by rememberSaveable(initialTab) { mutableIntStateOf(initialTab.coerceIn(0, 2)) }
    var showSoftRebootDialog by remember { mutableStateOf(false) }
    var requestingSoftReboot by remember { mutableStateOf(false) }
    val accessScroll = rememberLazyListState()
    val featuresScroll = rememberLazyListState()
    val assistantScroll = rememberLazyListState()
    val hookStore = remember(context) {
        HookModuleControlStore(
            context, scope,
            serviceProvider = { NexoApp.serviceInstance },
            remotePrefsProvider = {
                NexoApp.settingsPreferences.value ?: HookPreferences.remotePreferencesForUi(NexoApp.serviceInstance)
            },
        )
    }
    val hookBarState by hookStore.state.collectAsStateWithLifecycle()
    val remotePrefs by NexoApp.settingsPreferences.collectAsStateWithLifecycle()
    val telemetryMap by HookTelemetryStore.telemetryByModule.collectAsStateWithLifecycle()
    val auxTelemetryMap by AuxiliaryHookTelemetryStore.telemetryBySubsystem.collectAsStateWithLifecycle()

    DisposableEffect(hookStore) {
        val listener = object : NexoApp.ServiceStateListener {
            override fun onServiceStateChanged(service: XposedService?) {
                hookStore.refresh()
            }
        }
        NexoApp.addServiceStateListener(listener, notifyImmediately = false)
        onDispose { NexoApp.removeServiceStateListener(listener) }
    }
    LaunchedEffect(capabilities.xposedConnected, remotePrefs, telemetryMap, auxTelemetryMap) {
        hookStore.refresh()
    }

    MiuixScaffoldPage(
        listState = when (category) {
            1 -> featuresScroll
            2 -> assistantScroll
            else -> accessScroll
        },
        aboveContent = {
            NexoSettingsTabs(
                tabs = listOf(
                    stringResource(R.string.settings_tab_system_access),
                    "Hook 模块开关",
                    "系统助理与手势",
                ),
                selectedTab = category,
                onTabSelected = { category = it },
            )
        },
        title = stringResource(R.string.capability_enhancements),
        onBack = { onAction(AgentSystemEnhanceAction.NavigateBack) },
        modifier = modifier,
    ) {
        item(key = "overview") {
            Card(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = pageHorizontal, vertical = 8.dp),
                colors = CardDefaults.defaultColors(
                    MiuixTheme.colorScheme.surfaceContainer,
                    MiuixTheme.colorScheme.onSurface,
                ),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    NexoIconTile(Icons.Rounded.AdminPanelSettings, tone = NexoIconTone.RISK, size = 40.dp, glyphSize = 21.dp)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(
                            "系统接管",
                            style = MiuixTheme.textStyles.title3,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            when {
                                capabilities.root.isGranted && capabilities.xposedConnected -> "Root 与系统服务均可用"
                                capabilities.root.isGranted -> "Root 可用，系统服务未连接"
                                capabilities.xposedConnected -> "系统服务可用，Root 未授权"
                                else -> "当前使用标准 Android 权限"
                            },
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                    NexoStatusPill(
                        if (capabilities.root.isGranted || capabilities.xposedConnected) "增强" else "标准",
                        tone = if (capabilities.root.isGranted || capabilities.xposedConnected) NexoStatusTone.Positive else NexoStatusTone.Neutral,
                    )
                }
            }
        }
        if (category == 0) item(key = "access") {
            NexoSettingsSectionTitle("访问能力")
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = pageHorizontal)
                    .padding(bottom = 12.dp),
                colors = CardDefaults.defaultColors(
                    MiuixTheme.colorScheme.surfaceContainer,
                    MiuixTheme.colorScheme.onSurface,
                ),
            ) {
                BasicComponent(
                    title = "Root",
                    summary = capabilities.root.description(context),
                    endActions = {
                        TextButton(
                            text = stringResource(
                                if (canRequestRoot) R.string.capability_root_request
                                else R.string.capability_root_refresh,
                            ),
                            enabled = !capabilities.root.isChecking,
                            minWidth = 0.dp,
                            minHeight = 32.dp,
                            insideMargin = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            onClick = {
                                onAction(
                                    if (canRequestRoot) AgentSystemEnhanceAction.RequestRoot
                                    else AgentSystemEnhanceAction.RefreshRoot,
                                )
                            },
                        )
                    },
                )
                NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
                BasicComponent(
                    title = stringResource(R.string.capability_xposed_service),
                    summary = stringResource(
                        if (capabilities.xposedConnected) R.string.capability_xposed_connected
                        else R.string.capability_xposed_disconnected,
                    ),
                    endActions = {
                        NexoStatusPill(
                            if (capabilities.xposedConnected) "已连接" else "未连接",
                            tone = if (capabilities.xposedConnected) NexoStatusTone.Positive else NexoStatusTone.Neutral,
                        )
                    },
                )
            }
        }
        if (category == 0) item(key = "system-maintenance") {
            NexoSettingsSectionTitle("系统维护")
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = pageHorizontal)
                    .padding(bottom = 12.dp),
                colors = CardDefaults.defaultColors(
                    MiuixTheme.colorScheme.surfaceContainer,
                    MiuixTheme.colorScheme.onSurface,
                ),
            ) {
                ArrowPreference(
                    title = "系统软重启",
                    summary = if (capabilities.root.isGranted) "快速重启系统框架" else "需要 Root",
                    startAction = {
                        NexoIconTile(
                            icon = Icons.Rounded.PowerSettingsNew,
                            tone = NexoIconTone.RISK,
                            enabled = !requestingSoftReboot,
                            modifier = Modifier.padding(end = 4.dp),
                        )
                    },
                    enabled = !requestingSoftReboot,
                    onClick = { showSoftRebootDialog = true },
                )
            }
        }
        if (category == 0 && !capabilities.xposedConnected) item(key = "framework-help") {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = pageHorizontal)
                    .padding(bottom = 12.dp),
                colors = CardDefaults.defaultColors(
                    MiuixTheme.colorScheme.surfaceContainer,
                    MiuixTheme.colorScheme.onSurface,
                ),
            ) {
                BasicComponent(
                    title = stringResource(R.string.capability_xposed_help),
                    summary = "在 LSPosed 勾选系统框架并重启",
                )
            }
        }
        if (category == 1) item(key = "root-lsposed-health-guide") {
            RootAndLsposedHealthCard(
                rootGranted = capabilities.root.isGranted,
                xposedConnected = capabilities.xposedConnected,
                horizontalPadding = pageHorizontal,
            )
        }
        if (category == 1) item(key = "root-features") {
            NexoSettingsSectionTitle(stringResource(R.string.capability_root_features))
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = pageHorizontal)
                    .padding(bottom = 12.dp),
                colors = CardDefaults.defaultColors(
                    MiuixTheme.colorScheme.surfaceContainer,
                    MiuixTheme.colorScheme.onSurface,
                ),
            ) {
                EnhanceFeatureRow(Icons.Rounded.PhoneAndroid, stringResource(R.string.capability_root_device), "高速截屏与虚拟屏")
                NexoHairlineDivider(startInset = 62.dp, endInset = 16.dp)
                EnhanceFeatureRow(Icons.Rounded.Storage, stringResource(R.string.capability_root_data), "应用数据读写")
                NexoHairlineDivider(startInset = 62.dp, endInset = 16.dp)
                EnhanceFeatureRow(Icons.Rounded.Terminal, stringResource(R.string.capability_root_linux), "Chroot 原生隔离")
            }
        }
        if (category == 1) item(key = "hook-features") {
            HookModuleBarSection(
                state = hookBarState,
                onToggle = hookStore::toggleModule,
                onResetBreaker = hookStore::resetCircuitBreaker,
                onResetAuxiliaryBreaker = hookStore::resetAuxiliaryBreaker,
                onResetAllAuxiliaryBreakers = hookStore::resetAllTrippedAuxiliaryBreakers,
                onRequestScope = hookStore::requestScope,
                onRefresh = { hookStore.refresh(feedback = null) },
            )
        }
        if (category == 2) item(key = "assistant-and-gestures") {
            AssistantAndGestureEmbeddedContent(
                onNavigate = onNavigate,
                onOpenAccessTab = { category = 0 },
            )
        }
    }

    WindowDialog(
        show = showSoftRebootDialog,
        title = "确认执行系统软重启？",
        summary = stringResource(R.string.nexo_soft_reboot_confirm),
        onDismissRequest = { if (!requestingSoftReboot) showSoftRebootDialog = false },
    ) {
        MiuixDialogActions(
            confirmText = stringResource(R.string.nexo_soft_reboot),
            cancelText = stringResource(R.string.action_cancel),
            destructive = true,
            confirmEnabled = !requestingSoftReboot,
            cancelEnabled = !requestingSoftReboot,
            onCancel = { showSoftRebootDialog = false },
            onConfirm = {
                if (requestingSoftReboot) return@MiuixDialogActions
                showSoftRebootDialog = false
                requestingSoftReboot = true
                scope.launch {
                    try {
                        val message = when (NexoSoftReboot.request(context.applicationContext)) {
                            NexoSoftRebootResult.REQUESTED -> R.string.nexo_soft_reboot_requested
                            NexoSoftRebootResult.ROOT_REQUIRED -> R.string.nexo_soft_reboot_root_required
                            NexoSoftRebootResult.UNSUPPORTED -> R.string.nexo_soft_reboot_unsupported
                            NexoSoftRebootResult.BUSY -> R.string.nexo_soft_reboot_busy
                            NexoSoftRebootResult.UNCONFIRMED -> R.string.nexo_soft_reboot_unconfirmed
                        }
                        Toast.makeText(context.applicationContext, message, Toast.LENGTH_LONG).show()
                    } finally {
                        requestingSoftReboot = false
                    }
                }
            },
        )
    }
}

@Composable
private fun RootAndLsposedHealthCard(
    rootGranted: Boolean,
    xposedConnected: Boolean,
    horizontalPadding: androidx.compose.ui.unit.Dp,
) {
    val colors = MiuixTheme.colorScheme
    val dark = colors.surface.luminance() < 0.42f
    val statusLabel = when {
        xposedConnected -> "LSPosed 已就绪"
        rootGranted -> "仅 Root 可用"
        else -> "未连接框架"
    }
    val statusTone = when {
        xposedConnected -> NexoStatusTone.Positive
        rootGranted -> NexoStatusTone.Warning
        else -> NexoStatusTone.Neutral
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = horizontalPadding, vertical = 6.dp),
        colors = CardDefaults.defaultColors(
            colors.surfaceContainer,
            colors.onSurface,
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                NexoIconTile(
                    icon = if (xposedConnected) Icons.Rounded.VerifiedUser else Icons.Rounded.Extension,
                    tone = if (xposedConnected) NexoIconTone.AUTOMATION else NexoIconTone.SYSTEM,
                    size = 38.dp,
                    glyphSize = 20.dp,
                )
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "Root 与 LSPosed 环境说明",
                        style = MiuixTheme.textStyles.body1.copy(fontWeight = FontWeight.SemiBold),
                        color = colors.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "Nexo APK 已内置全部 6 项 Xposed Hook 模块，无需另装模块包",
                        style = MiuixTheme.textStyles.footnote2,
                        color = colors.onSurfaceVariantSummary,
                    )
                }
                NexoStatusPill(text = statusLabel, tone = statusTone)
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(smoothShape(12.dp))
                    .background(colors.onSurface.copy(alpha = if (dark) 0.06f else 0.04f))
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = if (rootGranted) {
                        "Root 专属能力已就绪（无需 LSPosed）"
                    } else {
                        "仅需 Root 即可使用的能力（无需 LSPosed）"
                    },
                    style = MiuixTheme.textStyles.footnote1.copy(fontWeight = FontWeight.SemiBold),
                    color = if (rootGranted) colors.primary else colors.onSurface,
                )
                Text(
                    text = "无障碍保活、高速截屏、后台虚拟屏、Chroot Linux 与应用数据读写均直接基于 Root 运行，不依赖 LSPosed。",
                    style = MiuixTheme.textStyles.footnote2.copy(lineHeight = 17.sp),
                    color = colors.onSurfaceVariantSummary,
                )
            }

            if (xposedConnected) {
                Text(
                    text = "LSPosed 服务已连接，下方 4 项可选系统 Hook 与内置模块可按需开关并即时管理作用域。",
                    style = MiuixTheme.textStyles.footnote2,
                    color = colors.onSurfaceVariantSummary,
                )
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "如需启用 4 项可选系统 Hook，请按以下 3 步配置 LSPosed：",
                        style = MiuixTheme.textStyles.footnote1.copy(fontWeight = FontWeight.Medium),
                        color = colors.onSurface,
                    )
                    HealthGuideStepRow(
                        step = "1",
                        title = "在 Root 管理器开启 Zygisk",
                        detail = "于 Magisk、KernelSU 或 APatch 中启用 Zygisk（或 Zygisk Next）后重启设备。",
                    )
                    HealthGuideStepRow(
                        step = "2",
                        title = "安装 LSPosed（Zygisk 版）模块",
                        detail = "刷入 LSPosed 模块并重启，待桌面或通知栏出现 LSPosed 管理器入口。",
                    )
                    HealthGuideStepRow(
                        step = "3",
                        title = "启用 Nexo 并勾选推荐作用域",
                        detail = "在 LSPosed「模块」内勾选启用 Nexo 及「系统框架」等作用域，重启或执行系统软重启生效。",
                    )
                }
            }
        }
    }
}

@Composable
private fun HealthGuideStepRow(
    step: String,
    title: String,
    detail: String,
) {
    val colors = MiuixTheme.colorScheme
    val dark = colors.surface.luminance() < 0.42f
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Box(
            modifier = Modifier
                .padding(top = 1.dp)
                .size(20.dp)
                .clip(CircleShape)
                .background(colors.primary.copy(alpha = if (dark) 0.22f else 0.13f)),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = step,
                style = MiuixTheme.textStyles.footnote2.copy(fontWeight = FontWeight.Bold, fontSize = 11.sp),
                color = colors.primary,
            )
        }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = title,
                style = MiuixTheme.textStyles.footnote1.copy(fontWeight = FontWeight.SemiBold),
                color = colors.onSurface,
            )
            Text(
                text = detail,
                style = MiuixTheme.textStyles.footnote2.copy(lineHeight = 16.5.sp),
                color = colors.onSurfaceVariantSummary,
            )
        }
    }
}

@Composable
private fun EnhanceFeatureRow(
    icon: ImageVector,
    title: String,
    summary: String,
    tone: NexoIconTone = NexoIconTone.SYSTEM,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        NexoIconTile(icon, tone = tone, size = 34.dp, glyphSize = 18.dp)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                title,
                style = MiuixTheme.textStyles.body2,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                summary,
                style = MiuixTheme.textStyles.footnote2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
