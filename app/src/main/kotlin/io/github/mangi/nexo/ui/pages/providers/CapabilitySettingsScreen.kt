package io.github.mangi.nexo.ui.pages.providers

import io.github.mangi.nexo.application.capability.MediaSettingsOptions
import io.github.mangi.nexo.application.capability.ProviderGuideState
import io.github.mangi.nexo.application.capability.providerGuide
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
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
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.mangi.nexo.R
import io.github.mangi.nexo.data.model.CloudCapabilities
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.repository.CloudToolsSettingsRepository
import io.github.mangi.nexo.data.repository.RelayCapabilityOverrideStore
import io.github.mangi.nexo.data.repository.ServiceConnectionsRepository
import io.github.mangi.nexo.data.repository.SpeechSettingsRepository
import io.github.mangi.nexo.data.repository.WebToolsSettingsRepository
import io.github.mangi.nexo.ui.components.MiuixDialogActions
import io.github.mangi.nexo.ui.components.MiuixScaffoldPage
import io.github.mangi.nexo.ui.components.NexoDialogActionSpec
import io.github.mangi.nexo.ui.components.NexoEqualButtonRow
import io.github.mangi.nexo.ui.components.NexoIconButton
import io.github.mangi.nexo.ui.components.NexoSettingsArrowPreference
import io.github.mangi.nexo.ui.components.NexoSettingsDropdownPreference
import io.github.mangi.nexo.ui.components.NexoSettingsSurface
import io.github.mangi.nexo.ui.components.NexoSettingsSwitchPreference
import io.github.mangi.nexo.ui.components.NexoSettingsTabs
import io.github.mangi.nexo.ui.components.NexoWindowDialog
import io.github.mangi.nexo.ui.components.UnifiedBrandAvatar
import io.github.mangi.nexo.ui.components.magpieBrandLogoRes
import io.github.mangi.nexo.ui.components.nexoTactileBounce
import io.github.mangi.nexo.ui.navigation.AppRoute
import io.github.mangi.nexo.ui.navigation.EntryBackHandler
import io.github.mangi.nexo.ui.rememberProviderConfiguration
import io.github.mangi.nexo.ui.screens.tools.CloudCapabilitySection
import io.github.mangi.nexo.ui.screens.tools.CloudProviderSection
import io.github.mangi.nexo.ui.screens.tools.CloudSaveBlock
import io.github.mangi.nexo.ui.screens.tools.CloudToolsSettingsStore
import io.github.mangi.nexo.ui.screens.tools.CustomFetchSection
import io.github.mangi.nexo.ui.screens.tools.CustomSearchSection
import io.github.mangi.nexo.ui.screens.tools.WebToolsCapability
import io.github.mangi.nexo.ui.screens.tools.WebToolsDeepSeekEndpoint
import io.github.mangi.nexo.ui.screens.tools.WebToolsLoadingState
import io.github.mangi.nexo.ui.screens.tools.WebToolsSaveBlock
import io.github.mangi.nexo.ui.screens.tools.WebToolsServicePreference
import io.github.mangi.nexo.ui.screens.tools.WebToolsSettingsStore
import io.github.mangi.nexo.ui.screens.tools.cloudProviders
import io.github.mangi.nexo.ui.screens.tools.cloudToolProviderLabel
import io.github.mangi.nexo.ui.voice.rememberSpeechSettingsContent
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

private enum class CapabilityTab(val title: String) {
    VOICE("语音"),
    MEDIA("创作"),
    WEB("网页"),
    CLOUD("云工具"),
}

