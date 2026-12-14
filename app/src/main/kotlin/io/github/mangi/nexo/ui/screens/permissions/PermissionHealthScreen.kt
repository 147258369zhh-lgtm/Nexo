package io.github.mangi.nexo.ui.screens.permissions

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Inbox
import androidx.compose.material.icons.rounded.PanTool
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.mangi.nexo.agent.permission.NexoAndroidPermissionRegistry
import io.github.mangi.nexo.application.approval.PendingApprovalInboxService
import io.github.mangi.nexo.config.Prefs
import io.github.mangi.nexo.fork.a2a.A2AInboundApprovalRepository
import io.github.mangi.nexo.ui.app.rememberDeviceCapabilities
import io.github.mangi.nexo.ui.app.sortedByActionPriority
import io.github.mangi.nexo.ui.components.MiuixDialogActions
import io.github.mangi.nexo.ui.components.MiuixScaffoldPage
import io.github.mangi.nexo.ui.components.NexoIconTile
import io.github.mangi.nexo.ui.components.NexoIconTone
import io.github.mangi.nexo.ui.components.NexoSettingsArrowPreference as ArrowPreference
import io.github.mangi.nexo.ui.components.NexoSettingsGroup
import io.github.mangi.nexo.ui.components.NexoSettingsSectionTitle
import io.github.mangi.nexo.ui.components.NexoSettingsTabs
import io.github.mangi.nexo.ui.components.NexoStatusPill
import io.github.mangi.nexo.ui.components.NexoStatusTone
import io.github.mangi.nexo.ui.components.NexoTextButton as TextButton
import io.github.mangi.nexo.ui.components.NexoTextField as TextField
import io.github.mangi.nexo.ui.components.NexoWindowDialog as WindowDialog
import io.github.mangi.nexo.ui.model.PermissionHealthAction
import io.github.mangi.nexo.ui.model.PermissionHealthItemUi
import io.github.mangi.nexo.ui.model.PermissionHealthUiState
import io.github.mangi.nexo.ui.model.PermissionStatusUi
import io.github.mangi.nexo.ui.navigation.AppRoute
import io.github.mangi.nexo.ui.navigation.EntryBackHandler
import io.github.mangi.nexo.ui.navigation.SettingsNavigationHints
import io.github.mangi.nexo.ui.screens.plugin2.LocalPlugin2Navigator
import io.github.mangi.nexo.ui.screens.skills.BoundaryToolsScreen
import io.github.mangi.nexo.ui.screens.skills.rememberBoundaryToolsSectionState
import io.github.mangi.nexo.ui.toolBoundarySettingsContent
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import kotlinx.coroutines.flow.catch
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal const val PERMISSIONS_UI_TAB_APPROVAL = 0
internal const val PERMISSIONS_UI_TAB_SYSTEM = 1
internal const val PERMISSIONS_UI_TAB_TOOLS = 2

internal fun mapPermissionsTabHint(hint: Int?): Int = when (hint) {
    SettingsNavigationHints.PERMISSIONS_TAB_SYSTEM -> PERMISSIONS_UI_TAB_SYSTEM
    SettingsNavigationHints.PERMISSIONS_TAB_APPROVAL -> PERMISSIONS_UI_TAB_APPROVAL
    SettingsNavigationHints.PERMISSIONS_TAB_TOOLS -> PERMISSIONS_UI_TAB_TOOLS
    else -> PERMISSIONS_UI_TAB_APPROVAL
}

