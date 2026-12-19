package io.github.mangi.nexo.ui.screens.tools

import io.github.mangi.nexo.application.capability.ConfiguredCapabilities
import io.github.mangi.nexo.ui.rememberProviderConfiguration
import io.github.mangi.nexo.data.provider.SharedProviderCredentials
import io.github.mangi.nexo.ui.pages.providers.SharedModelAccountPreference
import io.github.mangi.nexo.ui.navigation.EntryBackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ErrorOutline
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.data.repository.providerCredential
import io.github.mangi.nexo.data.model.CloudCapabilities
import io.github.mangi.nexo.data.model.CloudCapabilityDefinition
import io.github.mangi.nexo.data.model.CloudCapabilityRoute
import io.github.mangi.nexo.ui.components.ListEmptyState
import io.github.mangi.nexo.ui.components.MiuixDialogActions
import io.github.mangi.nexo.ui.components.MiuixScaffoldPage
import io.github.mangi.nexo.ui.components.NexoSettingsTabs
import io.github.mangi.nexo.ui.components.StatusError
import io.github.mangi.nexo.ui.components.StatusSuccess
import io.github.mangi.nexo.ui.components.StatusWarning
import io.github.mangi.nexo.ui.navigation.AppRoute
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.InfiniteProgressIndicator
import top.yukonga.miuix.kmp.basic.Text
import io.github.mangi.nexo.ui.components.NexoTextButton as TextButton
import io.github.mangi.nexo.ui.components.NexoTextField as TextField
import top.yukonga.miuix.kmp.theme.MiuixTheme
import io.github.mangi.nexo.ui.components.NexoWindowDialog as WindowDialog
import io.github.mangi.nexo.ui.components.NexoSettingsArrowPreference as ArrowPreference
import io.github.mangi.nexo.ui.components.NexoSettingsCard as Card
import io.github.mangi.nexo.ui.components.NexoSettingsDropdownPreference as DropdownPreference
import io.github.mangi.nexo.ui.components.NexoSettingsSmallTitle as SmallTitle
import io.github.mangi.nexo.ui.components.NexoSettingsSwitchPreference as SwitchPreference