@Composable
internal fun CapabilitySettingsScreen(
    onBack: () -> Unit,
    onNavigate: (AppRoute) -> Unit,
    initialTab: Int = 0,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var tabIndex by rememberSaveable(initialTab) {
        mutableIntStateOf(initialTab.coerceIn(0, CapabilityTab.entries.lastIndex))
    }
    val tab = CapabilityTab.entries.getOrElse(tabIndex) { CapabilityTab.VOICE }
    val relayRevision by RelayCapabilityOverrideStore.changes.collectAsStateWithLifecycle()
    val media = if (tab == CapabilityTab.MEDIA) {
        val options by rememberProviderConfiguration(MediaSettingsOptions(), relayRevision) { providers ->
            providerGuide.media(context, providers)
        }
        options
    } else MediaSettingsOptions()
    val listStates = listOf(
        rememberLazyListState(),
        rememberLazyListState(),
        rememberLazyListState(),
        rememberLazyListState(),
    )
    var info by rememberSaveable { mutableStateOf(false) }
    var advanced by rememberSaveable { mutableStateOf(false) }
    var webAdvanced by rememberSaveable { mutableStateOf(false) }
    var cloudAdvanced by rememberSaveable { mutableStateOf(false) }
    var cloudProvider by rememberSaveable { mutableStateOf(cloudProviders.first()) }
    var openWeb by rememberSaveable { mutableStateOf(initialTab == CapabilityTab.WEB.ordinal) }
    var openCloud by rememberSaveable { mutableStateOf(initialTab == CapabilityTab.CLOUD.ordinal) }
    var leaveAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    val web = if (openWeb || tab == CapabilityTab.WEB) remember(context, scope) { WebToolsSettingsStore(context, scope) } else null
    val cloud = if (openCloud || tab == CapabilityTab.CLOUD) remember(context, scope) { CloudToolsSettingsStore(context, scope) } else null
    val busy = web?.saving == true || cloud?.saving == true
    val dirty = web?.hasUnsavedChanges == true || cloud?.hasUnsavedChanges == true
    fun leave(action: () -> Unit) {
        if (busy) return
        if (dirty) leaveAction = action else action()
    }
    val speechContent = if (tab == CapabilityTab.VOICE) {
        rememberSpeechSettingsContent(
            onNavigate = { route -> leave { onNavigate(route) } },
            showCredentials = false,
        )
    } else null
    EntryBackHandler(enabled = busy || dirty) { leave(onBack) }

    MiuixScaffoldPage(
        title = "语音与多模态",
        onBack = { leave(onBack) },
        modifier = Modifier.imePadding(),
        listState = listStates[tab.ordinal],
        aboveContent = {
            NexoSettingsTabs(CapabilityTab.entries.map { it.title }, tab.ordinal, { selected ->
                if (tab == CapabilityTab.WEB || selected == CapabilityTab.WEB.ordinal) openWeb = true
                if (tab == CapabilityTab.CLOUD || selected == CapabilityTab.CLOUD.ordinal) openCloud = true
                tabIndex = selected
            })
        },
        actions = {
            NexoIconButton(onClick = { info = true }) {
                Icon(Icons.Rounded.Info, contentDescription = "厂家能力指南")
            }
            NexoIconButton(onClick = { advanced = true }, modifier = Modifier.padding(end = 8.dp)) {
                Icon(Icons.Rounded.Settings, contentDescription = "能力高级设置")
            }
        },
        overlay = {
            if (info) {
                ConnectedCapabilitiesDialog(
                    onClose = { info = false },
                    onOpenRoute = { route ->
                        info = false
                        leave { onNavigate(route) }
                    },
                )
            }
            if (advanced) NexoWindowDialog(show = true, title = "高级设置", onDismissRequest = { advanced = false }) {
                fun open(route: AppRoute) {
                    advanced = false
                    leave { onNavigate(route) }
                }
                Column {
                    NexoSettingsArrowPreference(
                        title = "独立第三方服务凭据",
                        onClick = { open(AppRoute.ServiceConnections()) },
                    )
                    NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
                    NexoSettingsSwitchPreference(
                        title = "自定义网页接口",
                        checked = webAdvanced,
                        onCheckedChange = { enabled ->
                            webAdvanced = enabled
                            if (enabled) {
                                openWeb = true
                                tabIndex = CapabilityTab.WEB.ordinal
                                advanced = false
                            }
                        },
                    )
                    NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
                    NexoSettingsSwitchPreference(
                        title = "云服务商参数",
                        checked = cloudAdvanced,
                        onCheckedChange = { enabled ->
                            cloudAdvanced = enabled
                            if (enabled) {
                                openCloud = true
                                tabIndex = CapabilityTab.CLOUD.ordinal
                                advanced = false
                            }
                        },
                    )
                }
            }
            if (leaveAction != null) NexoWindowDialog(show = true, title = "有未保存的配置", onDismissRequest = { leaveAction = null }) {
                MiuixDialogActions(
                    confirmText = "放弃修改",
                    cancelText = "继续编辑",
                    onCancel = { leaveAction = null },
                    onConfirm = {
                        if (!busy) {
                            val action = leaveAction
                            leaveAction = null
                            web?.discardDraft()
                            cloud?.discardDraft()
                            action?.invoke()
                        }
                    },
                )
            }
        },
    ) {
        when (tab) {
            CapabilityTab.VOICE -> speechContent?.invoke(this)
            CapabilityTab.MEDIA -> {
                item("image_defaults") { ImageModelPreferences(media.image, media.imageEdit) }
                item("video_defaults") { VideoModelPreferences(media.textVideo, media.imageVideo) }
                item("music_defaults") { MusicModelPreferences(media.music) }
            }
            CapabilityTab.WEB -> if (web != null) {
                if (!web.loaded) item("web_loading") { WebToolsLoadingState(web.message) }
                else {
                    item("web_services") {
                        ProviderSection("网页服务") {
                            WebToolsServicePreference(web, WebToolsCapability.SEARCH)
                            WebToolsServicePreference(web, WebToolsCapability.FETCH)
                        }
                    }
                    if (webAdvanced) {
                        item("web_deepseek") { WebToolsDeepSeekEndpoint(web) }
                        item("web_search_settings") { CustomSearchSection(web) }
                        item("web_fetch_settings") { CustomFetchSection(web) }
                    }
                    item("web_save") { WebToolsSaveBlock(web, showPendingState = true) }
                }
            }
            CapabilityTab.CLOUD -> if (cloud != null) {
                item("cloud_routing") {
                    CloudRoutingSettings(
                        store = cloud,
                        onProvider = { provider ->
                            if (provider in cloudProviders) {
                                cloudProvider = provider
                                cloudAdvanced = true
                            } else leave { onNavigate(AppRoute.ModelProviders) }
                        },
                    )
                }
                if (cloud.loaded) {
                    if (cloudAdvanced) {
                        item("cloud_backend_picker") {
                            ProviderSection("服务商参数") {
                                NexoSettingsDropdownPreference(
                                    title = stringResource(R.string.cloud_tools_provider),
                                    items = cloudProviders.map { stringResource(cloudToolProviderLabel(it)) },
                                    selectedIndex = cloudProviders.indexOf(cloudProvider).coerceAtLeast(0),
                                    onSelectedIndexChange = { index -> cloudProviders.getOrNull(index)?.let { cloudProvider = it } },
                                )
                            }
                        }
                        item("cloud_backend_fields") { key(cloudProvider) { CloudProviderSection(cloud, cloudProvider) } }
                    }
                    item("cloud_save") { CloudSaveBlock(cloud) }
                }
            }
        }
    }
}