@Composable
fun PermissionHealthScreen(
    state: PermissionHealthUiState,
    onAction: (PermissionHealthAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    var showBoundaryTools by rememberSaveable { mutableStateOf(false) }
    var showRuntimeLimits by rememberSaveable { mutableStateOf(false) }
    EntryBackHandler(enabled = showBoundaryTools || showRuntimeLimits) {
        showBoundaryTools = false
        showRuntimeLimits = false
    }
    if (showBoundaryTools) {
        BoundaryToolsScreen(onBack = { showBoundaryTools = false })
        return
    }
    if (showRuntimeLimits) {
        RuntimeLimitsSettingsScreen(onBack = { showRuntimeLimits = false })
        return
    }

    val context = LocalContext.current
    val appContext = context.applicationContext
    val coroutineScope = rememberCoroutineScope()
    val navigator = LocalPlugin2Navigator.current
    val toolsPrefs = remember { Prefs.localAgentPreferences() }
    val capabilities = rememberDeviceCapabilities()
    val boundaryToolsState = rememberBoundaryToolsSectionState()

    var category by rememberSaveable {
        mutableIntStateOf(mapPermissionsTabHint(SettingsNavigationHints.consumePermissionsTab()))
    }
    LaunchedEffect(Unit) {
        SettingsNavigationHints.consumePermissionsTab()?.let { target ->
            category = mapPermissionsTabHint(target)
        }
    }

    val pendingFlow = remember(appContext) { PendingApprovalInboxService.observePending(appContext) }
    val pendingItems by pendingFlow.collectAsStateWithLifecycle(initialValue = emptyList())
    val a2aPendingItems by remember(appContext) {
        A2AInboundApprovalRepository(appContext).observe().catch { emit(emptyList()) }
    }.collectAsStateWithLifecycle(initialValue = emptyList())
    val pendingCount = pendingItems.size + a2aPendingItems.size

    var showWirelessAdbPairDialog by remember { mutableStateOf(false) }
    var pairingCode by remember { mutableStateOf("") }
    var showAdvancedPermissions by rememberSaveable { mutableStateOf(false) }
    val approvalScroll = rememberLazyListState()
    val permissionsScroll = rememberLazyListState()
    val toolsScroll = rememberLazyListState()
    LaunchedEffect(state.wirelessAdb.paired) {
        if (state.wirelessAdb.paired) showWirelessAdbPairDialog = false
    }

    val activeTab = category.coerceIn(PERMISSIONS_UI_TAB_APPROVAL, PERMISSIONS_UI_TAB_TOOLS)

    val accessibilityItem = remember(state.items) {
        state.items.firstOrNull { it.id == "accessibility" }
    }
    val coreItems = remember(state.items) {
        state.items
            .filter { it.requiredForCore && it.id != "accessibility" }
            .sortedByActionPriority()
    }
    val commonItems = remember(state.items) {
        state.items
            .filter {
                !it.requiredForCore &&
                    !it.id.startsWith(NexoAndroidPermissionRegistry.INDIVIDUAL_PERMISSION_PREFIX) &&
                    it.id != "root"
            }
            .sortedByActionPriority()
    }
    val advancedItems = remember(state.items) {
        state.items
            .filter { it.id.startsWith(NexoAndroidPermissionRegistry.INDIVIDUAL_PERMISSION_PREFIX) }
            .sortedByActionPriority()
    }

    MiuixScaffoldPage(
        listState = when (activeTab) {
            PERMISSIONS_UI_TAB_APPROVAL -> approvalScroll
            PERMISSIONS_UI_TAB_SYSTEM -> permissionsScroll
            else -> toolsScroll
        },
        aboveContent = {
            NexoSettingsTabs(
                tabs = listOf("审批与收件箱", "系统通道", "工具边界"),
                selectedTab = activeTab,
                onTabSelected = { category = it },
            )
        },
        title = "权限与安全",
        onBack = { onAction(PermissionHealthAction.NavigateBack) },
        modifier = modifier,
    ) {
        when (activeTab) {
            PERMISSIONS_UI_TAB_APPROVAL -> {
                item(key = "pending_approval_inbox") {
                    NexoSettingsSectionTitle("挂起确认")
                    NexoSettingsGroup {
                        ArrowPreference(
                            title = "待审批收件箱",
                            summary = if (pendingCount > 0) "$pendingCount 项待确认" else "暂无待审批项",
                            startAction = {
                                NexoIconTile(
                                    icon = Icons.Rounded.Inbox,
                                    tone = if (pendingCount > 0) NexoIconTone.RISK else NexoIconTone.SYSTEM,
                                    modifier = Modifier.padding(end = 4.dp),
                                )
                            },
                            endActions = {
                                NexoStatusPill(
                                    text = if (pendingCount > 0) "$pendingCount 待处理" else "0 待处理",
                                    tone = if (pendingCount > 0) NexoStatusTone.Warning else NexoStatusTone.Neutral,
                                )
                            },
                            onClick = { PendingApprovalInboxService.openSheet() },
                        )
                    }
                }
                item(key = "agent_approval") {
                    NexoSettingsSectionTitle("Agent 权限审批")
                    NexoSettingsGroup {
                        Column {
                            AgentPermissionMode.entries.forEachIndexed { index, mode ->
                                if (index > 0) {
                                    NexoHairlineDivider(startInset = 56.dp, endInset = 16.dp)
                                }
                                PermissionModeRow(
                                    mode = mode,
                                    selected = state.agentPermissionMode == mode,
                                    onClick = { onAction(PermissionHealthAction.SetAgentPermissionMode(mode)) },
                                )
                            }
                        }
                    }
                }
                item(key = "option_b_hard_red_lines") {
                    OptionBHardRedLinesCard()
                }
                item(key = "protected_packages") {
                    ProtectedPackagesSection()
                }
                item(key = "approval_learning") {
                    ApprovalLearningPanel()
                }
            }
            PERMISSIONS_UI_TAB_SYSTEM -> {
                item(key = "privileged_control_tiers") {
                    PrivilegedControlTierCard(
                        control = state.privilegedControl,
                        wirelessAdb = state.wirelessAdb,
                        accessibilityItem = accessibilityItem,
                        rootAccessibilityRecovery = state.rootAccessibilityRecovery,
                        onOpenRoot = { onAction(PermissionHealthAction.OpenItemAction("root")) },
                        onOpenAccessibility = { onAction(PermissionHealthAction.OpenItemAction("accessibility")) },
                        onOpenWirelessAdbPair = {
                            pairingCode = ""
                            showWirelessAdbPairDialog = true
                        },
                        onSetWirelessAdbEnabled = { onAction(PermissionHealthAction.SetWirelessAdbEnabled(it)) },
                        onCheckWirelessAdb = { onAction(PermissionHealthAction.CheckWirelessAdb) },
                        onForgetWirelessAdb = { onAction(PermissionHealthAction.ForgetWirelessAdb) },
                        onSetRootAccessibilityRecovery = {
                            onAction(PermissionHealthAction.SetRootAccessibilityRecovery(it))
                        },
                        onRetryRootAccessibilityRecovery = {
                            onAction(PermissionHealthAction.RetryRootAccessibilityRecovery)
                        },
                    )
                }
                if (coreItems.isNotEmpty()) {
                    item(key = "core_permissions") {
                        NexoSettingsSectionTitle("核心权限")
                        NexoSettingsGroup {
                            coreItems.forEach { item ->
                                PermissionItemRow(
                                    item = item,
                                    isCore = true,
                                    onActionClick = { onAction(PermissionHealthAction.OpenItemAction(item.id)) },
                                )
                            }
                        }
                    }
                }
                if (commonItems.isNotEmpty()) {
                    item(key = "common_capability_permissions") {
                        NexoSettingsSectionTitle("常用能力权限")
                        NexoSettingsGroup {
                            commonItems.forEach { item ->
                                PermissionItemRow(
                                    item = item,
                                    isCore = false,
                                    onActionClick = { onAction(PermissionHealthAction.OpenItemAction(item.id)) },
                                )
                            }
                        }
                    }
                }
                if (advancedItems.isNotEmpty()) {
                    item(key = "advanced_system_permissions") {
                        val grantedCount = advancedItems.count { it.status == PermissionStatusUi.Available }
                        NexoSettingsSectionTitle("高级系统权限")
                        NexoSettingsGroup {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { showAdvancedPermissions = !showAdvancedPermissions }
                                    .padding(horizontal = 16.dp, vertical = 13.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                NexoIconTile(
                                    icon = Icons.Rounded.Tune,
                                    tone = NexoIconTone.SYSTEM,
                                )
                                Text(
                                    text = "系统运行时权限",
                                    style = MiuixTheme.textStyles.body1,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                NexoStatusPill(
                                    text = "已授权 $grantedCount/${advancedItems.size}",
                                    tone = if (grantedCount == advancedItems.size) {
                                        NexoStatusTone.Positive
                                    } else {
                                        NexoStatusTone.Neutral
                                    },
                                )
                                Icon(
                                    imageVector = if (showAdvancedPermissions) {
                                        Icons.Rounded.ExpandLess
                                    } else {
                                        Icons.Rounded.ExpandMore
                                    },
                                    contentDescription = if (showAdvancedPermissions) "收起" else "展开",
                                    modifier = Modifier.size(18.dp),
                                    tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                )
                            }
                            AnimatedVisibility(visible = showAdvancedPermissions) {
                                Column {
                                    NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
                                    advancedItems.forEach { item ->
                                        PermissionItemRow(
                                            item = item,
                                            isCore = false,
                                            grantedLabel = "已授权",
                                            missingLabel = "去授权",
                                            onActionClick = {
                                                onAction(PermissionHealthAction.OpenItemAction(item.id))
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
            else -> {
                toolBoundarySettingsContent(
                    context = context,
                    scope = coroutineScope,
                    toolsPrefs = toolsPrefs,
                    rootGranted = capabilities.root.isGranted,
                    xposedConnected = capabilities.xposedConnected,
                    boundaryToolsState = boundaryToolsState,
                    onOpenBoundaryTools = { showBoundaryTools = true },
                    onOpenRuntimeLimits = { showRuntimeLimits = true },
                    onOpenToolsCatalog = navigator?.let { nav -> { nav(AppRoute.Tools) } },
                )
            }
        }
    }

    WindowDialog(
        show = showWirelessAdbPairDialog,
        title = "配对本机无线调试",
        summary = "开启系统无线调试后输入 6 位配对码",
        onDismissRequest = { if (!state.wirelessAdb.busy) showWirelessAdbPairDialog = false },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            TextButton(
                text = "打开系统开发者选项",
                enabled = !state.wirelessAdb.busy,
                onClick = { onAction(PermissionHealthAction.OpenWirelessAdbSettings) },
            )
            TextField(
                value = pairingCode,
                onValueChange = { value -> pairingCode = value.filter(Char::isDigit).take(6) },
                label = "6 位配对码",
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                enabled = !state.wirelessAdb.busy,
                modifier = Modifier.fillMaxWidth(),
            )
            if (state.wirelessAdb.busy) {
                Text("正在配对…", style = MiuixTheme.textStyles.footnote1)
            } else if (state.wirelessAdb.message.isNotBlank() && !state.wirelessAdb.paired) {
                Text(
                    state.wirelessAdb.message,
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
            Spacer(Modifier.height(4.dp))
            MiuixDialogActions(
                confirmText = "配对",
                cancelText = "取消",
                confirmEnabled = !state.wirelessAdb.busy && pairingCode.length == 6,
                cancelEnabled = !state.wirelessAdb.busy,
                onCancel = { showWirelessAdbPairDialog = false },
                onConfirm = {
                    onAction(PermissionHealthAction.PairWirelessAdb(pairingCode))
                    pairingCode = ""
                },
            )
        }
    }
}

@Composable
private fun PermissionModeRow(
    mode: AgentPermissionMode,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val icon = when (mode) {
        AgentPermissionMode.FULL_ACCESS -> Icons.Rounded.VerifiedUser
        AgentPermissionMode.SMART_APPROVAL -> Icons.Rounded.AutoAwesome
        AgentPermissionMode.MANUAL_APPROVAL -> Icons.Rounded.PanTool
    }
    val tone = when (mode) {
        AgentPermissionMode.FULL_ACCESS -> NexoIconTone.RISK
        AgentPermissionMode.SMART_APPROVAL -> NexoIconTone.MODEL
        AgentPermissionMode.MANUAL_APPROVAL -> NexoIconTone.SYSTEM
    }
    val title = when (mode) {
        AgentPermissionMode.FULL_ACCESS -> "完全访问"
        AgentPermissionMode.SMART_APPROVAL -> "智能审批"
        AgentPermissionMode.MANUAL_APPROVAL -> "手动审批"
    }
    val summary = when (mode) {
        AgentPermissionMode.FULL_ACCESS -> "仅四条红线需确认"
        AgentPermissionMode.SMART_APPROVAL -> "规则与偏好自动放行"
        AgentPermissionMode.MANUAL_APPROVAL -> "仅只读操作自动执行"
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 13.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        NexoIconTile(
            icon = icon,
            tone = tone,
        )
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                style = MiuixTheme.textStyles.body1,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = summary,
                style = MiuixTheme.textStyles.footnote2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Icon(
            imageVector = if (selected) Icons.Rounded.CheckCircle else Icons.Rounded.RadioButtonUnchecked,
            contentDescription = if (selected) "当前" else null,
            modifier = Modifier.size(20.dp),
            tint = if (selected) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
    }
}

@Composable
private fun PermissionItemRow(
    item: PermissionHealthItemUi,
    isCore: Boolean,
    grantedLabel: String = "已开启",
    missingLabel: String = "去开启",
    onActionClick: () -> Unit,
) {
    val pillText = when (item.status) {
        PermissionStatusUi.Available -> grantedLabel
        PermissionStatusUi.Warning -> item.summary.takeIf(String::isNotBlank) ?: "异常"
        PermissionStatusUi.Missing, PermissionStatusUi.Disabled -> missingLabel
    }
    val pillTone = when (item.status) {
        PermissionStatusUi.Available -> NexoStatusTone.Positive
        PermissionStatusUi.Warning -> NexoStatusTone.Warning
        PermissionStatusUi.Missing, PermissionStatusUi.Disabled -> {
            if (isCore) NexoStatusTone.Warning else NexoStatusTone.Neutral
        }
    }
    ArrowPreference(
        title = item.title,
        summary = item.summary.takeIf { it.isNotBlank() && item.status != PermissionStatusUi.Warning },
        endActions = {
            NexoStatusPill(text = pillText, tone = pillTone)
        },
        onClick = onActionClick,
    )
}