@Composable
internal fun CloudToolsSettingsScreen(
    onBack: () -> Unit,
    onNavigate: (AppRoute) -> Unit,
) {
    val context = LocalContext.current
    var draftGeneration by remember { mutableIntStateOf(0) }
    val store = key(draftGeneration) {
        val scope = rememberCoroutineScope()
        remember(context, scope) { CloudToolsSettingsStore(context, scope) }
    }
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var selectedOperation by rememberSaveable { mutableStateOf(cloudCapabilityGroups.first().operations.first()) }
    var provider by rememberSaveable { mutableStateOf("deepseek") }
    var leaveAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    val capabilitiesList = rememberLazyListState()
    val providersList = rememberLazyListState()
    val group = cloudCapabilityGroups.indexOfFirst { selectedOperation in it.operations }.coerceAtLeast(0)
    val chosen = cloudCapabilityGroups[group]
    // Older saved screen state may still point to the removed web group.
    val operation = selectedOperation.takeIf { it in chosen.operations } ?: chosen.operations.first()
    fun leave(action: () -> Unit) {
        if (store.saving) return
        if (store.hasUnsavedChanges) leaveAction = action else action()
    }
    EntryBackHandler(enabled = store.saving || store.hasUnsavedChanges) { leave(onBack) }

    MiuixScaffoldPage(
        title = stringResource(R.string.cloud_tools_title),
        onBack = { leave(onBack) },
        modifier = Modifier.imePadding(),
        listState = if (tab == 0) capabilitiesList else providersList,
        aboveContent = {
            NexoSettingsTabs(
                tabs = listOf(stringResource(R.string.cloud_tools_tab_capabilities),
                    stringResource(R.string.cloud_tools_tab_providers)),
                selectedTab = tab,
                onTabSelected = { tab = it },
            )
        },
        actions = {
            TextButton(
                text = stringResource(if (store.saving) R.string.cloud_tools_saving else R.string.cloud_tools_save),
                onClick = store::save,
                enabled = store.editable && store.hasUnsavedChanges,
            )
        },
        overlay = {
            WindowDialog(
                show = leaveAction != null,
                title = stringResource(R.string.cloud_tools_pending_title),
                onDismissRequest = { leaveAction = null },
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    Text(stringResource(R.string.cloud_tools_pending_leave), style = MiuixTheme.textStyles.body2)
                    MiuixDialogActions(
                        confirmText = stringResource(R.string.cloud_tools_discard),
                        cancelText = stringResource(R.string.cloud_tools_keep_editing),
                        onCancel = { leaveAction = null },
                        onConfirm = {
                            val action = leaveAction
                            leaveAction = null
                            if (action != null && !store.saving) {
                                // Credential links can push another route while this entry is retained.
                                // Discard here too, rather than only relying on the entry being disposed.
                                draftGeneration++
                                action()
                            }
                        },
                    )
                }
            }
        },
    ) {
        if (tab == 0) {
            item(key = "capability_selection") {
                SmallTitle(stringResource(R.string.cloud_tools_tab_capabilities))
                CloudCard {
                    val groups = cloudCapabilityGroups
                    DropdownPreference(
                        title = stringResource(R.string.cloud_tools_group),
                        items = groups.map { stringResource(it.title) },
                        selectedIndex = group,
                        onSelectedIndexChange = { index ->
                            groups.getOrNull(index)?.let {
                                selectedOperation = it.operations.first()
                            }
                        },
                    )
                    DropdownPreference(
                        title = stringResource(R.string.cloud_tools_capability),
                        items = chosen.operations.map { cloudCapabilityLabel(it) },
                        selectedIndex = chosen.operations.indexOf(operation),
                        onSelectedIndexChange = { index -> chosen.operations.getOrNull(index)?.let { selectedOperation = it } },
                    )
                }
            }
        }
        if (!store.loaded) {
            item(key = "loading") {
                if (store.message != null) {
                    ListEmptyState(
                        title = store.message.orEmpty(),
                        icon = Icons.Rounded.ErrorOutline,
                        action = {
                            TextButton(stringResource(R.string.cloud_tools_retry), onClick = store::reload,
                                enabled = !store.loading)
                        },
                    )
                } else Box(Modifier.fillMaxWidth().padding(vertical = 48.dp), contentAlignment = Alignment.Center) {
                    InfiniteProgressIndicator(size = 24.dp)
                }
            }
            return@MiuixScaffoldPage
        }
        item(key = "overview") {
            CloudNote(stringResource(R.string.cloud_tools_upload_note), modifier = Modifier.padding(top = 8.dp))
        }
        if (tab == 0) {
            item(key = "master") {
                CloudCard {
                    SwitchPreference(
                        title = stringResource(R.string.cloud_tools_enable),
                        summary = stringResource(R.string.cloud_tools_enable_summary),
                        checked = store.settings.enabled,
                        enabled = store.editable,
                        onCheckedChange = { store.edit(store.settings.copy(enabled = it)) },
                    )
                }
            }
            val definition = CloudCapabilities.definitions.firstOrNull { it.operation == operation }
                ?: CloudCapabilities.definitions.first()
            item(key = "route-$operation") {
                CloudCapabilitySection(
                    store = store,
                    definition = definition,
                    onProvider = {
                        if (it == "elevenlabs") leave { onNavigate(AppRoute.ModelProviders) }
                        else { provider = it; tab = 1 }
                    },
                )
            }
        } else {
            item(key = "provider_selector") {
                SmallTitle(stringResource(R.string.cloud_tools_tab_providers))
                CloudCard {
                    DropdownPreference(
                        title = stringResource(R.string.cloud_tools_provider),
                        items = cloudProviders.map { stringResource(cloudToolProviderLabel(it)) },
                        selectedIndex = cloudProviders.indexOf(provider).coerceAtLeast(0),
                        onSelectedIndexChange = { index -> cloudProviders.getOrNull(index)?.let { provider = it } },
                    )
                    BasicComponent(
                        title = credentialStatus(store, provider),
                        summary = stringResource(R.string.cloud_tools_not_verified),
                    )
                }
            }
            if (store.credentialsError != null) item(key = "credential_error") {
                Column(Modifier.padding(horizontal = 28.dp, vertical = 4.dp)) {
                    Text(store.credentialsError.orEmpty(), style = MiuixTheme.textStyles.footnote2, color = StatusError)
                    TextButton(
                        text = stringResource(if (store.loading) R.string.cloud_tools_loading else R.string.cloud_tools_retry_credentials),
                        onClick = store::retryCredentials,
                        enabled = store.editable,
                    )
                }
            }
            item(key = "credential_center") {
                CloudCard {
                    ArrowPreference(title = "服务账户与凭据",
                        onClick = { leave { onNavigate(AppRoute.ModelProviders) } })
                }
            }
            item(key = "provider-$provider") {
                key(provider) { CloudProviderSection(store, provider) }
            }
        }
        item(key = "save") { CloudSaveBlock(store) }
    }
}