@Composable
private fun CloudRoutingSettings(
    store: CloudToolsSettingsStore,
    onProvider: (String) -> Unit,
) {
    val definitions = CloudCapabilities.definitions
    var selected by rememberSaveable { mutableStateOf(definitions.first().operation) }
    val index = definitions.indexOfFirst { it.operation == selected }.coerceAtLeast(0)
    Column {
        if (!store.loaded) {
            WebToolsLoadingState(store.message)
            if (store.message != null) NexoSettingsArrowPreference(title = stringResource(R.string.cloud_tools_retry), onClick = store::reload)
        } else {
            ProviderSection("云端工具") {
                NexoSettingsSwitchPreference(
                    title = stringResource(R.string.cloud_tools_enable),
                    checked = store.settings.enabled,
                    enabled = store.editable,
                    onCheckedChange = { store.edit(store.settings.copy(enabled = it)) },
                )
                NexoSettingsDropdownPreference(
                    title = stringResource(R.string.cloud_tools_capability),
                    items = definitions.map { it.label },
                    selectedIndex = index,
                    onSelectedIndexChange = { definitions.getOrNull(it)?.let { definition -> selected = definition.operation } },
                    maxHeight = 320.dp,
                )
                if (store.credentialsError != null) NexoSettingsArrowPreference(
                    title = stringResource(R.string.cloud_tools_retry_credentials),
                    summary = store.credentialsError,
                    onClick = store::retryCredentials,
                )
            }
            key(selected) { CloudCapabilitySection(store, definitions[index], onProvider) }
        }
    }
}