@Composable
internal fun CloudCapabilitySection(store: CloudToolsSettingsStore, definition: CloudCapabilityDefinition,
    onProvider: (String) -> Unit) {
    val route = store.settings.routes[definition.operation]
        ?: CloudCapabilityRoute(primary = definition.providers.first())
    val settings = store.settings
    val credentials = store.credentials
    val configured by rememberProviderConfiguration(emptyList<ConfiguredCapabilities.CloudChoice>(), definition, settings, credentials) { providers ->
        ConfiguredCapabilities.cloudChoices(definition, settings, credentials, providers)
    }
    fun current(backend: String): ConfiguredCapabilities.CloudChoice? {
        val id = ConfiguredCapabilities.cloudAccountId(store.settings, backend)
        val entries = configured.filter { it.backend == backend }
        if (id != null) return entries.singleOrNull { it.accountId == id }
        return entries.firstOrNull { it.accountId == null } ?: entries.singleOrNull()?.takeUnless {
            backend == "bailian" && store.settings.bailian.baseUrl.isBlank()
        }
    }
    val primary = current(route.primary)
    val backup = current(route.backup)
    val primaryOptions = listOf(primary) + configured.filterNot { it == primary }
    val backupOptions = if (route.backup.isNotBlank()) listOf(backup, null) + configured.filterNot {
        it.backend == route.primary || it == backup
    } else listOf(null) + configured.filterNot { it.backend == route.primary }
    fun apply(choice: ConfiguredCapabilities.CloudChoice, isBackup: Boolean) {
        val settings = store.settings
        val next = ConfiguredCapabilities.selectCloudAccount(settings, choice)
        val updated = if (isBackup) route.copy(backup = choice.backend) else route.copy(primary = choice.backend,
            backup = route.backup.takeUnless { it == choice.backend }.orEmpty())
        store.edit(next.copy(routes = next.routes + (definition.operation to updated)))
    }
    val timeoutOptions = (listOf(30, 60, 120, 180, 300, 600) + route.timeoutSeconds).distinct().sorted()
    val sizeOptions = (listOf(1, 5, 8, 10, 20, 32, 64, 100) + route.maxFileMiB).distinct().sorted()
    Column {
        SmallTitle(definition.label)
        CloudCard {
            SwitchPreference(
                title = stringResource(R.string.cloud_tools_capability_enable),
                checked = route.enabled,
                enabled = store.editable,
                onCheckedChange = { store.editRoute(definition.operation, route.copy(enabled = it)) },
            )
            key(primaryOptions, route.primary) {
                DropdownPreference(title = stringResource(R.string.cloud_tools_primary),
                    summary = if (route.primary in setOf("deepseek", "bailian")) "同一服务商的云工具共用账户" else null,
                    items = primaryOptions.map { choice -> choice?.accountName ?: choice?.let { stringResource(cloudToolProviderLabel(it.backend)) }
                        ?: "${stringResource(cloudToolProviderLabel(route.primary))} · 待配置" }, selectedIndex = 0,
                    enabled = store.editable && primaryOptions.size > 1, maxHeight = 320.dp,
                    onSelectedIndexChange = { index -> if (index > 0) primaryOptions.getOrNull(index)?.let { apply(it, false) } })
            }
            key(backupOptions, route.backup) {
                DropdownPreference(title = stringResource(R.string.cloud_tools_backup),
                    items = backupOptions.mapIndexed { i, choice -> choice?.accountName ?: choice?.let { stringResource(cloudToolProviderLabel(it.backend)) }
                        ?: if (i == 0 && route.backup.isNotBlank()) "${stringResource(cloudToolProviderLabel(route.backup))} · 待配置"
                        else stringResource(R.string.cloud_tools_backup_none) }, selectedIndex = 0,
                    enabled = store.editable && backupOptions.size > 1, maxHeight = 320.dp,
                    onSelectedIndexChange = { index -> if (index in 1 until backupOptions.size) {
                        val choice = backupOptions[index]
                        if (choice == null) store.editRoute(definition.operation, route.copy(backup = "")) else apply(choice, true)
                    } })
            }
            DropdownPreference(
                title = stringResource(R.string.cloud_tools_timeout),
                items = timeoutOptions.map { stringResource(R.string.cloud_tools_seconds, it) },
                selectedIndex = timeoutOptions.indexOf(route.timeoutSeconds),
                enabled = store.editable,
                onSelectedIndexChange = { index -> timeoutOptions.getOrNull(index)?.let {
                    store.editRoute(definition.operation, route.copy(timeoutSeconds = it))
                } },
            )
            DropdownPreference(
                title = stringResource(R.string.cloud_tools_file_limit),
                summary = stringResource(R.string.cloud_tools_file_limit_summary),
                items = sizeOptions.map { "$it MiB" },
                selectedIndex = sizeOptions.indexOf(route.maxFileMiB),
                enabled = store.editable,
                onSelectedIndexChange = { index -> sizeOptions.getOrNull(index)?.let {
                    store.editRoute(definition.operation, route.copy(maxFileMiB = it))
                } },
            )
            ArrowPreference(
                title = stringResource(R.string.cloud_tools_configure_provider, stringResource(cloudToolProviderLabel(route.primary))),
                summary = if (route.primary == "elevenlabs") stringResource(R.string.provider_music_models)
                    else credentialStatus(store, route.primary),
                onClick = { onProvider(route.primary) },
            )
        }
        CloudNote(stringResource(capabilityDescription(definition.operation)))
        if (definition.operation == "ocr") CloudNote(stringResource(R.string.cloud_tools_backup_note))
    }
}

@Composable
internal fun CloudProviderSection(store: CloudToolsSettingsStore, provider: String) {
    val settings = store.settings
    val credentials = store.credentials
    when (provider) {
        "deepseek" -> {
            CloudCard {
                SharedModelAccountPreference(settings.deepSeek.baseUrl, settings.deepSeekAccountId,
                    credentials.deepSeekApiKey.isNotBlank(), store.editable, SharedProviderCredentials::deepSeek) { id ->
                    store.edit(settings.copy(deepSeekAccountId = id))
                }
                CloudFields {
                    CloudField(stringResource(R.string.cloud_tools_base_url), settings.deepSeek.baseUrl,
                        enabled = store.editable, url = true,
                        onChange = { store.edit(settings.copy(deepSeek = settings.deepSeek.copy(baseUrl = it.trim()))) })
                    CloudField(stringResource(R.string.cloud_tools_model), settings.deepSeek.model,
                        enabled = store.editable,
                        onChange = { store.edit(settings.copy(deepSeek = settings.deepSeek.copy(model = it.trim()))) })
                }
            }
            CloudNote(stringResource(R.string.cloud_tools_deepseek_note))
        }
        "bailian" -> {
            val config = settings.bailian
            var selectedModel by rememberSaveable { mutableIntStateOf(0) }
            val models = listOf(
                CloudModelField(R.string.cloud_tools_model_embedding, config.embeddingModel) { config.copy(embeddingModel = it) },
                CloudModelField(R.string.cloud_tools_model_rerank, config.rerankModel) { config.copy(rerankModel = it) },
                CloudModelField(R.string.cloud_tools_model_translation, config.translationModel) { config.copy(translationModel = it) },
            )
            CloudCard {
                SharedModelAccountPreference(settings.bailian.baseUrl, settings.bailianAccountId,
                    credentials.bailianApiKey.isNotBlank(), store.editable, SharedProviderCredentials::bailianCloud) { id ->
                    store.edit(settings.copy(bailianAccountId = id))
                }
                CloudFields {
                    CloudField(stringResource(R.string.cloud_tools_workspace), config.workspaceId,
                        enabled = store.editable,
                        onChange = { store.edit(settings.copy(bailian = config.copy(workspaceId = it.trim()))) })
                    CloudField(stringResource(R.string.cloud_tools_region), config.region,
                        enabled = store.editable,
                        onChange = { store.edit(settings.copy(bailian = config.copy(region = it.trim()))) })
                    CloudField(stringResource(R.string.cloud_tools_optional_url), config.baseUrl,
                        enabled = store.editable, url = true,
                        onChange = { store.edit(settings.copy(bailian = config.copy(baseUrl = it.trim()))) })
                }
            }
            CloudNote(stringResource(R.string.cloud_tools_bailian_note))
            SmallTitle(stringResource(R.string.cloud_tools_provider_models))
            CloudCard {
                DropdownPreference(
                    title = stringResource(R.string.cloud_tools_model_usage),
                    items = models.map { stringResource(it.title) },
                    selectedIndex = selectedModel.coerceIn(models.indices),
                    onSelectedIndexChange = { selectedModel = it },
                )
                val model = models[selectedModel.coerceIn(models.indices)]
                CloudFields {
                    CloudField(stringResource(R.string.cloud_tools_model), model.value, enabled = store.editable,
                        onChange = { store.edit(settings.copy(bailian = model.update(it.trim()))) })
                }
            }
        }
        "baidu" -> {
            CloudCard {
                CloudFields {
                    CloudField(stringResource(R.string.cloud_tools_base_url), settings.baidu.baseUrl,
                        enabled = store.editable, url = true,
                        onChange = { store.edit(settings.copy(baidu = settings.baidu.copy(baseUrl = it.trim()))) })
                }
            }
            CloudNote(stringResource(R.string.cloud_tools_baidu_note))
        }
        "tencent" -> {
            val config = settings.tencent
            CloudCard {
                CloudFields {
                    CloudField(stringResource(R.string.cloud_tools_region), config.region,
                        enabled = store.editable,
                        onChange = { store.edit(settings.copy(tencent = config.copy(region = it.trim()))) })
                    CloudField(stringResource(R.string.cloud_tools_base_url), config.baseUrl,
                        enabled = store.editable, url = true,
                        onChange = { store.edit(settings.copy(tencent = config.copy(baseUrl = it.trim()))) })
                    CloudField(stringResource(R.string.cloud_tools_biz_type), config.bizType,
                        enabled = store.editable,
                        onChange = { store.edit(settings.copy(tencent = config.copy(bizType = it.trim()))) })
                }
            }
            CloudNote(stringResource(R.string.cloud_tools_tencent_note))
        }
    }
}