@Composable
private fun ConnectedCapabilitiesDialog(
    onClose: () -> Unit,
    onOpenRoute: (AppRoute) -> Unit,
) {
    val context = LocalContext.current.applicationContext
    val cloud by remember { CloudToolsSettingsRepository.settingsFlow() }.collectAsStateWithLifecycle(initialValue = null)
    val speech by remember { SpeechSettingsRepository.settingsFlow() }.collectAsStateWithLifecycle(initialValue = null)
    val web by remember { WebToolsSettingsRepository.settingsFlow() }.collectAsStateWithLifecycle(initialValue = null)
    val revision by ServiceConnectionsRepository.changes.collectAsStateWithLifecycle()
    val relayRevision by RelayCapabilityOverrideStore.changes.collectAsStateWithLifecycle()
    var configuringRelay by remember { mutableStateOf<ProviderSetting?>(null) }
    val guide by rememberProviderConfiguration<Result<ProviderGuideState>?>(null, cloud, speech, web, revision, relayRevision) { rows ->
        val cloudSettings = cloud ?: return@rememberProviderConfiguration null
        val speechSettings = speech ?: return@rememberProviderConfiguration null
        val webSettings = web ?: return@rememberProviderConfiguration null
        providerGuide.overview(context, rows, cloudSettings, speechSettings, webSettings)
    }
    NexoWindowDialog(show = true, title = "厂家能力指南", onDismissRequest = onClose) {
        val state = guide?.getOrNull()
        LazyColumn(Modifier.heightIn(max = 420.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            when {
                guide == null -> item("loading") { BasicComponent(title = "正在读取厂家能力") }
                state == null -> item("error") { BasicComponent(title = "暂时无法读取厂家能力") }
                else -> {
                    if (state.unlocked.isNotEmpty()) {
                        item("unlocked_section") {
                            ProviderGuideSection(title = "已解锁厂家") {
                                state.unlocked.forEachIndexed { index, item ->
                                    if (index > 0) NexoHairlineDivider(startInset = 58.dp, endInset = 14.dp)
                                    val ready = item.account.capabilities
                                        .filter { it.selectable }
                                        .joinToString(" · ") { it.label }
                                    val pending = item.account.capabilities
                                        .filterNot { it.selectable }
                                        .joinToString(" · ") { it.label }
                                    val summary = when {
                                        ready.isNotBlank() && pending.isNotBlank() -> "$ready（待启用：$pending）"
                                        ready.isNotBlank() -> ready
                                        pending.isNotBlank() -> "待启用：$pending"
                                        else -> "已连接"
                                    }
                                    val logo = item.provider?.let { provider ->
                                        providerBrandLogoRes(provider)
                                            ?: if (provider.baseUrl.contains("volces.com", ignoreCase = true)) magpieBrandLogoRes("doubao") else null
                                    }
                                    ProviderGuideRow(
                                        logoRes = logo,
                                        title = item.account.name,
                                        subtitle = summary,
                                        onClick = { onOpenRoute(AppRoute.ModelProviderDetail(item.account.id)) },
                                    )
                                }
                            }
                        }
                    }
                    if (state.unlockable.isNotEmpty()) {
                        item("unlockable_section") {
                            ProviderGuideSection(title = "可解锁厂家") {
                                state.unlockable.forEachIndexed { index, item ->
                                    if (index > 0) NexoHairlineDivider(startInset = 58.dp, endInset = 14.dp)
                                    val logo = providerBrandLogoRes(item.sourceType) ?: magpieBrandLogoRes(item.brandKey)
                                    val target = item.providerId?.let { AppRoute.ModelProviderDetail(it) }
                                        ?: AppRoute.ModelProviders
                                    ProviderGuideRow(
                                        logoRes = logo,
                                        title = item.name,
                                        subtitle = "支持：${item.capabilities.joinToString(" · ")}",
                                        onClick = { onOpenRoute(target) },
                                    )
                                }
                            }
                        }
                    }
                    item("relay_section") {
                        RelayCapabilitiesGuideSection(
                            relayProviders = state.relayProviders,
                            relayOverrides = state.relayOverrides,
                            onAddRelay = { onOpenRoute(AppRoute.ModelProviders) },
                            onOpenProvider = { providerId -> onOpenRoute(AppRoute.ModelProviderDetail(providerId)) },
                            onConfigureRelay = { provider -> configuringRelay = provider },
                        )
                    }
                    if (state.unlocked.isEmpty() && state.unlockable.isEmpty() && state.relayProviders.isEmpty()) {
                        item("empty") { BasicComponent(title = "暂无可显示的厂家能力") }
                    }
                }
            }
        }
        Spacer(Modifier.height(10.dp))
        NexoHairlineDivider()
        Spacer(Modifier.height(10.dp))
        NexoEqualButtonRow(
            actions = listOf(
                NexoDialogActionSpec(text = "管理云端模型", onClick = { onOpenRoute(AppRoute.ModelProviders) }, primary = true),
                NexoDialogActionSpec(text = "关闭", onClick = onClose),
            ),
        )
    }
    val targetRelay = configuringRelay
    if (targetRelay != null) {
        RelayCapabilityConfigDialog(
            provider = targetRelay,
            initial = guide?.getOrNull()?.relayOverrides?.get(targetRelay.id),
            onDismiss = { configuringRelay = null },
        )
    }
}

@Composable
private fun ProviderGuideSection(
    title: String,
    content: @Composable () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = title,
            fontSize = 12.5.sp,
            lineHeight = 17.sp,
            fontWeight = FontWeight.SemiBold,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            modifier = Modifier.padding(horizontal = 4.dp),
        )
        NexoSettingsSurface(content = content)
    }
}

@Composable
private fun ProviderGuideRow(
    logoRes: Int?,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .nexoTactileBounce(pressedScale = 0.978f, label = "guide:$title")
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        UnifiedBrandAvatar(
            logoRes = logoRes,
            size = 34.dp,
            cornerRadius = 9.dp,
        )
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                fontSize = 14.5.sp,
                lineHeight = 20.sp,
                fontWeight = FontWeight.Medium,
                color = MiuixTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = subtitle,
                fontSize = 12.sp,
                lineHeight = 16.sp,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Icon(
            imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
            contentDescription = null,
            tint = MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.65f),
            modifier = Modifier.size(18.dp),
        )
    }
}