@Composable
private fun credentialStatus(store: CloudToolsSettingsStore, provider: String): String {
    val settings = store.settings
    val credentials = store.credentials
    val effectiveReady by rememberProviderConfiguration(credentials.configured(provider), settings, credentials, provider) { providers ->
        io.github.mangi.nexo.data.repository.resolveCloudProviderCredentials(settings.copy(enabled = true), credentials, providers)
            .credentials.configured(provider)
    }
    val account = when (provider) {
        "deepseek" -> settings.deepSeekAccountId
        "bailian" -> settings.bailianAccountId
        else -> null
    }
    if (effectiveReady && (account != null || !credentials.configured(provider))) return "复用模型提供商账户"
    if (account != null) return "所选模型提供商账户不可用"
    return stringResource(when {
        !store.credentialsReadable -> R.string.cloud_tools_credential_unreadable
        store.credentials.configured(provider) -> R.string.cloud_tools_credential_saved
        providerCredential(store.credentials, provider).any { it.isNotBlank() } -> R.string.cloud_tools_credential_incomplete
        else -> R.string.cloud_tools_credential_missing
    })
}

@Composable
private fun CloudFields(content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp), content = content)
}

@Composable
private fun CloudField(label: String, value: String, enabled: Boolean,
    url: Boolean = false, onChange: (String) -> Unit) {
    TextField(
        value = value,
        onValueChange = onChange,
        label = label,
        enabled = enabled,
        singleLine = true,
        maxLines = 1,
        modifier = Modifier.fillMaxWidth(),
        keyboardOptions = KeyboardOptions(
            keyboardType = if (url) KeyboardType.Uri else KeyboardType.Text,
            autoCorrectEnabled = false,
        ),
    )
}

@Composable
private fun CloudCard(content: @Composable ColumnScope.() -> Unit) {
    Card(modifier = Modifier.padding(horizontal = 16.dp).padding(bottom = 8.dp), content = content)
}

@Composable
private fun CloudNote(text: String, modifier: Modifier = Modifier) {
    Text(text, style = MiuixTheme.textStyles.footnote2, color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        modifier = modifier.padding(horizontal = 28.dp).padding(bottom = 12.dp))
}

@Composable
internal fun CloudSaveBlock(store: CloudToolsSettingsStore) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(top = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = stringResource(if (store.hasUnsavedChanges) R.string.cloud_tools_pending else R.string.cloud_tools_no_pending),
            style = MiuixTheme.textStyles.footnote2,
            color = if (store.hasUnsavedChanges) StatusWarning else MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
        TextButton(
            text = stringResource(if (store.saving) R.string.cloud_tools_saving else R.string.cloud_tools_save),
            onClick = store::save,
            enabled = store.editable && store.hasUnsavedChanges,
            colors = ButtonDefaults.textButtonColorsPrimary(),
            modifier = Modifier.fillMaxWidth(),
        )
        store.message?.let {
            Text(it, style = MiuixTheme.textStyles.footnote2,
                color = if (store.messageIsError) StatusError else StatusSuccess, textAlign = TextAlign.Center)
        }
    }
}

internal val cloudProviders = listOf("deepseek", "bailian", "baidu", "tencent")
private data class CloudCapabilityGroup(@StringRes val title: Int, val operations: List<String>)
private val cloudCapabilityGroups = listOf(
    CloudCapabilityGroup(R.string.cloud_tools_group_documents, listOf("ocr", "file_upload", "file_question", "file_status",
        "file_list", "file_delete", "baidu_ocr", "document_parse", "document_status", "table_recognize")),
    CloudCapabilityGroup(R.string.cloud_tools_group_visual, listOf("vision", "image_generate", "image_edit", "image_status",
        "video_understand", "video_generate", "video_status", "media_tasks")),
    CloudCapabilityGroup(R.string.provider_music_models, listOf("music_generate")),
    CloudCapabilityGroup(R.string.cloud_tools_group_retrieval, listOf("embedding", "rerank", "translate")),
    CloudCapabilityGroup(R.string.cloud_tools_group_moderation, listOf("moderate")),
)

private fun cloudCapabilityLabel(operation: String): String =
    CloudCapabilities.definitions.firstOrNull { it.operation == operation }?.label.orEmpty()

private data class CloudModelField(@StringRes val title: Int, val value: String,
    val update: (String) -> io.github.mangi.nexo.data.model.CloudBailianConfig)

@StringRes
internal fun cloudToolProviderLabel(provider: String): Int = when (provider) {
    "elevenlabs" -> R.string.cloud_tools_provider_elevenlabs
    "bailian" -> R.string.cloud_tools_provider_bailian
    "baidu" -> R.string.cloud_tools_provider_baidu
    "tencent" -> R.string.cloud_tools_provider_tencent
    else -> R.string.cloud_tools_provider_deepseek
}

@StringRes
private fun capabilityDescription(operation: String): Int = when (operation) {
    "ocr", "baidu_ocr" -> R.string.cloud_tools_description_ocr
    "file_upload" -> R.string.cloud_tools_description_upload
    "file_question" -> R.string.cloud_tools_description_question
    "file_delete" -> R.string.cloud_tools_description_delete
    "file_list", "file_status" -> R.string.cloud_tools_description_files
    "document_parse", "document_status", "table_recognize" -> R.string.cloud_tools_description_parse
    "vision", "video_understand" -> R.string.cloud_tools_description_understand
    "image_generate", "image_edit", "image_status" -> R.string.cloud_tools_description_image
    "video_generate", "video_status" -> R.string.cloud_tools_description_video
    "music_generate" -> R.string.cloud_tools_description_music
    "media_tasks" -> R.string.cloud_tools_description_tasks
    "embedding", "rerank" -> R.string.cloud_tools_description_retrieval
    "translate" -> R.string.cloud_tools_description_translation
    else -> R.string.cloud_tools_description_moderation
}
